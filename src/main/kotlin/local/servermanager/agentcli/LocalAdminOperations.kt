package local.servermanager

import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The part of `sm-agent local` that reads more, cuts access and makes new servers. The owner is already verified by [LocalAdminCommands].
 * Every rule about servers, runners and imports stays in the services the web UI uses; this class only checks, asks and explains.
 */
@Service
class LocalAdminOperations(private val manager:ServerManager,private val accounts:AuthStore,private val store:AgentCredentialStore,private val audit:AuditLog,
    private val logs:SystemLogs,private val runners:RunnerRegistry,private val relay:DirectRelayService,private val ssh:SupportSshGateway,
    private val transfers:RunnerTransferApi,private val network:GameNetwork,private val jobs:LocalAdminJobs) {
    internal var javas=JavaRuntimes(Path.of(System.getProperty("java.home"),"bin","java"))
    internal var lookupSeconds=15L
    private val lookups=Executors.newFixedThreadPool(4) {Thread(it,"local-admin-lookup").apply {isDaemon=true}}
    private val log=org.slf4j.LoggerFactory.getLogger(javaClass)
    private val identifier=Regex("[A-Za-z0-9-]{1,64}")

    /** Null for a command this class does not know. */
    internal fun execute(dir:Path,user:Account,op:String,o:LocalOptions,mutate:(String,(Account)->Any)->Any):Any? = try {run(dir,user,op,o,mutate)}
        catch(e:LocalAdminError) {throw e}
        catch(e:ResponseStatusException) {throw LocalAdminError(if(e.statusCode.value()==404)"not_found" else "conflict",e.reason ?: "요청을 처리할 수 없습니다",if(e.statusCode.value()==404)AgentCli.NOT_FOUND else AgentCli.INVALID)}
        catch(e:IllegalStateException) {throw LocalAdminError("conflict",e.message ?: "지금은 처리할 수 없습니다")}
        catch(e:IllegalArgumentException) {throw LocalAdminError("invalid_request",e.message ?: "요청을 확인하세요")}
        catch(e:java.io.IOException) {throw LocalAdminError("io_error","파일을 처리하지 못했습니다: ${e.javaClass.simpleName}",AgentCli.FAILURE)}
        catch(e:RuntimeException) {
            // Without this an unexpected fault would look like a refused request. The message may hold private values, so only its place is kept.
            log.error("Local admin command {} failed: {} at {}",op,e.javaClass.name,e.stackTrace.firstOrNull {it.className.startsWith("local.")})
            throw LocalAdminError("internal_error","처리하지 못했습니다. `sm-agent local system-logs`에서 이유를 확인하세요",AgentCli.FAILURE)
        }

    private fun run(dir:Path,user:Account,op:String,o:LocalOptions,mutate:(String,(Account)->Any)->Any):Any? = when(op) {
        "audit"->{val limit=limited(o,50,300);o.done();audit.recent().take(limit)}
        "system-logs"->{
            val after=o.number("after") ?: 0;val limit=limited(o,100,500);val level=o.optional("level") ?: "ALL";o.done()
            logs.buffer.page(after.toLong(),limit,level)
        }
        "transfer-alerts"->{o.done();transfers.ownerRecoveryAlerts()}
        "capacity"->{o.done();capacity()}
        "versions"->{
            val loader=o.need("loader");val minecraft=o.optional("minecraft");o.done()
            require(loader in Launchers.types) {"--loader 는 ${Launchers.types.joinToString(", ")} 중 하나입니다"}
            lookup {if(minecraft==null)manager.minecraftVersions(loader) else manager.versionCatalog(false,loader,minecraft)}.getOrElse {
                if(it is IllegalArgumentException)throw it
                throw LocalAdminError("catalog_unavailable","공식 버전 목록을 가져오지 못했습니다. 잠시 후 다시 시도하세요",AgentCli.UNAVAILABLE)
            }
        }
        "logs"->{
            val id=server(o,user,false);val limit=limited(o,100,500);val after=o.number("after");o.done()
            require(after==null || after>=0) {"--after 는 0 이상입니다"}
            AgentLogs.page(manager,id,limit,after?.toLong())
        }
        "runner"->{val id=runner(o,user);o.done();runnerDetail(user,id)}
        "jobs"->{o.done();mapOf("jobs" to jobs.list(user.id))}
        "job"->{
            val id=o.need("id");val log=o.number("log");o.done()
            val job=jobs.find(user.id,id)
            linkedMapOf<String,Any>("job" to jobs.view(job)).also {if(log!=null)it["events"]=jobs.events(job,log)}
        }

        "revoke-all"->{
            require(o.need("confirm")=="yes") {"--confirm yes가 필요합니다"};o.done()
            mutate("revoke-all") {mapOf("revoked" to store.revokeAll(it.id))}
        }
        "runner-disallow"->{
            val runner=runner(o,user);val id=server(o,user,false);o.done()
            mutate("runner-disallow runner=$runner instance=$id") {runners.allow(it.id,runner,id,false);mapOf("runner" to runnerDetail(it,runner))}
        }
        "runner-revoke"->{
            val runner=runner(o,user);val confirm=o.need("confirm");o.done()
            if(runners.device(runner)?.name!=confirm)throw LocalAdminError("confirm_mismatch","--confirm 이 실행기 이름과 다릅니다")
            mutate("runner-revoke runner=$runner") {runners.revoke(it.id,runner);mapOf("revoked" to runner)}
        }
        "relay-cut"->{
            val runner=runner(o,user);o.done()
            mutate("relay-cut runner=$runner") {linkedMapOf("impactedStreams" to relay.core.cut(runner),"until" to "관리 앱을 재시작하거나 중계 설정을 저장할 때까지")}
        }
        "ssh-close"->{val runner=runner(o,user);o.done();mutate("ssh-close runner=$runner") {ssh.stop(runner);mapOf("temporary" to ssh.status(runner))}}
        "ssh-revoke"->{val runner=runner(o,user);o.done();mutate("ssh-revoke runner=$runner") {ssh.revokeStanding(runner,it.id);mapOf("standing" to ssh.standingStatus(runner))}}

        "assign"->{
            val id=server(o,user,true);val target=o.need("runner").takeIf {it!="none"};o.done()
            if(target!=null && !runners.canAssign(user.id,id,target))throw LocalAdminError("runner_not_allowed","이 서버를 허용한 실행기가 아닙니다. 새 허용은 웹에서 패스키로 하세요",AgentCli.FORBIDDEN)
            mutate("assign instance=$id runner=${target ?: "none"}") {
                val i=manager.assignRunner(id,target)["config"] as Instance
                mapOf("instance" to linkedMapOf("id" to i.id,"name" to i.name,"runnerId" to i.runnerId,"port" to i.port))
            }
        }

        "create"->create(o,mutate)
        "import-archive"->importArchive(dir,o,mutate)
        "import-pack"->importPack(dir,o,mutate)
        "install"->{val id=server(o,user,true);o.done();mutate("install instance=$id") {mapOf("job" to jobs.view(jobs.install(it,id)))}}
        "job-cancel"->{val id=job(o);o.done();mutate("job-cancel $id") {linkedMapOf("cancelRequested" to true,"job" to jobs.view(jobs.cancel(it.id,id)))}}
        "job-discard"->{val id=job(o);val confirm=o.need("confirm");o.done();mutate("job-discard $id") {mapOf("job" to jobs.view(jobs.discard(it.id,id,confirm)))}}
        else->null
    }

    private fun limited(o:LocalOptions,default:Int,max:Int):Int {
        val n=o.number("limit") ?: default
        require(n in 1..max) {"--limit 은(는) 1~${max}입니다"}
        return n
    }
    private fun job(o:LocalOptions)=o.need("id").also {if(!identifier.matches(it))throw LocalAdminError("not_found","작업을 찾을 수 없습니다",AgentCli.NOT_FOUND)}
    private fun server(o:LocalOptions,user:Account,write:Boolean):String {
        val id=o.need("id")
        if(!identifier.matches(id) || manager.list().none {(it["config"] as Instance).id==id})throw LocalAdminError("not_found","서버를 찾을 수 없습니다",AgentCli.NOT_FOUND)
        if(!accounts.allowed(user.id,id,write))denied()
        return id
    }
    private fun runner(o:LocalOptions,user:Account):String {
        val id=o.need("runner")
        if(runners.views(user.id).none {it.id==id})throw LocalAdminError("not_found","실행기를 찾을 수 없습니다",AgentCli.NOT_FOUND)
        return id
    }
    private fun runnerDetail(user:Account,id:String):Map<String,Any?> {
        val view=runners.views(user.id).firstOrNull {it.id==id} ?: throw LocalAdminError("not_found","실행기를 찾을 수 없습니다",AgentCli.NOT_FOUND)
        val report=runCatching {relay.core.diagnostics(id)}.getOrNull()
        return linkedMapOf("id" to view.id,"name" to view.name,"platform" to view.platform,"version" to view.version,"enabled" to view.enabled,"online" to view.online,"lastSeen" to view.lastSeen,
            "registeredBy" to view.registeredByName,"allowedInstanceIds" to view.allowedInstanceIds.sorted(),
            "assignedInstances" to manager.list().filter {(it["config"] as Instance).runnerId==id}.map {linkedMapOf("id" to (it["config"] as Instance).id,"state" to it["state"],"running" to (it["pid"]!=null))},
            "update" to view.update,"relay" to report,"supportSsh" to linkedMapOf("temporary" to ssh.status(id)["stage"],"standing" to ssh.standingStatus(id)["stage"]))
    }
    private fun capacity():Map<String,Any?> = linkedMapOf("memory" to manager.capacity(),"diskFreeBytes" to free(),
        "javas" to javas.list().map {linkedMapOf("major" to it.major,"version" to it.version,"vendor" to it.vendor,"default" to it.bundled)},
        "sharedRelay" to network.config().enabled,"nextFreePort" to jobs.freePort(),
        "createLimit" to linkedMapOf("running" to LocalAdminJobs.MAX_RUNNING,"perDay" to LocalAdminJobs.MAX_DAILY,"blocked" to jobs.blocked()))
    private fun free()=Files.getFileStore(manager.root).usableSpace

    /** The socket answers within 30 seconds, while an official catalogue may take minutes to fail. */
    private fun <T> lookup(block:()->T):Result<T> = try {Result.success(lookups.submit<T> {block()}.get(lookupSeconds,TimeUnit.SECONDS))}
        catch(e:java.util.concurrent.ExecutionException) {Result.failure(e.cause ?: e)} catch(e:Exception) {Result.failure(e)}

    // ---- new servers

    /** [ok] null is a warning: it does not stop the request, because the installer or start checks it again. */
    private class Checks {
        val rows=mutableListOf<Map<String,Any?>>()
        val ok get()=rows.none {it["ok"]==false}
        fun add(name:String,ok:Boolean?,detail:String) {rows+=linkedMapOf("check" to name,"ok" to ok,"detail" to detail)}
    }
    private class Target(val name:String,val loader:String?,val minecraft:String?,val version:String?,val port:Int?,val memoryMb:Int,val java:Int?)
    private class Planned(val java:JavaRuntime?,val requiredJava:Int?)

    /** An archive may bring a working server of a build that is no longer listed, so [official] is only required where the installer runs. */
    private fun check(c:Checks,t:Target,bytes:Long,official:Boolean=true):Planned {
        c.add("name",t.name.length in 1..80 && t.name.none {it.isISOControl()},"이름 '${t.name.take(80)}' · 1~80자")
        c.add("name_unused",!jobs.nameTaken(t.name),"같은 이름의 서버나 진행 중인 작업이 없어야 합니다")
        val known=t.loader!=null && t.minecraft!=null && t.version!=null
        val valid=known && runCatching {Launchers.validate(t.loader!!,t.minecraft!!,t.version!!)}.onFailure {c.add("version",false,it.message ?: "버전을 확인하세요")}.isSuccess
        if(!known)c.add("version",false,"서버 종류와 버전을 알 수 없습니다. --loader, --minecraft, --loader-version을 지정하세요")
        var required:Int?=null
        if(valid) {
            val listing=lookup {manager.versionCatalog(false,t.loader!!,t.minecraft!!)}.getOrNull()
            val listed=listing?.versions?.contains(t.version)
            c.add("version",if(listed==false && !official)null else listed,"${t.loader} ${t.version} · Minecraft ${t.minecraft}"+when(listed) {true->"";false->" · 공식 목록에 없습니다";null->" · 공식 목록을 확인하지 못했습니다. 설치할 때 다시 확인합니다"})
            required=lookup {manager.requiredJava(t.minecraft!!)}.getOrNull()?.takeIf {it in 8..99}
        }
        val used=manager.list().map {it["config"] as Instance}.filter {!network.config().enabled || it.runnerId==null}.map {it.port}
        if(t.port==null)c.add("port",true,"빈 포트를 자동으로 고릅니다. 지금은 ${jobs.freePort()}")
        else c.add("port",t.port in 1024..65535 && t.port !in used,"포트 ${t.port} · 1024~65535이고 다른 서버와 겹치지 않아야 합니다")
        val memory=manager.capacity()
        c.add("memory",t.memoryMb.toLong() in 512L..memory.maxHeapMb,"최대 메모리 ${t.memoryMb} MiB · 허용 512~${memory.maxHeapMb} MiB")
        val installed=javas.list()
        val chosen=if(t.java!=null)installed.firstOrNull {it.major==t.java} else runCatching {javas.select(required ?: 21,null)}.getOrNull()
        c.add("java",when {chosen==null->false;required==null->null;else->chosen.major>=required},
            "필요 ${required?.let {"Java $it 이상"} ?: "버전을 확인하지 못함"} · 선택 ${chosen?.let {"Java ${it.major}"} ?: "없음"} · 설치됨 ${installed.map {it.major}.distinct().sorted().joinToString()}")
        c.add("disk",free()>=bytes+RESERVE,"필요 약 ${(bytes+RESERVE)/MIB} MiB · 여유 ${free()/MIB} MiB")
        val blocked=jobs.blocked()
        c.add("limit",blocked==null,blocked ?: "동시 ${LocalAdminJobs.MAX_RUNNING}개, 24시간 ${LocalAdminJobs.MAX_DAILY}개까지")
        return Planned(chosen,required)
    }
    /** Shows the plan, or stops here unless every check passed and the caller gave the consent the plan asks for. */
    private fun plan(c:Checks,proposal:Map<String,Any?>,planOnly:Boolean,consents:List<Pair<String,Boolean>>):Map<String,Any?>? {
        val missing=consents.filter {!it.second}.map {it.first}
        val plan=linkedMapOf("executed" to false,"ok" to c.ok,"proposal" to proposal,"checks" to c.rows,"requires" to missing)
        if(!c.ok)throw LocalAdminError("plan_failed",c.rows.filter {it["ok"]==false}.joinToString(" / ") {"${it["check"]}: ${it["detail"]}"}.take(500),data=plan)
        if(planOnly)return plan
        if(missing.isNotEmpty())throw LocalAdminError(if("--accept-eula" in missing)"eula_required" else "consent_required","실제 실행에는 ${missing.joinToString(", ")} 이(가) 필요합니다. --plan으로 먼저 확인할 수 있습니다",data=plan)
        return null
    }
    private fun describe(action:String,t:Target,p:Planned)=linkedMapOf<String,Any?>("action" to action,"name" to t.name,"loader" to t.loader,"minecraft" to t.minecraft,"loaderVersion" to t.version,
        "port" to (t.port ?: jobs.freePort()),"memoryMb" to t.memoryMb,"java" to p.java?.major,"runnerId" to null,"overwritesExisting" to false,"autoStart" to false)

    private fun create(o:LocalOptions,mutate:(String,(Account)->Any)->Any):Any {
        val planOnly=o.flag("plan");val eula=o.flag("accept-eula");val install=o.flag("install")
        val t=Target(o.need("name").trim(),o.need("loader"),o.need("minecraft"),o.need("loader-version"),o.number("port"),o.number("memory") ?: 2048,o.number("java"))
        o.done()
        val c=Checks();val p=check(c,t,if(install)1024*MIB else 0)
        plan(c,describe("create",t,p)+("install" to install),planOnly,listOf("--accept-eula" to eula))?.let {return it}
        return mutate("create name=${label(t.name)} ${t.loader} ${t.version} minecraft=${t.minecraft} install=$install eula=accepted") {owner->
            result(jobs.create(owner,CreateRequest(t.name,t.version!!,t.port ?: 25565,t.memoryMb,p.java!!.path,t.loader!!,t.minecraft!!),t.port,install))
        }
    }
    private fun importArchive(dir:Path,o:LocalOptions,mutate:(String,(Account)->Any)->Any):Any {
        val planOnly=o.flag("plan");val eula=o.flag("accept-eula");val install=o.flag("install");val sha=sha(o)
        val file=LocalStaging.input(dir,o.need("file"),"zip")
        val found=readable {ServerArchiveFormat.inspect(file,file.fileName.toString())}
        val loader=o.optional("loader");val minecraft=o.optional("minecraft");val version=o.optional("loader-version");val jar=o.optional("jar");val java=o.number("java")
        val t=Target((o.optional("name") ?: found.name).trim(),loader ?: found.loader,minecraft ?: found.minecraft,version ?: found.loaderVersion,o.number("port"),o.number("memory") ?: 2048,null)
        o.done()
        val c=Checks()
        c.add("archive",true,"파일 ${found.files}개 · 압축 해제 ${found.bytes/MIB} MiB")
        listOf(Triple("loader",loader,found.loader),Triple("minecraft",minecraft,found.minecraft),Triple("loader-version",version,found.loaderVersion)).filter {(_,given,seen)->given!=null && seen!=null && given!=seen}
            .forEach {(name,given,seen)->c.add("archive_$name",null,"ZIP에서는 $seen(으)로 보이지만 $given(으)로 지정했습니다")}
        val entry=jar ?: found.entryJar.takeIf {t.loader !in setOf("Forge","NeoForge")}
        if(jar!=null)c.add("jar",t.loader !in setOf("Forge","NeoForge") && jar in found.jars,"실행할 JAR $jar · ZIP에 있는 JAR ${found.jars.take(10).joinToString()}")
        val wanted=java ?: found.requiredJava
        if(wanted!=null)c.add("archive_java",wanted in Launchers.supportedJava,"이 서버에 필요한 Java $wanted · 가능 ${Launchers.supportedJava.joinToString()}")
        val p=check(c,t,file.toFile().length()+found.bytes,official=install)
        val required=wanted ?: p.requiredJava ?: 21
        val chosen=runCatching {javas.select(required,null)}.getOrNull()
        if(chosen==null)c.add("java",false,"Java $required 이상이 설치되어 있지 않습니다")
        plan(c,describe("import-archive",t,Planned(chosen,required))+mapOf("requiredJava" to required,"entryJar" to entry,"files" to found.files,"bytes" to found.bytes,"installIfMissing" to install,"warnings" to found.warnings),
            planOnly,listOf("--accept-eula" to eula,"--sha256" to (sha!=null)))?.let {return it}
        return mutate("import-archive file=${file.fileName} sha256=$sha name=${label(t.name)} ${t.loader} ${t.version} minecraft=${t.minecraft} eula=accepted") {owner->
            result(jobs.importArchive(owner,LocalImport(file,sha!!,t.name,t.port,t.memoryMb,chosen!!.path),t.loader!!,t.minecraft!!,t.version!!,entry,required,install))
        }
    }
    private fun importPack(dir:Path,o:LocalOptions,mutate:(String,(Account)->Any)->Any):Any {
        val planOnly=o.flag("plan");val eula=o.flag("accept-eula");val client=o.flag("include-client-mods");val sha=sha(o)
        val file=LocalStaging.input(dir,o.need("file"),"mrpack")
        val pack=readable {PackFormat.inspect(file)}
        val t=Target((o.optional("name") ?: pack.name).trim(),pack.loader,pack.minecraft,pack.loaderVersion,o.number("port"),o.number("memory") ?: 2048,o.number("java"))
        o.done()
        val size=pack.files.sumOf {it.fileSize}
        val c=Checks()
        c.add("pack",true,"${pack.name.take(80)} ${pack.version.take(40)} · 내려받을 파일 ${pack.files.size}개 ${size/MIB} MiB")
        val p=check(c,t,file.toFile().length()+2*size+1024*MIB)
        plan(c,describe("import-pack",t,p)+mapOf("pack" to pack.name.take(80),"packVersion" to pack.version.take(40),"files" to pack.files.size,"bytes" to size,"excludeClientOnly" to !client,"install" to true,"warnings" to pack.warnings),
            planOnly,listOf("--accept-eula" to eula,"--sha256" to (sha!=null)))?.let {return it}
        return mutate("import-pack file=${file.fileName} sha256=$sha name=${label(t.name)} ${t.loader} ${t.version} minecraft=${t.minecraft} eula=accepted") {owner->
            result(jobs.importPack(owner,LocalImport(file,sha!!,t.name,t.port,t.memoryMb,p.java!!.path),!client))
        }
    }
    private fun result(job:LocalJob)=mapOf("job" to jobs.view(job))
    /** Names are free text, so they must not be able to look like another field of the audit line. */
    private fun label(name:String)=name.replace(Regex("[\\s=]+"),"_").take(80)
    private fun sha(o:LocalOptions)=o.optional("sha256")?.also {require(it.matches(Regex("[A-Fa-f0-9]{64}"))) {"--sha256 은(는) 16진수 64자입니다"}}?.lowercase()
    private fun <T> readable(block:()->T):T = try {block()} catch(e:Exception) {throw LocalAdminError("invalid_archive",(e.message ?: "압축 파일을 읽을 수 없습니다").take(300))}
    @jakarta.annotation.PreDestroy fun close() {lookups.shutdownNow()}
    private companion object {const val MIB=1024L*1024;const val RESERVE=512*MIB}
}
