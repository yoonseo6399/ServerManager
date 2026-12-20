package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.*
import kotlin.test.*

/** The installed runner entry point (`server-manager.jar --runner`) with Edward's stale endpoint: preflight and initHost. */
class RunnerEndpointReuseTest {
    @Test fun `packaged runner starts and spawns its own host when the stale endpoint pid was reused`() {
        val jar=Path.of("build/libs/server-manager-${Path.of("VERSION").readText().trim()}.jar").toAbsolutePath()
        assertTrue(jar.isRegularFile(),"test task must build bootJar first")
        val javaBin=Path.of(System.getProperty("java.home"),"bin","java").toString()
        val windows=System.getProperty("os.name").startsWith("Windows");val mapper=jacksonObjectMapper()
        val home=Files.createTempDirectory("runner-endpoint-reuse");home.resolve("host").createDirectories()
        val other=ProcessBuilder(javaBin,"-cp",System.getProperty("java.class.path"),"local.servermanager.IdleFixtureMain").start()
        var runner:Process?=null
        try {
            val handle=other.toHandle();val end=System.currentTimeMillis()+5000
            while(handle.info().startInstant().isEmpty && System.currentTimeMillis()<end)Thread.sleep(20)
            val reusedStart=handle.info().startInstant().orElseThrow().toEpochMilli()-60_000
            val port=java.net.ServerSocket(0).use {it.localPort}
            home.resolve("host/endpoint.json").writeText(mapper.writeValueAsString(HostEndpoint(port,"c2VjcmV0",other.pid(),"0.7.0-beta.49",1,1,reusedStart)))
            val key=Base64.getUrlEncoder().withoutPadding().encodeToString(KeyPairGenerator.getInstance("Ed25519").generateKeyPair().private.encoded)
            // Throwaway identity; the manager is an unreachable loopback port so nothing leaves the machine.
            home.resolve("identity.json").writeText(mapper.writeValueAsString(RunnerIdentity("https://127.0.0.1:9",UUID.randomUUID().toString(),"endpoint-reuse",key,if(windows)"WINDOWS" else "MAC")))
            val ready=home.resolve("ready");val log=home.resolve("runner.out")
            runner=ProcessBuilder(javaBin,"-jar",jar.toString(),"--runner").redirectErrorStream(true).redirectOutput(log.toFile())
                .also {it.environment().putAll(mapOf("SERVER_MANAGER_RUNNER_HOME" to home.toString(),"SERVER_MANAGER_RUNNER_READY_FILE" to ready.toString()))}.start()
            val deadline=System.currentTimeMillis()+90_000
            while(!ready.exists() && runner.isAlive && System.currentTimeMillis()<deadline)Thread.sleep(100)
            assertTrue(ready.exists() && runner.isAlive,"runner must pass preflight and initHost: "+log.readText().takeLast(1500))
            val endpoint=GameHostClient.readEndpoint(home)!!
            assertNotEquals(other.pid(),endpoint.pid,"a new host replaced the stale endpoint")
            assertEquals(ProcessHandle.of(endpoint.pid).orElseThrow().info().startInstant().orElseThrow().toEpochMilli(),endpoint.startMillis)
            assertTrue(other.isAlive,"the process that reused the old PID is never touched")
            assertFalse(log.readText().contains("HOST_UNREACHABLE_WITH_LIVE_GAME"))
        } finally {
            runner?.let {it.destroy();it.waitFor(15,TimeUnit.SECONDS)}
            HostLifecycle.replaceIfIdle(home) // the host this test caused, identified by PID and start time
            home.resolve("host-launch-label.txt").takeIf {it.exists()}?.readText()?.let {ProcessBuilder("/bin/launchctl","remove",it).start().waitFor()}
            other.destroy()
        }
    }
}
