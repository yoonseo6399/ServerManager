package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import java.nio.file.Path
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.*
import kotlin.test.*

class ServiceRestartTest {
    @TempDir lateinit var home:Path
    private val fixtureJava=Path.of(System.getProperty("java.home"),"bin",if(System.getProperty("os.name").startsWith("Windows"))"java.exe" else "java").toString()
    private fun fixture(supervised:Boolean=true,action:(ServerManager,DesktopLifecycle)->Unit) {
        val manager=ServerManager();val runtime=mock(DesktopRuntime::class.java)
        `when`(runtime.supervised).thenReturn(supervised);`when`(runtime.home).thenReturn(home)
        val desktop=DesktopLifecycle(manager,mock(ConfigurableApplicationContext::class.java),runtime=runtime)
        try {action(manager,desktop)}finally{manager.shutdown()}
    }
    @Test fun `same version restart requires supervisor fresh auth and runs through the lifecycle gate`()=fixture {_,desktop->
        val audit=mock(AuditLog::class.java);val api=ServiceRestartApi(desktop,audit);val request=MockHttpServletRequest()
        val user=UsernamePasswordAuthenticationToken("owner","unused")
        assertFails {api.restart(user,request)};verifyNoInteractions(audit)
        request.getSession(true)!!.setAttribute("sm.verified",System.currentTimeMillis())
        val done=CountDownLatch(1);desktop.restartProcess={done.countDown()}
        assertEquals("REQUESTED",api.restart(user,request).stage)
        assertFails {api.restart(user,request)}
        desktop.restart();assertTrue(done.await(5,TimeUnit.SECONDS));assertTrue(desktop.stopping)
        verify(audit).append("owner","manager service restart requested",202,"web")
    }
    @org.junit.jupiter.api.Timeout(20)
    @Test fun `a long running upload delays the restart without holding back other changes`()=fixture {_,desktop->
        val done=CountDownLatch(1);desktop.restartProcess={done.countDown()};desktop.requestServiceRestart()
        val uploading=CountDownLatch(1);val uploaded=CountDownLatch(1)
        val upload=kotlin.concurrent.thread {desktop.gate.readLock().lock();uploading.countDown();uploaded.await();desktop.gate.readLock().unlock()}
        try {
            uploading.await();val tick=kotlin.concurrent.thread {desktop.restart()}
            Thread.sleep(300) // Long enough for a waiting restart to be first in line.
            val stop=CountDownLatch(1);kotlin.concurrent.thread(isDaemon=true) {desktop.gate.readLock().lock();stop.countDown();desktop.gate.readLock().unlock()}
            assertTrue(stop.await(3,TimeUnit.SECONDS),"stopping a server waits for somebody else's upload");tick.join(3000);assertFalse(tick.isAlive);assertFalse(desktop.stopping)
        } finally {uploaded.countDown();upload.join()}
        desktop.restart();assertTrue(done.await(5,TimeUnit.SECONDS));assertTrue(desktop.stopping)
    }
    @Test fun `unsupervised and pending update never exit`() {
        fixture(false){_,d->assertFalse(d.serviceRestartStatus().supported);assertFails {d.requestServiceRestart()}}
        fixture {_,d->home.resolve("updates").createDirectories().resolve("pending.txt").writeText("future");assertEquals("UPDATE_PENDING",d.serviceRestartStatus().reason);assertFails {d.requestServiceRestart()}}
    }
    @Test fun `work starting after acceptance cancels manual restart and permits retry when idle`()=fixture {manager,desktop->
        val id=(manager.create(CreateRequest("restart-fixture","21.1.264",ServerSocket(0).use {it.localPort},512,javaPath=fixtureJava))["config"] as Instance).id
        try {
            manager.runtime(id).state="STOPPED"
            var exits=0;desktop.restartProcess={exits++}
            desktop.requestServiceRestart();manager.runtime(id).modBusy=true;desktop.restart()
            assertEquals(0,exits);assertFalse(desktop.stopping);assertEquals("FAILED",desktop.serviceRestartStatus().stage)
            assertEquals("SERVER_PREPARING",desktop.serviceRestartStatus().reason)
            manager.runtime(id).modBusy=false;assertTrue(desktop.serviceRestartStatus().canRestart)
            val process=mock(Process::class.java);`when`(process.isAlive).thenReturn(true)
            manager.runtime(id).state="RUNNING";manager.runtime(id).process=process
            assertEquals("LEGACY_GAME_RUNNING",desktop.serviceRestartStatus().reason);assertFails {desktop.requestServiceRestart()}
        } finally {manager.runtime(id).process=null;manager.runtime(id).state="STOPPED";manager.root.resolve(id).toFile().deleteRecursively()}
    }
    @Test fun `manager maintenance gate opens only after verified local handoff recovery`()=fixture {manager,desktop->
        val cfg=manager.create(CreateRequest("off-handoff-restart-fixture","21.1.264",ServerSocket(0).use {it.localPort},512,javaPath=fixtureJava))["config"] as Instance
        val id=cfg.id
        val controller=mock(RemoteController::class.java)
        manager.attachRemoteController(controller)
        manager.assignRunner(id,"runner")
        val assigned=manager.instance(id)
        `when`(controller.supportsWorkspace(assigned)).thenReturn(true)
        `when`(controller.supportsLiveFiles(assigned.copy(fileSyncEnabled=false))).thenReturn(true)
        try {
            manager.runtime(id).state="STOPPED";manager.setFileSync(id,false)
            manager.start(id);manager.remoteState(id,"runner","RUNNING");manager.remoteState(id,"runner","SYNCING","종료 코드 0")
            val base=manager.root.resolve(id)
            val exit=RunnerExitReport(0,runToken=base.resolve("remote-run").readText())
            manager.remoteExited(id,"runner",exit);manager.remoteState(id,"runner","SYNC_FAILED","종료 복사본 접수 거부")
            assertFalse(desktop.updateDecision().apply);assertEquals("TRANSFER_ACTIVE",desktop.serviceRestartStatus().reason)
            assertFails {desktop.requestServiceRestart()}
            assertFails {manager.remoteExited(id,"runner",exit.copy(runToken="wrong"))}
            assertFalse(desktop.serviceRestartStatus().canRestart)
            manager.remoteWorkerReady(id,"runner")
            assertEquals("STOPPED",manager.runtime(id).state);assertFalse(base.resolve("remote-lease").exists())
            assertEquals("COMPLETE",manager.runtime(id).fileTransfer?.phase)
            assertTrue(desktop.updateDecision().apply);assertTrue(desktop.serviceRestartStatus().canRestart)
        }finally{manager.root.resolve(id).toFile().deleteRecursively()}
    }

}
