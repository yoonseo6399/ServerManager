package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository
import org.springframework.security.web.csrf.CsrfFilter
import org.springframework.web.bind.annotation.*
import org.springframework.web.filter.OncePerRequestFilter
import java.nio.file.Files
import java.time.Instant

/** Kill switch plus store, shared by the filter, the agent API and the owner's issuing endpoints. Off unless explicitly enabled. */
class AgentApiSettings(val enabled:Boolean)

class AgentApiException(val status:HttpStatus,val code:String,override val message:String):RuntimeException(message)

/**
 * Bearer-only authentication for /api/agent/v1. Session cookies are never consulted here, so a browser session cannot be
 * replayed as an agent and an agent token cannot reach any human endpoint. Every request, success or failure, is audited.
 */
class AgentTokenFilter(private val settings:AgentApiSettings,private val store:AgentCredentialStore,private val accounts:AuthStore,private val audit:AuditLog):OncePerRequestFilter() {
    private data class Bucket(var from:Long,var count:Int)
    private val failures=mutableMapOf<String,Bucket>()
    private val usage=mutableMapOf<String,Bucket>()
    @Synchronized private fun take(map:MutableMap<String,Bucket>,key:String,limit:Int):Boolean {
        val now=System.currentTimeMillis();map.entries.removeIf {now-it.value.from>60000}
        if(!map.containsKey(key) && map.size>=10000)return false
        val bucket=map.getOrPut(key) {Bucket(now,0)};return ++bucket.count<=limit
    }
    @Synchronized private fun blocked(key:String)=(failures[key]?.let {System.currentTimeMillis()-it.from<=60000 && it.count>=20}) ?: false
    override fun doFilterInternal(req:HttpServletRequest,res:HttpServletResponse,chain:FilterChain) {
        val client=req.getAttribute("sm.client")?.toString() ?: req.remoteAddr
        var actor="agent:unauthenticated"
        try {
            if(!settings.enabled) return reject(res,503,"agent_api_disabled","에이전트 API가 꺼져 있습니다. 소유자가 SERVER_MANAGER_AGENT_API_ENABLED=true로 켜야 합니다")
            if(req.getParameter("token")!=null || req.getParameter("access_token")!=null) return reject(res,400,"token_in_url","토큰을 URL에 넣지 마세요. Authorization 헤더만 사용합니다")
            if(blocked(client)) {res.setHeader("Retry-After","60");return reject(res,429,"rate_limited","인증 실패가 너무 많습니다. 1분 후 다시 시도하세요")}
            val header=req.getHeader("Authorization")
            if(header==null || !header.startsWith("Bearer ")) return reject(res,401,"missing_token","Authorization: Bearer <에이전트 토큰>이 필요합니다")
            val result=store.authenticate(header.removePrefix("Bearer "),accounts::account)
            val principal=result.principal
            if(principal==null) {take(failures,client,20);return reject(res,401,result.reason ?: "invalid_token",when(result.reason) {
                "expired"->"에이전트 자격 증명이 만료되었습니다. 소유자에게 새로 발급받으세요"
                "revoked"->"에이전트 자격 증명이 폐기되었습니다"
                "credential_owner_changed"->"발급한 소유자의 계정·세션 상태가 바뀌어 자격 증명이 무효화되었습니다"
                else->"유효하지 않은 에이전트 토큰입니다"})}
            actor="agent:${principal.id}"
            if(!take(usage,principal.id,120)) {res.setHeader("Retry-After","60");return reject(res,429,"rate_limited","요청이 너무 많습니다 (분당 120회)")}
            req.setAttribute(AgentApi.PRINCIPAL,principal)
            val context=SecurityContextHolder.createEmptyContext()
            context.authentication=UsernamePasswordAuthenticationToken.authenticated(actor,null,listOf(SimpleGrantedAuthority("ROLE_AGENT")))
            SecurityContextHolder.setContext(context)
            chain.doFilter(req,res)
        } finally {
            // Path only: no query string, body, headers or token is recorded.
            audit.append(actor,req.method+" "+req.requestURI.take(300),res.status,client)
        }
    }
    private fun reject(res:HttpServletResponse,status:Int,code:String,message:String) {
        res.status=status;res.contentType="application/json";res.characterEncoding="UTF-8";res.setHeader("Cache-Control","no-store")
        res.writer.write(jacksonObjectMapper().writeValueAsString(mapOf("error" to code,"message" to message)))
    }
}

@Configuration
class AgentApiConfig {
    @Bean fun agentApiSettings(@Value("\${server-manager.agent-api.enabled:false}") enabled:Boolean)=AgentApiSettings(enabled)
    @Bean fun agentCredentialStore(manager:ServerManager):AgentCredentialStore {
        val directory=manager.root.resolve("security/agent-cli")
        return try {AgentCredentialStore(directory)} catch(_:com.fasterxml.jackson.core.JacksonException) {
            // Without its records every token is refused, which is safe, and the manager itself still starts.
            DamagedSettings.setAside(directory.resolve("credentials.json"),"에이전트 접속 토큰");AgentCredentialStore(directory)
        }
    }
    /** Evaluated before the human chain. Stateless: no session is read or created, CSRF does not apply because no cookie is accepted. */
    @Bean @Order(Ordered.HIGHEST_PRECEDENCE)
    fun agentSecurity(http:HttpSecurity,settings:SecuritySettings,agent:AgentApiSettings,store:AgentCredentialStore,accounts:AuthStore,audit:AuditLog,manager:ServerManager):SecurityFilterChain {
        http.securityMatcher("/api/agent/v1/**")
        http.csrf {it.disable()}
        http.sessionManagement {it.sessionCreationPolicy(SessionCreationPolicy.STATELESS)}
        http.securityContext {it.securityContextRepository(RequestAttributeSecurityContextRepository())}
        http.requestCache {it.disable()};http.formLogin {it.disable()};http.httpBasic {it.disable()};http.logout {it.disable()};http.anonymous {it.disable()}
        http.exceptionHandling {it.authenticationEntryPoint {_,res,_->res.status=401;res.contentType="application/json";res.characterEncoding="UTF-8";res.writer.write("{\"error\":\"missing_token\",\"message\":\"에이전트 토큰이 필요합니다\"}")}
            it.accessDeniedHandler {_,res,_->res.status=403;res.contentType="application/json";res.characterEncoding="UTF-8";res.writer.write("{\"error\":\"forbidden\",\"message\":\"권한이 없습니다\"}")}}
        http.authorizeHttpRequests {it.anyRequest().hasRole("AGENT")}
        http.addFilterBefore(RequestGuard(settings,SecurityConfig.proxyToken(manager),audit),CsrfFilter::class.java)
        http.addFilterBefore(AgentTokenFilter(agent,store,accounts,audit),AnonymousAuthenticationFilter::class.java)
        return http.build()
    }
}

data class AgentArchiveSummary(val filename:String,val size:Long,val files:Int,val bytes:Long,val root:String="",
    val loader:String?=null,val minecraft:String?=null,val loaderVersion:String?=null,val entryJar:String?=null,val warnings:List<String> = emptyList())
data class AgentImportPlanRequest(val name:String,val loader:String,val minecraft:String,val loaderVersion:String,val runnerId:String?=null,
    val port:Int=25565,val memoryMb:Int=2048,val archive:AgentArchiveSummary?=null)

/** Read-only agent surface plus a dry-run import planner. There is deliberately no write, shell, file or console endpoint here. */
@RestController
@RequestMapping("/api/agent/v1")
class AgentApi(private val manager:ServerManager,private val accounts:AuthStore,private val runners:RunnerRegistry,private val relays:org.springframework.beans.factory.ObjectProvider<DirectRelayService>) {
    companion object {const val PRINCIPAL="sm.agent.principal"}
    private fun principal(req:HttpServletRequest)=req.getAttribute(PRINCIPAL) as? AgentPrincipal ?: throw AgentApiException(HttpStatus.UNAUTHORIZED,"missing_token","에이전트 토큰이 필요합니다")
    private fun scope(p:AgentPrincipal,scope:String) {if(!p.has(scope))throw AgentApiException(HttpStatus.FORBIDDEN,"missing_scope","이 자격 증명에는 '$scope' 권한이 없습니다")}
    private fun exists(id:String)=runCatching {manager.instance(id)}.isSuccess
    /** Allow-listed for the credential AND still visible to the owner who issued it AND existing. */
    private fun instanceAllowed(p:AgentPrincipal,id:String)=id in p.credential.instanceIds && exists(id) && accounts.allowed(p.creator.id,id,false)
    private fun requireInstance(p:AgentPrincipal,id:String) {
        // Same answer for "does not exist" and "not yours" so ids cannot be probed.
        if(!instanceAllowed(p,id))throw AgentApiException(HttpStatus.FORBIDDEN,"instance_not_permitted","이 자격 증명으로 접근할 수 없는 서버입니다")
    }
    private fun runnerView(p:AgentPrincipal,id:String)=if(id in p.credential.runnerIds) runners.views(p.creator.id).firstOrNull {it.id==id && runners.active(id)!=null} else null
    private fun summary(p:AgentPrincipal,row:Map<String,Any?>):Map<String,Any?> {
        val i=row["config"] as Instance
        val runner=i.runnerId?.let {if(runnerView(p,it)!=null)it else "hidden"}
        return linkedMapOf("id" to i.id,"name" to i.name,"loader" to i.loader,"minecraft" to i.minecraft,"loaderVersion" to i.loaderVersion,
            "state" to row["state"],"running" to (row["pid"]!=null),"port" to i.port,"memoryMb" to i.memoryMb,"runner" to (runner ?: "local"),
            "players" to (row["players"] as? PlayerSample)?.count)
    }

    @GetMapping("/whoami") fun whoami(req:HttpServletRequest):Map<String,Any?> {
        val p=principal(req);val c=p.credential
        return linkedMapOf("credentialId" to c.id,"name" to c.name,"scopes" to c.scopes,"expiresAt" to c.expiresAt,"noExpiry" to c.noExpiry,
            "instanceIds" to c.instanceIds.filter {instanceAllowed(p,it)},"runnerIds" to c.runnerIds.filter {runnerView(p,it)!=null},"readOnly" to (!p.has("discord:send") && !p.has("discord:dm-send")),"discord" to c.discord)
    }
    @GetMapping("/runners") fun runners(req:HttpServletRequest):List<Map<String,Any?>> {
        val p=principal(req);scope(p,AgentScopes.RUNNERS_READ)
        return p.credential.runnerIds.sorted().mapNotNull {runnerView(p,it)}.map {r->
            val assigned=p.credential.instanceIds.filter {instanceAllowed(p,it) && manager.instance(it).runnerId==r.id}.sorted()
            linkedMapOf("id" to r.id,"name" to r.name,"platform" to r.platform,"version" to r.version,"enabled" to r.enabled,"online" to r.online,"lastSeen" to r.lastSeen,
                "allowedInstanceIds" to r.allowedInstanceIds.filter {instanceAllowed(p,it)}.sorted(),
                "assignedInstances" to assigned.map {id->val row=manager.view(id);linkedMapOf("id" to id,"state" to row["state"],"running" to (row["pid"]!=null))},
                "relay" to relayDiagnostics(p,r.id),"update" to r.update)
        }
    }
    /**
     * Last relay report of an allow-listed runner, reduced to states and counts. Peer relay runners outside the allow-list are
     * shown only as "other"; free-text reasons go through the log redactor so addresses never leave.
     */
    private fun relayDiagnostics(p:AgentPrincipal,id:String):Map<String,Any?>? {
        val d=relays.ifAvailable?.core?.diagnostics(id) ?: return null
        fun peer(relayId:String)=if(relayId==id || runnerView(p,relayId)!=null)relayId else "other"
        return linkedMapOf("mode" to d.mode,"consent" to d.consent,"reportedAt" to d.reportedAt?.let {Instant.ofEpochMilli(it).toString()},"bindOk" to d.bindOk,"hostActive" to d.hostActive,
            "hub" to d.hub?.let {linkedMapOf("gameListening" to it.gameListening,"secureListening" to it.secureListening,"connectedAgents" to it.connectedAgents,"streams" to it.streams,
                "lastBindError" to it.lastBindError?.let(AgentLogRedactor::line),"rejects" to it.rejects.filterKeys {k->k.matches(Regex("[A-Za-z0-9_.-]{1,40}"))}.entries.take(20).associate {e->e.key to e.value})},
            "links" to d.links.take(20).map {linkedMapOf("relay" to peer(it.relayId),"state" to it.state,"reason" to it.reason?.let(AgentLogRedactor::line),"streams" to it.streams,
                "connectedAt" to it.connectedAt?.let {ms->Instant.ofEpochMilli(ms).toString()})})
    }
    @GetMapping("/instances") fun instances(req:HttpServletRequest):List<Map<String,Any?>> {
        val p=principal(req);scope(p,AgentScopes.INSTANCES_READ)
        return p.credential.instanceIds.filter {instanceAllowed(p,it)}.map {summary(p,manager.view(it))}.sortedBy {it["name"].toString()}
    }
    @GetMapping("/instances/{id}") fun instance(@PathVariable id:String,req:HttpServletRequest):Map<String,Any?> {
        val p=principal(req);scope(p,AgentScopes.INSTANCES_READ);requireInstance(p,id)
        val row=manager.view(id)
        return summary(p,row)+linkedMapOf("archiveImport" to (row["archiveImport"] as? ServerArchiveProgress)?.let {mapOf("phase" to it.phase,"files" to it.files,"totalFiles" to it.totalFiles)},
            "diagnosticActive" to row["diagnosticActive"],"backgroundSync" to row["backgroundSync"],"eulaAccepted" to row["eulaAccepted"],
            "fileTransfer" to transfer(row["fileTransfer"]),"folderImport" to transfer(row["folderImport"]))
    }
    /**
     * Read-only summary of the existing runner file-transfer/folder-import progress already shown in the web UI (same
     * instances:read scope and allow-list). The free-text failure message goes through the log redactor; no paths or routes.
     */
    private fun transfer(value:Any?):Map<String,Any?>? {
        val t=value as? FolderImportProgress ?: return null
        return linkedMapOf("phase" to t.phase,"direction" to t.direction,"step" to AgentLogRedactor.line(t.step).take(200),"stepNo" to t.stepNo,"stepTotal" to t.stepTotal,
            "files" to t.files,"totalFiles" to t.totalFiles,"bytes" to t.bytes,"totalBytes" to t.totalBytes,"message" to t.message.takeIf {it.isNotBlank()}?.let(AgentLogRedactor::line))
    }
    @GetMapping("/instances/{id}/logs") fun logs(@PathVariable id:String,@RequestParam(defaultValue="100") limit:Int,@RequestParam(required=false) after:Long?,req:HttpServletRequest):Map<String,Any?> {
        val p=principal(req);scope(p,AgentScopes.LOGS_READ);requireInstance(p,id)
        require(limit in 1..500) {"limit은 1~500입니다"};require(after==null || after>=0) {"after는 0 이상입니다"}
        val instance=manager.instance(id)
        val console=manager.profileDir(id).resolve("console.log")
        if(instance.runnerId==null && Files.isRegularFile(console,java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            val files=LogFiles(manager.profileDir(id))
            val total=files.window("console.log",1,1).total
            val from=if(after!=null)after+1 else maxOf(1L,total-limit+1)
            val window=if(total==0L || from>total)LogFiles.Window(emptyList(),total,0,0,null) else files.window("console.log",from,limit)
            return linkedMapOf("source" to "console.log","cursor" to "line","lines" to window.lines.map {mapOf("no" to it.no,"kind" to it.kind,"text" to AgentLogRedactor.line(it.text))},
                "next" to window.last.takeIf {it>0},"total" to total,"redacted" to true)
        }
        @Suppress("UNCHECKED_CAST")
        val events=(manager.eventPage(id,null,after,limit)["events"] as List<Event>).filter {it.kind!="input"}
        return linkedMapOf("source" to "events","cursor" to "seq","lines" to events.map {mapOf("no" to it.seq,"time" to it.time,"kind" to it.kind,"text" to AgentLogRedactor.line(it.text))},
            "next" to events.lastOrNull()?.seq,"redacted" to true)
    }

    /**
     * Dry run only. Nothing is uploaded, created, assigned or started; the response lists what an owner still has to approve.
     * A runner outside the credential's allow-list is rejected outright rather than reported as a failed check.
     */
    @PostMapping("/import-plan") fun importPlan(@RequestBody body:AgentImportPlanRequest,req:HttpServletRequest):Map<String,Any?> {
        val p=principal(req);scope(p,AgentScopes.IMPORT_PLAN)
        val runner=body.runnerId?.let {id->runnerView(p,id) ?: throw AgentApiException(HttpStatus.FORBIDDEN,"runner_not_permitted","이 자격 증명으로 사용할 수 없는 실행기입니다")}
        val checks=mutableListOf<Map<String,Any?>>()
        fun check(name:String,ok:Boolean,detail:String) {checks.add(linkedMapOf("check" to name,"ok" to ok,"detail" to detail))}
        val name=body.name.trim()
        check("name",name.isNotEmpty() && name.length<=80 && name.none {it.isISOControl()},"새 서버 이름 1~80자")
        // Never overwrite: an import always creates a new instance id, and a clashing display name is refused to avoid confusion.
        check("name_unused",manager.list().none {(it["config"] as Instance).name.equals(name,true)},"같은 이름의 기존 서버가 없어야 합니다")
        val launcher=runCatching {Launchers.validate(body.loader,body.minecraft,body.loaderVersion)}
        check("launcher",launcher.isSuccess,launcher.exceptionOrNull()?.message ?: "${body.loader} ${body.loaderVersion} · Minecraft ${body.minecraft}")
        check("port",body.port in 1024..65535 && body.port !in manager.configuredGamePorts(body.runnerId),"포트 ${body.port}이(가) 범위 안이고 같은 실행 컴퓨터의 다른 서버와 겹치지 않아야 합니다")
        check("memory",body.memoryMb in 512..262144,"최대 메모리 ${body.memoryMb} MiB")
        val archive=body.archive
        if(archive==null) check("archive",false,"ZIP 검사 결과가 필요합니다 (CLI는 로컬에서 ZIP을 검사해 요약만 보냅니다)")
        else {
            check("archive",archive.size in 1..ServerArchiveFormat.MAX_ARCHIVE && archive.files>0 && archive.bytes in 0..ServerArchiveFormat.MAX_TOTAL,"ZIP ${archive.size} B · 파일 ${archive.files}개")
            archive.loader?.let {check("archive_loader",it.equals(body.loader,true),"ZIP에서 감지한 로더 $it")}
            archive.minecraft?.let {check("archive_minecraft",it==body.minecraft,"ZIP에서 감지한 Minecraft $it")}
        }
        if(runner!=null) check("runner_online",runner.online,"실행기 ${runner.name} ${if(runner.online)"온라인" else "오프라인"}")
        val ok=checks.all {it["ok"]==true}
        val approvals=mutableListOf("소유자: 웹 화면에서 ZIP 업로드·미리보기·가져오기를 직접 실행 (새 서버 1개 생성)")
        if(runner!=null) {approvals+="소유자: 새 서버를 실행기 '${runner.name}'에 허용 (패스키 재인증)";approvals+="소유자 또는 서버 관리자: 실행기 배정"}
        approvals+="서버 시작은 자동으로 하지 않습니다. 확인 후 사람이 시작합니다"
        return linkedMapOf("dryRun" to true,"executed" to false,"ok" to ok,
            "proposal" to linkedMapOf("action" to "create_new_instance_from_zip","name" to name,"loader" to body.loader,"minecraft" to body.minecraft,"loaderVersion" to body.loaderVersion,
                "port" to body.port,"memoryMb" to body.memoryMb,"runnerId" to runner?.id,"overwritesExisting" to false,"autoStart" to false),
            "checks" to checks,"requiredApprovals" to approvals,"plannedAt" to Instant.now().toString())
    }
}

@RestControllerAdvice(assignableTypes=[AgentApi::class])
@Order(Ordered.HIGHEST_PRECEDENCE)
class AgentApiErrors {
    @ExceptionHandler(AgentApiException::class) fun agent(e:AgentApiException)=ResponseEntity.status(e.status).body(mapOf("error" to e.code,"message" to e.message))
    @ExceptionHandler(IllegalArgumentException::class) fun bad(e:IllegalArgumentException)=ResponseEntity.status(400).body(mapOf("error" to "invalid_request","message" to (e.message ?: "요청을 확인하세요")))
    @ExceptionHandler(IllegalStateException::class) fun conflict(e:IllegalStateException)=ResponseEntity.status(409).body(mapOf("error" to "conflict","message" to (e.message ?: "지금은 처리할 수 없습니다")))
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException::class) fun unreadable()=ResponseEntity.status(400).body(mapOf("error" to "invalid_request","message" to "JSON 본문을 확인하세요"))
}

data class AgentRevokeAll(val confirm:Boolean=false)

/**
 * Owner-only (via the admin path rule). Issuing needs a passkey check within 5 minutes; revoking never does.
 * The token appears only in the issuing response (no-store); there is no endpoint that returns it again.
 */
@RestController
@RequestMapping("/api/admin/agent-credentials")
class AgentCredentialAdminApi(private val store:AgentCredentialStore,private val settings:AgentApiSettings,private val accounts:AuthStore,private val manager:ServerManager,private val runners:RunnerRegistry,private val audit:AuditLog) {
    private fun owner(auth:org.springframework.security.core.Authentication)=accounts.account(auth.name)?.takeIf {it.owner && it.enabled} ?: throw org.springframework.web.server.ResponseStatusException(HttpStatus.FORBIDDEN,"소유자만 사용할 수 있습니다")
    private fun <T> noStore(value:T)=ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(value)
    @GetMapping fun list(auth:org.springframework.security.core.Authentication)=owner(auth).let {noStore(mapOf("enabled" to settings.enabled,"scopes" to AgentScopes.all.sorted(),"noExpiryScopes" to AgentScopes.noExpiryAllowed.sorted(),"credentials" to store.list()))}
    @PostMapping fun issue(@RequestBody body:AgentCredentialRequest,auth:org.springframework.security.core.Authentication,req:HttpServletRequest):ResponseEntity<Map<String,Any?>> {
        val owner=owner(auth)
        if(!settings.enabled)throw org.springframework.web.server.ResponseStatusException(HttpStatus.CONFLICT,"에이전트 API가 꺼져 있습니다 (SERVER_MANAGER_AGENT_API_ENABLED)")
        val verified=req.getSession(false)?.getAttribute("sm.verified") as? Long ?: 0
        if(System.currentTimeMillis()-verified>5*60*1000)throw org.springframework.web.server.ResponseStatusException(HttpStatus.PRECONDITION_REQUIRED,"에이전트 자격 증명 발급 전에 패스키로 다시 인증하세요")
        val (view,token)=store.issue(owner,body,{id->runCatching {manager.instance(id)}.isSuccess && accounts.allowed(owner.id,id,false)},
            {id->runners.active(id)!=null && runners.views(owner.id).any {it.id==id}})
        audit.append(owner.id,"agent credential issued ${view.id} scopes=${view.scopes.joinToString(",")} instances=${view.instanceIds.size} runners=${view.runnerIds.size} expires=${view.expiresAt ?: "never"}",200,req.getAttribute("sm.client")?.toString() ?: "web")
        return noStore(mapOf("credential" to view,"token" to token,"notice" to "이 토큰은 지금 한 번만 표시됩니다. 에이전트 컴퓨터의 권한 600 파일에 저장하세요"+(if(view.noExpiry)". 만료되지 않으므로 필요 없어지면 반드시 폐기하세요" else "")))
    }
    @DeleteMapping("/{id}") fun revoke(@PathVariable id:String,auth:org.springframework.security.core.Authentication,req:HttpServletRequest):Map<String,Any> {
        val owner=owner(auth)
        if(!store.revoke(id,owner.id))throw org.springframework.web.server.ResponseStatusException(HttpStatus.NOT_FOUND,"자격 증명을 찾을 수 없습니다")
        audit.append(owner.id,"agent credential revoked $id",200,req.getAttribute("sm.client")?.toString() ?: "web");return mapOf("revoked" to true)
    }
    @PostMapping("/revoke-all") fun revokeAll(@RequestBody body:AgentRevokeAll,auth:org.springframework.security.core.Authentication,req:HttpServletRequest):Map<String,Any> {
        val owner=owner(auth);require(body.confirm) {"confirm=true가 필요합니다"}
        val count=store.revokeAll(owner.id);audit.append(owner.id,"agent credentials revoked all ($count)",200,req.getAttribute("sm.client")?.toString() ?: "web");return mapOf("revoked" to count)
    }
}
