package local.servermanager

import java.util.UUID
data class HostedExitProof(val instanceId:String,val pid:Long,val startMillis:Long,val exitCode:Int,val runToken:String){
    fun valid()=pid>0 && startMillis>0 && runCatching { UUID.fromString(instanceId).toString()==instanceId && UUID.fromString(runToken).toString()==runToken }.getOrDefault(false)
    fun matches(row:HostInstanceStatus)=valid() && row.id==instanceId && row.pid==pid && row.startMillis==startMillis && row.exitCode==exitCode && !row.alive && !row.exitAcked
}
data class HostedExitAcceptance(val runner:String,val runToken:String,val generation:String,val exitCode:Int,val proof:HostedExitProof)

/** [missing] names what is still needed before the exit can be released, see [HostedExitAnswer]. */
data class HostedExitDiagnostic(val runner:String,val reason:String,@get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) val missing:String?=null)

/** An ended game whose own records on the runner are gone. The runner asks what the manager knows of it; the claim itself proves nothing. */
data class HostedExitClaim(val pid:Long,val startMillis:Long,val exitCode:Int,val runToken:String?)
/** [RELEASE]: its files arrived and its end was recorded. [HAND_OVER]: the manager still waits for exactly this run. Anything else names what is missing. */
data class HostedExitAnswer(val answer:String,val syncEnabled:Boolean=true) {
    companion object {
        const val RELEASE="RELEASE"
        const val HAND_OVER="HAND_OVER"
        /** Everything that keeps an exit blocked, from the manager or from the runner itself. */
        val MISSING=setOf("BUSY","LEASE_OF_ANOTHER_RUN","RUN_MISMATCH","NO_RECEIPT","NO_EXIT_RECORD","TRANSFER_PENDING","PROCESS_UNCLEAR","MANAGER_TOO_OLD")
    }
}

/** Proof is persisted before the host or manager can release its prior record. */
fun persistHostedExitProof(path:java.nio.file.Path,text:String){
    java.nio.file.Files.createDirectories(path.parent)
    val temp=java.nio.file.Files.createTempFile(path.parent,".host-exit-",".tmp")
    try {
        java.nio.file.Files.writeString(temp,text)
        java.nio.channels.FileChannel.open(temp,java.nio.file.StandardOpenOption.WRITE).use {it.force(true)}
        java.nio.file.Files.move(temp,path,java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        runCatching {java.nio.channels.FileChannel.open(path.parent,java.nio.file.StandardOpenOption.READ).use {it.force(true)}}
    }finally {java.nio.file.Files.deleteIfExists(temp)}
}
