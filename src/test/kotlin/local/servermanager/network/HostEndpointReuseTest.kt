package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*

/**
 * Edward 2026-12-18: host/endpoint.json pointed at a closed port and PID 7052, which Windows had reused for an unrelated
 * service with a different start time; no game was live, yet preflight refused with HOST_UNREACHABLE_WITH_LIVE_GAME.
 * Only a proven reuse (both start times known and different) is stale; everything ambiguous stays protected.
 */
class HostEndpointReuseTest {
    private val mapper=jacksonObjectMapper()
    private val fixtures=mutableListOf<Process>()
    @AfterEach fun cleanup(){fixtures.forEach {it.destroy()}} // only processes this test started
    /** An unrelated live process standing in for the service that reused the host's PID. */
    private fun unrelated():ProcessHandle {
        val p=ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-cp",System.getProperty("java.class.path"),"local.servermanager.IdleFixtureMain").start();fixtures.add(p)
        val h=p.toHandle();val end=System.currentTimeMillis()+5000
        while(h.info().startInstant().isEmpty && System.currentTimeMillis()<end)Thread.sleep(20)
        return h
    }
    private fun started(h:ProcessHandle)=h.info().startInstant().orElseThrow().toEpochMilli()
    private fun closedPort()=freePort()
    /** The runner gives a silent host 20 seconds to answer. What it concludes afterwards does not depend on how long it waited. */
    private fun preflight(home:Path)=HostLifecycle.preflight(home,retryMillis=300)
    private fun home(pid:Long,startMillis:Long):Path {
        val home=Files.createTempDirectory("endpoint-reuse");home.resolve("host").createDirectories()
        home.resolve("host/endpoint.json").writeText(mapper.writeValueAsString(HostEndpoint(closedPort(),"c2VjcmV0",pid,"0.7.0-beta.49",1,1,startMillis)))
        return home
    }
    private fun liveGame(home:Path,h:ProcessHandle)=home.resolve("host/state.json").writeText(mapper.writeValueAsString(mapOf("instances" to listOf(mapOf("id" to "game","pid" to h.pid(),"startMillis" to started(h))))))

    @Test fun `a reused pid with a different start time and no live game is a stale endpoint`() {
        val other=unrelated()
        val result=preflight(home(other.pid(),started(other)-60_000))
        assertEquals(true to "STALE_ENDPOINT",result.ok to result.reason)
        assertTrue(other.isAlive,"the unrelated process is never touched")
    }
    @Test fun `a dead pid on a closed port stays a stale endpoint`() {
        val other=unrelated();val pid=other.pid();val start=started(other);fixtures.removeLast().apply {destroy();waitFor()}
        assertEquals(true to "STALE_ENDPOINT",preflight(home(pid,start)).let {it.ok to it.reason})
    }
    @Test fun `the same pid and start time on a closed port is protected as an unreachable live host`() {
        val other=unrelated()
        val result=preflight(home(other.pid(),started(other)))
        assertEquals(false to "HOST_UNREACHABLE_WITH_LIVE_GAME",result.ok to result.reason);assertTrue(other.isAlive)
    }
    @Test fun `an endpoint without a recorded start time is protected`() {
        val other=unrelated()
        assertEquals(false to "HOST_UNREACHABLE_WITH_LIVE_GAME",preflight(home(other.pid(),0)).let {it.ok to it.reason})
    }
    @Test fun `a reused host pid is still protected while the host records a live game or unreadable state`() {
        val other=unrelated();val game=unrelated()
        val withGame=home(other.pid(),started(other)-60_000);liveGame(withGame,game)
        assertEquals(false to "HOST_UNREACHABLE_WITH_LIVE_GAME",preflight(withGame).let {it.ok to it.reason})
        val unreadable=home(other.pid(),started(other)-60_000);unreadable.resolve("host/state.json").writeText("{not json")
        assertEquals(false to "HOST_UNREACHABLE_WITH_LIVE_GAME",preflight(unreadable).let {it.ok to it.reason})
        assertTrue(other.isAlive && game.isAlive)
    }
    @Test fun `a reachable real host passes without a stale verdict`() {
        val home=Files.createTempDirectory("endpoint-real")
        GameHostService(home,"0.7.0-beta.55").use {service->assertTrue(service.start())
            val result=HostLifecycle.preflight(home);assertTrue(result.ok);assertNull(result.reason)}
    }
}

class HostEndpointIdentityTest {
    @Test fun `only a known and different start time proves reuse`() {
        assertFalse(HostLifecycle.possiblySameProcess(alive=true,recordedStart=1000,actualStart=2000),"reused id")
        assertTrue(HostLifecycle.possiblySameProcess(alive=true,recordedStart=1000,actualStart=1000),"same start time")
        assertTrue(HostLifecycle.possiblySameProcess(alive=true,recordedStart=0,actualStart=2000),"endpoint from an older host without a start time")
        assertTrue(HostLifecycle.possiblySameProcess(alive=true,recordedStart=1000,actualStart=null),"OS cannot report the start time")
        assertFalse(HostLifecycle.possiblySameProcess(alive=false,recordedStart=1000,actualStart=1000),"dead pid")
        assertFalse(HostLifecycle.possiblySameProcess(alive=false,recordedStart=0,actualStart=null))
    }
}

object IdleFixtureMain {@JvmStatic fun main(args:Array<String>){Thread.sleep(300_000)}}
