package local.servermanager

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.io.path.*

/** Fixed local supervisor vocabulary. Never expose an OS error, command, path or identity on the wire. */
data class RunnerRecovery(
    val version:String, val phase:String, val reason:String, val attempts:Int,
    val knownGood:String?, val blockedVersion:String?, val block:String?, val supported:Boolean,val rejection:String?=null
) {
    fun validated():RunnerRecovery {
        listOfNotNull(version,knownGood,blockedVersion).forEach {SignedUpdates.compare(it,"0.0.0")}
        require(phase in setOf("STARTING","TRIAL","WAITING","KNOWN_GOOD","HELD","UNKNOWN"))
        require(reason in setOf("START","READY","READY_TIMEOUT","RECOVERED","RETRY","RETRY_LIMIT","HOST_UNAVAILABLE",
            "EARLY_EXIT","PROCESS_EXIT","IO","HANDOFF_LIMIT","CONTROLLER_ALIVE","NO_RECORD","INVALID_RECORD"))
        require(attempts in 0..3 && (blockedVersion==null)==(block==null))
        require(block==null || block in holds)
        require(rejection==null || block=="REJECTED" && rejection in setOf("SIGNATURE_INVALID","PACKAGE_MISSING","MANIFEST_INVALID","SIZE_MISMATCH","HASH_MISMATCH","REJECTED"))
        return this
    }
    fun retryable(target:String)=supported && blockedVersion==target && block in retryableHolds
    companion object {
        private val retryableHolds=setOf("LEGACY","DEFERRED","HANDOFF_IO","HOST_UNAVAILABLE","EARLY_EXIT")
        private val holds=retryableHolds+"REJECTED"
        private fun text(file:Path):String? {
            if(Files.notExists(file,NOFOLLOW_LINKS))return null
            require(file.isRegularFile(NOFOLLOW_LINKS) && file.fileSize() in 1..256)
            return file.readText().trim()
        }
        fun hold(home:Path,target:String):String? {
            SignedUpdates.compare(target,"0.0.0")
            text(home.resolve("updates/hold-$target.txt"))?.let {require(it in holds);return it}
            return if(text(home.resolve("failed-update-version.txt"))==target)"LEGACY" else null
        }
        fun read(home:Path,current:String,supported:Boolean):RunnerRecovery = runCatching {
            val updates=home.resolve("updates")
            val row=text(updates.resolve("recovery.txt"))?.split('|') ?: listOf(current,"UNKNOWN","NO_RECORD","0")
            require(row.size==4)
            val blocked=text(updates.resolve("blocked.txt")) ?: text(home.resolve("failed-update-version.txt"))
            val reason=blocked?.let {hold(home,it)}
            RunnerRecovery(row[0],row[1],row[2],row[3].toInt(),text(updates.resolve("known-good.txt")),
                blocked,reason,supported,if(reason=="REJECTED")text(updates.resolve("rejected-$blocked.txt")) else null).validated()
        }.getOrElse {RunnerRecovery(current,"UNKNOWN","INVALID_RECORD",0,null,null,null,false)}
    }
}
