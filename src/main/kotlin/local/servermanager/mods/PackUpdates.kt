package local.servermanager

import jakarta.annotation.PreDestroy
import org.springframework.http.ResponseEntity
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.*
import org.springframework.web.multipart.MultipartFile
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.io.path.*

/** [replaceSuperseded]: in merge mode, remove an existing enabled JAR when the installed pack JARs provide every mod ID it declares. */
data class PackUpdateRequest(val token:String,val mode:String,val overwriteConfig:Boolean=false,val excludeClientOnly:Boolean=true,val replaceSuperseded:Boolean=true)
/** One mod ID that both an existing enabled mod file and an incoming enabled pack file declare in their JAR metadata. [existingIds] are all IDs of the existing file. */
data class ModConflict(val modId:String,val existing:String,val incoming:String,val existingIds:List<String> = listOf(modId))
/** [heldBackMods]: pack files a merge does not install, because they would turn a mod on again that is disabled on the server. */
data class PackUpdatePlan(val pack:PackPlan,val currentMods:List<String>,val incomingMods:List<String>,val configFiles:List<String>,val excludedClientMods:List<String>,val ignoredFiles:List<String>,val warnings:List<String>,
    val supersededMods:List<ModConflict> = emptyList(),val unidentifiedMods:List<String> = emptyList(),val server:String?=null,val applyBlocker:PackUpdateError?=null,val heldBackMods:List<String> = emptyList())
/**
 * [step] is the current or failed sub-step: UPLOAD, INSPECT, COMPATIBILITY, DOWNLOAD, STAGE, SCAN, IDENTIFY, PRECHECK, BACKUP, APPLY, REFRESH.
 * [error] is set when the job failed, or when still READY but the last apply attempt was refused before any change.
 */
data class PackUpdateStatus(val token:String,val phase:String,val message:String,val plan:PackUpdatePlan?=null,val completed:Int=0,val total:Int=0,
    val step:String?=null,val error:PackUpdateError?=null,val correlationId:String?=null,val startedAt:String?=null,val updatedAt:String?=null,val backup:String?=null)

/** Only these paths can participate, even when the archive contains worlds or executable settings. */
object PackUpdatePaths {
    fun mod(path:String)=path.startsWith("mods/") && path.removePrefix("mods/").let { '/' !in it && (it.endsWith(".jar",true) || it.endsWith(".jar.disabled",true)) }
    fun enabledMod(path:String)=mod(path) && path.endsWith(".jar",true)
    fun allowed(path:String):Boolean {PackFormat.relative(path);return (mod(path) && !path.startsWith("mods/servermanager-sable-bridge-",true)) || path.startsWith("config/")}
    /** Windows and macOS usually treat paths as one file whatever the case or the Unicode form of the name. */
    private fun nameKey(path:String)=java.text.Normalizer.normalize(path,java.text.Normalizer.Form.NFC).uppercase().lowercase()
    fun sameFile(a:String,b:String)=nameKey(a)==nameKey(b)
    /** Existing file to pack file: writing the pack file could replace an existing file of another spelling, which would then be missing from the backup. */
    fun nameCollisions(existing:Set<String>,writes:Set<String>,removes:Set<String>):List<Pair<String,String>> {
        val kept=(existing-removes).groupBy(::nameKey)
        return writes.sorted().flatMap {path->kept[nameKey(path)].orEmpty().filter {it!=path}.map {it to path}}
    }
    /** The mod files this request installs. Merge never turns a mod on again that is disabled on the server. */
    private fun installs(plan:PackUpdatePlan,req:PackUpdateRequest)=plan.incomingMods.filterNot {(req.excludeClientOnly && it in plan.excludedClientMods) || (req.mode=="merge" && it in plan.heldBackMods)}.toSet()
    /** An existing enabled file that shares mod IDs with files this request installs. Only when nothing is [missing] may it be replaced. */
    data class Overlap(val existing:String,val covered:Set<String>,val missing:Set<String>,val incoming:List<String>) {
        fun describe():String {
            fun name(path:String)=path.removePrefix("mods/")
            return "기존 ${name(existing)}에는 모드 ID ${(covered+missing).sorted().joinToString()}가 있는데 팩에서 설치할 파일(${incoming.joinToString {name(it)}})에는 ${covered.sorted().joinToString()}만 있습니다. 이전 파일을 지우면 ${missing.sorted().joinToString()}가 사라지고, 남기면 ${covered.sorted().joinToString()}가 중복됩니다."
        }
    }
    /** Excluded client-only files, held back files and disabled files are not installed as active mods, so they never cover an ID. */
    fun overlaps(plan:PackUpdatePlan,req:PackUpdateRequest):List<Overlap> {
        val incoming=installs(plan,req).filter(::enabledMod).toSet()
        return plan.supersededMods.filter {it.incoming in incoming && it.existing !in incoming && enabledMod(it.existing) && it.existing in plan.currentMods}.groupBy {it.existing}.toSortedMap().map {(existing,rows)->
            val covered=rows.map {it.modId}.toSet()
            Overlap(existing,covered,rows.flatMap {it.existingIds}.toSet()-covered,rows.map {it.incoming}.distinct().sorted())
        }
    }
    fun changes(plan:PackUpdatePlan,req:PackUpdateRequest):Pair<Set<String>,Set<String>> {
        require(req.mode in setOf("merge","replace")) {"모드 업데이트 방식을 선택하세요"}
        val incoming=installs(plan,req)
        val writes=incoming + if(req.overwriteConfig)plan.configFiles.filterNot {req.excludeClientOnly && it in plan.excludedClientMods} else emptyList()
        // Merge keeps every other file. Only an identified older copy whose every mod ID is installed by the pack is replaced.
        val superseded=if(req.mode=="merge" && req.replaceSuperseded)overlaps(plan,req).filter {it.missing.isEmpty()}.map {it.existing}.toSet() else emptySet()
        val removes=if(req.mode=="replace")plan.currentMods.toSet()-incoming else superseded
        require((writes+removes).all(::allowed))
        return writes to removes
    }
    /**
     * Conflicts are decided only from JAR metadata IDs, never from file names. Disabled and unidentified files are never superseded.
     * Shared `provides` aliases are reported as warnings only and never cover an ID.
     */
    fun conflicts(existing:Map<String,ModIdentity.Identity>,incoming:Map<String,ModIdentity.Identity>,warn:(String)->Unit):List<ModConflict> {
        val result=mutableListOf<ModConflict>()
        for((path,identity) in existing) {
            if(!identity.known || !enabledMod(path))continue
            for((target,other) in incoming) {
                if(target==path || !enabledMod(target) || !other.known)continue
                val shared=identity.ids.intersect(other.ids)
                if(shared.isNotEmpty())shared.sorted().forEach {result+=ModConflict(it,path,target,identity.ids.sorted())}
                else if((identity.ids+identity.provides).intersect(other.ids+other.provides).isNotEmpty())
                    warn("${path.removePrefix("mods/")}와 ${target.removePrefix("mods/")}가 같은 대체 ID(provides)를 선언합니다. 자동으로 지우지 않으니 시작 전에 확인하세요.")
            }
        }
        fun duplicates(label:String,files:Map<String,ModIdentity.Identity>) {
            files.filterKeys(::enabledMod).flatMap {(path,identity)->identity.ids.map {it to path}}.groupBy({it.first},{it.second}).filterValues {it.size>1}.forEach {(id,paths)->
                warn("$label 같은 모드 ID($id)가 여러 파일에 있습니다: ${paths.joinToString {it.removePrefix("mods/")}}. Fabric은 중복 모드 ID가 있으면 시작하지 않습니다.")
            }
        }
        duplicates("현재 서버에",existing.filterKeys {p->p !in incoming && result.none {it.existing==p}});duplicates("팩 안에",incoming)
        return result.sortedWith(compareBy({it.existing},{it.incoming},{it.modId}))
    }
    /** Enabled pack files for a mod that is only present in disabled form on the server, by mod ID or by the same file name. */
    fun heldBack(current:Collection<String>,existing:Map<String,ModIdentity.Identity>,incoming:Map<String,ModIdentity.Identity>,warn:(String)->Unit):List<String> {
        val active=existing.filterKeys(::enabledMod).values.flatMap {it.ids}.toSet()
        val disabled=existing.filterKeys {!enabledMod(it)}
        return incoming.filter {(target,identity)->
            if(!enabledMod(target) || target in current)return@filter false
            val off=disabled.entries.firstOrNull {(_,other)->identity.ids.any {it in other.ids && it !in active}}?.key
                ?: current.firstOrNull {it.equals("$target.disabled",true) && identity.ids.none {id->id in active}} ?: return@filter false
            warn("비활성화한 ${off.removePrefix("mods/")}와 같은 모드가 팩에 있습니다: ${target.removePrefix("mods/")}. 기존 모드를 유지하는 방식에서는 저절로 켜지지 않도록 설치하지 않습니다. 팩 모드 목록으로 교체하면 활성 상태로 설치합니다.")
            true
        }.keys.sorted()
    }
}

internal interface PackWorkspace {
    fun list(path:String):List<FileEntry>
    fun revision(path:String):String
    fun read(path:String,target:Path)
    fun write(path:String,source:Path)
    fun delete(path:String)
    /** Mod IDs from the file's JAR metadata; NONE when it cannot be identified unambiguously. */
    fun identity(path:String):ModIdentity.Identity=ModIdentity.Identity.NONE
}
internal class PackRollbackFailed(path:String?,unrestored:List<String>,cause:Throwable):PackApplyFailed(path,"FAILED",unrestored,
    "업데이트 복구를 완료하지 못했습니다. 서버 시작을 차단했습니다. 복구하지 못한 파일: ${unrestored.take(10).joinToString()} · 원인: ${cause.message}",cause)

/** Back up every affected original before writing anything; keep a persistent marker across process death. */
internal object PackUpdateTransaction {
    fun apply(workspace:PackWorkspace,stage:Path,backup:Path,expected:Map<String,String>,writes:Set<String>,removes:Set<String>,progress:(Int,Int)->Unit={_,_->},onStep:(String)->Unit={}) {
        require((writes+removes).all(PackUpdatePaths::allowed))
        // Older files go first: on a file system that ignores case, a new name could otherwise land on the file to be removed.
        val affected=removes.sorted()+(writes-removes).sorted();backup.createDirectories()
        onStep("BACKUP")
        affected.filter {it in expected}.forEach {path->
            if(workspace.revision(path)!=expected[path])throw PackStepException("FILE_CHANGED","BACKUP","미리보기 후 파일이 변경되었습니다: $path",file=path)
            val target=backup.resolve(path);target.parent.createDirectories();workspace.read(path,target)
            if(workspace.revision(path)!=expected[path])throw PackStepException("FILE_CHANGED","BACKUP","백업 중 파일이 변경되었습니다: $path",file=path)
        }
        onStep("APPLY")
        val touched=mutableListOf<String>()
        try {
            affected.forEachIndexed {index,path->
                // Re-check immediately before each mutation, including a newly created conflicting file.
                val now=runCatching {workspace.revision(path)}
                if(path in expected){if(now.getOrNull()!=expected[path])throw PackStepException("FILE_CHANGED","APPLY","파일이 변경되었습니다: $path",file=path)}
                else if(workspace.list(path.substringBeforeLast('/')).any {PackUpdatePaths.sameFile(it.path,path)})throw PackStepException("FILE_CHANGED","APPLY","새 파일이 생겼습니다: $path",file=path)
                touched+=path
                if(path in writes)workspace.write(path,stage.resolve(path)) else workspace.delete(path)
                progress(index+1,affected.size)
            }
        } catch(e:Exception) {
            // Restore only files that actually differ from the original. A refused write leaves the original in place;
            // rewriting it would fail the same way and falsely report a broken rollback (and block the server).
            val unrestored=mutableListOf<String>()
            touched.asReversed().forEach {path->runCatching {
                val now=runCatching {workspace.revision(path)}.getOrNull()
                fun present()=workspace.list(path.substringBeforeLast('/')).any {it.path==path}
                if(path in expected) {
                    if(now!=expected[path]) {
                        workspace.write(path,backup.resolve(path))
                        check(sameAsOriginal(workspace,path,backup,expected.getValue(path))) {"복구한 파일이 원본과 다릅니다: $path"}
                    }
                } else if(present()){workspace.delete(path);check(!present()) {"새로 추가한 파일을 지우지 못했습니다: $path"}}
            }.onFailure {unrestored+=path}}
            val failed=touched.lastOrNull()
            if(unrestored.isNotEmpty())throw PackRollbackFailed(failed,unrestored,e)
            throw PackApplyFailed(failed,"RESTORED",emptyList(),"업데이트 실패 · 변경한 파일은 백업으로 복구했습니다: ${e.message}",e)
        }
    }
    /** A restore only counts when the file reads back as the original. A runner's revision contains the write time, so a rewritten file is compared by content. */
    private fun sameAsOriginal(workspace:PackWorkspace,path:String,backup:Path,revision:String):Boolean {
        if(runCatching {workspace.revision(path)}.getOrNull()==revision)return true
        val copy=backup.resolveSibling(".restored-${UUID.randomUUID()}.tmp")
        return try {workspace.read(path,copy);Files.mismatch(copy,backup.resolve(path))==-1L} finally {copy.deleteIfExists()}
    }
}

@Service
class PackUpdates(private val manager:ServerManager,private val importer:MrpackImporter,private val catalog:ModrinthCatalog,private val mods:ModManagement) {
    private val remote=RemoteFiles(manager)
    private val executor=Executors.newFixedThreadPool(2)
    private data class Prepared(val status:PackUpdateStatus,val dir:Path,val expected:Map<String,String> = emptyMap(),val runner:String?=null)
    private val prepared=ConcurrentHashMap<String,Prepared>()
    private val directory=manager.root.resolve("pack-updates").also {it.createDirectories()}
    private fun now()=Instant.now().toString()
    private fun relativeBackup(token:String)="pack-updates/$token/backup"
    private fun workspace(id:String):PackWorkspace=object:PackWorkspace {
        private val isRemote=remote.remote(id)
        override fun list(path:String):List<FileEntry> {
            if(path.isNotEmpty()) {
                val parent=path.substringBeforeLast('/',"")
                if(list(parent).none {it.path==path && it.directory})return emptyList()
            }
            return if(isRemote)remote.files(id,path) else manager.files(id,path)
        }
        override fun revision(path:String)=if(isRemote)remote.revision(id,path) else FileInventory.digest(manager.path(id,path).also {require(it.isRegularFile()) {"파일을 찾을 수 없습니다: $path"}})
        override fun read(path:String,target:Path) {target.outputStream().use {out->if(isRemote)remote.download(id,path,out,PackFormat.MAX_FILE) else Files.copy(manager.path(id,path),out)}}
        override fun write(path:String,source:Path) {
            source.inputStream().use {input->if(isRemote)remote.writeUnreserved(id,path,input) else {
                val dest=manager.path(id,path);dest.parent.createDirectories();val temp=Files.createTempFile(dest.parent,".pack-update-",".tmp")
                try{Files.copy(input,temp,REPLACE_EXISTING);Files.move(temp,dest,REPLACE_EXISTING,java.nio.file.StandardCopyOption.ATOMIC_MOVE)}finally{temp.deleteIfExists()}
            }}
        }
        override fun delete(path:String) {if(isRemote)remote.changeUnreserved(id,"DELETE",path) else manager.path(id,path).deleteExisting()}
        override fun identity(path:String):ModIdentity.Identity = if(!isRemote)ModIdentity.local(manager.path(id,path)) else runCatching {
            val (size,revision)=remote.stat(id,path)
            ModIdentity.ids(size) {offset,_->remote.readRange(id,path,offset,revision)}
        }.getOrDefault(ModIdentity.Identity.NONE)
    }
    private fun snapshot(workspace:PackWorkspace):Map<String,String> {
        val result=sortedMapOf<String,String>()
        fun visit(path:String,depth:Int=0) {
            require(depth<32) {"설정 폴더가 너무 깊습니다"}
            workspace.list(path).forEach {entry->
                if(entry.directory){if(path=="config" || path.startsWith("config/"))visit(entry.path,depth+1)}
                else if(PackUpdatePaths.allowed(entry.path)) {require(result.size<10000) {"mods·config 파일이 10,000개를 넘습니다"};result[entry.path]=workspace.revision(entry.path)}
            }
        }
        val top=workspace.list("").filter {it.directory}.map {it.path}
        for(name in listOf("mods","config"))top.firstOrNull {it!=name && it.equals(name,true)}?.takeIf {name !in top}?.let {
            throw PackStepException("NAME_COLLISION","SCAN","서버의 $it 폴더 이름이 $name 와 대소문자만 다릅니다. 안의 파일을 확인할 수 없어 진행하지 않았습니다.",file=it,hint="폴더 이름을 $name 로 바꾼 뒤 mrpack을 다시 업로드하세요.")
        }
        visit("mods");visit("config");return result
    }
    private fun stateLabel(state:String)=mapOf("NEW" to "설치 필요","STOPPED" to "정지됨","STARTING" to "시작 중","RUNNING" to "실행 중","STOPPING" to "종료 중","FAILED" to "오류","INSTALLING" to "설치 중","IMPORTING" to "가져오는 중","IMPORT_FAILED" to "가져오기 실패","TRANSFERRING" to "파일 전송 중","SYNCING" to "파일 인계 중","SYNC_FAILED" to "인계 재시도 대기","UNKNOWN" to "연결 확인 중")[state]?.let {"$it · $state"} ?: state
    /** Why apply would be refused right now, before touching any file. A stopped server waiting for file handoff is reported apart from a running one. */
    internal fun blocker(id:String,correlationId:String,holdingFiles:Boolean=false):PackUpdateError? {
        val r=manager.runtime(id);val state=r.state;val label=stateLabel(state)
        val marker=manager.root.resolve(id).resolve("import.pending").takeIf {it.isRegularFile()}?.let {runCatching {it.readText().take(200)}.getOrNull()}
        // While this job holds the file lock, withRemoteFiles has already checked transfers and wrote its own edit marker.
        val edits=!holdingFiles && manager.root.resolve(id).resolve("runner-edits.pending").exists()
        val background=!holdingFiles && runCatching {manager.backgroundPending(id)}.getOrDefault(false)
        val (code,detail)=when {
            r.process?.isAlive==true || r.remotePid!=null || state in setOf("RUNNING","STARTING","STOPPING") -> "SERVER_RUNNING" to "서버가 실행 중입니다(상태: $label). 서버를 정지한 뒤 적용하세요."
            state=="SYNC_FAILED" -> "SYNC_FAILED" to "서버 프로세스는 정지했지만 종료 후 실행기→관리 서버 파일 인계가 실패한 상태입니다(상태: $label). 서버 화면에서 파일 인계가 다시 완료되어 '정지됨'이 된 뒤 적용하세요."
            state in setOf("SYNCING","TRANSFERRING") || r.cloudSyncActive || r.recoveringFiles -> "TRANSFER_ACTIVE" to "파일 인계·전송이 진행 중입니다(상태: $label). 완료되어 '정지됨'이 된 뒤 적용하세요."
            edits -> "TRANSFER_ACTIVE" to "서버는 정지됨(상태: $label)이지만, 실행기에서 바뀐 파일의 중앙 복사본 접수가 아직 끝나지 않았습니다(runner-edits.pending). 실행기가 연결된 상태로 잠시 기다린 뒤 다시 적용하세요. 계속 남아 있으면 관리자에게 이 오류 ID를 전달하세요."
            background -> "TRANSFER_ACTIVE" to "서버는 정지됨(상태: $label)이지만, 종료 복사본 전송이 아직 남아 있습니다. 실행기가 연결된 상태로 전송이 끝난 뒤 다시 적용하세요."
            state=="UNKNOWN" -> "RUNNER_STATE_UNKNOWN" to "실행기 연결이 끊겼거나 서버 상태를 확인하는 중입니다(상태: $label). 실행기 연결과 정지 상태가 확인된 뒤 적용하세요."
            marker?.startsWith("pack-update:")==true -> marker.removePrefix("pack-update:").let {token->"INTERRUPTED_UPDATE" to "이전 mrpack 업데이트(${PackDiagnostics.correlation(token)})의 복구가 완료되지 않아 서버 시작과 새 업데이트를 막았습니다. 원본 백업: ${if(token.matches(Regex("[a-f0-9-]{36}")))relativeBackup(token) else "pack-updates"} (관리 서버 데이터 폴더 기준)."}
            state=="IMPORT_FAILED" -> "IMPORT_FAILED" to "가져오기가 완료되지 않은 서버입니다(상태: $label). 원본에서 다시 가져온 뒤 업데이트하세요."
            state in setOf("INSTALLING","IMPORTING") || r.modBusy || (r.remoteFileBusy && !holdingFiles) || r.diagnosticActive -> "SERVER_BUSY" to "설치·모드 검사·파일 작업이 진행 중입니다(상태: $label). 끝난 뒤 적용하세요."
            marker!=null -> "SERVER_BUSY" to "다른 가져오기·모드 작업 기록이 남아 있습니다. 해당 작업이 끝난 뒤 적용하세요."
            state !in setOf("STOPPED","FAILED","NEW") -> "STATE_NOT_READY" to "현재 상태($label)에서는 적용할 수 없습니다."
            else -> return null
        }
        return PackUpdateError(code,"PRECHECK",PackDiagnostics.title(code),detail,correlationId=correlationId)
    }
    /** Removing the older file would lose a mod and keeping it would duplicate one, so neither is done without a choice by the user. */
    private fun partialOverlap(plan:PackUpdatePlan,req:PackUpdateRequest,correlationId:String):PackUpdateError? {
        if(req.mode!="merge" || !req.replaceSuperseded)return null
        val partial=PackUpdatePaths.overlaps(plan,req).filter {it.missing.isNotEmpty()}.ifEmpty {return null}
        return PackUpdateError("MOD_ID_CONFLICT","PRECHECK",PackDiagnostics.title("MOD_ID_CONFLICT"),PackDiagnostics.sanitize(partial.take(2).joinToString(" ") {it.describe()}+if(partial.size>2)" 외 ${partial.size-2}개" else ""),partial.first().existing,
            "팩 모드 목록으로 교체하거나, 기존 파일을 직접 정리한 뒤 mrpack을 다시 업로드하세요.",correlationId=correlationId)
    }
    private fun nameCollision(existing:Set<String>,writes:Set<String>,removes:Set<String>,correlationId:String):PackUpdateError? {
        val found=PackUpdatePaths.nameCollisions(existing,writes,removes).ifEmpty {return null}
        return PackUpdateError("NAME_COLLISION","PRECHECK",PackDiagnostics.title("NAME_COLLISION"),PackDiagnostics.sanitize("기존 파일과 팩 파일의 이름이 대소문자만 다릅니다: ${found.take(3).joinToString {(old,new)->"$old ↔ $new"}}${if(found.size>3)" 외 ${found.size-3}개" else ""}. 기존 파일이 백업 없이 덮어써질 수 있어 적용하지 않았습니다."),found.first().first,
            "기존 파일의 이름을 팩과 똑같이 바꾸거나 다른 곳으로 옮긴 뒤 mrpack을 다시 업로드하세요.",correlationId=correlationId)
    }
    /** Intentional restriction: an existing server is only updated with a pack of the same Minecraft version and loader type. */
    private fun compatibility(instance:Instance,plan:PackPlan) {
        if(plan.loader==instance.loader && plan.minecraft==instance.minecraft)return
        val versions="현재 서버 ${instance.loader} ${instance.loaderVersion} · Minecraft ${instance.minecraft}, 팩 ${plan.loader} ${plan.loaderVersion} · Minecraft ${plan.minecraft}"
        val older=plan.loader==instance.loader && runCatching {RuntimeUpdate.compareMinecraft(plan.minecraft,instance.minecraft)<0}.getOrDefault(false)
        val hint=when {
            plan.loader!=instance.loader -> "로더 종류가 다른 팩은 기존 서버에 적용할 수 없습니다. 'mrpack 가져오기'로 새 서버를 만들어 사용하세요."
            older -> "Minecraft 다운그레이드는 월드 손상 위험 때문에 지원하지 않습니다. 서버 버전(${instance.minecraft})과 같은 팩을 받으세요."
            else -> "기존 서버 업데이트는 Minecraft 버전을 바꾸지 않습니다. 같은 버전(${instance.minecraft}) 팩을 받거나, 버전을 올리려면 ① 월드 백업 ② 'mrpack 가져오기'로 새 서버에서 먼저 시험 ③ 서버 설정 > 버전 변경으로 ${plan.minecraft}·${plan.loader} ${plan.loaderVersion}로 변경한 뒤 이 팩을 다시 업로드하세요. 월드 변환은 되돌릴 수 없습니다."
        }
        throw PackStepException("VERSION_MISMATCH","COMPATIBILITY","$versions. 기존 서버 업데이트는 같은 Minecraft 버전·로더 종류의 팩만 지원합니다.",hint=hint,status=400)
    }
    private fun update(id:String,token:String,change:(Prepared)->Prepared) {prepared.computeIfPresent(id) {_,job->if(job.status.token==token)change(job) else job}}
    @Synchronized fun preview(id:String,input:InputStream):PackUpdateStatus {
        val instance=manager.instance(id).copy()
        check(prepared[id]?.status?.phase !in setOf("PREPARING","APPLYING")) {"팩 업데이트 작업 중입니다"}
        val token=UUID.randomUUID().toString();val dir=directory.resolve(token);dir.createDirectories()
        val correlation=PackDiagnostics.correlation(token);val started=now()
        prepared.remove(id) // a rejected replacement upload must not leave the previous pack selectable
        var step="UPLOAD"
        val plan=try {
            input.use {PackFormat.copyBounded(it,dir.resolve("pack.mrpack"),PackFormat.MAX_FILE)}
            step="INSPECT";val plan=PackFormat.inspect(dir.resolve("pack.mrpack"))
            step="COMPATIBILITY";compatibility(instance,plan);plan
        } catch(e:Exception){
            dir.toFile().deleteRecursively()
            val error=PackDiagnostics.error(e,step,correlation).let {if(it.code=="UNKNOWN" && step in setOf("UPLOAD","INSPECT"))it.copy(code="PACK_INVALID",title=PackDiagnostics.title("PACK_INVALID")) else it}
            prepared[id]=Prepared(PackUpdateStatus(token,"FAILED","${error.title}: ${error.detail}",step=step,error=error,correlationId=correlation,startedAt=started,updatedAt=now()),dir)
            runCatching {manager.runtime(id).event("error","mrpack 업데이트 미리보기 실패 [$correlation] ${error.code}: ${error.detail}")}
            throw e as? PackStepException ?: PackStepException(error.code,step,error.detail,hint=error.hint,status=400,cause=e)
        }
        val initial=PackUpdateStatus(token,"PREPARING","팩 파일과 서버 변경 내역을 확인합니다",step="DOWNLOAD",correlationId=correlation,startedAt=started,updatedAt=now())
        prepared[id]=Prepared(initial,dir,runner=instance.runnerId)
        executor.submit {
            var stage="DOWNLOAD"
            fun progress(message:String,done:Int=0,total:Int=0)=update(id,token) {it.copy(status=it.status.copy(message=message,step=stage,completed=done,total=total,updatedAt=now()))}
            try {
                val staged=dir.resolve("stage");staged.createDirectories()
                plan.files.forEachIndexed {index,file->
                    if(PackUpdatePaths.allowed(file.path))importer.downloadVerified(file,staged.resolve(file.path))
                    progress("파일 검증 ${index+1}/${plan.files.size}: ${file.path}",index+1,plan.files.size)
                }
                // Extract only permitted overrides; worlds and server properties never enter the stage.
                stage="STAGE";progress("팩 내부 파일을 확인합니다")
                val replaced=mutableSetOf<String>()
                java.util.zip.ZipFile(dir.resolve("pack.mrpack").toFile()).use {zip->for(prefix in listOf("overrides/","server-overrides/"))zip.entries().asSequence().filter {!it.isDirectory && it.name.startsWith(prefix)}.forEach {entry->
                    val path=PackFormat.relative(entry.name.removePrefix(prefix))
                    if(PackUpdatePaths.allowed(path)){zip.getInputStream(entry).use {PackFormat.copyBounded(it,staged.resolve(path),PackFormat.MAX_FILE)};replaced+=path}
                }}
                val warnings=mutableListOf<String>()
                val excluded=ClientModFilter.candidates(staged,plan,replaced,{catalog.lookup(dir.resolve("sources.json"),it,true)},warnings::add).map {staged.relativize(it).toString()}.sorted()
                val incoming=Files.walk(staged).use {paths->paths.filter {it.isRegularFile()}.map {staged.relativize(it).toString()}.toList()}.sorted()
                stage="SCAN";progress("서버의 mods·config 파일을 확인합니다")
                val ws=workspace(id);val existing=snapshot(ws)
                val currentMods=existing.keys.filter(PackUpdatePaths::mod)
                stage="IDENTIFY"
                val incomingIds=incoming.filter(PackUpdatePaths::mod).associateWith {ModIdentity.local(staged.resolve(it))}
                // A server file is also kept when the pack's file of the same name is an excluded client-only mod.
                val candidates=currentMods.filter {it !in incomingIds || it in excluded}
                val existingIds=candidates.mapIndexed {index,path->progress("모드 ID 확인 ${index+1}/${candidates.size}: $path",index+1,candidates.size);path to ws.identity(path)}.toMap()
                val superseded=PackUpdatePaths.conflicts(existingIds,incomingIds,warnings::add)
                val heldBack=PackUpdatePaths.heldBack(currentMods,existingIds,incomingIds,warnings::add)
                val unidentified=existingIds.filter {(p,i)->PackUpdatePaths.enabledMod(p) && !i.known}.keys.sorted()
                if(unidentified.isNotEmpty())warnings+="모드 ID를 확인할 수 없는 기존 파일 ${unidentified.size}개는 병합 방식에서 그대로 유지합니다: ${unidentified.take(8).joinToString {it.removePrefix("mods/")}}${if(unidentified.size>8)" 외" else ""}"
                val ignored=(plan.files.map {it.path}+plan.overrides.map {it.substringAfter('/')}).filterNot(PackUpdatePaths::allowed).distinct()
                if(instance.loaderVersion!=plan.loaderVersion)warnings+="팩은 ${plan.loader} ${plan.loaderVersion}, 현재 서버는 ${instance.loaderVersion}입니다. 이 작업은 로더를 바꾸지 않습니다. 팩 모드가 더 높은 로더를 요구하면 시작에 실패할 수 있으니 서버 설정 > 버전 변경에서 로더를 ${plan.loaderVersion}로 맞추세요."
                val server="${instance.loader} ${instance.loaderVersion} · Minecraft ${instance.minecraft}"
                val diff=PackUpdatePlan(plan,currentMods,incoming.filter(PackUpdatePaths::mod),incoming.filter {it.startsWith("config/")},excluded,ignored,warnings,superseded,unidentified,server,blocker(id,correlation),heldBack).let {full->
                    full.copy(warnings=full.warnings+PackUpdatePaths.overlaps(full,PackUpdateRequest(token,"merge")).filter {it.missing.isNotEmpty()}.map {"${it.describe()} 자동으로 교체하지 않습니다."})
                }
                prepared[id]=Prepared(initial.copy(phase="READY",message="업데이트 방법을 선택하세요",plan=diff,step=null,updatedAt=now()),dir,existing,instance.runnerId)
            } catch(e:Exception){
                val error=PackDiagnostics.error(e,stage,correlation)
                update(id,token) {it.copy(status=initial.copy(phase="FAILED",message="${error.title}: ${error.detail}",step=stage,error=error,updatedAt=now()))}
                runCatching {manager.runtime(id).event("error","mrpack 업데이트 미리보기 실패 [$correlation] ${error.step} ${error.code}: ${error.detail}")}
            }
        }
        return initial
    }
    fun status(id:String):PackUpdateStatus? {manager.instance(id);return prepared[id]?.status}
    @Synchronized fun apply(id:String,req:PackUpdateRequest):PackUpdateStatus {
        val job=prepared[id] ?: throw PackStepException("PREVIEW_EXPIRED","PRECHECK","팩을 먼저 업로드하세요")
        if(job.status.token!=req.token || job.status.phase!="READY")throw PackStepException("PREVIEW_EXPIRED","PRECHECK","업데이트 미리보기를 다시 확인하세요 (현재 단계: ${job.status.phase})")
        val plan=job.status.plan!!;val (writes,removes)=PackUpdatePaths.changes(plan,req)
        if(writes.isEmpty() && removes.isEmpty())throw PackStepException("NOTHING_TO_CHANGE","PRECHECK","변경할 파일이 없습니다")
        val correlation=job.status.correlationId ?: PackDiagnostics.correlation(req.token)
        // Refuse before any change and keep the READY preview, so the user can fix the state and retry without re-uploading.
        (blocker(id,correlation) ?: partialOverlap(plan,req,correlation) ?: nameCollision(job.expected.keys,writes,removes,correlation))?.let {error->
            prepared[id]=job.copy(status=job.status.copy(error=error,message="${error.title}: ${error.detail}",updatedAt=now()))
            throw PackStepException(error.code,"PRECHECK",error.detail,file=error.file,hint=error.hint)
        }
        val applying=job.status.copy(phase="APPLYING",message="원본 백업 후 업데이트합니다",completed=0,total=(writes+removes).size,step="PRECHECK",error=null,updatedAt=now())
        prepared[id]=job.copy(status=applying)
        executor.submit {
            val marker=manager.root.resolve(id).resolve("import.pending")
            var step="PRECHECK"
            fun progress(message:String,done:Int=0,total:Int=applying.total)=update(id,req.token) {it.copy(status=applying.copy(message=message,step=step,completed=done,total=total,updatedAt=now()))}
            try {
                manager.withRemoteFiles(id,write=remote.remote(id),stopped=true) {
                    blocker(id,correlation,holdingFiles=true)?.let {throw PackStepException(it.code,"PRECHECK",it.detail)}
                    if(manager.instance(id).runnerId!=job.runner)throw PackStepException("RUNNER_CHANGED","PRECHECK","미리보기 후 서버 실행기가 변경되었습니다. mrpack을 다시 업로드하세요")
                    step="SCAN";progress("서버 파일이 미리보기와 같은지 확인합니다")
                    val ws=workspace(id);val current=snapshot(ws)
                    if(current!=job.expected) {
                        val changed=(current.keys+job.expected.keys).filter {current[it]!=job.expected[it]}.sorted()
                        throw PackStepException("FILE_CHANGED","SCAN","미리보기 후 모드·설정 파일이 변경되었습니다: ${changed.take(5).joinToString()}${if(changed.size>5)" 외 ${changed.size-5}개" else ""}",file=changed.firstOrNull())
                    }
                    if(marker.exists())throw PackStepException("SERVER_BUSY","PRECHECK","다른 가져오기·모드 작업이 진행 중입니다")
                    job.dir.resolve("update.json").writeText(com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().writeValueAsString(mapOf("instanceId" to id,"correlationId" to correlation,"request" to req,"writes" to writes,"removes" to removes,"original" to job.expected,"startedAt" to now())))
                    marker.writeText("pack-update:${req.token}")
                    try {
                        PackUpdateTransaction.apply(ws,job.dir.resolve("stage"),job.dir.resolve("backup"),job.expected,writes,removes,{done,total->progress("파일 반영 중",done,total)}) {step=it;progress(if(it=="BACKUP")"변경할 원본을 백업합니다" else "파일 반영 중")}
                        marker.deleteExisting()
                    } catch(e:Exception){if(e !is PackRollbackFailed)marker.deleteIfExists();throw e}
                    manager.runtime(id).event("system","mrpack 업데이트 완료 [$correlation]: ${plan.pack.name} ${plan.pack.version}. 추가·교체 ${writes.size}개, 삭제 ${removes.size}개. 월드·데이터 보존, config ${if(req.overwriteConfig)"덮어쓰기" else "보존"}.")
                }
                step="REFRESH"
                val refresh=runCatching {mods.refresh(id)}
                update(id,req.token) {it.copy(status=applying.copy(phase="COMPLETE",message="업데이트 완료 · 월드와 데이터 보존 · 원본 백업: ${relativeBackup(req.token)} (관리 서버 데이터 폴더 기준)${if(refresh.isFailure)" · 모드 목록 새로고침을 다시 실행하세요" else ""}",completed=applying.total,step=null,updatedAt=now(),backup=relativeBackup(req.token)))}
            } catch(e:Exception){
                val failed=generateSequence<Throwable>(e) {it.cause}.take(6).firstNotNullOfOrNull {it as? PackApplyFailed}
                val error=PackDiagnostics.error(e,step,correlation,failed?.rollback ?: "NOT_STARTED",failed?.unrestored.orEmpty(),failed?.path).let {
                    when(failed?.rollback) {
                        "FAILED" -> it.copy(hint="서버 시작을 막았습니다. 원본 백업 ${relativeBackup(req.token)}(관리 서버 데이터 폴더 기준)에서 복구하지 못한 파일을 되돌린 뒤 관리자에게 오류 ID ${correlation}를 전달하세요. ${it.hint.orEmpty()}".trim())
                        "RESTORED" -> it.copy(hint="변경한 파일은 모두 원래대로 되돌렸습니다. ${it.hint.orEmpty()}".trim())
                        else -> it
                    }
                }
                update(id,req.token) {it.copy(status=applying.copy(phase="FAILED",message="${error.title}: ${error.detail}",step=error.step,error=error,updatedAt=now(),backup=if(failed!=null)relativeBackup(req.token) else null))}
                runCatching {manager.runtime(id).event("error","mrpack 업데이트 실패 [$correlation] ${error.step} ${error.code}${error.file?.let {" ($it)"} ?: ""}: ${error.detail} · 복구: ${error.rollback}")}
            }
        }
        return applying
    }
    @Scheduled(fixedDelay=3600000) @Synchronized fun cleanup() {
        if(!directory.exists())return
        val active=prepared.values.filter {it.status.phase in setOf("PREPARING","APPLYING","READY")}.map {it.dir}.toSet()
        directory.listDirectoryEntries().filter {it.isDirectory(LinkOption.NOFOLLOW_LINKS) && it !in active && Files.getLastModifiedTime(it).toMillis()<System.currentTimeMillis()-86400000}.forEach {dir->
            // The backup of an applied update stays, but the pack and its unpacked copy are only needed while it is applied.
            if(!dir.resolve("backup").exists())dir.deleteTree() else if(!needsRepair(dir))listOf("pack.mrpack","stage","sources.json").forEach {dir.resolve(it).deleteTree()}
        }
    }
    /** An update that was cut off or could not be rolled back still holds its marker at the server; its files are needed to repair that server. */
    private fun needsRepair(dir:Path):Boolean = runCatching {
        val id=com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().readTree(dir.resolve("update.json").readText()).path("instanceId").asText()
        val marker=manager.root.resolve(id).resolve("import.pending")
        id.isEmpty() || marker.exists() && marker.readText().trim()=="pack-update:${dir.name}"
    }.getOrDefault(true)
    @PreDestroy fun close(){executor.shutdownNow()}
}

@RestController
@RequestMapping("/api/instances/{id}/pack-update")
class PackUpdateApi(private val updates:PackUpdates) {
    @PostMapping("/preview") fun preview(@PathVariable id:String,@RequestParam file:MultipartFile):PackUpdateStatus {
        if(file.originalFilename?.endsWith(".mrpack",true)!=true)throw PackStepException("PACK_INVALID","UPLOAD",".mrpack 파일을 선택하세요",status=400)
        return updates.preview(id,file.inputStream)
    }
    @GetMapping fun status(@PathVariable id:String)=updates.status(id)
    @PostMapping fun apply(@PathVariable id:String,@RequestBody request:PackUpdateRequest)=updates.apply(id,request)
    /** Keeps the reason code and step through HTTP so the dialog can show more than a generic message. */
    @ExceptionHandler(PackStepException::class)
    fun failed(e:PackStepException)=ResponseEntity.status(e.status).body(mapOf("message" to PackDiagnostics.sanitize(e.message),"code" to e.code,"step" to e.step,"hint" to e.hint?.let {PackDiagnostics.sanitize(it)}))
}
