package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import java.net.http.WebSocket
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.*
import kotlin.test.*

/** The runner notices the end of a game and keeps the records its file handoff needs, whatever happens to the files meanwhile. */
@DisabledOnOs(OS.WINDOWS)
class RunnerExitRecordTest {
    @TempDir lateinit var home:Path
    private val id="66666666-6666-6666-6666-666666666666"
    private val mapper=jacksonObjectMapper()
    private val sent=CopyOnWriteArrayList<RunnerMessage>()
    private val agent by lazy {RunnerAgent(home,RunnerIdentity("https://localhost:1","device","fixture","unused","MAC"))}
    private val folder by lazy {home.resolve("instances/$id").createDirectories().also {it.resolve("server").createDirectories()}}
    private fun await(message:String,condition:()->Boolean){val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(12);while(!condition()){assertTrue(System.nanoTime()<end,message+sent.takeLast(5));Thread.sleep(20)}}
    @Suppress("UNCHECKED_CAST") private fun <T> field(name:String)=RunnerAgent::class.java.getDeclaredField(name).also {it.isAccessible=true}.get(agent) as T
    private fun run(script:String):Process {
        val socket=mock(WebSocket::class.java)
        doAnswer {sent.add(mapper.readValue(it.arguments[0].toString()));CompletableFuture.completedFuture(socket)}.`when`(socket).sendText(any(CharSequence::class.java),anyBoolean())
        field<AtomicReference<WebSocket?>>("connection").set(socket)
        val process=ProcessBuilder("/bin/sh","-c",script).redirectErrorStream(true).start()
        field<ConcurrentHashMap<String,Process>>("processes")[id]=process
        val instance=Instance(id,"exit",loaderVersion="21.1.249",port=25565,memoryMb=512,javaPath="java",runnerId="device")
        RunnerAgent::class.java.getDeclaredMethod("watch",String::class.java,Instance::class.java,Process::class.java,Map::class.java,Boolean::class.java)
            .also {it.isAccessible=true}.invoke(agent,id,instance,process,emptyMap<String,String>(),true)
        return process
    }
    private fun ended()=sent.any {it.type=="state" && it.state=="SYNCING"}

    @Test @Timeout(30) fun `an unwritable console log hides neither the output nor the end of the game`() {
        folder.resolve("console.log").createDirectory() // Stands for a full disk or a folder without write permission.
        run("echo first; echo second; exit 3")
        await("the end of the game is recorded"){ended()}
        assertEquals(listOf("first","second"),sent.filter {it.type=="log" && it.state=="output"}.map {it.detail})
        assertEquals(3,mapper.readTree(folder.resolve("exit.json").readText()).path("code").asInt())
        assertTrue(folder.resolve("dirty").exists());assertTrue(field<Map<String,Process>>("processes").isEmpty())
        assertEquals(1,sent.count {it.type=="log" && it.state=="error" && it.detail?.contains("콘솔 로그를 기록하지 못했습니다")==true})
    }

    @Test @Timeout(30) fun `an exit that cannot be stored yet is stored as soon as it can be`() {
        val blocked=folder.resolve("exit.json").createDirectory().also {it.resolve("in-the-way").writeText("")}
        val process=run("exit 7")
        await("the delay is reported"){sent.any {it.type=="log" && it.state=="error" && it.detail?.contains("종료 기록을 저장하지 못해")==true}}
        assertFalse(ended(),"nothing may be handed over without its record");assertSame(process,field<Map<String,Process>>("processes")[id])
        blocked.resolve("in-the-way").deleteExisting();blocked.deleteExisting()
        await("the end of the game is recorded"){ended()}
        assertEquals(7,mapper.readTree(blocked.readText()).path("code").asInt());assertTrue(field<Map<String,Process>>("processes").isEmpty())
    }

    @Test @Timeout(30) fun `copies that an earlier run could not finish are cleared at the start and finished ones stay`() {
        val copies=folder.resolve("stopped-snapshots");val finished=StoppedSnapshots(copies).capture(folder.resolve("server").also {it.resolve("level.dat").writeText("world")},"run",null,null)
        val cut=copies.resolve(".capturing-123").createDirectories();cut.resolve("server").createDirectory().resolve("level.dat").writeText("half")
        home.resolve("instances/without-copies").createDirectories()
        agent.initializeController {}
        await("the unfinished copy is gone"){!cut.exists()}
        assertEquals("world",finished.path.resolve("server/level.dat").readText());assertEquals("world",folder.resolve("server/level.dat").readText())
        assertEquals(1,StoppedSnapshots(copies).list().size)
    }
}
