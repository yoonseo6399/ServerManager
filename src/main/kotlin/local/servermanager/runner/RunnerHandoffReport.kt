package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.*

/** A bounded observation from the runner. No exception text, file names, tokens or network addresses. */
data class RunnerHandoffReport(val reportId:String,val observedAt:Long,val phase:String,val failure:String,val httpStatus:Int?=null,
    val gameObservation:String,val dirtyMarker:Boolean?,val stoppedCopies:Int?) {
    fun validated():RunnerHandoffReport {
        require(UUID.fromString(reportId).toString()==reportId)
        require(observedAt in 1L..(System.currentTimeMillis()+24*60*60*1000))
        require(phase in setOf("STOPPED_COPY","LEGACY_UPLOAD","SYNC_OFF"))
        require(failure in setOf("RETRY","IO_FAILURE","STATE_CONFLICT","UNCLASSIFIED"))
        require(httpStatus==null || httpStatus in 100..599)
        require(gameObservation in setOf("TRACKED_RUNNING","ORPHAN_RUNNING","NOT_OBSERVED","UNKNOWN"))
        require(stoppedCopies==null || stoppedCopies in 0..1_000_000)
        return this
    }
}
data class ReceivedHandoffReport(val runnerId:String,val receivedAt:Long,val report:RunnerHandoffReport)

/** One bounded report per instance, persisted across reconnects; ACK may clear only the matching report.
 * All access here is synchronized separately from transfer and websocket locks. */
object RunnerHandoffReports {
    private val mapper=jacksonObjectMapper()
    private fun pending(root:Path)=root.resolve("handoff-report.pending.json")
    private fun accepted(root:Path)=root.resolve("runner-handoff-diagnostic.json")
    private fun <T> read(path:Path,decode:(String)->T):T? = if(path.isRegularFile(NOFOLLOW_LINKS) && path.fileSize()<=4096)
        runCatching {decode(path.readText())}.getOrNull() else null
    @Synchronized fun queued(root:Path):RunnerHandoffReport?=read(pending(root)){mapper.readValue<RunnerHandoffReport>(it).validated()}
    @Synchronized fun queue(root:Path,report:RunnerHandoffReport){
        report.validated()
        val old=queued(root)
        if(old!=null && old.copy(reportId=report.reportId,observedAt=report.observedAt)==report)return
        // Preserve an unacknowledged same-class observation instead of replacing it every retry.
        atomicText(pending(root),mapper.writeValueAsString(report))
    }
    @Synchronized fun acknowledge(root:Path,reportId:String):Boolean {
        if(queued(root)?.reportId!=reportId)return false
        pending(root).deleteIfExists();return true
    }
    @Synchronized fun latest(root:Path):ReceivedHandoffReport?=read(accepted(root)){
        mapper.readValue<ReceivedHandoffReport>(it).also {r->r.report.validated()}
    }
    @Synchronized fun receive(root:Path,runnerId:String,report:RunnerHandoffReport):Boolean {
        report.validated()
        val old=latest(root)
        if(old?.runnerId==runnerId && (old.report.reportId==report.reportId || old.report.observedAt>report.observedAt))return false
        atomicText(accepted(root),mapper.writeValueAsString(ReceivedHandoffReport(runnerId,System.currentTimeMillis(),report)))
        return old?.runnerId!=runnerId || old.report.failure!=report.failure || old.report.httpStatus!=report.httpStatus || old.report.phase!=report.phase
    }
}
