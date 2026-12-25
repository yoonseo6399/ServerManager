package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.apache.sshd.common.config.keys.KeyUtils
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlin.io.path.*

private val standingMapper=jacksonObjectMapper()
internal fun standingFingerprint(publicKey:String)=KeyUtils.getFingerPrint(SupportSshServer.parseKey(publicKey))
internal fun standingId(id:String):String=id.also {require(UUID.fromString(it).toString()==it)}
private fun standingPrivateDirectory(path:Path) {
    require(!Files.isSymbolicLink(path));path.createDirectories()
    if(!System.getProperty("os.name").startsWith("Windows"))Files.setPosixFilePermissions(path,PosixFilePermissions.fromString("rwx------"))
}
private fun standingSyncDir(path:Path){runCatching {FileChannel.open(path,READ).use {it.force(true)}}}
private fun standingDelete(path:Path){if(path.deleteIfExists())standingSyncDir(path.parent)}
private fun standingWrite(path:Path,value:Any) {
    standingPrivateDirectory(path.parent);require(!Files.isSymbolicLink(path))
    val temp=Files.createTempFile(path.parent,".standing-",".tmp")
    try {
        if(!System.getProperty("os.name").startsWith("Windows"))Files.setPosixFilePermissions(temp,PosixFilePermissions.fromString("rw-------"))
        temp.writeBytes(standingMapper.writeValueAsBytes(value))
        FileChannel.open(temp,WRITE).use {it.force(true)}
        Files.move(temp,path,ATOMIC_MOVE,REPLACE_EXISTING);standingSyncDir(path.parent)
    } finally {temp.deleteIfExists()}
}
private inline fun <reified T> standingRead(path:Path):T? = runCatching {
    if(!path.isRegularFile(NOFOLLOW_LINKS) || path.fileSize()>32768)return null
    standingMapper.readValue<T>(path.readBytes())
}.getOrNull()

data class StandingSshConsent(val runnerId:String,val managerUrl:String,val fingerprint:String,val consentId:String)
class StandingSshConsentStore(home:Path,private val runnerId:String,private val managerUrl:String) {
    private val path=home.resolve("standing-ssh").resolve("consent.json")
    fun read():StandingSshConsent? {
        if(System.getenv("RUNNER_SUPPORT_SSH_DISABLED")=="true")return null
        return standingRead<StandingSshConsent>(path)?.takeIf {it.runnerId==runnerId && it.managerUrl==managerUrl && it.fingerprint.matches(Regex("SHA256:[A-Za-z0-9+/]{43}")) && runCatching {standingId(it.consentId)}.isSuccess}
    }
    fun fingerprint():String?=read()?.fingerprint
    fun allow(key:String):String {check(System.getenv("RUNNER_SUPPORT_SSH_DISABLED")!="true") {"실행기에서 SSH 진단을 차단했습니다"};val fp=standingFingerprint(key);standingWrite(path,StandingSshConsent(standingId(runnerId),managerUrl,fp,UUID.randomUUID().toString()));return fp}
    fun revoke(){require(!Files.isSymbolicLink(path.parent));standingDelete(path)}
}
data class StandingSshGrant(val runnerId:String,val runnerSigningKey:String,val publicKey:String,val fingerprint:String,val ownerId:String,val ownerEpoch:Int,val consentId:String,val createdAt:Long)
data class StandingSshInfo(val runnerId:String,val port:Int,val username:String="support",val host:String="127.0.0.1",
    val hostPublicKey:String,val fingerprint:String,val expiresAt:Long,val grantFingerprint:String)
class StandingSshStore(root:Path,clearRuntime:Boolean=true) {
    private val directory=root.resolve("security/runners/standing-ssh")
    private val grants=directory.resolve("grants")
    private val runtime=directory.resolve("local-connections")
    init {if(clearRuntime){standingPrivateDirectory(directory);standingPrivateDirectory(grants);standingPrivateDirectory(runtime);runtime.listDirectoryEntries("*.json").forEach {it.deleteIfExists()}}}
    private fun grantPath(id:String)=grants.resolve(standingId(id)+".json")
    private fun infoPath(id:String)=runtime.resolve(standingId(id)+".json")
    fun grant(id:String):StandingSshGrant?=standingRead<StandingSshGrant>(grantPath(id))?.takeIf {it.runnerId==id && runCatching {standingId(it.consentId);standingFingerprint(it.publicKey)==it.fingerprint}.getOrDefault(false)}
    fun all():List<StandingSshGrant> = grants.listDirectoryEntries("*.json").mapNotNull {file->runCatching {grant(file.nameWithoutExtension)}.getOrNull()}
    fun allow(grant:StandingSshGrant){require(standingFingerprint(grant.publicKey)==grant.fingerprint);standingWrite(grantPath(grant.runnerId),grant)}
    fun revoke(id:String){standingDelete(grantPath(id));clear(id)}
    fun clear(id:String){standingDelete(infoPath(id))}
    fun publish(info:StandingSshInfo){require(info.host=="127.0.0.1" && info.port in 1..65535);standingWrite(infoPath(info.runnerId),info)}
    fun localInfo(id:String):StandingSshInfo? {
        val grant=grant(id) ?: return null
        return standingRead<StandingSshInfo>(infoPath(id))?.takeIf {it.runnerId==id && it.host=="127.0.0.1" && it.username=="support" && it.port in 1..65535 && it.expiresAt>System.currentTimeMillis() && it.grantFingerprint==grant.fingerprint && runCatching {standingFingerprint(it.hostPublicKey)==it.fingerprint}.getOrDefault(false)}
    }
}
