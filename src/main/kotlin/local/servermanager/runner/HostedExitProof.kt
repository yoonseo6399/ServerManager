package local.servermanager

import java.util.UUID
data class HostedExitProof(val instanceId:String,val pid:Long,val startMillis:Long,val exitCode:Int,val runToken:String){
    fun valid()=pid>0 && startMillis>0 && runCatching { UUID.fromString(instanceId).toString()==instanceId && UUID.fromString(runToken).toString()==runToken }.getOrDefault(false)
    fun matches(row:HostInstanceStatus)=valid() && row.id==instanceId && row.pid==pid && row.startMillis==startMillis && row.exitCode==exitCode && !row.alive && !row.exitAcked
}
data class HostedExitAcceptance(val runner:String,val runToken:String,val generation:String,val exitCode:Int,val proof:HostedExitProof)

data class HostedExitDiagnostic(val runner:String,val reason:String)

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
