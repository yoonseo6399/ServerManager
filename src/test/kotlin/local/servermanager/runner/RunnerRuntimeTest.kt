package local.servermanager

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*

class JvmArgsTest {
    @Test fun `common tuning flags and properties are accepted`() {
        val args=JvmArgs.parse(" -XX:+UseG1GC  -XX:MaxGCPauseMillis=50 -XX:-OmitStackTraceInFastThrow -Dfml.readTimeout=180 -Dlog4j2.formatMsgNoLookups=true -Xss4M -Xmn512m --add-opens=java.base/java.lang=ALL-UNNAMED -server ")
        assertEquals(9,args.size)
        assertEquals(args,JvmArgs.validate(args))
        assertEquals(emptyList(),JvmArgs.validate(null))
    }
    @Test fun `options that run programs, load code or write to arbitrary paths are refused`() {
        listOf("-XX:OnError=sh -c id","-XX:OnOutOfMemoryError=calc","-XX:OnError=calc","-javaagent:/tmp/a.jar","-agentlib:jdwp=transport=dt_socket","-agentpath:/x.so",
            "@/etc/args","-XX:Flags=/tmp/f","-XX:VMOptionsFile=f","-XX:HeapDumpPath=/etc","-XX:ErrorFile=/tmp/e","-Xbootclasspath/a:/x","-cp","-jar",
            "-Djava.library.path=/tmp","-Djava.security.manager=allow","-Dfoo=/etc/passwd","-Dfoo=http://x","-Xlog:gc:file=/tmp/gc.log","-XX:StartFlightRecording=filename=x",
            "-Djna.library.path=x","nogui","-Dfoo=a b").forEach {bad->
            assertFailsWith<IllegalArgumentException>(bad) {JvmArgs.validate(listOf(bad))}
        }
    }
    @Test fun `heap size stays in the memory setting`() {
        listOf("-Xmx8G","-Xms2G","-XX:MaxRAMPercentage=80").forEach {assertFailsWith<IllegalArgumentException>(it) {JvmArgs.validate(listOf(it))}}
    }
    @Test fun `launch arguments put user options between the heap size and the server entry`() {
        val dir=Files.createTempDirectory("jvm-args");dir.resolve("server.jar").writeText("x")
        val i=Instance("id","n","Vanilla","1.21.1","1.21.1",25565,1024,"java",jvmArgs=listOf("-XX:+UseG1GC"))
        assertEquals(listOf("java","-Xms512M","-Xmx1024M","-XX:+UseG1GC","-jar"),Launchers.arguments(i,dir).take(5))
        assertFailsWith<IllegalArgumentException> {Launchers.arguments(i.copy(jvmArgs=listOf("-XX:OnError=x")),dir)}
    }
}

class JavaRuntimesTest {
    private val dir=Files.createTempDirectory("javas")
    private fun java(name:String):Path=dir.resolve(name).also {it.writeText("#!/bin/sh\n");it.toFile().setExecutable(true)}.toRealPath()
    private val bundled=java("bundled21");private val j17=java("j17");private val j25=java("j25");private val j21b=java("j21b")
    private val majors=mapOf(bundled to 21,j17 to 17,j25 to 25,j21b to 21)
    private fun runtimes(extra:List<Path> = listOf(j17,j25,j21b))=JavaRuntimes(bundled,false,{extra},{p->majors[p]?.let {JavaRuntime(p.toString(),it,"$it.0.1","Vendor")}})

    @Test fun `automatic keeps the bundled Java when it is new enough, like earlier runners`() {
        assertEquals(bundled.toString(),runtimes().select(21,null).path)
        assertEquals(bundled.toString(),runtimes().select(17,null).path)
    }
    @Test fun `automatic falls back to the oldest installed Java that satisfies the server`() {
        assertEquals(j25.toString(),runtimes().select(25,null).path)
        val missing=assertFailsWith<IllegalStateException> {runtimes(listOf(j17)).select(25,null)}
        assertTrue("Java 25" in missing.message!! && "Java 17" in missing.message!!,missing.message)
    }
    @Test fun `an explicit choice must be a Java this runner found and new enough`() {
        assertEquals(j17.toString(),runtimes().select(17,j17.toString()).path)
        assertFailsWith<IllegalArgumentException> {runtimes().select(21,j17.toString())}
        val outside=java("not-scanned")
        assertFailsWith<IllegalStateException>("a path the runner did not discover is never executed") {runtimes().select(8,outside.toString())}
        assertFailsWith<IllegalStateException> {runtimes().select(8,"/bin/sh")}
    }
    @Test fun `duplicates through symlinks collapse`() {
        val link=dir.resolve("link-to-j17");Files.createSymbolicLink(link,j17)
        assertEquals(listOf(21,17,21,25),runtimes(listOf(j25,link,j17,j21b)).list().map {it.major})
    }
    @Test fun `list is bundled first then by version and a path found twice appears once`() {
        val list=runtimes(listOf(j25,j17,j17,j21b)).list()
        assertTrue(list.first().bundled)
        assertEquals(listOf(21,17,21,25),list.map {it.major})
        assertEquals(4,list.map {it.path}.toSet().size)
    }
    @Test fun `the real bundled Java of this test JVM is probed`() {
        val home=Path.of(JavaRuntimes.own())
        val found=JavaRuntimes.probeJava(home.toRealPath())
        assertNotNull(found);assertEquals(Runtime.version().feature(),found.major)
    }
}

class RunnerRuntimeCompatibilityTest {
    @Test fun `memory report uses the same reserve rule the runner enforces at start`() {
        val m=RunnerMemory.of(16384,4000,2048)
        assertEquals(1639,m.reservedMb);assertEquals(14745,m.maxHeapMb);assertEquals(12697,m.startableHeapMb)
        assertEquals(1024,RunnerMemory.of(4096,100,0).reservedMb)
    }
    @Test fun `instances without the new settings serialize exactly as older runners expect`() {
        val strict=jacksonObjectMapper() // older runners fail on unknown properties
        val plain=Instance("id","n",loaderVersion="21.1.249",port=25565,memoryMb=2048,javaPath="java")
        val json=strict.writeValueAsString(plain)
        assertFalse("runnerJava" in json || "jvmArgs" in json,json)
        assertEquals(plain,strict.readValue<Instance>(json))
        val tuned=strict.writeValueAsString(plain.copy(runnerJava="/j",jvmArgs=listOf("-XX:+UseG1GC")))
        assertTrue("runnerJava" in tuned && "jvmArgs" in tuned)
    }
    @Test fun `tolerant readers accept fields added by a newer peer`() {
        val tolerant=jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,false)
        val message=tolerant.readValue<RunnerMessage>("""{"type":"heartbeat","version":"9.9","futureField":{"x":1}}""")
        assertEquals("heartbeat",message.type)
        val report=tolerant.readValue<RunnerRuntimeReport>("""{"javas":[{"path":"/j","major":21,"version":"21.0.1","bundled":true,"arch":"arm64"}],"memory":{"totalMb":1,"freeMb":1,"reservedMb":1,"maxHeapMb":1,"committedHeapMb":0,"startableHeapMb":1},"features":["JAVA_SELECT_V1","LATER_V9"],"gpu":"x"}""")
        assertEquals(21,report.javas.single().major);assertTrue(RunnerRuntimeReport.JAVA_SELECT in report.features)
    }
}
