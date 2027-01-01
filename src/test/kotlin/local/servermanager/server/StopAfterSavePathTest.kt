package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.mockito.Mockito.*
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.http.WebSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference
import java.util.jar.*
import kotlin.io.path.*
import kotlin.test.*

/**
 * The same request the web page sends (start, stop, restart, force) against real child JVMs and the real 30 second wait:
 * games started by the manager itself, games owned by the resident host, and games on a runner with report and upload.
 */
@DisabledOnOs(OS.WINDOWS)
@Execution(ExecutionMode.SAME_THREAD)
class StopAfterSavePathTest {
    private val mapper=jacksonObjectMapper()
    private val cleanup=ArrayDeque<()->Unit>()
    @AfterEach fun tearDown(){while(cleanup.isNotEmpty())runCatching {cleanup.removeLast()()}}
    private fun await(message:String,seconds:Long=20,condition:()->Boolean){val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds);while(!condition()){assertTrue(System.nanoTime()<end,message);Thread.sleep(50)}}
    private fun alive(pid:Long)=ProcessHandle.of(pid).map {it.isAlive}.orElse(false)
    private fun launches(dir:Path)=dir.resolve("launches.txt").takeIf {it.exists()}?.readLines()?.map(String::toLong).orEmpty()
    private fun events(m:ServerManager,id:String)=@Suppress("UNCHECKED_CAST") (m.eventPage(id,null,null,300)["events"] as List<Event>).map {it.text}
    private fun sent(m:ServerManager,id:String)=events(m,id).count {it.contains("정상 종료 신호(SIGTERM)를 보냈습니다")}
    private fun port()=ServerSocket(0).use {it.localPort}

    private fun manager()=ServerManager().also {m->cleanup.addLast {m.shutdown()}}
    /** A server folder whose JAR is the fixture, started by the manager's own launch code. */
    private fun server(m:ServerManager,mode:String):String {
        val id=(m.create(CreateRequest("stop-$mode-${UUID.randomUUID()}","0.16.14",port(),512,StopFixture.java(),loader="Fabric"))["config"] as Instance).id
        cleanup.addLast {m.root.resolve(id).deleteTree()}
        val dir=m.serverDir(id)
        val manifest=Manifest().apply {mainAttributes.putValue("Manifest-Version","1.0");mainAttributes.putValue("Main-Class","local.servermanager.StopFixtureMain")
            mainAttributes.putValue("Class-Path",System.getProperty("java.class.path").split(java.io.File.pathSeparator).joinToString(" ") {Path.of(it).toUri().toString()})}
        JarOutputStream(dir.resolve("fabric-server-launch.jar").outputStream(),manifest).close()
        val i=m.instance(id)
        dir.resolve("server-manager-runtime.json").writeText(mapper.writeValueAsString(mapOf("loader" to i.loader,"minecraft" to i.minecraft,"loaderVersion" to i.loaderVersion,"requiredJava" to 21)))
        dir.resolve("mode.txt").writeText(mode);m.runtime(id).state="STOPPED"
        cleanup.addLast {m.runtime(id).process?.destroyForcibly()?.waitFor(5,TimeUnit.SECONDS)}
        return id
    }
    private fun running(m:ServerManager,id:String,launch:Int):Long {
        await("run $launch: ${events(m,id).takeLast(5)}"){m.view(id)["state"]=="RUNNING" && launches(m.serverDir(id)).size==launch}
        return launches(m.serverDir(id)).last().also {assertEquals(it,m.view(id)["pid"])}
    }

    @Test fun `manager owned games restart and stop after one signal while others are left alone`() {
        val m=manager();val hang=server(m,"hang");val locked=server(m,"locked");val idle=server(m,"clean")
        val exits=CopyOnWriteArrayList<ServerSignal>();m.onSignal {if(it.kind=="stop")exits.add(it)}
        listOf(hang,locked,idle).forEach(m::start)
        val first=running(m,hang,1);val lockedPid=running(m,locked,1);val idlePid=running(m,idle,1)
        m.restart(hang);m.stop(locked,false)
        val second=run {await("restarted: ${events(m,hang).takeLast(5)}",55){launches(m.serverDir(hang)).size==2};running(m,hang,2)}
        assertNotEquals(first,second);assertFalse(alive(first));assertEquals(1,sent(m,hang))
        // The open world blocks the signal, and the manual force stop works as before.
        Thread.sleep(3000);assertEquals("STOPPING",m.view(locked)["state"]);assertTrue(alive(lockedPid));assertEquals(0,sent(m,locked))
        assertContains((m.view(locked)["shutdownWatchdog"] as StopWatchStatus).lastProgress,"저장 완료 로그 확인")
        m.stop(locked,true);await("forced"){m.view(locked)["state"]=="FAILED"};assertEquals(137 to "FORCED",m.runtime(locked).lastExit!!.let {it.code to it.reason})
        // The next stop of the restarted process is followed by its own monitor.
        m.stop(hang,false);await("second stop: ${events(m,hang).takeLast(5)}",55){m.view(hang)["state"]=="STOPPED"}
        assertEquals(2,sent(m,hang));assertFalse(alive(second))
        val exit=m.runtime(hang).lastExit!!;assertEquals(listOf<Any?>(143,true,"MANUAL",null),listOf(exit.code,exit.requested,exit.reason,exit.crashReport))
        assertEquals(143,exits.last {it.instanceId==hang}.exit!!.code)
        assertNull(m.view(hang)["shutdownWatchdog"]);assertEquals(idlePid,m.view(idle)["pid"]);assertTrue(alive(idlePid))
        m.stop(idle,false);await("clean exit"){m.view(idle)["state"]=="STOPPED"};assertEquals(0,m.runtime(idle).lastExit!!.code);assertEquals(0,sent(m,idle))
        println("STOP-PATH-PROOF local restart $first -> $second exit=${exit.summary()}")
    }

    private fun hosted(m:ServerManager,signals:Boolean):GameHostService {
        val home=Files.createTempDirectory("stop-host");val host=GameHostService(home,"0.7.0",normalTermination=signals);assertTrue(host.start())
        m.localLauncher=HostedGames(home,"stop-test",{false},retryMillis=2000)
        cleanup.addLast {(m.localLauncher as? AutoCloseable)?.close();host.close()}
        return host
    }
    @Test fun `resident host signals its own child and an older host keeps the previous policy`() {
        val m=manager();val host=hosted(m,true);val id=server(m,"hang")
        val old=manager();hosted(old,false);val oldId=server(old,"hang")
        m.start(id);old.start(oldId);val pid=running(m,id,1);val oldPid=running(old,oldId,1)
        assertIs<HostedProcess>(m.runtime(id).process)
        m.serverDir(id).resolve("mode.txt").writeText("clean") // for the start after the restart
        m.restart(id);old.restart(oldId)
        // The host accepts the next start only after the exit was acknowledged.
        await("restarted by the host: ${events(m,id).takeLast(5)}",55){launches(m.serverDir(id)).size==2};val next=running(m,id,2)
        assertFalse(alive(pid));assertNotEquals(pid,next);assertEquals(1,sent(m,id));assertTrue(events(m,id).any {it.contains("종료 코드 143 · 종료 신호로 끝남")})
        m.stop(id,false);await("stopped"){m.view(id)["state"]=="STOPPED"};assertEquals(0,m.runtime(id).lastExit!!.code);assertEquals(1,sent(m,id))
        assertTrue(host.statuses().none {it.id==id})
        await("unsupported is reported",30){events(old,oldId).any {it.contains("지원하지 않습니다")}}
        assertTrue(alive(oldPid));assertEquals("STOPPING",old.view(oldId)["state"]);assertEquals(0,sent(old,oldId))
        old.stop(oldId,true);await("forced"){old.view(oldId)["state"]=="FAILED"};assertEquals(137,old.runtime(oldId).lastExit!!.code)
        await("no restart after a forced stop"){events(old,oldId).any {it.contains("다시 시작하지 않았습니다")}};assertEquals(1,launches(old.serverDir(oldId)).size)
    }
    @Test fun `host refuses a signal for another process without a stop or without support`() {
        fun client(signals:Boolean):GameHostClient {
            val home=Files.createTempDirectory("stop-host");val host=GameHostService(home,"0.7.0",normalTermination=signals);assertTrue(host.start());cleanup.addLast {host.close()}
            return GameHostClient.connect(home,"c").also {c->cleanup.addLast {c.close()}}
        }
        val c=client(true);val dir=Files.createTempDirectory("stop-game");assertContains(c.hostCaps,GameHostProtocol.TERMINATE)
        val p=c.start("a",StopFixture.command(dir,"hang"),dir,System.getenv()).process;cleanup.addLast {p.destroyForcibly()}
        assertEquals(StopSignal.REFUSED,p.terminate(),"no stop was requested")
        p.outputStream.write("stop\n".toByteArray());p.outputStream.flush()
        assertEquals(StopSignal.REFUSED,c.terminate("a",p.pid()+1,p.startMillis));assertEquals(StopSignal.REFUSED,c.terminate("a",p.pid(),p.startMillis+1));assertEquals(StopSignal.REFUSED,c.terminate("b",p.pid(),p.startMillis))
        Thread.sleep(300);assertTrue(p.isAlive)
        assertEquals(StopSignal.SENT,NormalTermination.request(p));assertTrue(p.waitFor(10,TimeUnit.SECONDS));assertEquals(143,p.exitValue())
        assertEquals(StopSignal.REFUSED,p.terminate())
        assertEquals(StopSignal.UNSUPPORTED,client(false).also {assertFalse(GameHostProtocol.TERMINATE in it.hostCaps)}.terminate("a",1,1))
        c.close();assertEquals(StopSignal.UNCONFIRMED,p.terminate(),"a lost connection is not a refusal")
    }

    @Suppress("UNCHECKED_CAST") private fun <T> field(agent:RunnerAgent,name:String):T=RunnerAgent::class.java.getDeclaredField(name).also {it.isAccessible=true}.get(agent) as T
    @Test fun `runner games report the exit upload their files and restart after the signal`() {
        val m=manager();val agentHome=Files.createTempDirectory("stop-runner")
        val registry=mock(RunnerRegistry::class.java);val transfer=RunnerTransfer(m,registry);val transferErrors=CopyOnWriteArrayList<String>()
        val http=com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0);http.executor=Executors.newVirtualThreadPerTaskExecutor()
        val reports=ConcurrentHashMap<String,RunnerExitReport>()
        http.createContext("/") {exchange->
            var status=200;val parts=exchange.requestURI.path.split('/');val op=parts.last();val id=parts[parts.size-2]
            val query=exchange.requestURI.rawQuery.orEmpty().split('&').filter {it.isNotEmpty()}.associate {val pair=it.split('=',limit=2);pair[0] to java.net.URLDecoder.decode(pair.getOrElse(1){""},Charsets.UTF_8)}
            val body=exchange.requestBody.readAllBytes()
            val result:Any=try {when(op) {
                "capabilities"->mapOf("stoppedSnapshotProtocol" to 1,"batchProtocol" to 0,"exitReasonProtocol" to 1,"exitReportProtocol" to 2)
                "exit"->{val report=mapper.readValue(body,RunnerExitReport::class.java);reports[id]=report;m.remoteExited(id,"runner",report);mapOf("ok" to true)}
                "snapshot-ready"->{m.snapshotReady(id,"runner",mapper.readValue(body,SnapshotReady::class.java));mapOf("ok" to true)}
                "snapshot-progress"->mapOf("ok" to true)
                "transfer-state"->mapOf("state" to transfer.transferState("runner",id,query.getValue("transferId")))
                "begin"->{val request=mapper.readValue(body,RunnerTransferBegin::class.java);transfer.begin("runner",id,request.manifest,resumeProtocol=request.resumeProtocol,generation=request.generation)}
                "chunk"->{transfer.upload("runner",id,query.getValue("transferId"),query.getValue("path"),query.getValue("offset").toLong(),body);mapOf("ok" to true)}
                "commit"->{transfer.commit("runner",id,query.getValue("transferId"));mapOf("ok" to true)}
                else->{status=404;mapOf("error" to op)}
            }}catch(e:Throwable){status=409;transferErrors.add("$op ${e.message}");mapOf("error" to (e.message ?: e.javaClass.simpleName))}
            val bytes=mapper.writeValueAsBytes(result);exchange.sendResponseHeaders(status,bytes.size.toLong());exchange.responseBody.use {it.write(bytes)}
        }
        http.start();cleanup.addLast {http.stop(0);transfer.close()}
        val agent=RunnerAgent(agentHome,RunnerIdentity("http://127.0.0.1:${http.address.port}","runner","fixture","unused","MAC"))
        cleanup.addLast {field<Map<String,Process>>(agent,"processes").values.forEach {it.destroyForcibly().waitFor(5,TimeUnit.SECONDS)};agent.shutdownGracefully()
            // The runner still notes how the game ended. The folder is deleted after this.
            field<java.util.concurrent.ExecutorService>(agent,"workers").awaitTermination(20,TimeUnit.SECONDS)}
        RunnerAgent::class.java.getDeclaredField("sessionToken").also {it.isAccessible=true}.set(agent,"session")
        val toRunner=Executors.newSingleThreadExecutor();val toManager=Executors.newSingleThreadExecutor();cleanup.addLast {toRunner.shutdownNow();toManager.shutdownNow()}
        val socket=mock(WebSocket::class.java);field<AtomicReference<WebSocket?>>(agent,"connection").set(socket)
        val progress=CopyOnWriteArrayList<StopWatchStatus>()
        doAnswer {call->
            val e=mapper.readValue<RunnerMessage>(call.arguments[0].toString())
            toManager.submit {runCatching {when(e.type) {
                "state"->if(e.state=="STOPPED")m.remoteWorkerReady(e.instanceId!!,"runner") else {m.remoteState(e.instanceId!!,"runner",e.state!!,e.detail);if(e.pid!=null)m.remoteMetrics(e.instanceId,"runner",e.pid,null,null,null,null,null)}
                "log"->m.remoteLog(e.instanceId!!,"runner",e.state ?: "output",e.detail.orEmpty())
                "stop-progress"->mapper.readValue<StopWatchStatus>(e.detail!!).let {progress.add(it);m.remoteStopProgress(e.instanceId!!,"runner",e.pid!!,it)}
            }}}
            CompletableFuture.completedFuture(socket)
        }.`when`(socket).sendText(any(CharSequence::class.java),anyBoolean())
        val watch=RunnerAgent::class.java.getDeclaredMethod("watch",String::class.java,Instance::class.java,Process::class.java,Map::class.java,Boolean::class.javaPrimitiveType).also {it.isAccessible=true}
        val dirty=RunnerAgent::class.java.getDeclaredMethod("markDirty",String::class.java,Process::class.java).also {it.isAccessible=true}
        fun folder(id:String)=agentHome.resolve("instances/$id/server").createDirectories()
        val modes=ConcurrentHashMap<String,ArrayDeque<String>>()
        fun launch(i:Instance) {
            val dir=folder(i.id);val p=ProcessBuilder(StopFixture.command(dir,modes.getValue(i.id).removeFirst())).redirectErrorStream(true).start()
            field<MutableMap<String,Instance>>(agent,"configs")[i.id]=i.copy(runToken=m.root.resolve(i.id).resolve("remote-run").readText())
            field<MutableMap<String,Process>>(agent,"processes")[i.id]=p;dirty.invoke(agent,i.id,p);watch.invoke(agent,i.id,i,p,emptyMap<String,String>(),true)
            agent.javaClass.getDeclaredMethod("report",String::class.java,Process::class.java).also {it.isAccessible=true}.invoke(agent,i.id,p)
        }
        fun request(type:String,i:Instance){toRunner.submit {agent.onText(socket,mapper.writeValueAsString(RunnerMessage(type,instanceId=i.id)),true)}}
        m.attachRemoteController(object:RemoteController {
            override fun start(instance:Instance){toRunner.submit {launch(instance)}}
            override fun stop(instance:Instance)=request("stop",instance)
            override fun restart(instance:Instance)=request("restart",instance)
            override fun command(instance:Instance,value:String){}
            override fun supportsLiveFiles(instance:Instance)=true
        })
        fun create(vararg order:String):String {
            val id=(m.create(CreateRequest("stop-runner-${UUID.randomUUID()}","0.16.14",port(),512,StopFixture.java(),loader="Fabric"))["config"] as Instance).id
            cleanup.addLast {m.root.resolve(id).deleteTree()}
            m.instance(id).runnerId="runner";m.runtime(id).state="STOPPED";modes[id]=ArrayDeque(order.toList());return id
        }
        val restart=create("hang","clean");val idle=create("hang")
        `when`(registry.active("runner")).thenReturn(RunnerDevice("runner","test","MAC","owner","key","now",allowedInstanceIds=setOf(restart,idle)))
        listOf(restart,idle).forEach(m::start)
        listOf(restart,idle).forEach {id->await("$id runs: ${events(m,id).takeLast(5)}"){m.view(id)["state"]=="RUNNING" && m.runtime(id).remotePid!=null}}
        val first=launches(folder(restart)).single();val idlePid=launches(folder(idle)).single()
        m.restart(restart)
        // The runner's own confirmed idle stop, which must keep its reason.
        field<MutableSet<String>>(agent,"idleStops").add(idle);request("stop",m.instance(idle))
        await("idle stop is reported: ${events(m,idle).takeLast(6)} $transferErrors",60){m.view(idle)["state"]=="STOPPED"}
        assertFalse(alive(idlePid));val exit=m.runtime(idle).lastExit!!
        assertEquals(listOf<Any?>(143,true,"IDLE",null),listOf(exit.code,exit.requested,exit.reason,exit.crashReport));assertEquals(1,sent(m,idle))
        assertEquals(RunnerExitReport(143,null,"IDLE",reports.getValue(idle).runToken),reports.getValue(idle));assertEquals(RunnerExitReport(143,null,null,reports.getValue(restart).runToken),reports.getValue(restart))
        await("restarted: ${events(m,restart).takeLast(6)} $transferErrors",60){launches(folder(restart)).size==2 && m.view(restart)["state"]=="RUNNING"}
        assertFalse(alive(first));assertEquals(1,sent(m,restart));assertEquals("RESTART",m.runtime(restart).lastExit?.reason ?: "RESTART")
        // The copy handed over is the one written by the ended process, although the game already runs again.
        for((id,pid) in listOf(restart to first,idle to idlePid))await("uploaded $id: $transferErrors",30){m.serverDir(id).resolve("world/region/r.0.0.mca").let {it.exists() && it.readText()=="saved by $pid"}}
        assertTrue(alive(launches(folder(restart)).last()));assertFalse(agentHome.resolve("instances/$idle/dirty").exists())
        m.stop(restart,false);await("clean stop",30){m.view(restart)["state"]=="STOPPED"};assertEquals(0 to 1,m.runtime(restart).lastExit!!.code to sent(m,restart))
        println("STOP-PATH-PROOF runner idle=${reports[idle]} restart=${launches(folder(restart))} progress=${progress.map {it.lastProgress}.distinct()}")
    }
}
