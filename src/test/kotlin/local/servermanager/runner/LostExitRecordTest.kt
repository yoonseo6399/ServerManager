package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import org.springframework.http.HttpMethod
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.WebSocket
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.*
import kotlin.test.*

/**
 * A runner or its computer went down around the end of a game. Real manager, transfer API, resident host, game process and runner code;
 * only the connection that carries the status messages is replaced.
 */
@DisabledOnOs(OS.WINDOWS)
@Timeout(120)
class LostExitRecordTest {
    @TempDir lateinit var temp:Path
    private val mapper=jacksonObjectMapper()
    private val javaBinary=Path.of(System.getProperty("java.home"),"bin","java").toString()
    private fun await(message:String,condition:()->Boolean){val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);while(!condition()){assertTrue(System.nanoTime()<end,message);Thread.sleep(25)}}

    private inner class World:AutoCloseable {
        val manager=ServerManager()
        val id=(manager.create(CreateRequest("lost-${UUID.randomUUID()}","0.16.14",ServerSocket(0).use {it.localPort},512,javaPath=javaBinary,loader="Fabric"))["config"] as Instance).id
        val profile:Path=manager.root.resolve(id)
        val home:Path=temp.resolve("home-${UUID.randomUUID()}").createDirectories()
        val folder:Path=home.resolve("instances/$id").createDirectories()
        val world:Path=folder.resolve("server").createDirectories().resolve("world.txt")
        val sent=CopyOnWriteArrayList<RunnerMessage>()
        init {world.resolveSibling("eula.txt").writeText("eula=true\n")}
        /** Paths that the manager answers with this status instead, such as a question that an older one does not know. */
        val refused=ConcurrentHashMap<String,Int>()
        /** The same for the next question only. */
        val once=ConcurrentHashMap<String,Int>()
        private val registry=mock(RunnerRegistry::class.java);private val gateway=mock(RunnerGateway::class.java)
        val transfer=RunnerTransfer(manager,registry);private val api=RunnerTransferApi(transfer,gateway,manager)
        private val mvc=MockMvcBuilders.standaloneSetup(api).build()
        private val threads=Executors.newCachedThreadPool()
        private val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        var host=GameHostService(home,"fixture").also {assertTrue(it.start())}
        private var linked:HostedGames?=null
        private var agent:RunnerAgent?=null
        val running get()=agent
        init {
            val device=RunnerDevice("runner","fixture","MAC","user","key","now",allowedInstanceIds=setOf(id))
            `when`(registry.active("runner")).thenReturn(device)
            `when`(gateway.authorized("runner","session")).thenReturn(true);`when`(gateway.permitsInstance("runner",id)).thenReturn(true)
            manager.instance(id).runnerId="runner";manager.runtime(id).state="STOPPED"
            controller()
            server.executor=threads
            server.createContext("/") {exchange->
                val operation=exchange.requestURI.path.substringAfterLast('/')
                val request=MockMvcRequestBuilders.request(HttpMethod.valueOf(exchange.requestMethod),URI(exchange.requestURI.toString())).content(exchange.requestBody.readBytes())
                exchange.requestHeaders.forEach {(name,values)->if(name.startsWith("X-sm",true) || name.equals("Content-Type",true))request.header(name,values.first())}
                val (status,body)=(once.remove(operation) ?: refused[operation])?.let {it to ByteArray(0)} ?: try {
                    val reply=mvc.perform(request).andReturn().response
                    reply.getHeader("Retry-After")?.let {exchange.responseHeaders.add("Retry-After","1")};reply.status to reply.contentAsByteArray
                } catch(e:Exception) {409 to (e.cause ?: e).toString().toByteArray()}
                exchange.sendResponseHeaders(status,if(body.isEmpty())-1 else body.size.toLong());exchange.responseBody.use {if(body.isNotEmpty())it.write(body)}
            }
            server.start()
        }
        fun controller() {
            val controller=mock(RemoteController::class.java)
            for(sync in listOf(null,false)) {val instance=manager.instance(id).copy(fileSyncEnabled=sync)
                `when`(controller.supportsLiveFiles(instance)).thenReturn(true);`when`(controller.supportsWorkspace(instance)).thenReturn(true)}
            manager.attachRemoteController(controller)
        }
        fun file(name:String)=folder.resolve(name)
        /** A start as the runner carries it out, up to the running game. Returns the line the marker has for it. */
        fun play():HostInstanceStatus {
            manager.start(id)
            val token=profile.resolve("remote-run").readText()
            file("instance.json").writeText(mapper.writeValueAsString(manager.instance(id).copy(runToken=token)))
            val client=GameHostClient.connect(home,"before",retryMillis=10000)
            val game=client.start(id,listOf(javaBinary,"-cp",System.getProperty("java.class.path"),"local.servermanager.FakeGameMain",world.parent.toString()),world.parent,System.getenv()).process
            manager.remoteState(id,"runner","RUNNING");manager.runtime(id).remotePid=game.pid()
            world.writeText("played ${UUID.randomUUID()}")
            val row=client.status().single();file("dirty").writeText("${row.pid}|${row.startMillis}");client.close()
            await("the host is free again") {!host.controllerAttached()}
            return row
        }
        /** The game ends while no runner is connected, and the host is started again like after a restart of the computer. */
        fun endUnseen(row:HostInstanceStatus,hostSaw:Boolean=true) {
            // Closing the host inside this test lets it still write an end that a host without power never notes.
            val before=home.resolve("host/state.json").readText();if(!hostSaw)host.close()
            ProcessHandle.of(row.pid).ifPresent {it.destroyForcibly()}
            await("the game is gone") {ProcessHandle.of(row.pid).map {!it.isAlive}.orElse(true)}
            if(hostSaw){await("the host noted the end") {host.statuses().single().exitCode!=null};host.close()} else {Thread.sleep(300);home.resolve("host/state.json").writeText(before)}
            host=GameHostService(home,"fixture").also {assertTrue(it.start())}
            manager.remoteDisconnected("runner")
        }
        fun runner(hosted:Boolean=true):RunnerAgent {
            leave()
            val next=RunnerAgent(home,RunnerIdentity("http://127.0.0.1:${server.address.port}","runner","fixture","unused","MAC"))
            fun field(name:String)=RunnerAgent::class.java.getDeclaredField(name).also {it.isAccessible=true}
            val socket=mock(WebSocket::class.java)
            doAnswer {sent.add(mapper.readValue(it.arguments[0].toString()));CompletableFuture.completedFuture(socket)}.`when`(socket).sendText(any(CharSequence::class.java),anyBoolean())
            @Suppress("UNCHECKED_CAST") (field("connection").get(next) as AtomicReference<WebSocket?>).set(socket)
            field("sessionToken").set(next,"session")
            if(hosted){linked=HostedGames(home,"after",{false});field("hosted").set(next,linked)}
            agent=next;return next
        }
        fun leave() {agent?.let {old->RunnerAgent::class.java.getDeclaredField("hosted").also {it.isAccessible=true}.set(old,null);old.shutdownGracefully()};linked?.close();linked=null;agent=null
            await("the host is free again") {!host.controllerAttached()}}
        fun upload() {RunnerAgent::class.java.getDeclaredMethod("uploadStopped",String::class.java).also {it.isAccessible=true}.invoke(agent,id)}
        /** One round of the check that a connected runner repeats every ten seconds; returns what it told the manager about this server. */
        fun check():RunnerMessage {
            val before=sent.size
            RunnerAgent::class.java.getDeclaredMethod("recoverHostedExits").also {it.isAccessible=true}.invoke(agent)
            await("the check answers") {sent.drop(before).any {it.type=="host-exit-status"}}
            return sent.drop(before).first {it.type=="host-exit-status"}
        }
        fun kept()=host.statuses().any {it.id==id}
        fun central()=manager.serverDir(id).resolve("world.txt").takeIf {it.exists()}?.readText()
        /** Blocked like servers up to 0.7.0-beta.68: the files were uploaded, the marker is gone, and the host was never told. */
        fun blocked():HostInstanceStatus {
            val row=play();endUnseen(row)
            runner(hosted=false);once["capabilities"]=500;upload()
            assertFalse(file("dirty").exists(),sent.takeLast(4).toString());assertTrue(kept());assertEquals(world.readText(),central())
            assertFalse(profile.resolve("remote-lease").exists());assertEquals("STOPPED",manager.runtime(id).state)
            return row
        }
        fun startsAgain() {
            val content=world.readText();assertFalse(kept())
            val row=play();assertNotNull(host.statuses().single().takeIf {it.alive})
            world.writeText(content);endUnseen(row)
        }
        override fun close() {
            runCatching {leave()};host.statuses().forEach {row->ProcessHandle.of(row.pid).ifPresent {it.destroyForcibly()}};host.close()
            server.stop(0);threads.shutdownNow();api.close();transfer.close();manager.shutdown();profile.deleteTree()
        }
    }
    private fun claim(world:World,row:HostInstanceStatus,token:String?)=HostedExitClaim(row.pid,row.startMillis,137,token).let {world.transfer.unprovenExit("runner",world.id,it).answer}

    @Test fun `an upload of the older kind lets the host forget the exit it handed over`() {World().use {w->
        val row=w.play();w.endUnseen(row);w.runner()
        w.once["capabilities"]=500;w.upload()
        assertFalse(w.file("dirty").exists(),w.sent.takeLast(4).toString());assertEquals(w.world.readText(),w.central());assertFalse(w.kept())
        w.leave();w.startsAgain()
    }}
    @Test fun `a server that is already blocked frees itself once both sides are new`() {World().use {w->
        w.blocked();val content=w.world.readText()
        // Switched off afterwards; the runner still has the settings of the last start. An edit made since then stays here.
        w.manager.setFileSync(w.id,false);w.file("local-edits.pending").writeText("edit")
        w.runner()
        // New runner, old manager: blocked as before, and it says why.
        w.refused["host-exit-unproven"]=404
        w.check().let {assertEquals("HOST_EXIT_MISSING_PROOF",it.state);assertEquals("MANAGER_TOO_OLD",it.detail)};assertTrue(w.kept())
        // The manager is updated as well.
        w.refused.clear()
        assertEquals("CLEAR",w.check().state);assertFalse(w.kept());assertEquals(content,w.world.readText())
        assertEquals(false,mapper.readValue<Instance>(w.file("instance.json").readText()).fileSyncEnabled)
        assertEquals(1,w.sent.count {it.type=="log" && it.detail.orEmpty().contains("이제 시작할 수 있습니다")})
        w.leave();w.startsAgain()
    }}
    @Test fun `with file sync left on the same evidence frees it unless an edit still has to be sent`() {World().use {w->
        w.blocked();w.runner();w.file("local-edits.pending").writeText("edit")
        assertEquals("HOST_EXIT_LOCAL_PENDING",w.check().state);assertTrue(w.kept())
        w.file("local-edits.pending").deleteExisting();assertEquals("CLEAR",w.check().state);assertFalse(w.kept())
    }}
    @Test fun `without the receipt or the record of the end it stays blocked and says what is missing`() {World().use {w->
        w.blocked();w.manager.setFileSync(w.id,false);w.runner()
        fun told(missing:String){w.check().let {assertEquals("HOST_EXIT_MISSING_PROOF",it.state);assertEquals(missing,it.detail)};assertTrue(w.kept())}
        val receipts=w.profile.resolve("transfer-receipts");val receipt=receipts.listDirectoryEntries().single()
        val text=receipt.readText();val time=receipt.getLastModifiedTime()
        receipt.deleteExisting();told("NO_RECEIPT")
        // Receipts of an import, a copy, another runner or an earlier run are no evidence for this one.
        val fields=mapper.readValue<Map<String,Any?>>(text)
        for(change in listOf("importRequest" to UUID.randomUUID().toString(),"generation" to "x","runnerId" to "another","context" to "/elsewhere")) {
            receipt.writeText(mapper.writeValueAsString(fields+change));told("NO_RECEIPT")
        }
        receipt.writeText("");told("NO_RECEIPT")
        receipt.writeText(text);receipt.setLastModifiedTime(FileTime.fromMillis(w.profile.resolve("remote-run").getLastModifiedTime().toMillis()-60_000));told("NO_RECEIPT")
        receipt.setLastModifiedTime(time)
        val ended=w.profile.resolve("remote-exit-notified");ended.deleteExisting();told("NO_EXIT_RECORD");ended.writeText("notified")
        val cached=w.profile.resolve("runner-transfer/left").also {it.parent.createDirectories();it.writeText("")};told("TRANSFER_PENDING");cached.deleteExisting()
        val lease=w.profile.resolve("remote-lease");lease.writeText("another");told("LEASE_OF_ANOTHER_RUN");lease.deleteExisting()
        w.file("upload.pending").writeText("x");assertEquals("HOST_EXIT_LOCAL_PENDING",w.check().state);w.file("upload.pending").deleteExisting()
        assertEquals("CLEAR",w.check().state);assertFalse(w.kept())
    }}
    @Test fun `the evidence has to belong to this run`() {World().use {w->
        val row=w.blocked();val run=w.profile.resolve("remote-run").readText()
        assertEquals("RELEASE",claim(w,row,run));assertEquals("RUN_MISMATCH",claim(w,row,UUID.randomUUID().toString()))
        // A runner that forgot the run has only the time of the process.
        assertEquals("RELEASE",claim(w,row,null));assertEquals("RUN_MISMATCH",claim(w,row.copy(startMillis=row.startMillis-3_600_000),null))
        assertFails {w.transfer.unprovenExit("another",w.id,HostedExitClaim(row.pid,row.startMillis,137,run))}
        w.manager.start(w.id);assertEquals("BUSY",claim(w,row,run))
    }}
    @Test fun `a marker that was lost before the files were handed over is written again`() {World().use {w->
        val row=w.play();w.endUnseen(row);w.file("dirty").deleteExisting();w.runner()
        assertEquals("HOST_EXIT_LOCAL_PENDING",w.check().state)
        await("the files arrive"){w.upload();w.central()==w.world.readText() && !w.profile.resolve("remote-lease").exists() && !w.manager.backgroundPending(w.id)}
        assertFalse(w.kept());assertFalse(w.file("dirty").exists());w.leave();w.startsAgain()
    }}
    @Test fun `without file sync a server whose computer went down in the middle of the game starts again`() {World().use {w->
        w.manager.setFileSync(w.id,false);w.controller()
        val row=w.play();val content=w.world.readText();w.endUnseen(row,hostSaw=false);assertFalse(w.kept())
        w.runner();w.upload()
        assertFalse(w.file("dirty").exists(),w.sent.takeLast(4).toString());assertEquals("STOPPED",w.manager.runtime(w.id).state);assertFalse(w.profile.resolve("remote-lease").exists())
        assertEquals(content,w.world.readText());assertNull(w.manager.runtime(w.id).lastExit?.code)
        w.leave();w.startsAgain()
    }}
    @Test fun `an exit code that the runner could not learn blocks neither the files nor the next start`() {
        for(sync in listOf(true,false))World().use {w->
            if(!sync){w.manager.setFileSync(w.id,false);w.controller()}
            val row=w.play();w.endUnseen(row)
            val token=w.profile.resolve("remote-run").readText()
            w.file("exit.json").writeText(mapper.writeValueAsString(RunnerExitReport(-1)))
            w.file("host-exit-proof.json").writeText(mapper.writeValueAsString(HostedExitProof(w.id,row.pid,row.startMillis,-1,token)))
            w.runner();w.upload()
            assertFalse(w.kept(),"file sync $sync");assertFalse(w.file("dirty").exists(),w.sent.takeLast(4).toString());assertFalse(w.profile.resolve("remote-lease").exists())
            if(sync)assertEquals(w.world.readText(),w.central())
            w.leave();w.startsAgain()
        }
    }
    // ---- Records that a power failure left empty or half written ----
    /** As if the computer was started after this marker was written: no process that is alive now can be the one it stood for. */
    private fun World.emptied(name:String,content:String="") {file(name).writeText(content);file(name).setLastModifiedTime(FileTime.fromMillis(1_000))}
    @Test fun `records emptied by a power failure block neither the files nor the next start`() {
        for(sync in listOf(true,false))for(content in listOf("","\u0000\u0000\u0000"))World().use {w->
            if(!sync){w.manager.setFileSync(w.id,false);w.controller()}
            val played=w.play().let {row->w.world.readText().also {w.endUnseen(row,hostSaw=false)}}
            w.emptied("dirty",content);w.emptied("exit.json",content);if(sync)w.emptied("upload.pending",content)
            w.runner();await("the stop is handed over, sync $sync: ${w.sent.takeLast(4)}"){w.upload();!w.file("dirty").exists() && !w.profile.resolve("remote-lease").exists() && !w.manager.backgroundPending(w.id)}
            assertEquals(played,w.world.readText());if(sync)assertEquals(played,w.central())
            assertEquals(content,w.file("exit.json.damaged").readText());w.leave();w.startsAgain()
        }
    }
    @Test fun `a marker without its process does not hide a game that is still running`() {World().use {w->
        val row=w.play();w.emptied("dirty");w.runner();w.upload()
        assertTrue(w.file("dirty").exists());assertTrue(w.profile.resolve("remote-lease").exists());assertTrue(ProcessHandle.of(row.pid).get().isAlive)
    }}
    @Test fun `a marker without its process waits while an older program could be the game`() {World().use {w->
        w.endUnseen(w.play(),hostSaw=false)
        val other=ProcessBuilder(javaBinary,"-cp",System.getProperty("java.class.path"),"local.servermanager.FakeGameMain",temp.resolve("other").createDirectories().toString()).redirectErrorStream(true).redirectOutput(temp.resolve("other.log").toFile()).start()
        try {
            w.file("dirty").writeText("");w.runner();w.upload()
            assertTrue(w.file("dirty").exists());assertTrue(w.profile.resolve("remote-lease").exists())
        } finally {other.destroyForcibly().waitFor()}
    }}
    @Test fun `a marker without its process takes it from the exit that the host still keeps`() {World().use {w->
        val row=w.play();w.endUnseen(row);w.emptied("dirty");w.runner()
        await("the files arrive: ${w.sent.takeLast(4)}"){w.upload();w.central()==w.world.readText() && !w.profile.resolve("remote-lease").exists() && !w.manager.backgroundPending(w.id)}
        assertFalse(w.kept());w.leave();w.startsAgain()
    }}
    @Test fun `a lost confirmation of a local stop is made again`() {World().use {w->
        w.manager.setFileSync(w.id,false);w.controller();val row=w.play();w.endUnseen(row);w.runner()
        // The manager has the report and the marker is deleted; the last answer never came.
        w.once["local-stop-confirmed"]=500;w.upload();assertFalse(w.file("dirty").exists());assertTrue(w.profile.resolve("remote-lease").exists())
        w.emptied("local-stop.ack-pending.json");w.upload()
        assertFalse(w.file("local-stop.ack-pending.json").exists(),w.sent.takeLast(4).toString());assertFalse(w.profile.resolve("remote-lease").exists());assertEquals("STOPPED",w.manager.runtime(w.id).state)
        w.leave();w.startsAgain()
    }}
    // ---- A start that was cut off before there was a game ----
    private fun World.ask(token:String?):RunnerMessage? {
        val before=sent.size
        RunnerAgent::class.java.getDeclaredMethod("answerRunCheck",String::class.java,String::class.java).also {it.isAccessible=true}.invoke(running!!,id,token)
        return sent.drop(before).singleOrNull {it.type=="state" && it.state=="START_FAILED"}
    }
    private fun World.answer(message:RunnerMessage)=manager.remoteStartFailed(id,"runner",message.detail,answered=true,token=message.token?.ifEmpty {null})
    @Test fun `a start that was cut off while it was prepared can be repeated`() {World().use {w->
        w.world.writeText("here");w.manager.start(w.id);val run=w.profile.resolve("remote-run").readText();assertTrue(w.manager.unresolvedRuns("runner").isEmpty())
        w.manager.remoteDisconnected("runner");w.runner()
        assertEquals(mapOf<String,String?>(w.id to run),w.manager.unresolvedRuns("runner"));assertTrue(w.manager.unresolvedRuns("another").isEmpty());assertFails {w.manager.start(w.id)}
        val answer=assertNotNull(w.ask(run))
        // An answer about another run, or one that nobody asked for, changes nothing.
        w.answer(answer.copy(token=UUID.randomUUID().toString()));w.manager.remoteStartFailed(w.id,"runner","late");assertTrue(w.profile.resolve("remote-lease").exists())
        w.answer(answer);assertEquals("FAILED",w.manager.runtime(w.id).state);assertFalse(w.profile.resolve("remote-lease").exists());assertFalse(w.profile.resolve("remote-run").exists())
        w.leave();w.startsAgain()
    }}
    @Test fun `a run that left any trace is never called not started`() {World().use {w->
        val row=w.play();w.manager.remoteDisconnected("runner");w.runner();val run=w.profile.resolve("remote-run").readText()
        assertNull(w.ask(run)) // its marker
        val marker=w.file("dirty").readText();w.file("dirty").deleteExisting();assertNull(w.ask(run)) // its process
        ProcessHandle.of(row.pid).get().destroyForcibly();await("the host noted the end") {w.host.statuses().single().exitCode!=null};assertNull(w.ask(run)) // its exit
        w.file("dirty").writeText(marker)
    }}
    @Test fun `a power failure between the marker and the process is handed over like a run`() {World().use {w->
        w.manager.start(w.id);w.file("instance.json").writeText(mapper.writeValueAsString(w.manager.instance(w.id).copy(runToken=w.profile.resolve("remote-run").readText())))
        w.world.writeText("here");w.emptied("dirty","starting");w.manager.remoteDisconnected("runner");w.runner()
        assertNull(w.ask(w.profile.resolve("remote-run").readText()))
        await("the files arrive: ${w.sent.takeLast(4)}"){w.upload();w.central()=="here" && !w.profile.resolve("remote-lease").exists() && !w.manager.backgroundPending(w.id)}
        assertFalse(w.file("dirty").exists());w.leave();w.startsAgain()
    }}
    @Test fun `settings that the runner can no longer read come back from the manager`() {World().use {w->
        w.endUnseen(w.play(),hostSaw=false);val run=w.profile.resolve("remote-run").readText();val played=w.world.readText();w.emptied("instance.json");w.runner()
        fun restore()=RunnerAgent::class.java.getDeclaredMethod("restoreSettings",String::class.java).also {it.isAccessible=true}.invoke(w.running,w.id)
        w.refused["settings"]=500;restore();w.upload();assertTrue(w.file("dirty").exists());assertEquals("",w.file("instance.json").readText())
        w.refused.clear();restore();assertEquals(run,mapper.readValue<Instance>(w.file("instance.json").readText()).runToken);assertTrue(w.file("instance.json.damaged").exists())
        await("the files arrive: ${w.sent.takeLast(4)}"){w.upload();w.central()==played && !w.profile.resolve("remote-lease").exists() && !w.manager.backgroundPending(w.id)}
        assertFails {w.manager.settingsForRunner(w.id,"another")};w.leave();w.startsAgain()
    }}
}
