package local.servermanager

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.*
import kotlin.test.*

/** The end of a local server is always handled: whatever happened to its log, its host connection or the app in the meantime. */
class LocalServerExitTest {
    private val closeables=mutableListOf<AutoCloseable>()
    private val managers=mutableListOf<ServerManager>()
    private val folders=mutableListOf<Path>()
    private val pids=CopyOnWriteArrayList<Long>()
    @AfterEach fun cleanup() {
        closeables.reversed().forEach {runCatching {it.close()}}
        pids.forEach {pid->ProcessHandle.of(pid).ifPresent {it.destroyForcibly()}}
        managers.forEach {runCatching {it.shutdown()}};folders.forEach {it.toFile().deleteRecursively()}
    }
    private fun <T:AutoCloseable> T.track():T{closeables.add(this);return this}
    private fun await(message:String,timeout:Long=20000,condition:()->Boolean){val end=System.currentTimeMillis()+timeout;while(!condition()){assertTrue(System.currentTimeMillis()<end,message);Thread.sleep(30)}}
    private val game=Files.createTempDirectory("exit-game")
    private fun host():Path {val home=Files.createTempDirectory("exit-home");assertTrue(GameHostService(home,"test").track().start());return home}
    /** Launches the stand-in game instead of the command line the manager built. */
    private fun launcher(home:Path,name:String,mode:String="chatter"):LocalGameLauncher {
        val hosted=HostedGames(home,name,{false},retryMillis=5000).track()
        val command=listOf(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-cp",System.getProperty("java.class.path"),"local.servermanager.FakeGameMain",game.toString(),mode)
        return object:LocalGameLauncher by hosted {
            override fun launch(id:String,command:List<String>,dir:Path,env:Map<String,String>,port:Int?)=hosted.launch(id,launch,dir,System.getenv(),port)?.also {pids.add(it.pid())}
            private val launch=command
        }
    }
    private fun manager()=ServerManager().also {managers.add(it)}
    private fun server(manager:ServerManager,port:Int):String {
        val id=(manager.create(CreateRequest("exit","21.1.252",port,512))["config"] as Instance).id;folders.add(manager.root.resolve(id))
        manager.serverDir(id).resolve("libraries/net/neoforged/neoforge/21.1.252").createDirectories().resolve("unix_args.txt").writeText("")
        manager.serverDir(id).resolve("libraries/net/neoforged/neoforge/21.1.252/win_args.txt").writeText("")
        return id
    }
    private fun state(manager:ServerManager,id:String)=manager.view(id)["state"]
    private fun events(manager:ServerManager,id:String)=synchronized(manager.runtime(id)) {manager.runtime(id).events.map {it.text}}

    @Test fun `restarting a hosted server reports the stop and starts a new process`() {
        // The log of the shutdown is still being written when the process has already ended.
        val manager=manager();manager.localLauncher=launcher(host(),"m","busy-stop");val id=server(manager,31961)
        val signals=CopyOnWriteArrayList<ServerSignal>();manager.onSignal {signals.add(it)}
        manager.start(id);await("running"){state(manager,id)=="RUNNING"};val first=manager.view(id)["pid"]
        manager.restart(id)
        await("running again: ${events(manager,id).takeLast(5)}"){state(manager,id)=="RUNNING" && manager.view(id)["pid"].let {it!=null && it!=first}}
        assertEquals(listOf("RESTART"),signals.filter {it.kind=="stop"}.map {it.exit?.reason})
        assertEquals(2,(game/"launches.txt").readLines().count {it.isNotBlank()})
        assertNull(manager.runtime(id).stopMonitor,"the old stop watchdog must not outlive its process")
        manager.command(id,"stop");await("stopped"){state(manager,id)=="STOPPED"}
        assertEquals(listOf("RESTART","MANUAL"),signals.filter {it.kind=="stop"}.map {it.exit?.reason})
    }

    @Test fun `a console log that cannot be written does not hide the server's state or exit`() {
        val manager=manager();manager.localLauncher=launcher(host(),"m");val id=server(manager,31962)
        val signals=CopyOnWriteArrayList<ServerSignal>();manager.onSignal {signals.add(it)}
        manager.root.resolve(id).resolve("console.log").createDirectories() // appending to it fails like a full or read-only disk
        manager.start(id);await("running: ${events(manager,id).takeLast(5)}"){state(manager,id)=="RUNNING"}
        assertEquals(1,events(manager,id).count {it.startsWith("콘솔 로그를 기록하지 못했습니다")})
        manager.command(id,"stop");await("stopped"){state(manager,id)=="STOPPED"}
        await("stop notification"){signals.any {it.kind=="stop" && it.exit?.reason=="MANUAL"}}
    }

    @Test fun `a server that ended while the app was closed can be started again`() {
        val home=host();val before=manager();before.localLauncher=launcher(home,"before");val id=server(before,31963)
        before.start(id);await("running"){state(before,id)=="RUNNING"};val pid=before.view(id)["pid"] as Long
        before.shutdown();closeables.filterIsInstance<HostedGames>().forEach {it.close()}
        ProcessHandle.of(pid).orElseThrow().let {it.destroyForcibly();it.onExit().get(10,java.util.concurrent.TimeUnit.SECONDS)}
        val after=manager();after.localLauncher=launcher(home,"after")
        await("the host noticed the exit"){after.adoptHostedGames().isEmpty() && state(after,id)=="FAILED"}
        assertTrue(events(after,id).any {it.startsWith("관리 앱이 꺼져 있는 동안 서버가 종료됐습니다")})
        after.start(id);await("running again: ${events(after,id).takeLast(5)}"){state(after,id)=="RUNNING"}
    }
}
