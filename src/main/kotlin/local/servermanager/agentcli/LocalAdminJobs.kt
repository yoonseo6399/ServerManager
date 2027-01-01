package local.servermanager

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import jakarta.annotation.PreDestroy
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.io.path.*

/** [state] RUNNING, SUCCEEDED, FAILED, CANCELLED or INTERRUPTED. [ownServer] marks a server this job created. */
internal data class LocalJob(val id:String,val kind:String,val ownerId:String,val ownerEpoch:Int,val name:String,val createdAt:String,val updatedAt:String=createdAt,
    val state:String="RUNNING",val phase:String="QUEUED",val instanceId:String?=null,val ownServer:Boolean=false,val source:String?=null,val sha256:String?=null,
    val eventsAfter:Long=0,val message:String="",val files:Int=0,val totalFiles:Int=0,val bytes:Long=0,val totalBytes:Long=0,val discarded:Boolean=false)

/** What an import needs besides the file. [port] null picks a free port when the server is created. */
internal data class LocalImport(val file:Path,val sha256:String,val name:String,val port:Int?,val memoryMb:Int,val javaPath:String)

/**
 * Long work started through the local CLI. It only drives the same importers and installer as the web UI and records how far they got,
 * so an answer lost on the way or a restarted manager never leads to doing the work twice.
 */
@Service
class LocalAdminJobs(private val manager:ServerManager,private val archives:ServerArchiveImporter,private val packs:MrpackImporter,private val accounts:AuthStore,
    private val runners:RunnerRegistry,private val network:GameNetwork,private val audit:AuditLog):AutoCloseable {
    private class Cancelled:Exception("요청에 따라 취소했습니다")
    private class Failed(message:String):Exception(message)
    private val mapper=jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,false)
    private val directory=manager.root.resolve("local-jobs")
    private val jobs=ConcurrentHashMap<String,LocalJob>()
    private val cancelled=ConcurrentHashMap.newKeySet<String>()
    private val workers=Executors.newCachedThreadPool {Thread(it,"local-admin-job").apply {isDaemon=true}}
    internal var pollMillis=500L
    @Volatile private var closing=false
    init {
        if(directory.isDirectory(NOFOLLOW_LINKS))directory.listDirectoryEntries("*.json").filter {it.isRegularFile(NOFOLLOW_LINKS) && it.fileSize()<=65536}.forEach {file->
            runCatching {mapper.readValue<LocalJob>(file.readText())}.getOrNull()?.takeIf {"${it.id}.json"==file.name}?.let {jobs[it.id]=it}
        }
        jobs.values.filter {it.state=="RUNNING"}.forEach {job->
            val installed=job.instanceId?.let(::installed)==true
            save(if(installed)job.copy(state="SUCCEEDED",phase="DONE",message="관리 앱이 재시작되기 전에 설치를 마쳤습니다")
                else job.copy(state="INTERRUPTED",message="관리 앱이 재시작되어 중단됐습니다"+(if(job.instanceId==null)". 만들어진 서버는 없습니다" else ". 서버의 현재 상태를 확인하세요")))
        }
    }

    // ---- records

    private fun save(job:LocalJob):LocalJob {
        val next=job.copy(updatedAt=Instant.now().toString())
        jobs[next.id]=next
        directory.createDirectories();Files.setPosixFilePermissions(directory,PosixFilePermissions.fromString("rwx------"))
        // createTempFile makes the file 0600 and the move keeps that.
        atomicText(directory.resolve("${next.id}.json"),mapper.writeValueAsString(next))
        return next
    }
    @Synchronized private fun change(id:String,write:Boolean=true,edit:(LocalJob)->LocalJob):LocalJob {
        val next=edit(jobs.getValue(id))
        return if(write)save(next) else next.also {jobs[id]=it}
    }
    private fun prune() {
        val old=Instant.now().minus(Duration.ofDays(30)).toString()
        jobs.values.filter {it.state!="RUNNING"}.sortedByDescending {it.createdAt}.filterIndexed {i,job->i>=KEEP || job.createdAt<old}
            .forEach {jobs.remove(it.id);directory.resolve("${it.id}.json").deleteIfExists()}
    }
    internal fun list(owner:String)=jobs.values.filter {it.ownerId==owner}.sortedByDescending {it.createdAt}.map(::view)
    internal fun find(owner:String,id:String)=jobs[id]?.takeIf {it.ownerId==owner} ?: throw LocalAdminError("not_found","작업을 찾을 수 없습니다",AgentCli.NOT_FOUND)
    private fun instance(id:String):Instance?=runCatching {manager.instance(id)}.getOrNull()
    private fun installed(id:String)=instance(id)!=null && manager.root.resolve(id).resolve("installed.ok").exists()
    internal fun view(job:LocalJob):Map<String,Any?> {
        val server=job.instanceId?.let(::instance)
        val state=server?.let {manager.runtime(it.id).state}
        val ready=server!=null && installed(server.id)
        val next=when {
            job.state=="RUNNING"->listOfNotNull("job","job-cancel".takeIf {job.phase in cancellable})
            server==null->emptyList()
            ready->if(server.runnerId==null && network.config().enabled)listOf("assign") else listOf("start")
            else->listOfNotNull("install".takeIf {state in setOf("NEW","FAILED")},"job-discard".takeIf {job.ownServer && server.runnerId==null})
        }
        return linkedMapOf("id" to job.id,"kind" to job.kind,"state" to job.state,"phase" to job.phase,"message" to job.message,"name" to job.name,
            "instanceId" to job.instanceId,"instanceState" to state,"installed" to ready,"discarded" to job.discarded,"source" to job.source,"sha256" to job.sha256,
            "progress" to linkedMapOf("files" to job.files,"totalFiles" to job.totalFiles,"bytes" to job.bytes,"totalBytes" to job.totalBytes),
            "createdAt" to job.createdAt,"updatedAt" to job.updatedAt,"next" to next)
    }
    /** Server events since the job began, scrubbed like the lines agents may read. */
    internal fun events(job:LocalJob,limit:Int):List<Map<String,Any?>> {
        if(limit !in 1..200)throw LocalAdminError("invalid_request","--log 은(는) 1~200입니다")
        val id=job.instanceId?.takeIf {instance(it)!=null} ?: return emptyList()
        @Suppress("UNCHECKED_CAST") val rows=manager.eventPage(id,null,null,500)["events"] as List<Event>
        return rows.filter {it.seq>job.eventsAfter && it.kind!="input"}.takeLast(limit).map {linkedMapOf("no" to it.seq,"time" to it.time,"kind" to it.kind,"text" to AgentLogRedactor.line(it.text))}
    }

    // ---- limits

    /** Null when another server may be made now, otherwise the reason. */
    @Synchronized internal fun blocked():String? {
        val day=Instant.now().minus(Duration.ofDays(1)).toString()
        return when {
            jobs.values.count {it.state=="RUNNING"}>=MAX_RUNNING->"진행 중인 작업이 ${MAX_RUNNING}개입니다. 끝난 뒤 다시 시도하세요"
            jobs.values.count {it.ownServer && it.createdAt>day}>=MAX_DAILY->"CLI로는 24시간에 서버를 ${MAX_DAILY}개까지 만들 수 있습니다"
            else->null
        }
    }
    @Synchronized internal fun nameTaken(name:String,except:String?=null)=manager.list().any {(it["config"] as Instance).name.equals(name,true)} ||
        jobs.values.any {it.state=="RUNNING" && it.ownServer && it.id!=except && it.name.equals(name,true)}
    fun freePort():Int {
        val used=manager.list().map {it["config"] as Instance}.filter {!network.config().enabled || it.runnerId==null}.map {it.port}.toSet()
        return ServerPortPlan.available(25565,used)
    }

    // ---- work

    @Synchronized private fun begin(owner:Account,kind:String,name:String,own:Boolean,edit:(LocalJob)->LocalJob):LocalJob {
        prune()
        if(own)blocked()?.let {throw LocalAdminError("limit_reached",it)}
        else if(jobs.values.count {it.state=="RUNNING"}>=MAX_RUNNING)throw LocalAdminError("limit_reached","진행 중인 작업이 ${MAX_RUNNING}개입니다. 끝난 뒤 다시 시도하세요")
        if(own && nameTaken(name))throw LocalAdminError("name_in_use","같은 이름의 서버나 진행 중인 작업이 있습니다")
        return save(edit(LocalJob(UUID.randomUUID().toString(),kind,owner.id,owner.epoch,name,Instant.now().toString(),ownServer=own)))
    }
    private fun work(job:LocalJob,block:()->String) {workers.execute {finish(job.id,block)}}
    private fun finish(id:String,block:()->String) {
        val job=jobs.getValue(id)
        try {
            val message=block()
            change(id) {it.copy(state="SUCCEEDED",phase="DONE",message=message)}
        } catch(e:Exception) {
            // Cut off by the shutdown of this app, not by a problem of the work. The record stays RUNNING and the next start explains it.
            if(closing)return
            val stopped=id in cancelled && (e is Cancelled || e is Failed)
            var message=if(stopped)Cancelled().message!! else AgentLogRedactor.line(e.message ?: "작업에 실패했습니다").take(500)
            // A cancelled creation leaves no half-made server behind. A failed one stays, so its log can be read.
            var gone=false
            if(stopped && job.ownServer)jobs.getValue(id).instanceId?.let {server->
                runCatching {discard(server);gone=true}.onFailure {message+=". 만들던 서버를 정리하지 못했습니다: ${it.message}"}
            }
            change(id) {it.copy(state=if(stopped)"CANCELLED" else "FAILED",message=message,discarded=gone)}
        } finally {cancelled.remove(id)}
        val end=jobs.getValue(id)
        audit.append(end.ownerId,"local job ${end.kind} ${end.id} ${end.state} instance=${end.instanceId ?: "-"}",if(end.state=="SUCCEEDED")200 else 409,"unix")
    }
    private fun stopIfCancelled(id:String) {if(id in cancelled)throw Cancelled()}
    /** The request was checked when it arrived. Copying can take minutes, so the owner must still be the same one before a server appears. */
    private fun ownerStillValid(job:LocalJob) {
        val now=accounts.account(job.ownerId)
        if(now==null || !now.enabled || !now.owner || now.epoch!=job.ownerEpoch)throw Failed("소유자 계정이나 권한이 바뀌어 서버를 만들지 않았습니다")
    }
    private fun created(id:String,row:Map<String,Any?>):String {
        val server=(row["config"] as Instance).id
        change(id) {it.copy(instanceId=server,phase="IMPORTING")}
        return server
    }

    internal fun create(owner:Account,request:CreateRequest,port:Int?,install:Boolean):LocalJob {
        val job=begin(owner,"create",request.name,true) {it}
        // The free port is picked and taken in one step, so parallel jobs cannot pick the same one.
        try {synchronized(this) {created(job.id,manager.create(request.copy(port=port ?: freePort())))}}
        catch(e:Exception) {finish(job.id) {throw e};throw LocalAdminError("create_failed",e.message ?: "서버를 만들지 못했습니다",data=mapOf("job" to view(jobs.getValue(job.id))))}
        if(install)work(job) {install(job.id)} else finish(job.id) {"빈 서버를 만들었습니다. 서버 파일은 아직 설치하지 않았습니다"}
        return jobs.getValue(job.id)
    }
    internal fun install(owner:Account,id:String):LocalJob {
        val server=manager.instance(id)
        if(jobs.values.any {it.state=="RUNNING" && it.instanceId==id})throw LocalAdminError("conflict","이 서버의 다른 작업이 진행 중입니다")
        val job=begin(owner,"install",server.name,false) {it.copy(instanceId=id,eventsAfter=manager.runtime(id).seq)}
        // The installer refuses servers that run, are installed already or whose import failed. Say so now instead of in the job.
        try {manager.install(id)} catch(e:Exception) {finish(job.id) {throw e};throw LocalAdminError("conflict",e.message ?: "지금은 설치할 수 없습니다",data=mapOf("job" to view(jobs.getValue(job.id))))}
        change(job.id) {it.copy(phase="INSTALLING")}
        work(job) {awaitInstall(job.id,id)}
        return jobs.getValue(job.id)
    }
    private fun install(job:String):String {
        val id=jobs.getValue(job).instanceId!!
        stopIfCancelled(job)
        change(job) {it.copy(phase="INSTALLING")}
        manager.install(id)
        return awaitInstall(job,id)
    }
    private fun lastError(id:String)=manager.runtime(id).let {r->synchronized(r) {r.events.lastOrNull {it.kind=="error"}?.text}}
    private fun state(id:String):String {
        if(instance(id)==null)throw Failed("작업 중에 서버가 삭제됐습니다")
        return manager.runtime(id).state
    }
    private fun awaitInstall(job:String,id:String):String {
        val end=System.nanoTime()+Duration.ofHours(6).toNanos()
        while(System.nanoTime()<end) {
            when(state(id)) {
                "STOPPED","STARTING","RUNNING","STOPPING"->return "설치를 마쳤습니다. 서버는 자동으로 시작하지 않습니다"
                "FAILED"->throw Failed(lastError(id) ?: "설치에 실패했습니다")
                "NEW","IMPORT_FAILED"->throw Failed("설치가 시작되지 않았습니다")
            }
            Thread.sleep(pollMillis)
        }
        throw Failed("설치가 6시간 안에 끝나지 않았습니다. 서버 상태를 확인하세요")
    }
    private fun verify(actual:MessageDigest,expected:String) {
        if(!actual.digest().toHexString().equals(expected,true))throw Failed("파일의 SHA-256이 --sha256과 다릅니다. 서버를 만들지 않았습니다")
    }

    internal fun importArchive(owner:Account,input:LocalImport,loader:String,minecraft:String,version:String,jar:String?,requiredJava:Int,install:Boolean):LocalJob {
        val size=input.file.fileSize()
        val job=begin(owner,"import-archive",input.name,true) {it.copy(phase="STAGING",source=input.file.name,sha256=input.sha256.lowercase(),totalBytes=size)}
        work(job) {
            val token=archives.create(owner.id,ServerArchiveUploadRequest(input.file.name,size)).token
            try {
                val digest=MessageDigest.getInstance("SHA-256");var offset=0L
                Files.newInputStream(input.file,NOFOLLOW_LINKS).use {stream->
                    while(offset<size) {
                        stopIfCancelled(job.id)
                        val chunk=stream.readNBytes(ServerArchiveFormat.CHUNK);if(chunk.isEmpty())break
                        digest.update(chunk);offset=archives.append(owner.id,token,offset,chunk.inputStream()).received
                        change(job.id,write=false) {it.copy(bytes=offset)}
                    }
                    if(offset!=size || stream.read()>=0)throw Failed("읽는 동안 대기 파일이 바뀌었습니다")
                }
                verify(digest,input.sha256)
                archives.preview(owner.id,token)
                stopIfCancelled(job.id);ownerStillValid(job)
                val id=synchronized(this) {
                    if(nameTaken(input.name,job.id))throw Failed("같은 이름의 서버가 생겼습니다. 서버를 만들지 않았습니다")
                    created(job.id,archives.import(owner.id,ServerArchiveImportRequest(token,input.name,loader,minecraft,version,jar,requiredJava,input.port ?: freePort(),input.memoryMb,input.javaPath)))
                }
                while(true) {
                    if(job.id in cancelled)archives.stopImport(token)
                    val phase=state(id);val p=manager.runtime(id).archiveImport
                    if(p!=null)change(job.id,write=false) {it.copy(files=p.files,totalFiles=p.totalFiles,bytes=p.bytes,totalBytes=p.totalBytes)}
                    if(phase=="IMPORT_FAILED")throw Failed(p?.message ?: "압축 파일을 가져오지 못했습니다")
                    if(p?.phase=="COMPLETE")break
                    Thread.sleep(pollMillis)
                }
                // The caller accepted the EULA explicitly, also when the archive carried a file that had not.
                if(!manager.eulaAccepted(id))manager.acceptEula(id)
                if(installed(id))"가져오기를 마쳤습니다. 서버는 자동으로 시작하지 않습니다"
                else if(install)install(job.id) else "파일은 가져왔지만 실행 파일이 없습니다. `install`로 공식 서버 파일을 설치하세요"
            } finally {releaseUpload(owner.id,token)}
        }
        return job
    }
    /** The importer removes its copy after success. After a failure the copy would block one of its four slots for a day. */
    private fun releaseUpload(owner:String,token:String) {
        repeat(20) {
            try {archives.cancel(owner,token);return}
            catch(_:IllegalStateException) {Thread.sleep(100)} catch(_:Exception) {return}
        }
    }

    internal fun importPack(owner:Account,input:LocalImport,excludeClientOnly:Boolean):LocalJob {
        val size=input.file.fileSize()
        val job=begin(owner,"import-pack",input.name,true) {it.copy(phase="STAGING",source=input.file.name,sha256=input.sha256.lowercase(),totalBytes=size)}
        work(job) {
            val digest=MessageDigest.getInstance("SHA-256")
            val preview=packs.preview(DigestInputStream(Files.newInputStream(input.file,NOFOLLOW_LINKS),digest))
            val id=try {
                verify(digest,input.sha256)
                stopIfCancelled(job.id);ownerStillValid(job)
                change(job.id,write=false) {it.copy(bytes=size,totalFiles=preview.plan.files.size)}
                synchronized(this) {
                    if(nameTaken(input.name,job.id))throw Failed("같은 이름의 서버가 생겼습니다. 서버를 만들지 않았습니다")
                    created(job.id,packs.import(PackImportRequest(preview.token,input.name,input.port ?: freePort(),input.memoryMb,input.javaPath,excludeClientOnly)))
                }
            } catch(e:Exception) {packs.discard(preview.token);throw e}
            while(true) {
                if(job.id in cancelled)packs.stopImport(preview.token)
                val state=state(id)
                if(state=="IMPORT_FAILED") {
                    val reason=lastError(id) ?: "모드팩을 가져오지 못했습니다"
                    repeat(20) {if(!packs.discard(preview.token))Thread.sleep(100) else throw Failed(reason)}
                    throw Failed(reason)
                }
                // NEW is the short moment between the files and the installer.
                if(state !in setOf("IMPORTING","NEW"))break
                change(job.id,write=false) {it.copy(files=packs.downloaded(preview.token) ?: it.files)}
                Thread.sleep(pollMillis)
            }
            change(job.id) {it.copy(phase="INSTALLING",files=it.totalFiles)}
            awaitInstall(job.id,id)
        }
        return job
    }

    @Synchronized internal fun cancel(owner:String,id:String):LocalJob {
        val job=find(owner,id)
        if(job.state!="RUNNING")throw LocalAdminError("conflict","이미 끝난 작업입니다 (${job.state})")
        if(job.phase !in cancellable)throw LocalAdminError("conflict","설치기가 실행 중이라 취소할 수 없습니다. 끝난 뒤 필요하면 job-discard를 쓰세요")
        cancelled.add(id);return job
    }
    internal fun discard(owner:String,id:String,confirm:String):LocalJob {
        val job=find(owner,id)
        val server=job.instanceId?.let(::instance)
        if(job.state=="RUNNING" || !job.ownServer || server==null)throw LocalAdminError("conflict","정리할 서버가 없거나 작업이 아직 진행 중입니다")
        if(confirm!=server.name)throw LocalAdminError("confirm_mismatch","--confirm 이 서버 이름과 다릅니다")
        discard(server.id)
        return change(id) {it.copy(discarded=true)}
    }
    /** Same archive folder as deleting in the web UI. Limited to servers that were never installed, assigned or started. */
    private fun discard(id:String) {
        val r=manager.runtime(id)
        check(manager.instance(id).runnerId==null && !installed(id) && r.state in setOf("NEW","FAILED","IMPORT_FAILED")) {"이미 설치했거나 실행기에 배정한 서버는 웹에서 삭제하세요"}
        manager.deleteInstance(id);accounts.removeInstancePermissions(id);runners.removeInstance(id);network.removeInstance(id)
    }
    @PreDestroy override fun close() {closing=true;workers.shutdownNow()}
    internal companion object {
        const val MAX_RUNNING=3;const val MAX_DAILY=20;private const val KEEP=100
        private val cancellable=setOf("QUEUED","STAGING","IMPORTING")
    }
}
