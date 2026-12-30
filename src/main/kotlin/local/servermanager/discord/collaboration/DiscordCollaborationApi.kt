package local.servermanager

import jakarta.servlet.http.HttpServletRequest
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("/api/admin/discord/collaboration")
class DiscordCollaborationAdmin(private val gateway:CollaborationGateway,private val settings:AgentApiSettings,
    private val store:AgentCredentialStore,private val accounts:AuthStore,private val audit:AuditLog) {
    @GetMapping fun overview():Map<String,Any> {
        val credentials=store.list().filter {it.discord.isNotEmpty()}
        val revoked=credentials.filter {it.revokedAt!=null}.map {"agent credential revoked ${it.id}"}.toSet()
        val events=audit.recent().filterIsInstance<Map<*,*>>().filter {
            val action=it["action"] as? String ?: ""
            action.startsWith("discord collaboration ") || action in revoked ||
                action.matches(Regex("(GET|POST) /api/agent/v1/discord/(channels|posts|history|identity|replies|events|forum-wake|forum-page|event-info|event-file|dm-inbox|dm-status|dm-read|preview|preview-v2|confirm)"))
        }.take(50).map {mapOf("at" to it["at"],"action" to it["action"],"status" to it["status"],
            "credential" to (it["actor"] as? String)?.takeIf {a->a.startsWith("agent:") }?.removePrefix("agent:")?.take(8))}
        return mapOf("enabled" to settings.enabled,"credentials" to credentials,"events" to events)
    }

    @GetMapping("/channels") fun channels(@RequestParam guildId:String,req:HttpServletRequest):List<CollaborationChannel> {
        freshDesktop(req)
        require(snowflake(guildId))
        return gateway.catalog(guildId)
    }

    @PostMapping fun issue(@RequestBody body:DiscordIssue,auth:Authentication,req:HttpServletRequest):ResponseEntity<*> {
        freshDesktop(req)
        if(!settings.enabled) discordError(HttpStatus.CONFLICT,"agent_api_disabled","먼저 에이전트 API를 켜세요")
        val owner=accounts.account(auth.name)?.takeIf {it.owner && it.enabled} ?: denied()
        body.validate()
        require(body.grants.all {it.peer==null && it.access.all {scope->scope=="read" || scope=="send"}})
        body.grants.forEach(gateway::checkGrant)
        val (credential,token)=store.issueDiscord(owner,body)
        audit.append(owner.id,"discord collaboration issued ${credential.id} ${credential.scopes.sorted().joinToString()} expires=${credential.expiresAt ?: "never"}",200,"web")
        return ResponseEntity.ok().header("Cache-Control","no-store").body(mapOf("credential" to credential,"token" to token))
    }
}

@RestController
@RequestMapping("/api/agent/v1/discord")
class DiscordCollaborationApi(private val gateway:CollaborationGateway,private val store:AgentCredentialStore,
    private val accounts:AuthStore,private val audit:AuditLog,manager:ServerManager,settings:AgentApiSettings) {
    private val receipts=DiscordReceipts(manager.root.resolve("security/agent-cli/discord-receipts"),gateway)
    private val events=DiscordEvents(gateway)
    private val inbox=DiscordInbox(manager.root.resolve("security/agent-cli/dm-read.json"),gateway)
    init {
        gateway.onDirect {event->
            if(settings.enabled) store.dmReaders(event.peer,accounts).forEach {inbox.notice(it,event)}
        }
    }
    private fun principal(req:HttpServletRequest,forum:Boolean=false):AgentPrincipal {
        val p=req.getAttribute(AgentApi.PRINCIPAL) as? AgentPrincipal ?: denied()
        if(p.credential.discord.isEmpty() || p.credential.discord.any {it.projectForum()}!=forum ||
            !store.current(p,accounts)) denied()
        return p
    }
    private fun page(limit:Int,before:String?) {
        require(limit in 1..50 && (before==null || snowflake(before))) {"페이지 크기 또는 커서가 잘못되었습니다"}
    }
    @GetMapping("/channels") fun channels(req:HttpServletRequest):Map<String,Any> {
        val p=principal(req)
        val channels=p.credential.discord.filterNot {it.direct()}.mapNotNull {grant->
            if(grant.access.isEmpty() || !grant.access.all {p.has("discord:$it")}) denied()
            try {gateway.channel(grant)} catch(e:AgentApiException) {
                if(e.status!=HttpStatus.FORBIDDEN) throw e
                null // deleted or inaccessible
            }
        }
        return mapOf("guildId" to p.credential.discord.first().guildId,"channels" to channels,"untrusted" to true)
    }

    @GetMapping("/identity") fun identity(req:HttpServletRequest,@RequestParam channel:String,@RequestParam member:String)=
        mapOf("untrusted" to true,"identity" to receipts.identity(principal(req),channel,member).also {principal(req)})

    @GetMapping("/event-info") fun eventInfo(req:HttpServletRequest):EventInfo {
        val p=principal(req)
        receipts.throttle("event-info:"+p.id,20)
        return gateway.eventInfo(events.grant(p)).also {principal(req)}
    }

    @GetMapping("/forum-wake") fun forumWake(req:HttpServletRequest,@RequestParam(required=false) cursor:String?,
        @RequestParam(defaultValue="20") wait:Int):ForumWake {
        val p=principal(req,forum=true)
        receipts.throttle("forum-wake:"+p.id,30)
        return events.forumWake(p,cursor,wait) {store.current(p,accounts)}
    }

    @GetMapping("/forum-page") fun forumPage(req:HttpServletRequest,@RequestParam thread:String,
        @RequestParam(required=false) after:String?):EventReply {
        val p=principal(req,forum=true)
        receipts.throttle("forum-page:"+p.id,40)
        return EventReply(null,events.forumPage(p,thread,after) {store.current(p,accounts)})
    }

    @GetMapping("/events") fun events(req:HttpServletRequest,@RequestParam(required=false) after:String?,
        @RequestParam(required=false) cursor:String?,@RequestParam(defaultValue="20") wait:Int):EventReply {
        val p=principal(req)
        receipts.throttle("events:"+p.id,30)
        return events.poll(p,after,cursor,wait) {store.current(p,accounts)}
    }

    @PostMapping("/event-file",consumes=["application/json"]) fun file(req:HttpServletRequest):ResponseEntity<DiscordUpload> {
        val p=principal(req)
        val g=events.grant(p)
        if(!p.has("discord:receive-files") || "receive-files" !in g.access) denied()
        val limit=512
        if(req.contentLengthLong>limit) discordError(HttpStatus.PAYLOAD_TOO_LARGE,"too_large","요청 크기를 확인하세요")
        val raw=req.inputStream.readNBytes(limit+1)
        if(raw.size>limit) discordError(HttpStatus.PAYLOAD_TOO_LARGE,"too_large","요청 크기를 확인하세요")
        val body=try {
            val node=discordJson.readTree(raw)
            require(node.size()==2 && node.path("message").isTextual && node.path("attachment").isTextual)
            FileRequest(node["message"].asText(),node["attachment"].asText())
        } catch(_:Exception) {throw IllegalArgumentException("invalid attachment request")}
        require(snowflake(body.message) && snowflake(body.attachment))
        receipts.throttle("download:"+p.id,8)
        if(!slots.tryAcquire()) discordError(HttpStatus.TOO_MANY_REQUESTS,"busy","잠시 후 다시 시도하세요")
        try {
            return ResponseEntity.ok().header("Cache-Control","no-store").body(gateway.eventFile(g,body,events.since(p)).also {principal(req)})
        } finally {slots.release()}
    }

    @GetMapping("/dm-status") fun status(req:HttpServletRequest,@RequestParam peer:String)=
        dm(req,peer,null,0,false)

    @GetMapping("/dm-inbox") fun messages(req:HttpServletRequest,@RequestParam peer:String,
        @RequestParam(required=false) before:String?,@RequestParam(defaultValue="20") limit:Int,
        @RequestParam(defaultValue="false") unread:Boolean):Map<String,Any?> {
        page(limit,before)
        return dm(req,peer,before,limit,unread)
    }

    @PostMapping("/dm-read") fun mark(req:HttpServletRequest,@RequestBody body:DmRead):Map<String,Any?> {
        val result=dm(req,body.peer,null,0,false,body.through)
        audit.append("agent:"+principal(req).id,"discord collaboration read "+body.peer+"/"+body.through,200,"cli")
        return result
    }

    private fun dm(req:HttpServletRequest,peer:String,before:String?,limit:Int,unread:Boolean,through:String?=null):Map<String,Any?> {
        val p=principal(req)
        receipts.throttle("inbox:"+p.id,20)
        return inbox.query(p,peer,before,limit,unread,through) {store.current(p,accounts)}
    }

    @GetMapping("/posts") fun posts(req:HttpServletRequest,@RequestParam channel:String,
        @RequestParam(defaultValue="false") archived:Boolean,@RequestParam(required=false) before:String?,
        @RequestParam(defaultValue="20") limit:Int):DiscordPage {
        val grant=principal(req).discordGrant(channel,null,"read")
        page(limit,before)
        return gateway.posts(grant,archived,before,limit).also {principal(req)}
    }

    @GetMapping("/history") fun history(req:HttpServletRequest,@RequestParam channel:String,
        @RequestParam(required=false) thread:String?,@RequestParam(required=false) before:String?,
        @RequestParam(defaultValue="20") limit:Int):DiscordPage {
        val grant=principal(req).discordGrant(channel,thread,"read")
        page(limit,before)
        return gateway.history(grant,thread,before,limit).also {principal(req)}
    }

    @GetMapping("/replies") fun replies(req:HttpServletRequest,@RequestParam key:String,
        @RequestParam(required=false) before:String?,@RequestParam(defaultValue="20") limit:Int):DiscordPage {
        page(limit,before)
        return receipts.replies(principal(req),key,before,limit).also {principal(req)}
    }

    private val slots=java.util.concurrent.Semaphore(2)

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=30000)
    fun expireDrafts() {receipts.prune();inbox.prune();events.prune()}

    // The separate endpoint prevents older managers silently dropping new audience or file fields.
    @PostMapping("/preview","/preview-v2",consumes=["application/json"])
    fun preview(req:HttpServletRequest):DiscordPreview {
        val p=principal(req)
        val v2=req.requestURI.endsWith("/preview-v2")
        val max=if(v2) DiscordUpload.MAX_BODY else 32768
        if(!slots.tryAcquire()) discordError(HttpStatus.TOO_MANY_REQUESTS,"busy","잠시 후 다시 시도하세요")
        try {
            if(req.contentLengthLong>max) discordError(HttpStatus.PAYLOAD_TOO_LARGE,"too_large","요청 크기를 확인하세요")
            val bytes=req.inputStream.readNBytes(max+1)
            if(bytes.size>max) discordError(HttpStatus.PAYLOAD_TOO_LARGE,"too_large","요청 크기를 확인하세요")
            val body=try {discordJson.readValue(bytes,DiscordPreviewRequest::class.java)}
                catch(_:Exception) {throw IllegalArgumentException("invalid preview")}
            require(v2 || (body.upload==null && body.task==null && body.draft.mentionId==null && !body.draft.direct))
            return receipts.preview(p,body)
        } finally {slots.release()}
    }

    @PostMapping("/confirm") fun confirm(req:HttpServletRequest,@RequestBody body:DiscordConfirmation):DiscordDelivery {
        val p=principal(req)
        try {
            return receipts.confirm(p,body,onDelivered={delivered->
                audit.append("agent:${p.id}","discord collaboration delivered ${delivered.guildId}/${delivered.channelId}/${delivered.messageId} direct=${delivered.direct} peer=${delivered.recipientId ?: "-"}",200,"cli")
            }) {store.current(p,accounts)}
        } catch(e:AgentApiException) {
            if(p.has("discord:dm-send") && e.code.matches(Regex("[a-z_]{1,48}")))
                audit.append("agent:"+p.id,"discord collaboration DM "+e.code,e.status.value(),"cli")
            throw e
        }
    }
}

// Never copy Discord response bodies, parsing exceptions, or local paths to an API response.
@RestControllerAdvice(assignableTypes=[DiscordCollaborationApi::class,DiscordCollaborationAdmin::class])
@Order(Ordered.HIGHEST_PRECEDENCE)
class DiscordCollaborationErrors {
    @ExceptionHandler(AgentApiException::class) fun failure(e:AgentApiException)=
        ResponseEntity.status(e.status).body(mapOf("error" to e.code,"message" to e.message))
    @ExceptionHandler(ResponseStatusException::class) fun fresh(e:ResponseStatusException)=
        ResponseEntity.status(e.statusCode).body(mapOf("message" to "패스키로 다시 인증하세요"))
    @ExceptionHandler(IllegalArgumentException::class,HttpMessageNotReadableException::class,
        org.springframework.web.bind.ServletRequestBindingException::class,org.springframework.beans.TypeMismatchException::class)
    fun invalid()=ResponseEntity.badRequest().body(mapOf("error" to "invalid_request","message" to "대상, 권한, 길이, 태그 및 멘션 여부를 확인하세요"))
    @ExceptionHandler(Exception::class) fun unavailable()=ResponseEntity.status(503)
        .body(mapOf("error" to "unavailable","message" to "처리할 수 없습니다. 전송 확인은 같은 키와 확인 번호로만 다시 조회하세요"))
}
