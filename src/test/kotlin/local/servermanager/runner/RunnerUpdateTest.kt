package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import java.io.InputStream
import java.net.URI
import java.net.http.*
import java.nio.file.Path
import java.security.*
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.*
import kotlin.test.*

class RunnerUpdateTest {
    @TempDir lateinit var temp:Path
    private fun updater(corrupt:Boolean=false,badSignature:Boolean=false):Pair<RunnerUpdater,List<RunnerUpdateStatus>> {
        val key=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();val bytes="signed disposable fixture jar".toByteArray()
        val hash=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
        val manifest="protocol=1\nversion=0.4.5\nfile=server-manager-0.4.5.jar\nsize=${bytes.size}\nsha256=$hash\n".toByteArray()
        val signature=Signature.getInstance("Ed25519").apply {initSign(key.private);update(manifest)}.sign().also {if(badSignature)it[0]=(it[0].toInt() xor 1).toByte()}
        val client=mock(HttpClient::class.java)
        doAnswer {call->
            val path=call.getArgument<HttpRequest>(0).uri().path
            val body=when {path.endsWith("/releases")->"""[{"tag_name":"v0.4.5","draft":false,"prerelease":false}]""".toByteArray();path.endsWith("update.properties")->manifest;path.endsWith("update.sig")->signature;else->bytes.copyOf().also {if(corrupt)it[0]=0}}
            @Suppress("UNCHECKED_CAST") val response=mock(HttpResponse::class.java) as HttpResponse<InputStream>
            `when`(response.statusCode()).thenReturn(200);`when`(response.body()).thenReturn(body.inputStream());response
        }.`when`(client).send(any(HttpRequest::class.java) ?: HttpRequest.newBuilder(URI("https://github.com")).build(),any<HttpResponse.BodyHandler<InputStream>>() ?: HttpResponse.BodyHandlers.ofInputStream())
        val states=CopyOnWriteArrayList<RunnerUpdateStatus>()
        return RunnerUpdater(temp,"0.4.4",client,key.public.encoded){states.add(it)} to states
    }
    @Test fun `download verifies pinned signature size and hash before marking a pending update`() {
        temp.resolve("identity.json").writeText("preserve fixture identity")
        val (service,states)=updater();service.check()
        assertTrue(service.pending());assertEquals("0.4.5",temp.resolve("updates/pending.txt").readText())
        assertTrue(states.any {it.phase=="DOWNLOADING"});assertEquals("READY",service.status().phase)
        assertEquals("preserve fixture identity",temp.resolve("identity.json").readText())
    }
    @Test fun `corrupt artifact and bad signature never become an applicable update`() {
        val (bad,_)=updater(corrupt=true);assertFails {bad.check()};assertFalse(bad.pending());assertEquals("FAILED",bad.status().phase)
        assertFalse(temp.resolve("updates/0.4.5/server-manager-0.4.5.jar").exists())
        val (signature,_)=updater(badSignature=true);assertFails {signature.check()};assertFalse(signature.pending())
        assertTrue(temp.resolve("updates/0.4.5").listDirectoryEntries("*.part").isEmpty())
    }
    @Test fun `a version that failed supervisor readiness is not automatically retried`() {
        temp.resolve("failed-update-version.txt").writeText("0.4.5")
        val (service,_)=updater();service.check();assertFalse(service.pending());assertEquals("FAILED",service.status().phase)
    }
    @Test fun `pause update preserves dirty upload tickets but waits for a live orphan Minecraft process`() {
        val service=mock(RunnerUpdater::class.java);`when`(service.pending()).thenReturn(true);`when`(service.status()).thenReturn(RunnerUpdateStatus("READY","0.4.5"))
        val id=java.util.UUID.randomUUID().toString();val folder=temp.resolve("instances/$id").createDirectories()
        val process=ProcessHandle.current();val dirty="${process.pid()}|${process.info().startInstant().orElseThrow().toEpochMilli()}"
        folder.resolve("dirty").writeText(dirty);folder.resolve("folder-import.pending").writeText("fixture pending");folder.resolve("received").writeText("already received")
        val agent=RunnerAgent(temp,RunnerIdentity("https://localhost","fixture","fixture","unused","MAC"),service)
        try {
            `when`(service.busy()).thenReturn(true);assertFalse(agent.restartForUpdate());`when`(service.busy()).thenReturn(false)
            assertFalse(agent.restartForUpdate())
            agent.requestUpdate(true);verify(service,timeout(3000)).phase("PAUSING")
            assertFalse(agent.restartForUpdate());assertTrue(process.isAlive)
            folder.resolve("dirty").writeText("999999999|0")
            assertTrue(agent.restartForUpdate());verify(service).phase("RESTARTING")
            assertTrue(folder.resolve("dirty").exists());assertEquals("fixture pending",folder.resolve("folder-import.pending").readText());assertEquals("already received",folder.resolve("received").readText())
        } finally {agent.shutdownGracefully()}
    }
    @Test fun `wire telemetry rejects unsupported phases oversized counters and arbitrary latest URLs`() {
        assertFails {RunnerUpdateStatus("execute").validated()};assertFails {RunnerUpdateStatus("READY","https://evil.invalid/jar").validated()}
        assertFails {RunnerUpdateStatus("DOWNLOADING",downloadedBytes=2,totalBytes=1).validated()}
        assertFalse(RunnerUpdateSupport.supported("0.4.3"));assertTrue(RunnerUpdateSupport.supported("0.4.4"))
    }
    @Test fun `incoming selected update command dispatches exact model independent version and consent`() {
        val service=mock(RunnerUpdater::class.java);`when`(service.status()).thenReturn(RunnerUpdateStatus("CURRENT"))
        val agent=RunnerAgent(temp,RunnerIdentity("https://localhost","fixture","fixture","unused","MAC"),service)
        val socket=mock(java.net.http.WebSocket::class.java);agent.onOpen(socket)
        try {
            val mapper=com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
            agent.onText(socket,mapper.writeValueAsString(RunnerMessage("update-request",detail="WHEN_IDLE",command="0.7.0-beta.2",state="BETA_OK")),true)
            verify(service,timeout(3000)).install("0.7.0-beta.2",true,false)
            agent.onText(socket,mapper.writeValueAsString(RunnerMessage("update-request",detail="WHEN_IDLE",command="0.6.2",state="STABLE_ROLLBACK")),true)
            verify(service,timeout(3000)).install("0.6.2",false,true)
            agent.onText(socket,mapper.writeValueAsString(RunnerMessage("retry-verified-update",detail="WHEN_IDLE",command="0.7.0-beta.59",state="BETA_OK")),true)
            verify(service,timeout(3000)).retryVerified("0.7.0-beta.59",true,false)
        }finally{agent.shutdownGracefully()}
    }
    @Test fun `an orphaned control layer keeps its connection instead of exiting into a missing supervisor`() {
        val service=mock(RunnerUpdater::class.java);`when`(service.pending()).thenReturn(true);`when`(service.status()).thenReturn(RunnerUpdateStatus("READY","0.7.0-beta.53"))
        temp.resolve("updates/0.7.0-beta.53").createDirectories().resolve("update.properties").writeText("version=0.7.0-beta.53\n")
        temp.resolve("updates/pending.txt").writeText("0.7.0-beta.53")
        val agent=RunnerAgent(temp,RunnerIdentity("https://localhost","fixture","fixture","unused","MAC"),service,supervisedRestart=true)
        agent.supervisorAlive={false}
        try {
            assertFalse(agent.restartForUpdate(),"exit 75 without a supervisor leaves the computer offline")
            assertNull(ActivationGuard(temp).read(),"no handoff journal, so the next start cannot blame the target")
            val row=UpdateCoordinator(temp).current(UpdateComponents.RUNNER_CONTROL)!!
            assertEquals("WAITING" to "SUPERVISOR_MISSING",row.stage to row.waitReason)
            assertEquals("0.7.0-beta.53",temp.resolve("updates/pending.txt").readText())
            assertEquals("UNSUPERVISED",agent.restartRequested("orphan"),"manager restart is refused for the same reason")
            agent.supervisorAlive={true}
            assertTrue(agent.restartForUpdate());assertEquals("0.7.0-beta.53",ActivationGuard(temp).read()!!.to)
        }finally{agent.shutdownGracefully()}
    }
    @Test fun `a missed handoff is reported as waiting, keeps its journal and never pauses transfers without a supervisor`() {
        val service=mock(RunnerUpdater::class.java);`when`(service.pending()).thenReturn(true);`when`(service.status()).thenReturn(RunnerUpdateStatus("READY","9.9.9"))
        val updates=temp.resolve("updates").createDirectories();updates.resolve("pending.txt").writeText("9.9.9")
        updates.resolve("9.9.9").createDirectories().resolve("update.properties").writeText("version=9.9.9\n")
        val running=RunnerAgent.version()
        val agent=RunnerAgent(temp,RunnerIdentity("https://localhost","fixture","fixture","unused","MAC"),service,supervisedRestart=true)
        agent.supervisorAlive={false}
        fun pausing()=RunnerAgent::class.java.getDeclaredField("updatePauseRequested").also {it.isAccessible=true}.getBoolean(agent)
        val confirm=RunnerAgent::class.java.getDeclaredMethod("confirmActivation").also {it.isAccessible=true}
        try {
            ActivationGuard(temp).begin(UpdateComponents.RUNNER_CONTROL,running,"9.9.9",600_000)
            confirm.invoke(agent)
            val row=UpdateCoordinator(temp).current(UpdateComponents.RUNNER_CONTROL)!!
            assertEquals(listOf("WAITING","SUPERVISOR_MISSING","9.9.9",running),listOf(row.stage,row.waitReason,row.target,row.current))
            assertFalse(temp.resolve("failed-update-version.txt").exists());assertEquals("9.9.9",ActivationGuard(temp).read()!!.to,"journal kept so attempts stay bounded")
            agent.requestUpdate(true);verify(service,timeout(3000).atLeastOnce()).phase("WAITING")
            assertFalse(pausing(),"transfers stay open while nothing can apply the update")
            assertFalse(agent.restartForUpdate());assertFalse(pausing());verify(service,never()).phase("RESTARTING")
            agent.supervisorAlive={true}
            confirm.invoke(agent)
            assertEquals("APPLY_WHEN_SAFE",UpdateCoordinator(temp).current(UpdateComponents.RUNNER_CONTROL)!!.waitReason)
        }finally{agent.shutdownGracefully()}
    }
    @Test @org.junit.jupiter.api.Timeout(30) fun `a player who came through the manager holds back an update and a restart until the player leaves`() {
        val service=mock(RunnerUpdater::class.java);`when`(service.pending()).thenReturn(true);`when`(service.status()).thenReturn(RunnerUpdateStatus("READY","0.7.0-beta.70"))
        temp.resolve("updates/0.7.0-beta.70").createDirectories().resolve("update.properties").writeText("version=0.7.0-beta.70\n")
        temp.resolve("updates/pending.txt").writeText("0.7.0-beta.70")
        val agent=RunnerAgent(temp,RunnerIdentity("https://localhost:1","fixture","fixture","unused","MAC"),service,supervisedRestart=true);agent.supervisorAlive={true}
        fun <T> read(name:String):T {@Suppress("UNCHECKED_CAST") return RunnerAgent::class.java.getDeclaredField(name).also {it.isAccessible=true}.get(agent) as T}
        val mapper=com.fasterxml.jackson.module.kotlin.jacksonObjectMapper();val sent=java.util.concurrent.CopyOnWriteArrayList<RunnerMessage>()
        val socket=mock(java.net.http.WebSocket::class.java)
        doAnswer {sent.add(mapper.readValue(it.arguments[0].toString(),RunnerMessage::class.java));java.util.concurrent.CompletableFuture.completedFuture(socket)}.`when`(socket).sendText(any(CharSequence::class.java),anyBoolean())
        read<java.util.concurrent.atomic.AtomicReference<java.net.http.WebSocket?>>("connection").set(socket)
        fun await(message:String,condition:()->Boolean){val end=System.nanoTime()+8_000_000_000L;while(!condition()){assertTrue(System.nanoTime()<end,message);Thread.sleep(10)}}
        val game=mock(HostedProcess::class.java);`when`(game.isAlive).thenReturn(true)
        java.net.ServerSocket(0,5,java.net.InetAddress.getLoopbackAddress()).use {listener->
            try {
                read<MutableMap<String,Process>>("processes")["game"]=game
                read<MutableMap<String,Instance>>("configs")["game"]=Instance("game","game",loaderVersion="21.1.249",port=listener.localPort,memoryMb=512,javaPath="java",runnerId="fixture")
                read<MutableSet<String>>("ready").add("game")
                agent.onText(socket,mapper.writeValueAsString(RunnerMessage("open",instanceId="game",streamId=1)),true)
                listener.accept().use {await("the player is connected"){sent.any {it.type=="opened"}}
                    // There is no resident host here to answer for the game, so only the player may be the reason to wait.
                    read<MutableMap<String,Process>>("processes").clear()
                    assertFalse(agent.restartForUpdate(),"the update must wait for the player");verify(service,never()).phase("RESTARTING")
                    val row=UpdateCoordinator(temp).current(UpdateComponents.RUNNER_CONTROL)!!
                    assertEquals("WAITING" to "RELAY_STREAMS_ACTIVE",row.stage to row.waitReason);assertContains(row.waitDetail.orEmpty(),"플레이어 연결 1개")
                    `when`(service.pending()).thenReturn(false);assertEquals("RELAY_STREAMS_ACTIVE",agent.restartRequested("by-manager"));`when`(service.pending()).thenReturn(true)
                    agent.onText(socket,mapper.writeValueAsString(RunnerMessage("close",instanceId="game",streamId=1)),true)
                }
                await("the connection has ended"){read<Map<Int,Any>>("gameStreams").isEmpty()}
                assertTrue(agent.restartForUpdate(),"nobody is left to wait for")
            } finally {read<MutableMap<String,Process>>("processes").clear();agent.shutdownGracefully()}
        }
    }
    @Test fun `activation uses staged manifest version rather than failed concurrent selection telemetry`() {
        val service=mock(RunnerUpdater::class.java);`when`(service.pending()).thenReturn(true)
        `when`(service.status()).thenReturn(RunnerUpdateStatus("FAILED","0.7.0-beta.3"))
        val folder=temp.resolve("updates/0.7.0-beta.2").createDirectories()
        folder.resolve("update.properties").writeText("version=0.7.0-beta.2\n")
        temp.resolve("updates/pending.txt").writeText("0.7.0-beta.2")
        val agent=RunnerAgent(temp,RunnerIdentity("https://localhost","fixture","fixture","unused","MAC"),service)
        try {
            assertTrue(agent.restartForUpdate())
            assertEquals("0.7.0-beta.2",ActivationGuard(temp).read()!!.to)
            assertEquals("0.7.0-beta.2",UpdateCoordinator(temp).current(UpdateComponents.RUNNER_CONTROL)!!.target)
        }finally{agent.shutdownGracefully()}
    }
    @Test @org.junit.jupiter.api.Timeout(20) fun `clearing old packages waits for a running download and never swallows a requested one`() {
        fun old(version:String)=temp.resolve("updates/$version").createDirectories().also {it.resolve("server-manager-$version.jar").writeText("old")}
        listOf("0.4.1","0.4.2","0.4.3","0.4.4").forEach(::old);temp.resolve("updates/active.txt").writeText("0.4.4");temp.resolve("updates/previous.txt").writeText("0.4.1")
        val key=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();val bytes="package".toByteArray();val hash=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
        val manifest="protocol=1\nversion=0.4.5\nfile=server-manager-0.4.5.jar\nsize=${bytes.size}\nsha256=$hash\n".toByteArray()
        val signature=Signature.getInstance("Ed25519").apply {initSign(key.private);update(manifest)}.sign()
        val downloading=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
        val client=mock(HttpClient::class.java)
        doAnswer {call->
            val path=call.getArgument<HttpRequest>(0).uri().path
            val body=when {path.endsWith("/releases")->"""[{"tag_name":"v0.4.5","draft":false,"prerelease":false}]""".toByteArray();path.endsWith("update.properties")->manifest;path.endsWith("update.sig")->signature;else->{downloading.countDown();release.await();bytes}}
            @Suppress("UNCHECKED_CAST") val response=mock(HttpResponse::class.java) as HttpResponse<InputStream>
            `when`(response.statusCode()).thenReturn(200);`when`(response.body()).thenReturn(body.inputStream());response
        }.`when`(client).send(any(HttpRequest::class.java) ?: HttpRequest.newBuilder(URI("https://github.com")).build(),any<HttpResponse.BodyHandler<InputStream>>() ?: HttpResponse.BodyHandlers.ofInputStream())
        val service=RunnerUpdater(temp,"0.4.4",client,key.public.encoded)
        val download=Thread {service.check()}.also {it.start()};assertTrue(downloading.await(5,java.util.concurrent.TimeUnit.SECONDS))
        val removed=java.util.concurrent.CompletableFuture.supplyAsync {service.tidy(emptySet())}
        Thread.sleep(300);assertFalse(removed.isDone,"a package is removed while another one is being prepared");assertTrue(temp.resolve("updates/0.4.2").exists())
        release.countDown();download.join(5000)
        // Active, previous and pending stay, and so do the newest three.
        assertEquals(listOf("0.4.2"),removed.get(5,java.util.concurrent.TimeUnit.SECONDS));assertTrue(service.pending());assertFalse(service.busy())
        assertEquals("package",temp.resolve("updates/0.4.5/server-manager-0.4.5.jar").readText())
    }
    @Test fun confirmedSessionAfterClockJumpNeverRewindsActive() {
        val v=RunnerAgent.version()
        val guard=ActivationGuard(temp)
        guard.begin(UpdateComponents.RUNNER_CONTROL,"0.6.2",v,600_000,now=System.currentTimeMillis()-47_958_128)
        temp.resolve("updates/active.txt").writeText(v)
        val agent=RunnerAgent(temp,RunnerIdentity("https://localhost","fixture","fixture","unused","MAC"))
        try {
            RunnerAgent::class.java.getDeclaredMethod("confirmActivation").also {it.isAccessible=true}.invoke(agent)
            assertNull(guard.read());assertFalse(temp.resolve("failed-update-version.txt").exists())
            assertEquals(v,temp.resolve("updates/active.txt").readText())
        }finally{agent.shutdownGracefully()}
    }
    @Test fun recoveryTelemetryIsBoundedAndRedacted() {
        val row=RunnerRecovery("0.7.0-beta.54","KNOWN_GOOD","READY",1,null,"0.7.0-beta.59","LEGACY",true)
        assertEquals(row,RunnerUpdateStatus(recovery=row).validated().recovery)
        for(bad in listOf(row.copy(version="../"),row.copy(attempts=4),row.copy(reason="private"),
            row.copy(block="arbitrary"),row.copy(rejection="arbitrary"),row.copy(blockedVersion="https://invalid")))
            assertFails {RunnerUpdateStatus(recovery=bad).validated()}
    }
    @Test fun failureRecordOnlyMattersWhileItsVersionCanStillBeChosen() {
        fun superseded(blocked:String?,running:String)=RunnerRecovery(running,"UNKNOWN","NO_RECORD",0,null,blocked,blocked?.let {"LEGACY"},false).comparedWith(running).superseded
        assertFalse(superseded("0.7.0-beta.59","0.7.0-beta.54"),"a newer version is really held back")
        assertTrue(superseded("0.7.0-beta.59","0.7.0-beta.67"));assertTrue(superseded("0.7.0-beta.59","0.7.0-beta.59"),"it runs, so nothing is held")
        assertFalse(superseded("0.6.2","0.7.0-beta.67"),"a stable version can still be chosen to go back to")
        assertTrue(superseded("0.5.9","0.7.0-beta.67"),"stable versions before 0.6.0 cannot")
        assertFalse(superseded(null,"0.7.0-beta.67"));assertFalse(superseded("0.7.0-beta.59","unknown"),"an unreadable version decides nothing")
        val claimed=RunnerRecovery("0.7.0-beta.54","UNKNOWN","NO_RECORD",0,null,"0.7.0-beta.59","LEGACY",false,superseded=true)
        assertFalse(claimed.comparedWith("0.7.0-beta.54").superseded,"never taken from the runner's own word")
    }
}
