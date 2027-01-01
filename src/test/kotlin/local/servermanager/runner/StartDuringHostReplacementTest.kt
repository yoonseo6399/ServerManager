package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import java.net.ServerSocket
import java.net.http.WebSocket
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.concurrent.thread
import kotlin.io.path.*
import kotlin.test.*

/** A start that arrives while the idle resident host is exchanged. The program that is started is a real process that counts its launches. */
@DisabledOnOs(OS.WINDOWS)
class StartDuringHostReplacementTest {
    @TempDir lateinit var temp:Path
    private val id="77777777-7777-4777-8777-777777777777"
    private val mapper=jacksonObjectMapper()
    private val sent=CopyOnWriteArrayList<RunnerMessage>()
    private val agent by lazy {RunnerAgent(temp.resolve("runner").createDirectory(),RunnerIdentity("https://localhost:1","device","fixture","unused","MAC"))}
    private val game by lazy {temp.toRealPath().resolve("game").createDirectory()}
    private val launches get()=game.resolve("nogui/launches.txt").let {if(it.exists())it.readLines().size else 0}
    private val processes get()=field<ConcurrentHashMap<String,Process>>("processes")
    @Suppress("UNCHECKED_CAST") private fun <T> field(name:String)=RunnerAgent::class.java.getDeclaredField(name).also {it.isAccessible=true}.get(agent) as T
    private fun set(name:String,value:Any?)=RunnerAgent::class.java.getDeclaredField(name).also {it.isAccessible=true}.set(agent,value)
    private fun await(message:String,condition:()->Boolean){val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);while(!condition()){assertTrue(System.nanoTime()<end,"$message ${sent.takeLast(5)}");Thread.sleep(20)}}
    private val config by lazy {
        val jar=game.resolve("game.jar")
        val manifest=Manifest().apply {mainAttributes[Attributes.Name.MANIFEST_VERSION]="1.0";mainAttributes[Attributes.Name.MAIN_CLASS]="local.servermanager.FakeGameMain"
            mainAttributes[Attributes.Name.CLASS_PATH]=System.getProperty("java.class.path").split(java.io.File.pathSeparator).joinToString(" ") {Path.of(it).toUri().toString()}}
        JarOutputStream(jar.outputStream(),manifest).close()
        game.resolve("nogui").createDirectory();game.resolve("server.properties").writeText("level-name=world\n");game.resolve("eula.txt").writeText("eula=true\n")
        val socket=mock(WebSocket::class.java)
        doAnswer {sent.add(mapper.readValue(it.arguments[0].toString()));CompletableFuture.completedFuture(socket)}.`when`(socket).sendText(any(CharSequence::class.java),anyBoolean())
        field<AtomicReference<WebSocket?>>("connection").set(socket)
        temp.resolve("runner/instances/$id").createDirectories().resolve("server-folder.properties").writeText("path=$game\ninitial=false\njar=game.jar\nrequiredJava=21\n")
        Instance(id,"start",loader="Fabric",loaderVersion="0.16.14",port=ServerSocket(0).use {it.localPort},memoryMb=512,javaPath="java",runnerId="device",fileSyncEnabled=false)
    }
    private fun start():Thread {val raw=mapper.writeValueAsString(config);val method=RunnerAgent::class.java.getDeclaredMethod("beginStart",String::class.java,String::class.java).also {it.isAccessible=true};return thread {method.invoke(agent,id,raw)}}
    private fun failures()=sent.filter {it.type=="state" && it.state in setOf("START_FAILED","SYNC_FAILED")}
    @AfterEach fun end() {
        processes.values.toList().forEach {p->p.destroyForcibly();p.waitFor(5,TimeUnit.SECONDS)};agent.shutdownGracefully()
        // The runner still notes how the game ended. The folder is deleted after this.
        assertTrue(field<java.util.concurrent.ExecutorService>("workers").awaitTermination(20,TimeUnit.SECONDS),"the runner is still at work")
    }

    @Test @Timeout(60) fun `a start waits for the exchange and then runs once`() {
        config;set("hostReplacing",true);val started=start()
        await("the wait is explained"){sent.any {it.type=="log" && it.detail.orEmpty().contains("상주 서비스를 교체하고 있습니다")}}
        Thread.sleep(400);assertTrue(started.isAlive);assertEquals(0,launches,"nothing may run on the host that is going away")
        set("hostReplacing",false)
        await("the game runs"){launches==1 && processes[id]?.isAlive==true};started.join(10_000)
        assertEquals(emptyList(),failures());assertEquals(1,sent.count {it.type=="state" && it.state=="STARTING" && it.detail=="원격 Minecraft 서버 시작"})
        assertEquals(1,sent.count {it.detail.orEmpty().contains("상주 서비스를 교체하고 있습니다")},"said once")
    }
    @Test @Timeout(60) fun `a second start during the wait does not launch a second game`() {
        config;set("hostReplacing",true);val both=listOf(start(),start());Thread.sleep(300);set("hostReplacing",false)
        await("the game runs"){launches==1 && processes[id]?.isAlive==true};both.forEach {it.join(10_000);assertFalse(it.isAlive)}
        Thread.sleep(700);assertEquals(1,launches);assertEquals(emptyList(),failures())
    }
    @Test @Timeout(60) fun `an exchange that does not end is reported once and starts nothing later`() {
        config;agent.hostReplaceWaitMillis=300;set("hostReplacing",true);start().join(10_000)
        assertEquals("START_FAILED",failures().single().state);assertContains(failures().single().detail!!,"안에 끝나지 않아 서버를 시작하지 않았습니다")
        set("hostReplacing",false);Thread.sleep(700);assertEquals(0,launches);assertTrue(processes.isEmpty())
        assertTrue(field<Set<String>>("preparing").isEmpty(),"a later exchange is not held back")
        start();await("the next start works"){launches==1}
    }
    @Test @Timeout(60) fun `an update of the runner ends the wait at once`() {
        config;set("hostReplacing",true);val started=start();Thread.sleep(200);set("updatePauseRequested",true);started.join(5_000)
        assertFalse(started.isAlive);assertContains(failures().single().detail!!,"업데이트");assertEquals(0,launches);set("updatePauseRequested",false)
    }
    @Test @Timeout(60) fun `no exchange begins between the end of the wait and the running game`() {
        config;RunnerAgent::class.java.getDeclaredMethod("admitStart",String::class.java).also {it.isAccessible=true}.invoke(agent,id)
        val blocker=RunnerAgent::class.java.getDeclaredMethod("hostReplacementBlocker").also {it.isAccessible=true}.invoke(agent) as Pair<*,*>
        assertEquals("SERVER_PREPARING",blocker.first)
    }
}
