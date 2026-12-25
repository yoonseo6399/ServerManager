package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.Assertions.*
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.*

class RunnerHandoffReportTest {
    @TempDir lateinit var temp:Path
    private fun report()=RunnerHandoffReport(UUID.randomUUID().toString(),System.currentTimeMillis(),"STOPPED_COPY","STATE_CONFLICT",409,"NOT_OBSERVED",true,1)
    @Test fun survivesReconnectAndMatchingAckOnly(){
        val root=temp.resolve("runner").createDirectories();val r=report()
        RunnerHandoffReports.queue(root,r)
        assertEquals(r,RunnerHandoffReports.queued(root))
        assertFalse(RunnerHandoffReports.acknowledge(root,UUID.randomUUID().toString()))
        RunnerHandoffReports.queue(root,r.copy(reportId=UUID.randomUUID().toString()))
        assertEquals(r,RunnerHandoffReports.queued(root))
        val changed=r.copy(reportId=UUID.randomUUID().toString(),failure="RETRY")
        RunnerHandoffReports.queue(root,changed)
        assertFalse(RunnerHandoffReports.acknowledge(root,r.reportId))
        assertEquals(changed,RunnerHandoffReports.queued(root))
        assertTrue(RunnerHandoffReports.acknowledge(root,changed.reportId))
        assertNull(RunnerHandoffReports.queued(root))
    }
    @Test fun managerDeduplicatesAndRejectsUnknownFieldsOfObservation(){
        val root=temp.resolve("manager").createDirectories();val r=report()
        assertThrows(IllegalArgumentException::class.java){RunnerHandoffReports.receive(root,"fixture",r.copy(failure="secret/raw/path"))}
        assertNull(RunnerHandoffReports.latest(root))
        assertTrue(RunnerHandoffReports.receive(root,"fixture",r))
        assertFalse(RunnerHandoffReports.receive(root,"fixture",r))
        assertFalse(RunnerHandoffReports.receive(root,"fixture",r.copy(reportId=UUID.randomUUID().toString(),observedAt=r.observedAt-1)))
        assertEquals(r,RunnerHandoffReports.latest(root)?.report)
        assertFalse(RunnerHandoffReports.receive(root,"fixture",r.copy(reportId=UUID.randomUUID().toString(),observedAt=r.observedAt+1)))
        assertEquals(r.observedAt+1,RunnerHandoffReports.latest(root)?.report?.observedAt)
    }
}
