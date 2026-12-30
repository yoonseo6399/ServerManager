package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.Mockito.*
import java.util.concurrent.TimeUnit
import kotlin.test.*

class RuntimeUpdatesTest {
    private val target=RuntimeUpdate.Target("1.21.1","21.1.264")
    private val before=Instance("a","remote",loaderVersion="21.1.249",port=25565,memoryMb=512,javaPath="java",runnerId="runner")
    private fun status(state:String)=RuntimeUpdate.Status("job",state,target,listOf(state))
    private fun fixture(vararg answers:()->RuntimeUpdate.Status):Pair<ServerManager,RuntimeUpdates> {
        val manager=mock(ServerManager::class.java);val remote=mock(RemoteFiles::class.java);val queue=ArrayDeque(answers.toList())
        `when`(manager.instance("a")).thenReturn(before);`when`(manager.reserveRuntimeUpdate("a",target)).thenReturn(before)
        `when`(remote.runtimeStart("a",target)).thenReturn(status("INSTALLING"));`when`(remote.runtimeStatus("a")).thenAnswer {queue.removeFirst()()}
        return manager to RuntimeUpdates(manager,remote)
    }
    private fun RuntimeUpdates.finish():RuntimeUpdates.View {
        start("a",target);val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(15)
        while(true) {val view=status("a")!!;if(view.state in setOf("COMPLETE","FAILED"))return view;assertTrue(System.nanoTime()<end,"still "+view.state);Thread.sleep(50)}
    }
    @Test @Timeout(20) fun `a short loss of the runner does not abandon a version change that goes on there`() {
        val offline={throw IllegalStateException("실행기가 오프라인입니다")}
        val (manager,updates)=fixture(offline,offline,{status("APPLYING")},{status("COMPLETE")})
        assertEquals("COMPLETE",updates.finish().state);verify(manager).finishRuntimeUpdate("a",before,target)
        verify(manager,timeout(2000)).releaseMods("a")
    }
    @Test @Timeout(20) fun `a runner that lost the job by restarting ends the wait at once`() {
        val (manager,updates)=fixture({throw IllegalStateException("진행한 버전 변경 작업이 없습니다")})
        val view=updates.finish();assertEquals("FAILED",view.state);assertContains(view.error!!,"다시 시작됐습니다")
        verify(manager,never()).finishRuntimeUpdate("a",before,target);verify(manager,timeout(2000)).releaseMods("a")
    }
}
