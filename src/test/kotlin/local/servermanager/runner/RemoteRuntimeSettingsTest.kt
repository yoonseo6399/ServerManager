package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import org.springframework.web.socket.TextMessage
import org.springframework.web.socket.WebSocketSession
import java.net.ServerSocket
import kotlin.io.path.*
import kotlin.test.*

/** The manager validates memory, Java and JVM options against the machine that runs the server, not against itself. */
class RemoteRuntimeSettingsTest {
    private val manager=ServerManager()
    private val created=mutableListOf<String>()
    @AfterEach fun cleanup() {
        manager.shutdown()
        created.forEach {id->manager.root.resolve(id).toFile().deleteRecursively()}
    }
    private val java21="/runner/jdk-21/bin/java";private val java17="/runner/jdk-17/bin/java"
    private class FakeRunner(var report:RunnerRuntimeReport?):RemoteController {
        val started=mutableListOf<Instance>()
        override fun runnerRuntime(runnerId:String)=report
        override fun supportsJavaSelection(instance:Instance)=report?.features?.contains(RunnerRuntimeReport.JAVA_SELECT)==true
        override fun supportsJvmArgs(instance:Instance)=report?.features?.contains(RunnerRuntimeReport.JVM_ARGS)==true
        override fun start(instance:Instance){started.add(instance)}
        override fun stop(instance:Instance) {}
        override fun restart(instance:Instance) {}
        override fun command(instance:Instance,value:String) {}
    }
    private fun report(maxHeap:Long=6000,features:List<String> = RunnerRuntimeReport.CURRENT)=RunnerRuntimeReport(
        listOf(JavaRuntime(java21,21,"21.0.5","Temurin",true),JavaRuntime(java17,17,"17.0.9","Temurin")),
        RunnerMemory(maxHeap+1024,3000,1024,maxHeap,0,maxHeap),features=features)
    private fun remoteInstance(runner:FakeRunner):Instance {
        manager.attachRemoteController(runner)
        val i=manager.create(CreateRequest("remote-runtime-fixture","21.1.249",ServerSocket(0).use {it.localPort},512))["config"] as Instance
        created+=i.id
        manager.serverDir(i.id).resolve("server-manager-runtime.json").writeText("""{"loader":"NeoForge","minecraft":"1.21.1","loaderVersion":"21.1.249","requiredJava":21}""")
        manager.assignRunner(i.id,"runner")
        return manager.instance(i.id)
    }
    private fun request(i:Instance,memory:Int=2048,runnerJava:String?=null,jvm:List<String>?=null,javaPath:String="/manager/does/not/have/this/java")=
        CreateRequest(i.name,i.loaderVersion,i.port,memory,javaPath,i.loader,i.minecraft,runnerJava,jvm)

    @Test fun `memory limit and java list come from the runner report`() {
        val runner=FakeRunner(report(maxHeap=6000));val i=remoteInstance(runner)
        val capacity=manager.capacityFor(i.id)
        assertEquals("RUNNER",capacity.source);assertEquals(6000,capacity.maxHeapMb)
        val view=manager.runtimeView(i.id)
        assertEquals(21,view["requiredJava"]);assertEquals(2,(view["javas"] as List<*>).size);assertEquals(true,view["javaSelectionSupported"])
        assertFailsWith<IllegalArgumentException> {manager.update(i.id,request(i,memory=7000))}
        // A javaPath that only exists on the runner (or nowhere on the manager) must not block saving a remote server.
        manager.update(i.id,request(i,memory=6000,runnerJava=java21,jvm=listOf("-XX:+UseG1GC")))
        val saved=manager.instance(i.id)
        assertEquals(6000,saved.memoryMb);assertEquals(java21,saved.runnerJava);assertEquals(listOf("-XX:+UseG1GC"),saved.jvmArgs)
    }
    @Test fun `only reported and new enough Java can be chosen`() {
        val runner=FakeRunner(report());val i=remoteInstance(runner)
        assertFailsWith<IllegalStateException> {manager.update(i.id,request(i,runnerJava="/usr/bin/evil"))}
        assertFailsWith<IllegalArgumentException> {manager.update(i.id,request(i,runnerJava=java17))}
        assertFailsWith<IllegalArgumentException> {manager.update(i.id,request(i,jvm=listOf("-XX:OnError=calc")))}
    }
    @Test fun `older runners keep working and refuse only the settings they cannot carry`() {
        val runner=FakeRunner(null);val i=remoteInstance(runner)
        assertEquals("UNKNOWN",manager.capacityFor(i.id).source)
        manager.update(i.id,request(i,memory=30000)) // runner enforces its own limit at start
        assertFailsWith<IllegalStateException> {manager.update(i.id,request(i,runnerJava=java21))}
        assertFailsWith<IllegalStateException> {manager.update(i.id,request(i,jvm=listOf("-XX:+UseG1GC")))}
        // Settings saved while a newer runner was attached cannot be sent to an older one.
        runner.report=report();manager.update(i.id,request(i,runnerJava=java21,jvm=listOf("-XX:+UseG1GC")))
        runner.report=report(features=emptyList())
        val failure=assertFails {manager.start(i.id)}
        assertTrue("0.7.0-beta.38" in failure.message.orEmpty(),failure.message)
        assertTrue(runner.started.isEmpty())
    }
    @Test fun `changing the runner resets the Java choice and local servers cannot use one`() {
        val runner=FakeRunner(report());val i=remoteInstance(runner)
        manager.update(i.id,request(i,runnerJava=java21))
        manager.assignRunner(i.id,null)
        assertNull(manager.instance(i.id).runnerJava)
        assertEquals("LOCAL",manager.capacityFor(i.id).source)
        val local=manager.instance(i.id)
        assertFailsWith<IllegalArgumentException> {manager.update(i.id,request(local,runnerJava=java21,javaPath=System.getProperty("java.home")+"/bin/java"))}
    }
}

class RunnerRuntimeReportGatewayTest {
    @Test fun `runtime reports are kept per connected runner and bounded`() {
        val manager=ServerManager()
        val registry=mock(RunnerRegistry::class.java)
        `when`(registry.active("runner")).thenReturn(RunnerDevice("runner","fixture","MAC","user","key","now"))
        `when`(registry.online("runner")).thenReturn(true)
        val session=mock(WebSocketSession::class.java)
        `when`(session.attributes).thenReturn(mutableMapOf<String,Any>("runnerId" to "runner"))
        val open=java.util.concurrent.atomic.AtomicBoolean(true)
        `when`(session.isOpen).thenAnswer {open.get()}
        val gateway=RunnerGateway(registry,manager)
        try {
            gateway.afterConnectionEstablished(session)
            assertNull(gateway.runnerRuntime("runner"))
            val javas=(1..80).map {JavaRuntime("/j$it",21,"21","v")}+JavaRuntime("/bad",200,"200")
            val report=RunnerRuntimeReport(javas,RunnerMemory.of(8192,1000,0),features=RunnerRuntimeReport.CURRENT)
            val mapper=jacksonObjectMapper()
            gateway.handleMessage(session,TextMessage(mapper.writeValueAsString(RunnerMessage("runtime-capability",state="JAVA_SELECT_V1",detail=mapper.writeValueAsString(report)))))
            val stored=assertNotNull(gateway.runnerRuntime("runner"))
            assertEquals(64,stored.javas.size);assertTrue(stored.javas.none {it.major>99})
            assertEquals(7168,stored.memory.maxHeapMb)
            val remote=Instance("x","n",loaderVersion="21.1.249",port=1,memoryMb=512,javaPath="j",runnerId="runner")
            assertTrue(gateway.supportsJavaSelection(remote) && gateway.supportsJvmArgs(remote))
            // Unknown future fields from a newer runner do not drop its messages.
            gateway.handleMessage(session,TextMessage("""{"type":"heartbeat","version":"9.9","futureField":1}"""))
            open.set(false);gateway.afterConnectionClosed(session,org.springframework.web.socket.CloseStatus.NORMAL)
            assertNull(gateway.runnerRuntime("runner"))
        } finally {manager.shutdown()}
    }
}
