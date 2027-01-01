package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import java.nio.file.*
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.*
import kotlin.test.*

class LiveRunnerOperationsTest {
    @TempDir lateinit var temp:Path
    private val mapper=jacksonObjectMapper()
    private val fixtureJava=Path.of(System.getProperty("java.home"),"bin",if(System.getProperty("os.name").startsWith("Windows"))"java.exe" else "java").toString()
    private fun config()=Instance(UUID.randomUUID().toString(),"live",loader="Fabric",loaderVersion="0.16.14",port=25565,memoryMb=512,javaPath="java",runnerId="runner")
    @Test fun `stopped copies survive source rewrites and queue reconstruction without hard links`() {
        val source=temp.resolve("source").createDirectory();source.resolve("world").createDirectory().resolve("data.txt").writeText("stopped world")
        val store=StoppedSnapshots(temp.resolve("copies"));val first=store.capture(source,"run-1",RunnerExitReport(1),"rev-1")
        source.resolve("world/data.txt").writeText("new running world")
        assertEquals("stopped world",first.path.resolve("server/world/data.txt").readText())
        val key=Files.getAttribute(source.resolve("world/data.txt"),"basic:fileKey")
        if(key!=null)assertNotEquals(key,Files.getAttribute(first.path.resolve("server/world/data.txt"),"basic:fileKey"))
        first.path.resolve("server/world/data.txt").writeText("changed in the copy");assertEquals("new running world",source.resolve("world/data.txt").readText())
        val second=store.capture(source,"run-2",RunnerExitReport(0),"rev-2")
        val restored=StoppedSnapshots(temp.resolve("copies")).list()
        assertEquals(listOf(first.ready,second.ready),restored.map {it.ready})
        store.remove(first);assertEquals("new running world",store.list().single().path.resolve("server/world/data.txt").readText())
    }
    @Test fun `a server with a link is not copied`() {
        val source=temp.resolve("source").createDirectory();source.resolve("data.txt").writeText("world");val store=StoppedSnapshots(temp.resolve("copies"));store.capture(source,"run-1",null,null)
        val outside=temp.resolve("outside").also {it.writeText("private")};Files.createSymbolicLink(source.resolve("link"),outside)
        assertFails {store.capture(source,"run-2",null,null)};assertEquals(1,store.list().size)
    }
    @Test fun `live files and mods preserve originals reject stale edits and enforce root`() {
        val base=temp.resolve("server").createDirectory();base.resolve("mods").createDirectory().resolve("sample.jar").writeText("jar fixture")
        val file=base.resolve("config.txt").also {it.writeText("first\r\nlast\r\n")};var marker:String?=null
        // Production live policy does not gate writes on Minecraft being alive; the callback only coordinates maintenance.
        val workspace=RunnerWorkspace(base,temp.resolve("history"),beforeMutation={marker=it}){}
        val cfg=config()
        fun call(op:String,path:String="",data:String?=null,revision:String?=null,upload:String?=null)=mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(workspace.execute(WorkspaceRequest(op,cfg,path,data=data,revision=revision,uploadId=upload,mutationToken="consent-1")))
        val upload=call("WRITE_BEGIN","config.txt",revision=FileInventory.digest(file)).path("uploadId").asText()
        val exact="first\r\nadded\r\nlast\r\n"
        call("WRITE_CHUNK","config.txt",java.util.Base64.getEncoder().encodeToString(exact.toByteArray()),upload=upload)
        call("WRITE_COMMIT","config.txt",upload=upload);assertEquals(exact,file.readText());assertEquals("consent-1",marker)
        assertTrue(temp.resolve("history").listDirectoryEntries().any {it.isRegularFile() && it.readText()=="first\r\nlast\r\n"})
        assertFails {call("WRITE_BEGIN","config.txt",revision="stale")}
        assertFails {call("READ","../outside")}
        val mods=call("MOD_SCAN");val revision=mods.path("revision").asText()
        call("MOD_TOGGLE",data=mapper.writeValueAsString(ModSelection(revision,setOf("sample.jar"),false)))
        assertFalse(base.resolve("mods/sample.jar").exists());assertEquals("jar fixture",base.resolve("mods/sample.jar.disabled").readText())
        assertFails {call("MOD_TOGGLE",data=mapper.writeValueAsString(ModSelection(revision,setOf("sample.jar"),false)))}
    }
    @Suppress("UNCHECKED_CAST") private fun <T> field(agent:RunnerAgent,name:String)=RunnerAgent::class.java.getDeclaredField(name).also {it.isAccessible=true}.get(agent) as T
    @Test fun `real runner workspace reads bypass transfer lock and live mod mutations are reported`() {
        val cfg=config();val home=temp.resolve("agent");val base=home.resolve("instances/${cfg.id}/server").createDirectories()
        base.resolve("mods").createDirectory().resolve("live.jar").writeText("actual runner mod");base.resolve("live.txt").writeText("actual runner file")
        val agent=RunnerAgent(home,RunnerIdentity("https://localhost:1","runner","fixture","unused","MAC"))
        val socket=mock(java.net.http.WebSocket::class.java);val messages=java.util.concurrent.CopyOnWriteArrayList<String>()
        doAnswer {messages.add(it.arguments[0].toString());CompletableFuture.completedFuture(socket)}.`when`(socket).sendText(any(CharSequence::class.java),anyBoolean())
        field<java.util.concurrent.atomic.AtomicReference<java.net.http.WebSocket?>>(agent,"connection").set(socket)
        val process=mock(Process::class.java);`when`(process.isAlive).thenReturn(true);field<MutableMap<String,Process>>(agent,"processes")[cfg.id]=process
        val lock=Any();field<MutableMap<String,Any>>(agent,"operationLocks")[cfg.id]=lock
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val pool=Executors.newSingleThreadExecutor()
        pool.submit {synchronized(lock){entered.countDown();release.await(5,TimeUnit.SECONDS)}}
        val method=RunnerAgent::class.java.getDeclaredMethod("workspace",String::class.java,String::class.java,String::class.java,Function0::class.java).also {it.isAccessible=true}
        fun call(request:WorkspaceRequest):com.fasterxml.jackson.databind.JsonNode {method.invoke(agent,cfg.id,"request",mapper.writeValueAsString(request),{true});return mapper.readTree(messages.last {it.contains("workspace-result")})}
        try {
            assertTrue(entered.await(2,TimeUnit.SECONDS));val start=System.nanoTime()
            val response=call(WorkspaceRequest("STAT",cfg,"live.txt"));assertEquals("OK",response.path("state").asText());assertTrue(System.nanoTime()-start<TimeUnit.SECONDS.toNanos(2))
            release.countDown()
            val revision=ModInventory.scan(base.resolve("mods")).revision
            val result=call(WorkspaceRequest("MOD_TOGGLE",cfg,data=mapper.writeValueAsString(ModSelection(revision,setOf("live.jar"))),mutationToken="approved-write"))
            assertEquals("OK",result.path("state").asText());assertEquals("actual runner mod",base.resolve("mods/live.jar.disabled").readText())
            assertEquals("approved-write",home.resolve("instances/${cfg.id}/local-edits.pending").readText())
        }finally{release.countDown();pool.shutdownNow();field<MutableMap<String,Process>>(agent,"processes").clear();agent.shutdownGracefully()}
    }
    @Test fun `control restart refuses while a live file mutation is in progress`() {
        val cfg=config().copy(fileSyncEnabled=false);val home=temp.resolve("restart-agent");val base=home.resolve("instances/${cfg.id}/server").createDirectories()
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val workspace=RunnerWorkspace(base,temp.resolve("restart-history"),beforeMutation={entered.countDown();check(release.await(5,TimeUnit.SECONDS))}){}
        val agent=RunnerAgent(home,RunnerIdentity("https://localhost:1","runner","fixture","unused","MAC"),supervisedRestart=true)
        agent.restartProcess={}
        field<MutableMap<String,RunnerWorkspace>>(agent,"workspaces")[cfg.id]=workspace
        val method=RunnerAgent::class.java.getDeclaredMethod("workspace",String::class.java,String::class.java,String::class.java,Function0::class.java).also {it.isAccessible=true}
        val pool=Executors.newSingleThreadExecutor()
        try {
            val write=pool.submit {method.invoke(agent,cfg.id,"write",mapper.writeValueAsString(WorkspaceRequest("MKDIR",cfg,"new-folder")),{true})}
            assertTrue(entered.await(3,TimeUnit.SECONDS));assertEquals("SERVER_PREPARING",agent.restartRequested("do-not-interrupt-file-change"))
            release.countDown();write.get(5,TimeUnit.SECONDS);assertTrue(base.resolve("new-folder").isDirectory())
        }finally{release.countDown();pool.shutdownNow();agent.shutdownGracefully()}
    }
    private fun managerFixture(action:(ServerManager,Instance)->Unit) {
        val manager=ServerManager();val cfg=(manager.create(CreateRequest("snapshot-${UUID.randomUUID()}","0.16.14",freePort(),512,javaPath=fixtureJava,loader="Fabric"))["config"] as Instance)
        manager.instance(cfg.id).runnerId="runner";manager.runtime(cfg.id).state="STOPPED"
        val controller=mock(RemoteController::class.java);`when`(controller.supportsLiveFiles(manager.instance(cfg.id))).thenReturn(true);manager.attachRemoteController(controller)
        try{action(manager,manager.instance(cfg.id))}finally{manager.shutdown();manager.root.resolve(cfg.id).deleteTree()}
    }
    @Test fun `web start creates no lease before recovered host exit clears`()=managerFixture {manager,cfg->
        val base=manager.root.resolve(cfg.id);val diag=base.resolve("host-exit-diagnostic.json")
        fun mark(reason:String)=atomicText(diag,mapper.writeValueAsString(HostedExitDiagnostic("runner",reason)))
        val actor=StartActor("WEB","fixture")
        mark("HOST_EXIT_MISSING_PROOF")
        assertFailsWith<IllegalStateException> {manager.startAs(cfg.id,actor)}
        assertFalse(base.resolve("remote-lease").exists())
        mark("HOST_EXIT_LOCAL_PENDING")
        val pool=Executors.newSingleThreadExecutor()
        try {
            val start=pool.submit {manager.startAs(cfg.id,actor)}
            assertFailsWith<TimeoutException>{start.get(250,TimeUnit.MILLISECONDS)}
            assertFalse(base.resolve("remote-lease").exists())
            diag.deleteIfExists();start.get(3,TimeUnit.SECONDS)
            assertTrue(base.resolve("remote-lease").exists())
        }finally {pool.shutdownNow()}
    }
    private fun generation(n:Int)="%019d-%s".format(n,UUID.randomUUID())
    @Test fun `old completion and repeated ready cannot stop new game or clear its lease`()=managerFixture {manager,cfg->
        manager.start(cfg.id)
        val root=manager.root.resolve(cfg.id);val token=root.resolve("remote-run").readText()
        val ready=SnapshotReady(generation(1),token,RunnerExitReport(1),null)
        manager.snapshotReady(cfg.id,"runner",ready);assertEquals("STOPPED",manager.runtime(cfg.id).state);assertTrue(manager.backgroundPending(cfg.id))
        assertFails {manager.assignRunner(cfg.id,"other")}
        manager.start(cfg.id);val nextToken=root.resolve("remote-run").readText();assertNotEquals(token,nextToken)
        manager.remoteState(cfg.id,"runner","RUNNING");manager.runtime(cfg.id).remotePid=9876
        manager.snapshotProgress(cfg.id,"runner",ready.generation,FolderImportProgress("UPLOADING",message="background"));manager.remoteState(cfg.id,"runner","RUNNING");assertEquals("UPLOADING",manager.runtime(cfg.id).fileTransfer?.phase)
        manager.snapshotReady(cfg.id,"runner",ready);manager.snapshotCommitted(cfg.id,"runner",ready.generation);manager.snapshotCommitted(cfg.id,"runner",ready.generation)
        assertEquals("RUNNING",manager.runtime(cfg.id).state);assertEquals(9876,manager.runtime(cfg.id).remotePid);assertEquals(nextToken,root.resolve("remote-run").readText());assertTrue(root.resolve("remote-lease").exists())
        assertFails {manager.snapshotReady(cfg.id,"runner",SnapshotReady(generation(2),token,null,null))}
        assertFails {manager.snapshotCommitted(cfg.id,"other",ready.generation)}
    }
    @Test fun `exact stopped host exit survives controller loss and requires matching manager committed copy`()=managerFixture {manager,cfg->
        val home=temp.resolve("exact-host");val game=temp.resolve("exact-game").createDirectory();val other=temp.resolve("other-game").createDirectory()
        GameHostService(home,"fixture").use {host->
            assertTrue(host.start())
            val command:(Path)->List<String> = {dir->listOf(fixtureJava,"-cp",System.getProperty("java.class.path"),"local.servermanager.FakeGameMain",dir.toString())}
            manager.start(cfg.id);val base=manager.root.resolve(cfg.id);val token=base.resolve("remote-run").readText()
            val first=GameHostClient.connect(home,"prior-controller")
            val stopped=first.start(cfg.id,command(game),game,System.getenv()).process
            val live=first.start("unrelated",command(other),other,System.getenv()).process
            val pid=stopped.pid()
            try {
                first.stop(cfg.id,pid);assertTrue(stopped.waitFor(10,TimeUnit.SECONDS));val row=first.status().single {it.id==cfg.id}
                val proof=HostedExitProof(cfg.id,row.pid,row.startMillis,row.exitCode!!,token);assertTrue(proof.matches(row))
                first.close() // real lost acknowledgement: host record persists, no ack was sent
                val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);while(host.controllerAttached()){check(System.nanoTime()<deadline);Thread.sleep(25)}
                HostedGames(home,"replacement-controller",{false}).use {linked->
                    val next=linked.connection()!!
                    assertTrue(proof.matches(next.status().single {it.id==cfg.id}));assertTrue(next.status().single {it.id=="unrelated"}.alive)
                    val ready=SnapshotReady(generation(1),token,RunnerExitReport(row.exitCode),null,hostExit=proof)
                    manager.snapshotReady(cfg.id,"runner",ready);assertFalse(manager.confirmHostedExit(cfg.id,"runner",proof))
                    assertFails {next.start(cfg.id,command(game),game,System.getenv())}
                    assertFails {next.ackExactExit(cfg.id,pid,row.startMillis+1,row.exitCode!!)}
                    manager.snapshotCommitted(cfg.id,"runner",ready.generation)
                    assertFalse(manager.confirmHostedExit(cfg.id,"runner",proof.copy(startMillis=proof.startMillis+1)))
                    assertFalse(manager.confirmHostedExit(cfg.id,"runner",proof.copy(runToken=UUID.randomUUID().toString())))
                    assertTrue(manager.confirmHostedExit(cfg.id,"runner",proof))
                    val local=home.resolve("instances/"+cfg.id).createDirectories()
                    local.resolve("instance.json").writeText(mapper.writeValueAsString(cfg.copy(runToken=token)))
                    // Simulate legacy failed start having removed exit.json, but the new durable proof survives.
                    local.resolve("host-exit-proof.json").writeText(mapper.writeValueAsString(proof))
                    val http=com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0)
                    http.createContext("/api/runners/transfer/${cfg.id}/host-exit-confirm"){exchange->
                        try{
                            check(exchange.requestHeaders.getFirst("X-SM-Runner-Id")=="runner" && exchange.requestHeaders.getFirst("X-SM-Session")=="fixture-session")
                            val received=mapper.readValue<HostedExitProof>(exchange.requestBody.readBytes())
                            val bytes=mapper.writeValueAsBytes(mapOf("confirmed" to manager.confirmHostedExit(cfg.id,"runner",received)))
                            exchange.sendResponseHeaders(200,bytes.size.toLong());exchange.responseBody.use {it.write(bytes)}
                        }finally{exchange.close()}
                    }
                    http.start()
                    val agent=RunnerAgent(home,RunnerIdentity("http://127.0.0.1:${http.address.port}","runner","fixture","unused","MAC"))
                    RunnerAgent::class.java.getDeclaredField("hosted").also {it.isAccessible=true;it.set(agent,linked)}
                    RunnerAgent::class.java.getDeclaredField("sessionToken").also {it.isAccessible=true;it.set(agent,"fixture-session")}
                    try{
                        val recovery=RunnerAgent::class.java.getDeclaredMethod("recoverHostedExits").also {it.isAccessible=true}
                        recovery.invoke(agent)
                        val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10)
                        while(next.status().any {it.id==cfg.id}){check(System.nanoTime()<until);Thread.sleep(50)}
                        assertTrue(local.resolve("host-exit-proof.json").exists());assertFalse(local.resolve("exit.json").exists())
                        assertTrue(next.status().single {it.id=="unrelated"}.alive)
                    }finally{
                        http.stop(0)
                        // Do not detach the fixture controller until the unrelated process is normally stopped below.
                        RunnerAgent::class.java.getDeclaredField("hosted").also {it.isAccessible=true;it.set(agent,null)}
                        agent.shutdownGracefully()
                    }
                    val adopted=next.adopt("unrelated",0)!!;next.stop("unrelated",live.pid());assertTrue(adopted.waitFor(10,TimeUnit.SECONDS))
                }
            }finally {first.close();runCatching {ProcessHandle.of(live.pid()).ifPresent {it.destroyForcibly()}}}
        }
    }
    @Test fun `an exit nobody saw is released once the runner has its own records of it`() {
        val cfg=config().copy(runToken=UUID.randomUUID().toString())
        val home=temp.resolve("runner-away");val root=home.resolve("instances/"+cfg.id).createDirectories()
        val game=temp.resolve("runner-away-game").createDirectory()
        val command=listOf(fixtureJava,"-cp",System.getProperty("java.class.path"),"local.servermanager.FakeGameMain",game.toString())
        root.resolve("instance.json").writeText(mapper.writeValueAsString(cfg))
        GameHostService(home,"fixture").use {host->
            assertTrue(host.start())
            val before=GameHostClient.connect(home,"runner-before");val process=before.start(cfg.id,command,game,System.getenv()).process
            before.stop(cfg.id,process.pid());assertTrue(process.waitFor(10,TimeUnit.SECONDS));val row=before.status().single {it.id==cfg.id};before.close()
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);while(host.controllerAttached()){check(System.nanoTime()<deadline);Thread.sleep(25)}
            HostedGames(home,"runner-after",{false}).use {linked->
                val agent=RunnerAgent(home,RunnerIdentity("https://localhost:1","runner","fixture","unused","MAC"))
                val hosted=RunnerAgent::class.java.getDeclaredField("hosted").also {it.isAccessible=true;it.set(agent,linked)}
                val stage=RunnerAgent::class.java.getDeclaredMethod("stageHostedExitProof",String::class.java).also {it.isAccessible=true}
                val marker=root.resolve("dirty");val client=linked.connection()!!
                try {
                    marker.writeText("${row.pid}|${row.startMillis+1}")
                    assertEquals(false,stage.invoke(agent,cfg.id));assertEquals(row,client.status().single {it.id==cfg.id});assertFalse(root.resolve("exit.json").exists())
                    marker.writeText("${row.pid}|${row.startMillis}")
                    assertEquals(true,stage.invoke(agent,cfg.id));assertTrue(client.status().none {it.id==cfg.id})
                    assertEquals(RunnerExitReport(row.exitCode,runToken=cfg.runToken),mapper.readValue<RunnerExitReport>(root.resolve("exit.json").readText()))
                    assertTrue(mapper.readValue<HostedExitProof>(root.resolve("host-exit-proof.json").readText()).matches(row))
                    assertTrue(marker.exists(),"the files still have to be handed over")
                    val next=client.start(cfg.id,command,game,System.getenv()).process
                    client.stop(cfg.id,next.pid());assertTrue(next.waitFor(10,TimeUnit.SECONDS))
                } finally {hosted.set(agent,null);agent.shutdownGracefully()}
            }
        }
    }
    @Test fun `without file sync the receipt of exactly this run confirms its hosted exit`()=managerFixture {manager,cfg->
        val controller=mock(RemoteController::class.java)
        `when`(controller.supportsWorkspace(cfg)).thenReturn(true)
        `when`(controller.supportsLiveFiles(cfg.copy(fileSyncEnabled=false))).thenReturn(true)
        manager.attachRemoteController(controller)
        val report=offStop(manager,cfg);val proof=HostedExitProof(cfg.id,4711,1798653913921,report.code!!,report.runToken!!)
        fun confirmed(proof:HostedExitProof)=manager.confirmHostedExit(cfg.id,"runner",proof)
        assertFalse(confirmed(proof));manager.localStopReady(cfg.id,"runner",report);assertFalse(confirmed(proof),"the lease is still held")
        manager.localStopConfirmed(cfg.id,"runner",report);assertTrue(confirmed(proof));assertTrue(confirmed(proof))
        assertFalse(confirmed(proof.copy(exitCode=proof.exitCode+1)));assertFalse(confirmed(proof.copy(runToken=UUID.randomUUID().toString())))
        manager.start(cfg.id);assertFalse(confirmed(proof),"a later run has begun")
    }
    @Test fun `rejected runner restart preserves prior config and exit record when hosted exit is unacknowledged`() {
        val cfg=config().copy(runToken=UUID.randomUUID().toString())
        val home=temp.resolve("runner-rejected");val root=home.resolve("instances/"+cfg.id).createDirectories()
        val game=temp.resolve("runner-rejected-game").createDirectory()
        val configText=mapper.writeValueAsString(cfg);val exitText=mapper.writeValueAsString(RunnerExitReport(0))
        root.resolve("instance.json").writeText(configText);root.resolve("exit.json").writeText(exitText)
        GameHostService(home,"fixture").use {host->
            assertTrue(host.start());val linked=HostedGames(home,"runner-controller",{false})
            val client=linked.connection()!!;val process=client.start(cfg.id,listOf(fixtureJava,"-cp",System.getProperty("java.class.path"),"local.servermanager.FakeGameMain",game.toString()),game,System.getenv()).process
            client.stop(cfg.id,process.pid());assertTrue(process.waitFor(10,TimeUnit.SECONDS))
            val agent=RunnerAgent(home,RunnerIdentity("https://localhost:1","runner","fixture","unused","MAC"))
            val f=RunnerAgent::class.java.getDeclaredField("hosted").also {it.isAccessible=true};f.set(agent,linked)
            try{
                val method=RunnerAgent::class.java.getDeclaredMethod("beginStart",String::class.java,String::class.java).also {it.isAccessible=true}
                method.invoke(agent,cfg.id,mapper.writeValueAsString(cfg.copy(runToken=UUID.randomUUID().toString())))
                assertEquals(configText,root.resolve("instance.json").readText());assertEquals(exitText,root.resolve("exit.json").readText())
                assertFalse(root.resolve("dirty").exists());assertFalse(root.resolve("host-exit-proof.json").exists())
                assertEquals(process.pid(),client.status().single {it.id==cfg.id}.pid)
            }finally{agent.shutdownGracefully();linked.close()}
        }
    }
    @Test fun `historical snapshot without exact host proof is never inferred from matching exit code`()=managerFixture {manager,cfg->
        manager.start(cfg.id);val root=manager.root.resolve(cfg.id);val token=root.resolve("remote-run").readText()
        val ready=SnapshotReady(generation(1),token,RunnerExitReport(0),null)
        manager.snapshotReady(cfg.id,"runner",ready);manager.snapshotCommitted(cfg.id,"runner",ready.generation)
        assertFalse(manager.confirmHostedExit(cfg.id,"runner",HostedExitProof(cfg.id,35148,1797938577509,0,token)))
        assertFalse(root.resolve("host-exit-accepted.json").exists())
    }
    @Test fun `stale stopped runtime cannot replace an uncompleted durable run`()=managerFixture {manager,cfg->
        manager.start(cfg.id)
        val root=manager.root.resolve(cfg.id);val token=root.resolve("remote-run").readText()
        manager.runtime(cfg.id).state="STOPPED"
        assertFailsWith<IllegalStateException>{manager.start(cfg.id)}
        assertEquals(token,root.resolve("remote-run").readText());assertTrue(root.resolve("remote-lease").exists())
        manager.snapshotReady(cfg.id,"runner",SnapshotReady(generation(1),token,RunnerExitReport(134),null))
        manager.start(cfg.id);assertNotEquals(token,root.resolve("remote-run").readText())
    }
    @Test fun `exit is reported before copy and duplicate copy does not repeat stop alert`()=managerFixture {manager,cfg->
        manager.start(cfg.id);val root=manager.root.resolve(cfg.id);val token=root.resolve("remote-run").readText()
        manager.remoteState(cfg.id,"runner","RUNNING")
        assertFails {manager.remoteExited(cfg.id,"runner",RunnerExitReport(134,runToken="wrong"))}
        assertNull(manager.runtime(cfg.id).lastExit)
        val signals=mutableListOf<ServerSignal>();manager.onSignal {signals.add(it)}
        val report=RunnerExitReport(134,"hs_err_pid123.log",runToken=token)
        manager.remoteExited(cfg.id,"runner",report)
        val exit=manager.runtime(cfg.id).lastExit!!
        assertEquals(134,exit.code);assertContains(exit.summary(),"네이티브");assertEquals("SYNCING",manager.runtime(cfg.id).state)
        assertTrue(root.resolve("remote-lease").exists());assertTrue(root.resolve("remote-exit-notified").exists())
        val time=root.resolve("remote-exit-notified").getLastModifiedTime()
        manager.remoteExited(cfg.id,"runner",report)
        manager.snapshotReady(cfg.id,"runner",SnapshotReady(generation(1),token,report,null))
        assertEquals(time,root.resolve("remote-exit-notified").getLastModifiedTime());assertEquals("STOPPED",manager.runtime(cfg.id).state)
        assertEquals(1,signals.count {it.kind=="stop"})
        manager.start(cfg.id);assertFalse(root.resolve("remote-exit-notified").exists())
    }
    @Test fun `active legacy run gains a stable generation token without restarting its process`()=managerFixture {manager,cfg->
        manager.start(cfg.id);manager.root.resolve(cfg.id).resolve("remote-run").deleteExisting()
        manager.remoteState(cfg.id,"runner","RUNNING");manager.runtime(cfg.id).remotePid=1234
        assertNull(manager.remoteRunToken(cfg.id,"other",1234));assertNull(manager.remoteRunToken(cfg.id,"runner",9999))
        val token=manager.remoteRunToken(cfg.id,"runner",1234)!!;assertEquals(token,manager.remoteRunToken(cfg.id,"runner",1234));assertEquals("RUNNING",manager.runtime(cfg.id).state)
        manager.snapshotReady(cfg.id,"runner",SnapshotReady(generation(1),token,RunnerExitReport(0),null));assertEquals("STOPPED",manager.runtime(cfg.id).state)
    }
    @Test fun `multiple stops and pending edits are ordered and stale mirrors cannot erase new edits`()=managerFixture {manager,cfg->
        val root=manager.root.resolve(cfg.id)
        fun stopCopy(n:Int):SnapshotReady {
            manager.start(cfg.id);val ready=SnapshotReady(generation(n),root.resolve("remote-run").readText(),RunnerExitReport(0),"edit-$n")
            root.resolve("runner-edits.pending").writeText("edit-$n");manager.snapshotReady(cfg.id,"runner",ready);return ready
        }
        val a=stopCopy(1);val b=stopCopy(2)
        assertFails {manager.checkSnapshot(cfg.id,"runner",b.generation)}
        manager.snapshotCommitted(cfg.id,"runner",a.generation);assertEquals("edit-2",root.resolve("runner-edits.pending").readText())
        manager.checkSnapshot(cfg.id,"runner",b.generation);manager.snapshotCommitted(cfg.id,"runner",b.generation);assertFalse(manager.backgroundPending(cfg.id))
        val edit=SnapshotReady(generation(3),null,null,"idle-edit",editOnly=true);root.resolve("runner-edits.pending").writeText("idle-edit")
        manager.snapshotReady(cfg.id,"runner",edit);assertEquals("STOPPED",manager.runtime(cfg.id).state)
        manager.snapshotCommitted(cfg.id,"runner",edit.generation);assertFalse(manager.backgroundPending(cfg.id))
    }
    @Test fun `snapshot clears completed edits even before RPC returns but not an unfinished upload`()=managerFixture {manager,cfg->
        val root=manager.root.resolve(cfg.id);root.resolve("runner-edits.pending").writeText("upload-in-progress")
        manager.start(cfg.id);val first=SnapshotReady(generation(1),root.resolve("remote-run").readText(),RunnerExitReport(0),null)
        manager.snapshotReady(cfg.id,"runner",first);manager.snapshotCommitted(cfg.id,"runner",first.generation)
        assertTrue(manager.backgroundPending(cfg.id));assertEquals("upload-in-progress",root.resolve("runner-edits.pending").readText())
        val committed=SnapshotReady(generation(2),null,null,"upload-in-progress",editOnly=true)
        manager.runtime(cfg.id).remoteFileBusy=true;manager.snapshotReady(cfg.id,"runner",committed);manager.snapshotCommitted(cfg.id,"runner",committed.generation)
        assertFalse(manager.backgroundPending(cfg.id));manager.runtime(cfg.id).remoteFileBusy=false
    }
    @Test fun `generation transfer mirrors files while active game state remains unchanged`()=managerFixture {manager,cfg->
        manager.start(cfg.id);val ready=SnapshotReady(generation(1),manager.root.resolve(cfg.id).resolve("remote-run").readText(),RunnerExitReport(0),null)
        manager.snapshotReady(cfg.id,"runner",ready);manager.start(cfg.id);manager.remoteState(cfg.id,"runner","RUNNING");manager.runtime(cfg.id).remotePid=321
        val registry=mock(RunnerRegistry::class.java);`when`(registry.active("runner")).thenReturn(RunnerDevice("runner","test","MAC","owner","key","now",allowedInstanceIds=setOf(cfg.id)))
        val transfer=RunnerTransfer(manager,registry)
        try {
            val manifest=RunnerFileManifest((1..8).associate {"file-$it.txt" to CloudFile(java.security.MessageDigest.getInstance("SHA-256").digest("value-$it".toByteArray()).joinToString(""){b->"%02x".format(b)},7)},emptySet())
            val plan=transfer.begin("runner",cfg.id,manifest,generation=ready.generation)
            val pool=Executors.newFixedThreadPool(4)
            try{pool.invokeAll((1..8).map {n->Callable {transfer.upload("runner",cfg.id,plan.transferId,"file-$n.txt",0,"value-$n".toByteArray())}}).forEach {it.get()}}finally{pool.shutdownNow()}
            assertFails {transfer.upload("runner",cfg.id,plan.transferId,"file-1.txt",0,"value-1".toByteArray())}
            transfer.commit("runner",cfg.id,plan.transferId);transfer.commit("runner",cfg.id,plan.transferId)
            assertEquals("RUNNING",manager.runtime(cfg.id).state);assertEquals(321,manager.runtime(cfg.id).remotePid)
            assertEquals("value-8",manager.serverDir(cfg.id).resolve("file-8.txt").readText())
        }finally{transfer.close()}
    }
    @Test fun `real runner HTTP resumes failed snapshot while newer original and game stay untouched`()=managerFixture {manager,cfg->
        manager.start(cfg.id);val token=manager.root.resolve(cfg.id).resolve("remote-run").readText()
        val registry=mock(RunnerRegistry::class.java);`when`(registry.active("runner")).thenReturn(RunnerDevice("runner","test","MAC","owner","key","now",allowedInstanceIds=setOf(cfg.id)))
        val transfer=RunnerTransfer(manager,registry);var fail=true;var failReady=true
        val server=com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/") {exchange->
            var status=200
            val query=exchange.requestURI.rawQuery.orEmpty().split('&').filter {it.isNotEmpty()}.associate {val pair=it.split('=',limit=2);pair[0] to java.net.URLDecoder.decode(pair.getOrElse(1){""},Charsets.UTF_8)}
            val op=exchange.requestURI.path.substringAfterLast('/')
            val result:Any=try {when(op) {
                "capabilities" -> mapOf("stoppedSnapshotProtocol" to 1,"batchProtocol" to 0,"exitReportProtocol" to 2)
                "exit" -> {manager.remoteExited(cfg.id,"runner",mapper.readValue(exchange.requestBody,RunnerExitReport::class.java));mapOf("ok" to true)}
                "snapshot-ready" -> {manager.snapshotReady(cfg.id,"runner",mapper.readValue(exchange.requestBody,SnapshotReady::class.java));if(failReady){failReady=false;status=500};mapOf("ok" to true)}
                "snapshot-progress" -> mapOf("ok" to true)
                "transfer-state" -> mapOf("state" to transfer.transferState("runner",cfg.id,query.getValue("transferId")))
                "begin" -> {val request=mapper.readValue(exchange.requestBody,RunnerTransferBegin::class.java);transfer.begin("runner",cfg.id,request.manifest,resumeProtocol=request.resumeProtocol,generation=request.generation)}
                "chunk" -> if(fail){fail=false;status=500;mapOf("error" to "injected connection failure")}else {transfer.upload("runner",cfg.id,query.getValue("transferId"),query.getValue("path"),query.getValue("offset").toLong(),exchange.requestBody.readAllBytes());mapOf("ok" to true)}
                "commit" -> {transfer.commit("runner",cfg.id,query.getValue("transferId"));mapOf("ok" to true)}
                else -> {status=404;mapOf("error" to op)}
            }}catch(e:Throwable){status=409;mapOf("error" to (e.message ?: e.javaClass.simpleName))}
            val bytes=mapper.writeValueAsBytes(result);exchange.sendResponseHeaders(status,bytes.size.toLong());exchange.responseBody.use {it.write(bytes)}
        }
        server.start();val home=temp.resolve("http-agent");val root=home.resolve("instances/${cfg.id}").createDirectories();val base=root.resolve("server").createDirectory()
        base.resolve("world.txt").writeText("stopped original")
        root.resolve("dirty").writeText("99999999|1");root.resolve("exit.json").writeText(mapper.writeValueAsString(RunnerExitReport(0)))
        val agent=RunnerAgent(home,RunnerIdentity("http://127.0.0.1:${server.address.port}","runner","fixture","unused","MAC"))
        field<MutableMap<String,Instance>>(agent,"configs")[cfg.id]=cfg.copy(runToken=token)
        RunnerAgent::class.java.getDeclaredField("sessionToken").also {it.isAccessible=true}.set(agent,"session")
        val upload=RunnerAgent::class.java.getDeclaredMethod("uploadStopped",String::class.java).also {it.isAccessible=true}
        try {
            upload.invoke(agent,cfg.id);assertEquals(1,StoppedSnapshots(root.resolve("stopped-snapshots")).list().size);assertTrue(root.resolve("dirty").exists());assertEquals("STOPPED",manager.runtime(cfg.id).state)
            // Ready was accepted but its response was lost; the exit now gets409, yet ready retry must clear dirty.
            upload.invoke(agent,cfg.id);assertFalse(root.resolve("dirty").exists());assertEquals(1,StoppedSnapshots(root.resolve("stopped-snapshots")).list().size)
            manager.start(cfg.id);manager.remoteState(cfg.id,"runner","RUNNING");manager.runtime(cfg.id).remotePid=4567
            val process=mock(Process::class.java);`when`(process.isAlive).thenReturn(true);field<MutableMap<String,Process>>(agent,"processes")[cfg.id]=process
            base.resolve("world.txt").writeText("new live original")
            upload.invoke(agent,cfg.id)
            assertTrue(StoppedSnapshots(root.resolve("stopped-snapshots")).list().isEmpty())
            assertEquals("stopped original",manager.serverDir(cfg.id).resolve("world.txt").readText());assertEquals("new live original",base.resolve("world.txt").readText())
            assertEquals("RUNNING",manager.runtime(cfg.id).state);assertEquals(4567,manager.runtime(cfg.id).remotePid)
        }finally{field<MutableMap<String,Process>>(agent,"processes").clear();agent.shutdownGracefully();server.stop(0);transfer.close()}
    }

    /** The manager answers from its real records; [oldManager] does not know the question about a copy yet. */
    private fun halfDeletedCopies(manager:ServerManager,cfg:Instance,oldManager:Boolean=false,action:(Path,(String)->StoppedSnapshot,()->List<RunnerMessage>,AtomicInteger)->Unit) {
        val begun=AtomicInteger();val token=manager.root.resolve(cfg.id).resolve("remote-run").readText()
        val server=com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/") {exchange->
            val op=exchange.requestURI.path.substringAfterLast('/');var status=200
            val result:Any=try {when(op) {
                "capabilities" -> mapOf("stoppedSnapshotProtocol" to 1)
                "snapshot-ready" -> {manager.snapshotReady(cfg.id,"runner",mapper.readValue(exchange.requestBody,SnapshotReady::class.java));mapOf("ok" to true)}
                "snapshot-state" -> if(oldManager){status=404;emptyMap<String,String>()} else mapOf("received" to manager.snapshotReceived(cfg.id,"runner",exchange.requestURI.rawQuery.substringAfter("generation=")))
                "begin" -> {begun.incrementAndGet();error("no files may be sent here")}
                else -> {status=404;mapOf("error" to op)}
            }}catch(e:Throwable){status=409;mapOf("error" to (e.message ?: e.javaClass.simpleName))}
            val bytes=mapper.writeValueAsBytes(result);exchange.sendResponseHeaders(status,bytes.size.toLong());exchange.responseBody.use {it.write(bytes)}
        }
        server.start();val home=temp.resolve("half-${UUID.randomUUID()}");val root=home.resolve("instances/${cfg.id}").createDirectories();val base=root.resolve("server").createDirectory()
        base.resolve("world.txt").writeText("original")
        val agent=RunnerAgent(home,RunnerIdentity("http://127.0.0.1:${server.address.port}","runner","fixture","unused","MAC"))
        val socket=mock(java.net.http.WebSocket::class.java);val sent=java.util.concurrent.CopyOnWriteArrayList<RunnerMessage>()
        doAnswer {sent.add(mapper.readValue(it.arguments[0].toString()));CompletableFuture.completedFuture(socket)}.`when`(socket).sendText(any(CharSequence::class.java),anyBoolean())
        field<java.util.concurrent.atomic.AtomicReference<java.net.http.WebSocket?>>(agent,"connection").set(socket)
        field<MutableMap<String,Instance>>(agent,"configs")[cfg.id]=cfg.copy(runToken=token)
        RunnerAgent::class.java.getDeclaredField("sessionToken").also {it.isAccessible=true}.set(agent,"session")
        val upload=RunnerAgent::class.java.getDeclaredMethod("uploadStopped",String::class.java).also {it.isAccessible=true}
        val copies=root.resolve("stopped-snapshots")
        try {action(copies,{run->StoppedSnapshots(copies).capture(base,run,RunnerExitReport(0),null)},{upload.invoke(agent,cfg.id);sent.toList()},begun)
            assertEquals("original",base.resolve("world.txt").readText())
        }finally{agent.shutdownGracefully();server.stop(0)}
    }
    @Test fun `a half deleted copy is released only by the record of the manager`()=managerFixture {manager,cfg->
        manager.start(cfg.id);val token=manager.root.resolve(cfg.id).resolve("remote-run").readText()
        halfDeletedCopies(manager,cfg) {copies,capture,upload,begun->
            val copy=capture(token);manager.snapshotReady(cfg.id,"runner",copy.ready);copy.path.resolve("ready.json").deleteExisting()
            val said=upload();assertTrue(copy.path.resolve("server/world.txt").exists(),"the manager still waits for this copy")
            assertTrue(said.any {it.type=="log" && it.state=="warn" && it.detail.orEmpty().contains(copy.path.name)})
            manager.snapshotCommitted(cfg.id,"runner",copy.ready.generation)
            val after=upload();assertTrue(copies.listDirectoryEntries().isEmpty(),"everything arrived");assertEquals(0,begun.get())
            assertEquals(1,after.count {it.type=="log" && it.state=="system" && it.detail.orEmpty().contains(copy.path.name)})
            assertEquals(1,upload().count {it.type=="log" && it.state=="system"},"said once")
        }
    }
    @Test fun `a half deleted copy without a record or an answer stays`()=managerFixture {manager,cfg->
        manager.start(cfg.id);val token=manager.root.resolve(cfg.id).resolve("remote-run").readText()
        halfDeletedCopies(manager,cfg) {_,capture,upload,_->
            val unknown=capture(token);unknown.path.resolve("ready.json").deleteExisting();upload()
            assertEquals("original",unknown.path.resolve("server/world.txt").readText())
        }
        halfDeletedCopies(manager,cfg,oldManager=true) {_,capture,upload,_->
            val copy=capture(token);manager.snapshotReady(cfg.id,"runner",copy.ready);manager.snapshotCommitted(cfg.id,"runner",copy.ready.generation)
            copy.path.resolve("ready.json").deleteExisting();upload()
            assertEquals("original",copy.path.resolve("server/world.txt").readText())
        }
    }
    @Test fun `a received copy whose deletion began is not sent a second time`()=managerFixture {manager,cfg->
        manager.start(cfg.id);val token=manager.root.resolve(cfg.id).resolve("remote-run").readText()
        halfDeletedCopies(manager,cfg) {copies,capture,upload,begun->
            val copy=capture(token);manager.snapshotReady(cfg.id,"runner",copy.ready);manager.snapshotCommitted(cfg.id,"runner",copy.ready.generation)
            copy.path.resolve("server/world.txt").deleteExisting();upload()
            assertEquals(0,begun.get());assertTrue(copies.listDirectoryEntries().isEmpty())
        }
    }
    @Test fun `only a committed copy of this runner counts as received`()=managerFixture {manager,cfg->
        manager.start(cfg.id);val ready=SnapshotReady(generation(1),manager.root.resolve(cfg.id).resolve("remote-run").readText(),RunnerExitReport(0),null)
        fun received(runner:String="runner",generation:String=ready.generation)=manager.snapshotReceived(cfg.id,runner,generation)
        assertFalse(received());manager.snapshotReady(cfg.id,"runner",ready);assertFalse(received(),"announced is not received")
        manager.snapshotCommitted(cfg.id,"runner",ready.generation);assertTrue(received())
        assertFalse(received(runner="another"));assertFalse(received(generation=generation(2)));assertFails {received(generation="../x")}
    }

    private fun offStop(manager:ServerManager,cfg:Instance):RunnerExitReport {
        // Real production configuration + run lease generation, no mocked manager state transitions.
        manager.setFileSync(cfg.id,false)
        manager.start(cfg.id)
        manager.remoteState(cfg.id,"runner","RUNNING")
        manager.remoteState(cfg.id,"runner","SYNCING","종료 코드 0")
        val report=RunnerExitReport(0,runToken=manager.root.resolve(cfg.id).resolve("remote-run").readText())
        manager.remoteExited(cfg.id,"runner",report)
        manager.remoteState(cfg.id,"runner","SYNC_FAILED","stale snapshot rejected")
        return report
    }
    @Test fun `old runner OFF stop completion accepts only exact durable exit after sync failure`()=managerFixture {manager,cfg->
        // setFileSync requires workspace support; fixture remote controller is otherwise unchanged.
        val controller=mock(RemoteController::class.java)
        `when`(controller.supportsWorkspace(cfg)).thenReturn(true)
        `when`(controller.supportsLiveFiles(cfg.copy(fileSyncEnabled=false))).thenReturn(true)
        manager.attachRemoteController(controller)
        val report=offStop(manager,cfg);val base=manager.root.resolve(cfg.id)
        assertFails {manager.remoteExited(cfg.id,"runner",report.copy(runToken="wrong-token"))}
        manager.remoteWorkerReady(cfg.id,"wrong-runner")
        assertEquals("SYNC_FAILED",manager.runtime(cfg.id).state);assertTrue(base.resolve("remote-lease").exists())
        val saved=base.resolve("remote-exit.json");val text=saved.readText()
        saved.writeText(mapper.writeValueAsString(report.copy(runToken="wrong-token")))
        manager.remoteWorkerReady(cfg.id,"runner")
        assertEquals("SYNC_FAILED",manager.runtime(cfg.id).state);assertTrue(base.resolve("remote-lease").exists())
        saved.writeText(text)
        manager.remoteWorkerReady(cfg.id,"runner")
        assertEquals("STOPPED",manager.runtime(cfg.id).state);assertFalse(base.resolve("remote-lease").exists())
        assertTrue(manager.runtime(cfg.id).remoteWorkerReady);assertTrue(manager.runtime(cfg.id).remoteCloudReady)
    }
    @Test fun `sync enabled failed state cannot use local-only completion`()=managerFixture {manager,cfg->
        manager.start(cfg.id);val base=manager.root.resolve(cfg.id)
        val report=RunnerExitReport(0,runToken=base.resolve("remote-run").readText())
        manager.remoteExited(cfg.id,"runner",report);manager.remoteState(cfg.id,"runner","SYNC_FAILED")
        assertFalse(manager.localStopQueueSafe(cfg.id,"runner"))
        assertFails {manager.localStopReady(cfg.id,"runner",report)}
        manager.remoteWorkerReady(cfg.id,"runner")
        assertEquals("SYNC_FAILED",manager.runtime(cfg.id).state);assertTrue(base.resolve("remote-lease").exists())
    }
    @Test fun `local stop rejects pending accepted snapshots and wrong run without clearing lease`()=managerFixture {manager,cfg->
        val controller=mock(RemoteController::class.java)
        `when`(controller.supportsWorkspace(cfg)).thenReturn(true)
        `when`(controller.supportsLiveFiles(cfg.copy(fileSyncEnabled=false))).thenReturn(true)
        manager.attachRemoteController(controller)
        val report=offStop(manager,cfg);val base=manager.root.resolve(cfg.id)
        assertFails {manager.localStopReady(cfg.id,"other",report)}
        assertFails {manager.localStopReady(cfg.id,"runner",report.copy(runToken="bad"))}
        base.resolve("snapshot-sync.json").writeText(mapper.writeValueAsString(mapOf("runner" to "runner","pending" to listOf(generation(1)))))
        assertFalse(manager.localStopQueueSafe(cfg.id,"runner"))
        assertFails {manager.localStopReady(cfg.id,"runner",report)}
        manager.remoteWorkerReady(cfg.id,"runner")
        assertEquals("SYNC_FAILED",manager.runtime(cfg.id).state);assertTrue(base.resolve("remote-lease").exists())
    }
    @Test fun `real runner preserves OFF snapshot queue and waits for exact durable manager acknowledgement`()=managerFixture {manager,cfg->
        val controller=mock(RemoteController::class.java)
        `when`(controller.supportsWorkspace(cfg)).thenReturn(true)
        `when`(controller.supportsLiveFiles(cfg.copy(fileSyncEnabled=false))).thenReturn(true)
        manager.attachRemoteController(controller)
        val report=offStop(manager,cfg)
        val base=manager.root.resolve(cfg.id)
        var advertiseProtocol=false;var advertiseOff=false;var failReady=true;var failConfirmed=true;var rejected=0;var readyCalls=0;var confirmCalls=0
        val server=com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/") {exchange->
            var status=200
            val op=exchange.requestURI.path.substringAfterLast('/')
            val result:Any=try {when(op){
                "capabilities" -> if(!advertiseProtocol)mapOf("exitReportProtocol" to 2) else mapOf("localStopProtocol" to 1,"fileSyncEnabled" to if(advertiseOff)0 else 1,
                    "localStopQueueSafe" to if(manager.localStopQueueSafe(cfg.id,"runner"))1 else 0,"exitReportProtocol" to 2)
                "exit" -> {manager.remoteExited(cfg.id,"runner",mapper.readValue(exchange.requestBody,RunnerExitReport::class.java));mapOf("ok" to true)}
                "local-stop-ready" -> {readyCalls++;manager.localStopReady(cfg.id,"runner",mapper.readValue(exchange.requestBody,RunnerExitReport::class.java));if(failReady){failReady=false;status=500};mapOf("ok" to true)}
                "local-stop-confirmed" -> {confirmCalls++;manager.localStopConfirmed(cfg.id,"runner",mapper.readValue(exchange.requestBody,RunnerExitReport::class.java));if(failConfirmed){failConfirmed=false;status=500};mapOf("ok" to true)}
                else -> {rejected++;status=409;mapOf("error" to "unexpected upload")}
            }}catch(e:Throwable){status=409;mapOf("error" to e.javaClass.simpleName)}
            val bytes=mapper.writeValueAsBytes(result);exchange.sendResponseHeaders(status,bytes.size.toLong());exchange.responseBody.use {it.write(bytes)}
        }
        server.start();val home=temp.resolve("off-http-agent");val localRoot=home.resolve("instances/${cfg.id}").createDirectories()
        val original=localRoot.resolve("server").createDirectory();val world=original.resolve("world.txt")
        val store=StoppedSnapshots(localRoot.resolve("stopped-snapshots"),cloneEnabled=false)
        world.writeText("old separate world copy")
        val old=store.capture(original,null,null,"old-edit",editOnly=true)
        world.writeText("actual stopped original")
        val current=store.capture(original,report.runToken,report,null)
        val partial=localRoot.resolve("stopped-snapshots/.capturing-old").createDirectory()
        partial.resolve("partial.txt").writeText("partial")
        localRoot.resolve("dirty").writeText("99999999|1")
        localRoot.resolve("exit.json").writeText(mapper.writeValueAsString(report.copy(runToken=null)))
        val identity=RunnerIdentity("http://127.0.0.1:${server.address.port}","runner","fixture","unused","MAC")
        val agent=RunnerAgent(home,identity)
        val localConfig=manager.instance(cfg.id).copy(runToken=report.runToken)
        localRoot.resolve("instance.json").writeText(mapper.writeValueAsString(localConfig))
        field<MutableMap<String,Instance>>(agent,"configs")[cfg.id]=localConfig
        RunnerAgent::class.java.getDeclaredField("sessionToken").also {it.isAccessible=true}.set(agent,"session")
        val upload=RunnerAgent::class.java.getDeclaredMethod("uploadStopped",String::class.java).also {it.isAccessible=true}
        var oldClosed=false
        try {
            upload.invoke(agent,cfg.id)
            assertEquals(2,store.list().size);assertTrue(localRoot.resolve("dirty").exists());assertEquals(0,readyCalls)
            advertiseProtocol=true;upload.invoke(agent,cfg.id)
            assertEquals(2,store.list().size);assertTrue(localRoot.resolve("dirty").exists());assertEquals(0,readyCalls)
            advertiseOff=true
            current.path.resolve("upload.pending").writeText("unconfirmed-receipt")
            upload.invoke(agent,cfg.id)
            assertEquals(2,store.list().size);assertEquals(0,readyCalls);assertTrue(localRoot.resolve("dirty").exists())
            current.path.resolve("upload.pending").deleteExisting()
            upload.invoke(agent,cfg.id)
            assertEquals(1,readyCalls);assertTrue(localRoot.resolve("dirty").exists(),"Lost ACK must preserve dirty")
            assertEquals("SYNC_FAILED",manager.runtime(cfg.id).state);assertTrue(base.resolve("remote-lease").exists())
            assertFails {manager.start(cfg.id)} // Start cannot race a lost first acknowledgement.
            manager.remoteWorkerReady(cfg.id,"runner") // Legacy frame cannot bypass stage 2.
            assertTrue(base.resolve("remote-lease").exists())
            val archive=localRoot.listDirectoryEntries("stopped-snapshots-preserved-*").single().resolve("stopped-snapshots")
            assertEquals("old separate world copy",archive.resolve(old.path.name).resolve("server/world.txt").readText())
            assertEquals("actual stopped original",archive.resolve(current.path.name).resolve("server/world.txt").readText())
            assertEquals("partial",archive.resolve(".capturing-old/partial.txt").readText())
            assertEquals("actual stopped original",world.readText());assertTrue(store.list().isEmpty())
            upload.invoke(agent,cfg.id)
            assertEquals(2,readyCalls);assertFalse(localRoot.resolve("dirty").exists());assertEquals(1,confirmCalls)
            assertTrue(localRoot.resolve("local-stop.ack-pending.json").exists(),"Lost final response must preserve retry marker")
            assertEquals("STOPPED",manager.runtime(cfg.id).state);assertFalse(base.resolve("remote-lease").exists())
            assertTrue(manager.runtime(cfg.id).remoteWorkerReady);assertTrue(manager.runtime(cfg.id).remoteCloudReady)
            // A fresh controller with no process/config cache must recover from durable metadata alone.
            RunnerAgent::class.java.getDeclaredField("sessionToken").also {it.isAccessible=true}.set(agent,null)
            agent.shutdownGracefully();oldClosed=true
            val recovered=RunnerAgent(home,identity)
            RunnerAgent::class.java.getDeclaredField("sessionToken").also {it.isAccessible=true}.set(recovered,"session")
            try {upload.invoke(recovered,cfg.id)} finally {recovered.shutdownGracefully()}
            assertEquals(2,readyCalls);assertEquals(2,confirmCalls);assertFalse(localRoot.resolve("local-stop.ack-pending.json").exists())
            assertEquals(0,rejected);assertEquals(1,localRoot.listDirectoryEntries("stopped-snapshots-preserved-*").size)
            manager.start(cfg.id)
            val newest=base.resolve("remote-run").readText();assertNotEquals(report.runToken,newest)
            assertFails {manager.localStopReady(cfg.id,"runner",report)}
            assertFails {manager.localStopConfirmed(cfg.id,"runner",report)}
            assertEquals(newest,base.resolve("remote-run").readText());assertTrue(base.resolve("remote-lease").exists())
        } finally {if(!oldClosed)agent.shutdownGracefully();server.stop(0)}
    }

    @Test fun `local stop API requires assigned runner session and exact run`()=managerFixture {manager,cfg->
        val controller=mock(RemoteController::class.java)
        `when`(controller.supportsWorkspace(cfg)).thenReturn(true)
        `when`(controller.supportsLiveFiles(cfg.copy(fileSyncEnabled=false))).thenReturn(true)
        manager.attachRemoteController(controller)
        val report=offStop(manager,cfg);val base=manager.root.resolve(cfg.id)
        val gateway=mock(RunnerGateway::class.java)
        `when`(gateway.authorized("runner","session")).thenReturn(true)
        `when`(gateway.permitsInstance("runner",cfg.id)).thenReturn(true)
        `when`(gateway.authorized("other","session")).thenReturn(true)
        `when`(gateway.permitsInstance("other",cfg.id)).thenReturn(true)
        val transfer=RunnerTransfer(manager,mock(RunnerRegistry::class.java));val api=RunnerTransferApi(transfer,gateway,manager)
        try {
            assertEquals(0,api.capabilities(cfg.id,"runner","session")["fileSyncEnabled"])
            assertEquals(1,api.capabilities(cfg.id,"runner","session")["localStopQueueSafe"])
            assertFailsWith<org.springframework.web.server.ResponseStatusException>{api.localStopReady(cfg.id,report,"runner","expired")}
            assertFailsWith<org.springframework.web.server.ResponseStatusException>{api.localStopReady(cfg.id,report,"other","session")}
            assertFails {api.localStopReady(cfg.id,report.copy(runToken="wrong"),"runner","session")}
            assertTrue(base.resolve("remote-lease").exists())
            assertFails {api.localStopConfirmed(cfg.id,report,"runner","session")}
            assertEquals(mapOf("ok" to true),api.localStopReady(cfg.id,report,"runner","session"))
            assertEquals(mapOf("ok" to true),api.localStopReady(cfg.id,report,"runner","session"))
            assertTrue(base.resolve("remote-lease").exists());assertEquals("SYNC_FAILED",manager.runtime(cfg.id).state)
            assertFailsWith<org.springframework.web.server.ResponseStatusException>{api.localStopConfirmed(cfg.id,report,"runner","expired")}
            assertFails {api.localStopConfirmed(cfg.id,report.copy(runToken="wrong"),"runner","session")}
            assertEquals(mapOf("ok" to true),api.localStopConfirmed(cfg.id,report,"runner","session"))
            assertEquals(mapOf("ok" to true),api.localStopConfirmed(cfg.id,report,"runner","session"))
            assertFalse(base.resolve("remote-lease").exists());assertEquals("STOPPED",manager.runtime(cfg.id).state)
        }finally{api.close();transfer.close()}
    }

    @Test fun `staged local exit survives manager reload without blocking another instance`()=managerFixture {manager,cfg->
        val controller=mock(RemoteController::class.java)
        `when`(controller.supportsWorkspace(cfg)).thenReturn(true)
        `when`(controller.supportsLiveFiles(cfg.copy(fileSyncEnabled=false))).thenReturn(true)
        manager.attachRemoteController(controller)
        val report=offStop(manager,cfg);val base=manager.root.resolve(cfg.id)
        manager.localStopReady(cfg.id,"runner",report)
        assertTrue(base.resolve("remote-lease").exists())
        val other=manager.create(CreateRequest("unrelated-${UUID.randomUUID()}","0.16.14",freePort(),512,javaPath=fixtureJava,loader="Fabric"))["config"] as Instance
        try {
            manager.assignRunner(other.id,"other-runner")
            manager.runtime(other.id).state="STOPPED"
            manager.start(other.id);manager.remoteState(other.id,"other-runner","RUNNING")
            assertEquals("RUNNING",manager.runtime(other.id).state)
            val otherLease=manager.root.resolve(other.id).resolve("remote-lease")
            assertEquals("other-runner",otherLease.readText())
            val reopened=ServerManager()
            try {
                assertEquals("UNKNOWN",reopened.runtime(cfg.id).state)
                reopened.localStopConfirmed(cfg.id,"runner",report)
                reopened.localStopConfirmed(cfg.id,"runner",report)
                assertEquals("STOPPED",reopened.runtime(cfg.id).state);assertFalse(base.resolve("remote-lease").exists())
                assertTrue(reopened.runtime(cfg.id).remoteWorkerReady);assertTrue(reopened.runtime(cfg.id).remoteCloudReady)
                assertEquals("other-runner",otherLease.readText());assertEquals("RUNNING",manager.runtime(other.id).state)
            }finally{reopened.shutdown()}
        }finally{manager.root.resolve(other.id).deleteTree()}
    }

}
