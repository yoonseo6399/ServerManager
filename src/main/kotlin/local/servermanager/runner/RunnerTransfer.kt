package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.time.Instant
import jakarta.servlet.http.HttpServletRequest
import org.springframework.scheduling.annotation.Scheduled
import kotlin.io.path.*

data class RunnerFileManifest(val files:Map<String,CloudFile>,val directories:Set<String>)
data class RunnerTransferBegin(val manifest:RunnerFileManifest,val importRequest:String?=null,val resumeProtocol:Int=0,val generation:String?=null)
data class RunnerTransferPlan(val transferId:String,val changedFiles:Set<String>,val offsets:Map<String,Long> = emptyMap(),val completedFiles:Int=0,val completedBytes:Long=0,val totalFiles:Int=0,val totalBytes:Long=0)
private data class StoredTransfer(val generation:String?=null,val protocol:Int=1,val runnerId:String,val instanceId:String,val context:String,val manifest:RunnerFileManifest,val before:RunnerFileManifest,val importRequest:String?,val createdAt:Long=System.currentTimeMillis())
private data class TransferReceipt(val runnerId:String,val instanceId:String,val context:String,val importRequest:String?,val generation:String?=null)
data class TransferRecoveryStatus(val transferId:String?=null,val runnerState:String="UNKNOWN",val managerState:String="UNKNOWN",val snapshotQueued:Boolean=false,val resetAllowed:Boolean=false,val reason:String="NO_PENDING_TRANSFER",val alert:String?=null,val observedAt:String=Instant.now().toString(),val bytes:Long?=null,val lastProgressAt:String?=null,val runnerReport:ReceivedHandoffReport?=null,val hostExitIssue:String?=null,val hostExitMissing:String?=null)
private data class RecoveryCandidate(val cache:Path,val record:Path,val saved:StoredTransfer,val transferId:String,val recordDigest:String)
private data class PendingTransfer(val id:String,val runnerId:String,val instanceId:String,val manifest:RunnerFileManifest,val changed:Set<String>,val folder:Path,
    val before:RunnerFileManifest,val importRequest:String?=null,val generation:String?=null,
    val progress:MutableMap<String,Long> = mutableMapOf(),@Volatile var bytes:Long=0,var files:Int=0,
    val totalBytes:Long=changed.sumOf {manifest.files.getValue(it).size}, @Volatile var progressedAt:Long=System.currentTimeMillis())

@Service
class RunnerTransfer(private val manager:ServerManager,private val registry:RunnerRegistry) {
    private val mapper=jacksonObjectMapper()
    private val pending=java.util.concurrent.ConcurrentHashMap<String,PendingTransfer>()
    private fun record(folder:Path)=folder.resolveSibling("${folder.name}.pending.json")
    private fun store(transfer:PendingTransfer) {
        val encoded=mapper.writeValueAsString(StoredTransfer(generation=transfer.generation,runnerId=transfer.runnerId,instanceId=transfer.instanceId,context=manager.profileDir(transfer.instanceId).toAbsolutePath().toString(),manifest=transfer.manifest,before=transfer.before,importRequest=transfer.importRequest))
        require(encoded.toByteArray().size<=64*1024*1024);atomicText(record(transfer.folder),encoded)
    }
    private fun cache(id:String)=manager.root.resolve(id).resolve("runner-transfer")
    private fun candidate(id:String):RecoveryCandidate? {
        val root=cache(id)
        if(!root.exists(NOFOLLOW_LINKS))return null
        require(root.isDirectory(NOFOLLOW_LINKS) && !Files.isSymbolicLink(root)) {"전송 기록 경로를 확인하세요"}
        val entries=root.listDirectoryEntries();if(entries.isEmpty())return null
        val records=entries.filter {it.name.endsWith(".pending.json")}
        check(records.size==1) {"전송 기록이 하나로 확정되지 않았습니다"}
        val file=records.single();require(file.isRegularFile(NOFOLLOW_LINKS) && file.fileSize()<=64*1024*1024)
        val recordBytes=file.readBytes();require(recordBytes.size<=64*1024*1024)
        val saved=mapper.readValue<StoredTransfer>(recordBytes).copy(createdAt=0)
        val recordDigest=java.security.MessageDigest.getInstance("SHA-256").digest(recordBytes).let {java.util.Base64.getEncoder().encodeToString(it)}
        val transfer=file.name.removeSuffix(".pending.json");require(UUID.fromString(transfer).toString()==transfer)
        val folder=root.resolve(transfer)
        require(entries.toSet()==setOf(file,folder) && folder.isDirectory(NOFOLLOW_LINKS) && !Files.isSymbolicLink(folder)) {"알 수 없는 전송 캐시가 있습니다"}
        require(saved.protocol==1 && saved.instanceId==id && saved.context==manager.profileDir(id).toAbsolutePath().toString()) {"전송 기록이 현재 서버와 다릅니다"}
        require(!receipt(id,transfer).exists(NOFOLLOW_LINKS)) {"완료 영수증이 존재합니다. 기존 전송을 먼저 확인하세요"}
        return RecoveryCandidate(root,file,saved,transfer,recordDigest)
    }
    private fun canPreserve(id:String,c:RecoveryCandidate,head:String?):String? {
        val profile=manager.profileDir(id);val r=manager.runtime(id)
        if(c.saved.runnerId!=manager.instance(id).runnerId)return "RUNNER_MISMATCH"
        if(c.saved.importRequest!=null || profile.resolve("folder-import.pending").exists(NOFOLLOW_LINKS))return "IMPORT_ACTIVE"
        if(profile.resolve("remote-lease").exists(NOFOLLOW_LINKS) || profile.resolve("remote-run").exists(NOFOLLOW_LINKS) || profile.resolve("remote-exit.json").exists(NOFOLLOW_LINKS))return "LEASE_ACTIVE"
        if(r.remotePid!=null || r.process?.isAlive==true || r.state in setOf("RUNNING","STARTING","STOPPING","INSTALLING","IMPORTING") || r.modBusy || r.remoteFileBusy || r.recoveringFiles || r.cloudSyncActive || r.diagnosticActive)return "SERVER_BUSY"
        if(head==null)return "SNAPSHOT_NOT_CONFIRMED"
        if(c.saved.generation!=null && c.saved.generation!=head)return "SNAPSHOT_ORDER_MISMATCH"
        if(!DeltaTransfer.resetSafe(manager.serverDir(id),history(id)))return "DELTA_RECOVERY_REQUIRED"
        return null
    }
    /** Caller holds the write lock and the runtime monitor. Rename the entire cache atomically;
     * a crash leaves either the original cache or an independently recoverable archived cache. */
    private fun preserve(id:String,c:RecoveryCandidate,head:String,reason:String):String {
        check(canPreserve(id,c,head)==null) {"안전 복구 조건이 바뀌었습니다"}
        check(candidate(id)==c) {"전송 기록이 바뀌었습니다"}
        check(pending.values.filter {it.instanceId==id}.all {it.id==c.transferId && it.runnerId==c.saved.runnerId && it.generation==c.saved.generation}) {"메모리의 전송 기록이 다릅니다"}
        val archiveRoot=manager.profileDir(id).resolve("transfer-recovery")
        archiveRoot.createDirectories();require(archiveRoot.isDirectory(NOFOLLOW_LINKS) && !Files.isSymbolicLink(archiveRoot))
        val archiveId=UUID.randomUUID().toString();val archive=archiveRoot.resolve(archiveId).createDirectory()
        val log=mapOf("archiveId" to archiveId,"transferId" to c.transferId,"runnerId" to c.saved.runnerId,"instanceId" to id,"reason" to reason,"previousGeneration" to c.saved.generation,"snapshotHead" to head,"at" to Instant.now().toString())
        val journal=archive.resolve("report.json")
        FileChannel.open(journal,CREATE,WRITE).use {channel->val bytes=ByteBuffer.wrap(mapper.writeValueAsBytes(log));while(bytes.hasRemaining())channel.write(bytes);channel.force(true)}
        Files.move(c.cache,archive.resolve("runner-transfer"),ATOMIC_MOVE)
        pending.remove(c.transferId);fileLocks.keys.removeIf {it.startsWith("${c.transferId}/")}
        invalidateInventory(id)
        manager.runtime(id).event("system","중단된 전송 캐시를 보존했습니다. 현재 종료 복사본은 원래 실행기에서 다시 전송합니다.")
        return archiveId
    }
    private fun archiveSuperseded(id:String,runner:String,generation:String?) {
        if(generation==null)return
        val r=manager.runtime(id)
        synchronized(r) {
            val head=manager.snapshotHead(id,runner)
            if(head!=generation)return
            val c=candidate(id) ?: return
            if(c.saved.generation!=null || c.saved.runnerId!=runner || canPreserve(id,c,head)!=null)return
            preserve(id,c,head,"LEGACY_SUPERSEDED_BY_SNAPSHOT")
        }
    }
    private val stalledMs=5*60*1000L
    private val CLOCK_ROOM=10*60*1000L
    private fun recoveryView(id:String,taskBusy:Boolean,onlineOverride:Boolean?=null):TransferRecoveryStatus {
        val runner=manager.instance(id).runnerId ?: return TransferRecoveryStatus(reason="LOCAL_INSTANCE")
        val online=onlineOverride ?: registry.online(runner);val r=manager.runtime(id);synchronized(r) {
            val runnerState=if(online)"ONLINE" else "OFFLINE_CAUSE_UNKNOWN"
            val head=try {manager.snapshotHead(id,runner)}catch(_:Exception){return TransferRecoveryStatus(runnerState=runnerState,managerState=r.state,reason="CORRUPT_SNAPSHOT_QUEUE",alert="CORRUPT_SNAPSHOT_QUEUE")}
            val c=try {candidate(id)}catch(_:Exception){return TransferRecoveryStatus(runnerState=runnerState,managerState=r.state,snapshotQueued=head!=null,reason="CORRUPT_TRANSFER_RECORD",alert="CORRUPT_TRANSFER_RECORD")}
            val p=c?.let {pending[it.transferId]};val bytes=p?.bytes;val last=p?.progressedAt ?: c?.record?.getLastModifiedTime()?.toMillis()
            val stalled=last!=null && System.currentTimeMillis()-last>=stalledMs
            val unfinished=r.fileTransfer?.phase in setOf("SCANNING","UPLOADING","VERIFYING","RETRYING","FAILED") || r.folderImport?.phase in setOf("SCANNING","UPLOADING","VERIFYING","RETRYING","FAILED") || r.state in setOf("SYNCING","SYNC_FAILED","TRANSFERRING","UNKNOWN")
            val superseded=c!=null && c.saved.generation==null && head!=null
            val alert=when {
                superseded->"LEGACY_SNAPSHOT_CONFLICT"
                !online && (c!=null || head!=null || unfinished)->"RUNNER_OFFLINE"
                r.fileTransfer?.phase in setOf("FAILED","RETRYING") || r.folderImport?.phase in setOf("FAILED","RETRYING") || r.state=="SYNC_FAILED"->"TRANSFER_ERROR"
                stalled && !taskBusy && p!=null && bytes!=null && p.totalBytes>bytes->"NO_PROGRESS"
                else->null
            }
            val blocker=when{c==null->"NO_PENDING_TRANSFER";taskBusy->"TRANSFER_BUSY";else->canPreserve(id,c,head) ?: if(!superseded && online && !stalled)"RECENT_PROGRESS" else null}
            return TransferRecoveryStatus(c?.transferId,runnerState,r.state,head!=null,blocker==null,blocker ?: "PRESERVE_AND_RETRY",alert,bytes=bytes,lastProgressAt=last?.let {Instant.ofEpochMilli(it).toString()})
        }
    }
    fun recoveryStatus(id:String,taskBusy:Boolean=false):TransferRecoveryStatus {
        val gate=lock(id).readLock();if(!gate.tryLock())return TransferRecoveryStatus(reason="TRANSFER_BUSY")
        try{
            val status=recoveryView(id,taskBusy);val issue=manager.profileDir(id).resolve("host-exit-diagnostic.json").takeIf {it.isRegularFile(NOFOLLOW_LINKS) && it.fileSize()<=4096}?.let {runCatching {mapper.readValue<HostedExitDiagnostic>(it.readText())}.getOrNull()}?.takeIf {it.runner==manager.instance(id).runnerId}
            return status.copy(runnerReport=RunnerHandoffReports.latest(manager.profileDir(id))?.takeIf {it.runnerId==manager.instance(id).runnerId},hostExitIssue=issue?.reason,hostExitMissing=issue?.missing,alert=status.alert ?: issue?.reason)
        }finally{gate.unlock()}
    }
    fun reset(id:String,expectedTransferId:String):String {
        val gate=lock(id).writeLock();check(gate.tryLock()) {"전송 작업이 진행 중입니다"}
        try {
            val online=manager.instance(id).runnerId?.let {registry.online(it)} ?: false
            val r=manager.runtime(id);synchronized(r) {
                val view=recoveryView(id,false,online);check(view.resetAllowed && view.transferId==expectedTransferId) {"현재 전송을 안전하게 초기화할 수 없습니다 (${view.reason})"}
                val c=candidate(id) ?: error("전송 기록이 없습니다")
                val head=manager.snapshotHead(id,c.saved.runnerId) ?: error("종료 복사본 순서를 확인하세요")
                return preserve(id,c,head,"OWNER_RESET")
            }
        }finally{gate.unlock()}
    }
    private fun compatibleTicket(old:String?,current:String?)=old==current || old!=null && current!=null
    private fun restore(id:String,runner:String,manifest:RunnerFileManifest,before:RunnerFileManifest,request:String?,generation:String?):PendingTransfer? {
        pending.values.firstOrNull {it.instanceId==id}?.let {previous->
            check(previous.generation==generation && previous.runnerId==runner && compatibleTicket(previous.importRequest,request) && previous.manifest==manifest && previous.before==before) {"중단된 전송의 실행기·요청·원본 파일 목록이 다릅니다. 원본 변경 여부를 확인하세요"}
            val saved=mapper.readValue<StoredTransfer>(record(previous.folder).toFile())
            check(saved.context==manager.profileDir(id).toAbsolutePath().toString()) {"전송 작업 폴더가 변경됐습니다"}
            return if(previous.importRequest==request)previous else previous.copy(importRequest=request).also {store(it);pending[it.id]=it}
        }
        val root=manager.root.resolve(id).resolve("runner-transfer")
        if(!root.exists())return null
        require(!Files.isSymbolicLink(root))
        val records=root.listDirectoryEntries("*.pending.json")
        check(records.size<=1) {"복수의 중단된 전송 기록이 있습니다. 기록을 보존하고 확인하세요"}
        if(records.isNotEmpty()) {
            val file=records.single();require(!Files.isSymbolicLink(file) && file.fileSize()<=64L*1024*1024)
            val saved=mapper.readValue<StoredTransfer>(file.toFile())
            check(saved.generation==generation && saved.protocol==1 && saved.instanceId==id && saved.runnerId==runner && saved.context==manager.profileDir(id).toAbsolutePath().toString() && compatibleTicket(saved.importRequest,request) && saved.manifest==manifest && saved.before==before) {"중단된 전송과 실행기·파일 목록이 다릅니다. 받은 파일은 보존했습니다"}
            val transferId=file.name.removeSuffix(".pending.json");require(UUID.fromString(transferId).toString()==transferId)
            val folder=root.resolve(transferId);require(folder.isDirectory() && !Files.isSymbolicLink(folder))
            return PendingTransfer(transferId,runner,id,manifest,manifest.files.filter {(p,f)->before.files[p]!=f}.keys,folder,before,request,generation).also {if(saved.importRequest!=request)store(it);pending[it.id]=it}
        }
        // Older managers did not persist a descriptor. Adopt exactly one cache only for
        // the current authenticated, still-pending original-folder import ticket.
        val legacy=root.listDirectoryEntries().filter {it.isDirectory(java.nio.file.LinkOption.NOFOLLOW_LINKS)}
        if(legacy.isEmpty())return null
        check(request!=null && legacy.size==1) {"이전 버전의 미완료 파일이 있습니다. 기존 가져오기 요청으로 재개하세요"}
        val folder=legacy.single();require(UUID.fromString(folder.name).toString()==folder.name && !Files.isSymbolicLink(folder))
        return PendingTransfer(folder.name,runner,id,manifest,manifest.files.filter {(p,f)->before.files[p]!=f}.keys,folder,before,request,generation).also {store(it);pending[it.id]=it}
    }
    private fun receipt(id:String,transfer:String):Path {
        require(UUID.fromString(transfer).toString()==transfer)
        return manager.profileDir(id).resolve("transfer-receipts").resolve("$transfer.json")
    }
    fun transferState(runner:String,id:String,transfer:String):String=locked(id) {
        val complete=receipt(id,transfer)
        if(complete.exists()) {
            require(!Files.isSymbolicLink(complete) && complete.fileSize()<65536)
            val data=mapper.readValue<TransferReceipt>(complete.toFile())
            require(data.runnerId==runner && data.instanceId==id && data.context==manager.profileDir(id).toAbsolutePath().toString())
            return@locked "COMPLETE"
        }
        val file=manager.root.resolve(id).resolve("runner-transfer/$transfer.pending.json")
        if(!file.exists())return@locked "EXPIRED"
        require(!Files.isSymbolicLink(file) && file.fileSize()<=64L*1024*1024)
        val data=mapper.readValue<StoredTransfer>(file.toFile())
        require(data.runnerId==runner && data.instanceId==id && data.context==manager.profileDir(id).toAbsolutePath().toString())
        "PENDING"
    }
    private val locks=java.util.concurrent.ConcurrentHashMap<String,java.util.concurrent.locks.ReentrantReadWriteLock>()
    private val fileLocks=java.util.concurrent.ConcurrentHashMap<String,Any>()
    private fun lock(id:String)=locks.computeIfAbsent(id){java.util.concurrent.locks.ReentrantReadWriteLock(true)}
    private fun <T> locked(id:String,action:()->T):T {val gate=lock(id).writeLock();gate.lock();try{return action()}finally{gate.unlock()}}
    private fun <T> shared(id:String,action:()->T):T {val gate=lock(id).readLock();gate.lock();try{return action()}finally{gate.unlock()}}

    /** A ZIP of the latest completed central copy must not observe half of a delta commit. Upload chunks stay parallel. */
    fun <T> withSnapshotRead(id:String,action:()->T):T=shared(id,action)

    private fun history(id:String)=manager.profileDir(id).resolve("runner-backups")
    private fun report(transfer:PendingTransfer,phase:String,message:String="") {
        val preparing=phase=="SCANNING"
        val value=FolderImportProgress(phase,transfer.files,transfer.bytes,transfer.changed.size,transfer.totalBytes,message,
            step=if(preparing)"관리 서버 비교·전송 계획" else "",stepNo=if(preparing)3 else 0,stepTotal=if(preparing)3 else 0)
        if(transfer.generation!=null)manager.snapshotProgress(transfer.instanceId,transfer.runnerId,transfer.generation,value)
        else if(transfer.importRequest!=null)manager.folderImportProgress(transfer.instanceId,transfer.runnerId,transfer.importRequest,value)
        else manager.fileTransferProgress(transfer.instanceId,transfer.runnerId,value)
    }
    private val inventories=VerifiedInventory()
    private val inventoryEpoch=java.util.concurrent.ConcurrentHashMap<String,Long>()
    @jakarta.annotation.PreDestroy fun close(){inventories.close()}
    private fun invalidateInventory(id:String){inventoryEpoch.merge(id,1L,Long::plus);inventories.invalidate(id)}
    fun preparedInventory(id:String,background:Boolean=false):RunnerFileManifest? {
        fun context():String {
            manager.checkTransferReady(id)
            val r=manager.runtime(id)
            synchronized(r) {
                check(background && manager.instance(id).runnerId!=null || r.state !in setOf("STARTING","RUNNING","STOPPING") && r.process?.isAlive!=true) {"서버를 종료한 뒤 파일 목록을 검증하세요"}
                return "${manager.serverDir(id).toRealPath()}|${r.activityVersion}|${inventoryEpoch[id]}"
            }
        }
        return inventories.request(id,manager.serverDir(id),::context)
    }
    fun inventory(id:String):RunnerFileManifest=locked(id) {
        manager.checkTransferReady(id)
        val (files,dirs)=FileInventory.collectCached(manager.serverDir(id))
        RunnerFileManifest(files,dirs)
    }
    fun begin(runnerId:String,instanceId:String,manifest:RunnerFileManifest,importRequest:String?=null,resumeProtocol:Int=0,prepared:RunnerFileManifest?=null,generation:String?=null):RunnerTransferPlan=locked(instanceId) {
        require(manager.instance(instanceId).runnerId==runnerId && registry.active(runnerId)?.allowedInstanceIds?.contains(instanceId)==true)
        if(generation!=null){require(importRequest==null);manager.checkSnapshot(instanceId,runnerId,generation)}
        else if(importRequest==null)check(manager.snapshotHead(instanceId,runnerId)==null) {"현재 종료 복사본의 전송을 먼저 완료하세요"}
        if(importRequest!=null)manager.checkFolderImport(instanceId,runnerId,importRequest)
        else check(!manager.root.resolve(instanceId).resolve("folder-import.pending").exists()) { "기존 폴더 가져오기 작업이 진행 중입니다" }
        manager.checkTransferReady(instanceId)
        DeltaTransfer.validate(manifest,manager.serverDir(instanceId))
        DeltaTransfer.recover(manager.serverDir(instanceId),history(instanceId))
        if(importRequest!=null)manager.folderImportProgress(instanceId,runnerId,importRequest,FolderImportProgress("SCANNING",message="관리 서버의 기존 파일과 비교하고 있습니다",step="관리 서버 비교·전송 계획",stepNo=3,stepTotal=3))
        else manager.fileTransferProgress(instanceId,runnerId,FolderImportProgress("SCANNING",message="관리 서버의 기존 파일과 비교하고 있습니다",step="관리 서버 비교·전송 계획",stepNo=3,stepTotal=3))
        val old=prepared ?: inventory(instanceId)
        val changed=manifest.files.filter { (path,file)->old.files[path]!=file }.keys
        val cacheRoot=manager.root.resolve(instanceId).resolve("runner-transfer")
        if(old==manifest && cacheRoot.exists()) {
            for(file in cacheRoot.listDirectoryEntries("*.pending.json")) {
                require(!Files.isSymbolicLink(file) && file.fileSize()<=64L*1024*1024)
                val saved=mapper.readValue<StoredTransfer>(file.toFile());val transferId=file.name.removeSuffix(".pending.json")
                if(saved.generation==generation && saved.runnerId==runnerId && compatibleTicket(saved.importRequest,importRequest) && saved.manifest==manifest && saved.context==manager.profileDir(instanceId).toAbsolutePath().toString()) {
                    // Delta application may have finished before a process interruption
                    // prevented its receipt. The full central manifest was just verified.
                    atomicText(receipt(instanceId,transferId),mapper.writeValueAsString(TransferReceipt(runnerId,instanceId,saved.context,importRequest,generation)))
                    if(generation!=null)manager.snapshotCommitted(instanceId,runnerId,generation)
                    else if(manager.root.resolve(instanceId).resolve("remote-lease").exists())manager.remoteCommitted(instanceId,runnerId,importRequest)
                    pending.remove(transferId);cacheRoot.resolve(transferId).deleteTree();file.deleteIfExists()
                    return@locked RunnerTransferPlan(transferId,emptySet())
                }
            }
        }
        require(resumeProtocol in 0..1)
        archiveSuperseded(instanceId,runnerId,generation)
        val previous=restore(instanceId,runnerId,manifest,old,importRequest,generation)
        val transfer=previous ?: run {
            val id=UUID.randomUUID().toString()
            val folder=manager.root.resolve(instanceId).resolve("runner-transfer").resolve(id).also {it.createDirectories()}
            PendingTransfer(id,runnerId,instanceId,manifest,changed,folder,old,importRequest,generation).also {store(it);pending[id]=it}
        }
        report(transfer,"SCANNING",if(previous!=null)"이미 받은 파일의 크기를 확인하고 중단된 위치부터 이어받을 준비를 하고 있습니다" else "전송할 파일과 임시 저장 위치를 준비하고 있습니다")
        transfer.progress.clear();transfer.bytes=0;transfer.files=0
        Files.walk(transfer.folder).use {paths->paths.filter {it!=transfer.folder}.forEach {p->
            require(!Files.isSymbolicLink(p)) {"전송 캐시에 심볼릭 링크가 있습니다"}
            if(p.isRegularFile())require(transfer.folder.relativize(p).toString().replace('\\','/') in changed) {"전송 캐시에 알 수 없는 파일이 있습니다"}
            else require(p.isDirectory())
        }}
        changed.forEach {path->
            val expected=manifest.files.getValue(path);val target=FileInventory.safePath(transfer.folder,path)
            target.parent.createDirectories()
            if(!target.exists() && expected.size==0L)target.writeBytes(byteArrayOf())
            var offset=if(target.exists())target.fileSize() else 0L
            if(offset>expected.size || resumeProtocol==0 && offset<expected.size && offset>0) {
                target.deleteIfExists();offset=0
            }
            transfer.progress[path]=offset;transfer.bytes+=offset
            if(offset==expected.size)transfer.files++
        }
        val remaining=changed.filter {transfer.progress.getValue(it)<manifest.files.getValue(it).size}.toSet()
        manager.beginTransferProgress(instanceId,transfer.bytes)
        report(transfer,"UPLOADING",if(previous!=null)"이어받기 · 받은 파일과 청크를 재사용합니다" else "변경 파일을 전송하고 있습니다")
        RunnerTransferPlan(transfer.id,remaining,if(resumeProtocol==1)remaining.associateWith {transfer.progress.getValue(it)} else emptyMap(),transfer.files,transfer.bytes,changed.size,transfer.totalBytes)
    }
    fun upload(runnerId:String,instanceId:String,transferId:String,path:String,offset:Long,bytes:ByteArray)=shared(instanceId) {
        val transfer=pending[transferId] ?: error("먼저 전송을 재개하세요")
        require(transfer.runnerId==runnerId && transfer.instanceId==instanceId)
        transfer.importRequest?.let {manager.checkFolderImport(instanceId,runnerId,it)}
        require(path in transfer.changed && bytes.size in 1..4*1024*1024)
        synchronized(fileLocks.computeIfAbsent("$transferId/$path"){Any()}) {
            val file=transfer.manifest.files.getValue(path)
            val progress=synchronized(transfer){transfer.progress[path] ?: 0L}
            check(offset==progress && offset+bytes.size<=file.size) {"파일 청크 순서가 맞지 않습니다"}
            val target=FileInventory.safePath(transfer.folder,path);target.parent.createDirectories()
            FileChannel.open(target,CREATE,WRITE).use {channel->channel.position(offset);val remaining=ByteBuffer.wrap(bytes);while(remaining.hasRemaining())channel.write(remaining)}
            synchronized(transfer){transfer.progress[path]=offset+bytes.size;transfer.bytes+=bytes.size;transfer.progressedAt=System.currentTimeMillis();if(offset+bytes.size==file.size)transfer.files++;report(transfer,"UPLOADING")}
        }
    }
    fun batch(runner:String,id:String,transferId:String,bytes:ByteArray)=shared(id) {
        val parts=TransferBatch.decode(bytes)
        val transfer=pending[transferId] ?: error("먼저 전송을 재개하세요")
        require(transfer.runnerId==runner && transfer.instanceId==id)
        parts.forEach {part->
            require(part.path in transfer.changed);FileInventory.safePath(transfer.folder,part.path)
            val file=transfer.manifest.files.getValue(part.path)
            synchronized(transfer){require(part.offset==(transfer.progress[part.path] ?: 0L) && part.bytes.isNotEmpty() && part.offset+part.bytes.size==file.size && file.size<=TransferBatch.SMALL_FILE)}
        }
        parts.forEach {upload(runner,id,transferId,it.path,it.offset,it.bytes)}
    }
    fun batchFiles(id:String,paths:List<String>):ByteArray=shared(id) {
        require(paths.size in 1..TransferBatch.MAX_FILES && paths.distinct().size==paths.size)
        var total=8L
        val files=paths.map {path->val file=manager.path(id,path);require(file.isRegularFile() && file.fileSize()<=TransferBatch.SMALL_FILE);total+=file.fileSize()+path.toByteArray().size+16;require(total<=TransferBatch.MAX_BYTES);path to file}
        TransferBatch.encode(files.map {(path,file)->TransferPart(path,0,file.inputStream().use {it.readNBytes(TransferBatch.SMALL_FILE+1)})})
    }
    /**
     * What is known here of an ended game whose records on the runner are gone, such as its marker that was deleted although the resident
     * host still kept the exit. Released only with both: the receipt of files that arrived for its run, and the record that the run ended.
     * Receipts do not name a run, but the run file is written when a run starts and nothing starts before the previous run was completed,
     * so an upload that completed after it belongs to that run. Both times are from this computer's clock.
     */
    fun unprovenExit(runner:String,id:String,claim:HostedExitClaim):HostedExitAnswer=shared(id) {
        val r=manager.runtime(id);synchronized(r) {
            val instance=manager.instance(id);require(instance.runnerId==runner && claim.pid>0 && claim.startMillis>0)
            val profile=manager.root.resolve(id)
            fun text(name:String)=profile.resolve(name).takeIf {it.isRegularFile(NOFOLLOW_LINKS) && it.fileSize()<=256}?.readText()
            fun present(name:String)=profile.resolve(name).exists(NOFOLLOW_LINKS)
            fun answer(value:String)=HostedExitAnswer(value,instance.syncEnabled())
            val run=text("remote-run")
            if(listOf("folder-import.pending","remote-install.pending","sync-enable.pending").any(::present) || r.remotePid!=null ||
                r.state in setOf("RUNNING","STARTING","STOPPING","INSTALLING","IMPORTING","TRANSFERRING"))return@shared answer("BUSY")
            if(present("remote-lease"))return@shared answer(if(claim.runToken!=null && run==claim.runToken && text("remote-lease")==runner)HostedExitAnswer.HAND_OVER else "LEASE_OF_ANOTHER_RUN")
            val cache=profile.resolve("runner-transfer")
            if(manager.backgroundPending(id) || present("remote-exit.json") || cache.exists(NOFOLLOW_LINKS) &&
                !(cache.isDirectory(NOFOLLOW_LINKS) && cache.listDirectoryEntries().isEmpty()))return@shared answer("TRANSFER_PENDING")
            // A stopped copy completes its run and deletes the run file. Its acceptance names the process.
            if(run==null)return@shared answer(if(manager.hostedExitCopied(id,runner,claim))HostedExitAnswer.RELEASE else "NO_RECEIPT")
            val began=profile.resolve("remote-run").getLastModifiedTime().toMillis()
            if(claim.runToken!=null && claim.runToken!=run)return@shared answer("RUN_MISMATCH")
            val arrived=profile.resolve("transfer-receipts").takeIf {it.isDirectory(NOFOLLOW_LINKS)}?.listDirectoryEntries("*.json").orEmpty().mapNotNull {file->
                if(!file.isRegularFile(NOFOLLOW_LINKS) || file.fileSize()>65536)return@mapNotNull null
                runCatching {mapper.readValue<TransferReceipt>(file.toFile())}.getOrNull()?.takeIf {
                    it.runnerId==runner && it.instanceId==id && it.context==manager.profileDir(id).toAbsolutePath().toString() && it.importRequest==null && it.generation==null
                }?.let {file.getLastModifiedTime().toMillis()}
            }.filter {it>=began}.maxOrNull()
            // Without a token the process has to fit into the time of that run, with room for clocks that differ.
            if(claim.runToken==null && arrived!=null && claim.startMillis !in began-CLOCK_ROOM..arrived+CLOCK_ROOM)return@shared answer("RUN_MISMATCH")
            when {
                claim.runToken!=null && manager.localStopCompleted(id,runner,run) -> answer(HostedExitAnswer.RELEASE)
                arrived==null -> answer("NO_RECEIPT")
                !present("remote-exit-notified") -> answer("NO_EXIT_RECORD")
                else -> answer(HostedExitAnswer.RELEASE)
            }
        }
    }
    fun commit(runnerId:String,instanceId:String,transferId:String)=locked(instanceId) {
        if(transferState(runnerId,instanceId,transferId)=="COMPLETE") {
            val done=mapper.readValue<TransferReceipt>(receipt(instanceId,transferId).toFile())
            if(done.generation!=null)manager.snapshotCommitted(instanceId,runnerId,done.generation)
            else if(manager.root.resolve(instanceId).resolve("remote-lease").exists())manager.remoteCommitted(instanceId,runnerId,done.importRequest)
            return@locked
        }
        val transfer=pending[transferId] ?: error("관리 서버 재시작 후에는 먼저 파일 목록으로 전송을 재개하세요")
        require(transfer.runnerId==runnerId && transfer.instanceId==instanceId)
        fun checkRequest() {transfer.generation?.let {manager.checkSnapshot(instanceId,runnerId,it)};transfer.importRequest?.let {manager.checkFolderImport(instanceId,runnerId,it)};if(transfer.generation==null && transfer.importRequest==null)check(manager.snapshotHead(instanceId,runnerId)==null) {"현재 종료 복사본의 전송을 먼저 완료하세요"}}
        checkRequest()
        invalidateInventory(instanceId)
        report(transfer,"VERIFYING","변경 파일을 검증하고 반영하고 있습니다")
        DeltaTransfer.apply(manager.serverDir(instanceId),transfer.folder,transfer.before,transfer.manifest,history(instanceId),::checkRequest)
        val done=receipt(instanceId,transferId)
        atomicText(done,mapper.writeValueAsString(TransferReceipt(runnerId,instanceId,manager.profileDir(instanceId).toAbsolutePath().toString(),transfer.importRequest,transfer.generation)))
        pending.remove(transferId)
        fileLocks.keys.removeIf {it.startsWith("$transferId/")}
        transfer.folder.deleteTree();record(transfer.folder).deleteIfExists()
        done.parent.listDirectoryEntries("*.json").sortedByDescending {it.getLastModifiedTime()}.drop(20).forEach {it.deleteIfExists()}
        invalidateInventory(instanceId)
        if(transfer.generation!=null)manager.snapshotCommitted(instanceId,runnerId,transfer.generation) else manager.remoteCommitted(instanceId,runnerId,transfer.importRequest)
    }
    fun chunk(instanceId:String,path:String,offset:Long):ByteArray=shared(instanceId) {
        val source=manager.path(instanceId,path)
        require(source.isRegularFile() && offset>=0 && offset<=source.fileSize())
        val bytes=ByteArray(minOf(4L*1024*1024,source.fileSize()-offset).toInt())
        FileChannel.open(source).use {channel->channel.position(offset);val buffer=ByteBuffer.wrap(bytes);while(buffer.hasRemaining())check(channel.read(buffer)>=0) {"파일이 읽는 중 바뀌었습니다"}}
        bytes
    }
}

@RestController
@RequestMapping("/api/runners/transfer")
class RunnerTransferApi(private val transfer:RunnerTransfer,private val gateway:RunnerGateway,private val manager:ServerManager) {
    private val tasks=TransferTasks()
    @jakarta.annotation.PreDestroy fun close(){tasks.close()}
    fun ownerRecoveryStatus(id:String)=transfer.recoveryStatus(id,tasks.busy(id))
    fun ownerRecoveryAlerts():List<Map<String,Any?>> = manager.transferRecoveryInstances().mapNotNull {instance->
        val status=ownerRecoveryStatus(instance.id);status.alert?.let {mapOf("instanceId" to instance.id,"name" to instance.name,"status" to status)}
    }
    fun ownerReset(id:String,expectedTransferId:String)=tasks.exclusiveIdle(id){transfer.reset(id,expectedTransferId)}
    /** Persist sanitized evidence only when the failure fingerprint changes; never log raw error or paths. */
    @Scheduled(fixedDelay=20000) fun watchRecovery() {
        manager.transferRecoveryInstances().forEach {instance->runCatching {
            val status=ownerRecoveryStatus(instance.id);if(status.reason=="TRANSFER_BUSY")return@runCatching
            val path=manager.profileDir(instance.id).resolve("transfer-recovery-report.json")
            val mapper=jacksonObjectMapper()
            val old=if(path.isRegularFile(NOFOLLOW_LINKS) && path.fileSize()<65536)runCatching {mapper.readValue<TransferRecoveryStatus>(path.toFile())}.getOrNull() else null
            val changed=old?.alert!=status.alert || old?.transferId!=status.transferId || old?.runnerState!=status.runnerState
            if(status.alert!=null && changed) {
                atomicText(path,mapper.writeValueAsString(status));manager.runtime(instance.id).event("system","파일 인계 진단 알림: ${status.alert} · 실행기 ${status.runnerState}")
            } else if(old?.alert!=null && status.alert==null)atomicText(path,mapper.writeValueAsString(status))
        }}
    }
    private fun pending(protocol:Int):ResponseEntity<Void> = ResponseEntity.status(if(protocol>=2)202 else 503).header("Retry-After","5").header("X-SM-Transfer-State","VERIFYING").header("Cache-Control","no-store").build()
    private fun taskKey(id:String,runner:String,operation:String,request:String)=TransferTasks.Key(id,runner,manager.profileDir(id).toAbsolutePath().toString(),operation,request)

    private fun check(runnerId:String,token:String?,instanceId:String) {
        if(!gateway.authorized(runnerId,token) || manager.instance(instanceId).runnerId!=runnerId || !gateway.permitsInstance(runnerId,instanceId))
            throw ResponseStatusException(HttpStatus.FORBIDDEN,"실행기 연결 또는 서버 배정을 확인하세요")
    }
    @GetMapping("/{instanceId}/capabilities") fun capabilities(@PathVariable instanceId:String,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?):Map<String,Int> {
        check(runnerId,token,instanceId);return mapOf("resumeProtocol" to 1,"batchProtocol" to 1,"parallel" to TransferBatch.PARALLEL,"exitReasonProtocol" to 1,"exitReportProtocol" to 2,"asyncTransferProtocol" to 2,"stoppedSnapshotProtocol" to 1,"hostExitProofProtocol" to 1,
            "localStopProtocol" to 1,"fileSyncEnabled" to if(manager.instance(instanceId).syncEnabled())1 else 0,
            "localStopQueueSafe" to if(!tasks.busy(instanceId) && manager.localStopQueueSafe(instanceId,runnerId))1 else 0)
    }
    @PutMapping("/{instanceId}/batch") fun batch(@PathVariable instanceId:String,@RequestParam transferId:String,req:jakarta.servlet.http.HttpServletRequest,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?):Map<String,Boolean> {
        check(runnerId,token,instanceId);val bytes=req.inputStream.readNBytes(TransferBatch.MAX_BYTES+1);require(bytes.size<=TransferBatch.MAX_BYTES);transfer.batch(runnerId,instanceId,transferId,bytes);return mapOf("ok" to true)
    }
    @PostMapping("/{instanceId}/files") fun files(@PathVariable instanceId:String,req:jakarta.servlet.http.HttpServletRequest,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?):ResponseEntity<ByteArray> {
        check(runnerId,token,instanceId);val bytes=req.inputStream.readNBytes(1024*1024+1);require(bytes.size<=1024*1024);val paths=jacksonObjectMapper().readValue<List<String>>(bytes);return ResponseEntity.ok().header("Cache-Control","no-store").body(transfer.batchFiles(instanceId,paths))
    }
    @PostMapping("/{instanceId}/host-exit-confirm") fun hostExitConfirm(@PathVariable instanceId:String,@RequestBody proof:HostedExitProof,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?):Map<String,Boolean>{
        check(runnerId,token,instanceId);return mapOf("confirmed" to (!tasks.busy(instanceId) && manager.confirmHostedExit(instanceId,runnerId,proof)))
    }
    /** For a runner whose records of an ended game are gone; managers up to 0.7.0-beta.68 do not know this question. */
    /** The settings of the last start once more, for a runner that lost its copy of them while files of that run wait there. */
    @GetMapping("/{instanceId}/settings") fun settings(@PathVariable instanceId:String,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?):Instance {
        check(runnerId,token,instanceId);return manager.settingsForRunner(instanceId,runnerId)
    }
    @PostMapping("/{instanceId}/host-exit-unproven") fun hostExitUnproven(@PathVariable instanceId:String,@RequestBody claim:HostedExitClaim,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?):HostedExitAnswer {
        check(runnerId,token,instanceId)
        return if(tasks.busy(instanceId))HostedExitAnswer("TRANSFER_PENDING",manager.instance(instanceId).syncEnabled()) else transfer.unprovenExit(runnerId,instanceId,claim)
    }
    @PostMapping("/{instanceId}/snapshot-progress") fun snapshotProgress(@PathVariable instanceId:String,@RequestParam generation:String,@RequestBody progress:FolderImportProgress,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?):Map<String,Boolean> {
        check(runnerId,token,instanceId);manager.snapshotProgress(instanceId,runnerId,generation,progress);return mapOf("ok" to true)
    }
    @PostMapping("/{instanceId}/snapshot-ready") fun snapshotReady(@PathVariable instanceId:String,@RequestBody ready:SnapshotReady,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?):Map<String,Boolean> {
        check(runnerId,token,instanceId);manager.snapshotReady(instanceId,runnerId,ready);return mapOf("ok" to true)
    }
    @PostMapping("/{instanceId}/exit") fun exited(@PathVariable instanceId:String,@RequestBody report:RunnerExitReport,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?):Map<String,Boolean> {
        check(runnerId,token,instanceId);manager.remoteExited(instanceId,runnerId,report);return mapOf("ok" to true)
    }
    @PostMapping("/{instanceId}/local-stop-ready") fun localStopReady(@PathVariable instanceId:String,@RequestBody report:RunnerExitReport,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?):Map<String,Boolean> {
        check(runnerId,token,instanceId);check(!tasks.busy(instanceId)) {"기존 파일 전송을 먼저 확인하세요"}
        manager.localStopReady(instanceId,runnerId,report);return mapOf("ok" to true)
    }
    @PostMapping("/{instanceId}/local-stop-confirmed") fun localStopConfirmed(@PathVariable instanceId:String,@RequestBody report:RunnerExitReport,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?):Map<String,Boolean> {
        check(runnerId,token,instanceId);check(!tasks.busy(instanceId)) {"기존 파일 전송을 먼저 확인하세요"}
        manager.localStopConfirmed(instanceId,runnerId,report);return mapOf("ok" to true)
    }
    @GetMapping("/{instanceId}/transfer-state") fun state(@PathVariable instanceId:String,@RequestParam transferId:String,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?,@RequestParam(defaultValue="1") protocol:Int=1):Any {
        check(runnerId,token,instanceId)
        if(tasks.busy(instanceId))return pending(protocol)
        return mapOf("state" to transfer.transferState(runnerId,instanceId,transferId))
    }
    @GetMapping("/{instanceId}/snapshot-state") fun snapshotState(@PathVariable instanceId:String,@RequestParam generation:String,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?):Map<String,Boolean> {
        check(runnerId,token,instanceId);return mapOf("received" to manager.snapshotReceived(instanceId,runnerId,generation))
    }
    @GetMapping("/{instanceId}/import-state") fun importState(@PathVariable instanceId:String,@RequestParam request:String,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?):Map<String,String> {
        check(runnerId,token,instanceId);return mapOf("state" to manager.folderImportState(instanceId,runnerId,request))
    }
    @GetMapping("/{instanceId}/manifest") fun manifest(@PathVariable instanceId:String,@RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?,@RequestParam(defaultValue="1") protocol:Int=1):ResponseEntity<*> {
        check(runnerId,token,instanceId)
        if(tasks.busy(instanceId))return pending(protocol)
        val manifest=transfer.preparedInventory(instanceId) ?: return pending(protocol)
        return ResponseEntity.ok().header("Cache-Control","no-store").body(manifest)
    }
    @GetMapping("/{instanceId}/file") fun file(@PathVariable instanceId:String,@RequestParam path:String,@RequestParam offset:Long,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?):ResponseEntity<ByteArray> {
        check(runnerId,token,instanceId)
        val bytes=transfer.chunk(instanceId,path,offset)
        return ResponseEntity.ok().header("Cache-Control","no-store").body(bytes)
    }
    @PostMapping("/{instanceId}/begin") fun begin(@PathVariable instanceId:String,@RequestBody request:RunnerTransferBegin,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?,@RequestParam(defaultValue="1") protocol:Int=1):Any {
        check(runnerId,token,instanceId)
        val encoded=com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().writeValueAsBytes(request)
        val hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(encoded))
        val key=taskKey(instanceId,runnerId,"begin",hash)
        val plan=tasks.poll(key,consume=true) {
            val deadline=System.nanoTime()+java.util.concurrent.TimeUnit.MINUTES.toNanos(30)
            var prepared=transfer.preparedInventory(instanceId,request.generation!=null)
            while(prepared==null) {
                check(System.nanoTime()<deadline) {"중앙 파일 검증 대기 시간이 초과됐습니다"}
                Thread.sleep(1000);prepared=transfer.preparedInventory(instanceId,request.generation!=null)
            }
            transfer.begin(runnerId,instanceId,request.manifest,request.importRequest,request.resumeProtocol,prepared,request.generation)
        } ?: return pending(protocol)
        // Older runner ObjectMappers reject unknown fields. Their wire shape must
        // stay exact even though the manager internally restores full counters.
        return if(request.resumeProtocol==0)mapOf("transferId" to plan.transferId,"changedFiles" to plan.changedFiles) else plan
    }
    @PutMapping("/{instanceId}/chunk") fun chunk(@PathVariable instanceId:String,@RequestParam transferId:String,@RequestParam path:String,@RequestParam offset:Long,@RequestBody bytes:ByteArray,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?):Map<String,Boolean> {
        check(runnerId,token,instanceId);transfer.upload(runnerId,instanceId,transferId,path,offset,bytes);return mapOf("ok" to true)
    }
    @PostMapping("/{instanceId}/commit") fun commit(@PathVariable instanceId:String,@RequestParam transferId:String,
        @RequestHeader("X-SM-Runner-Id") runnerId:String,@RequestHeader("X-SM-Session",required=false) token:String?,@RequestParam(defaultValue="1") protocol:Int=1):Any {
        check(runnerId,token,instanceId)
        return tasks.poll(taskKey(instanceId,runnerId,"commit",transferId)) {
            transfer.commit(runnerId,instanceId,transferId);mapOf("committed" to true)
        } ?: pending(protocol)
    }
}

/** Human owner admin API scope and fresh passkey for reset. */
@RestController
@RequestMapping("/api/admin/instances/{id}/transfer-recovery")
class TransferRecoveryApi(private val transfers:RunnerTransferApi,private val audit:AuditLog) {
    data class ResetRequest(val transferId:String,val confirmed:Boolean=false)
    @GetMapping fun status(@PathVariable id:String)=transfers.ownerRecoveryStatus(id)
    @PostMapping fun reset(@PathVariable id:String,@RequestBody body:ResetRequest,req:HttpServletRequest):Map<String,Any> {
        freshDesktop(req);require(body.confirmed)
        val archive=transfers.ownerReset(id,body.transferId)
        audit.append(req.userPrincipal.name,"preserve and retry transfer $id",200,"web")
        return mapOf("archiveId" to archive,"preserved" to true,"retryPending" to true)
    }
}

@RestController
@RequestMapping("/api/admin/transfer-recovery-alerts")
class TransferRecoveryAlertsApi(private val transfers:RunnerTransferApi) {
    @GetMapping fun alerts()=transfers.ownerRecoveryAlerts()
}
