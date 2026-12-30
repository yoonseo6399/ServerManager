package local.servermanager

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.springframework.http.HttpStatus
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlin.io.path.*

internal fun snowflake(id:String)=id.matches(Regex("[1-9][0-9]{16,19}")) && id.toULongOrNull()!=null
internal fun discordError(status:HttpStatus,code:String,message:String):Nothing =
    throw AgentApiException(status,code,message)
internal fun denied():Nothing=discordError(HttpStatus.FORBIDDEN,"discord_denied","허용되지 않거나 접근할 수 없는 Discord 대상입니다")

data class DiscordPeer(val id:String,val kind:String)
data class DiscordIdentity(val id:String,val display:String,val kind:String)
data class CollaborationGrant(val guildId:String,val channelId:String,val access:Set<String>,val threadIds:Set<String>,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val peer:DiscordPeer?=null) {
    fun projectForum()=access==setOf("forum-events")
    fun direct()="dm-send" in access || "dm-read" in access
    fun validate() {
        require(snowflake(guildId) && snowflake(channelId) && threadIds.size<=25 && threadIds.all(::snowflake))
        peer?.let {require(snowflake(it.id) && it.kind in setOf("user","bot"))}
        if(projectForum()) {
            require(guildId==PROJECT_GUILD && channelId==PROJECT_FORUM && threadIds.size in 1..16 &&
                peer?.kind=="user" && peer.id!=PROJECT_BOT)
            return
        }
        if("receive-files" in access) require("events" in access)
        if("events" in access) require(peer?.kind=="user" && threadIds.size<=1)
        if(direct()) {
            if("events" in access) require("dm-read" in access)
            require(peer==DiscordPeer(channelId,"user") && threadIds.isEmpty())
            val rest=access-setOf("dm-read","events","receive-files")
            require(rest.isEmpty() || rest==setOf("dm-send") || rest==setOf("dm-send","handoff","dm-replies"))
        } else {
            val ordinary=access-setOf("events","receive-files")
            require(access.isNotEmpty() && setOf("read","send","attach","mention","handoff").containsAll(ordinary))
            require((peer!=null)==("mention" in access || "handoff" in access || "events" in access))
            require("send" in ordinary || ordinary==setOf("read") || ordinary.isEmpty())
            if("handoff" in access) require(threadIds.size==1)
        }
    }
}
data class DiscordIssue(val name:String,val ttlMinutes:Int?,val grants:List<CollaborationGrant>,
    val noExpiry:Any?=null,val acknowledgeNoExpiry:Any?=null) {
    fun validate() {
        val expiration=AgentCredentialRequest(name,ttlMinutes,noExpiry=noExpiry,acknowledgeNoExpiry=acknowledgeNoExpiry)
        if(expiration.noExpiryFlag()) require(ttlMinutes==null && expiration.acknowledgeFlag())
        else require(!expiration.acknowledgeFlag() && ttlMinutes!=null &&
            ttlMinutes in AgentCredentialStore.MIN_TTL_MINUTES..AgentCredentialStore.MAX_TTL_MINUTES)
        require(grants.size in 1..25 && grants.map {it.guildId}.distinct().size==1 &&
            grants.distinctBy {it.channelId}.size==grants.size) {"한 서버에서 서로 다른 채널 1~25개를 선택하세요"}
        grants.forEach {it.validate()}
        if(grants.any {it.peer!=null}) require(grants.size==1)
    }
}

data class DiscordDraft(val channelId:String,val body:String,val threadId:String?=null,val title:String?=null,
    val tags:List<String> = emptyList(),val attachment:DiscordFile?=null,val mentionId:String?=null,val direct:Boolean=false,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val replyTo:String?=null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val replyDigest:String?=null) {
    fun labeled():DiscordDraft {
        require(replyTo==null || snowflake(replyTo))
        require(replyDigest==null || replyTo!=null && replyDigest.matches(Regex("[0-9a-f]{64}")))
        require(mentionId==null || (!direct && snowflake(mentionId)))
        if(direct) require(title==null && threadId==null && tags.isEmpty() && attachment==null)
        val text="[윤서] "+(mentionId?.let {"<@$it> "} ?: "")+body.trimEnd()
        require(body.isNotBlank() && text.length<=2000 && body.none {it.isISOControl() && it!='\n' && it!='\t'}) {"본문은 윤서 표시 포함 1~2000자입니다"}
        require(title==null || (title.isNotBlank() && title==title.trim() && title.length<=100 && title.none {it.isISOControl()})) {"제목은 1~100자입니다"}
        require(tags.size<=5 && tags.distinct()==tags && tags.all(::snowflake)) {"서로 다른 태그 ID를 최대 5개 지정하세요"}
        require(!Regex("@everyone|@here|<@|sma1\\.|[\\w-]{20,}\\.[\\w-]{6,}\\.[\\w-]{20,}",RegexOption.IGNORE_CASE)
            .containsMatchIn(body+"\n"+title.orEmpty())) {"멘션이나 자격 증명을 포함할 수 없습니다"}
        return copy(body=text)
    }
}
data class DiscordPreviewRequest(val key:String,val draft:DiscordDraft,val upload:DiscordUpload?=null,val task:DiscordTask?=null)
data class DiscordConfirmation(val key:String,val receipt:String)
data class DiscordRecipient(val guildId:String,val channelId:String,val channel:String,val threadId:String?,val thread:String?,val botId:String,
    val identity:DiscordIdentity?=null,val direct:Boolean=false,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val dmChannelId:String?=null)
data class DiscordPreview(val receipt:String,val expiresAt:String,val recipient:DiscordRecipient,val draft:DiscordDraft,
    val dryRun:Boolean=true,val untrusted:Boolean=true,val task:TaskRoute?=null) {
    @get:com.fasterxml.jackson.annotation.JsonIgnore
    internal var payload:ByteArray?=null
}
data class DiscordDelivery(val guildId:String,val channelId:String,val messageId:String,val url:String,val threadId:String?=null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val recipientId:String?=null,
    @get:JsonInclude(JsonInclude.Include.NON_DEFAULT) val direct:Boolean=false)
data class DiscordTag(val id:String,val name:String)
data class CollaborationChannel(val id:String,val name:String,val kind:String,val read:Boolean,val send:Boolean,
    val reply:Boolean,val tags:List<DiscordTag>,val tagRequired:Boolean)
data class DiscordPage(val items:List<Any>,val next:String?,val untrusted:Boolean=true,val truncated:Boolean=false)

/** No JDA object, token, executable tool or server command crosses this boundary. */
interface CollaborationGateway {
    fun watchEvents(listener:(EventNotice?)->Unit) {}
    fun forumCandidates(grant:CollaborationGrant,since:Instant):List<String> = denied()
    fun eventInfo(grant:CollaborationGrant):EventInfo=denied()
    fun eventPage(grant:CollaborationGrant,after:String,since:Instant):EventPage=denied()
    fun eventFile(grant:CollaborationGrant,request:FileRequest,since:Instant):DiscordUpload=denied()
    fun onDirect(listener:(DmNotice)->Unit) {}
    fun dmPage(grant:CollaborationGrant,before:String?,limit:Int):DmSnapshot=denied()
    fun member(guildId:String,id:String):DiscordIdentity=denied()
    fun replies(grant:CollaborationGrant,route:TaskRoute,delivery:DiscordDelivery,before:String?,limit:Int):DiscordPage=denied()
    fun catalog(guildId:String):List<CollaborationChannel>
    fun checkGrant(grant:CollaborationGrant)
    fun channel(grant:CollaborationGrant):CollaborationChannel
    fun posts(grant:CollaborationGrant,archived:Boolean,before:String?,limit:Int):DiscordPage
    fun history(grant:CollaborationGrant,threadId:String?,before:String?,limit:Int):DiscordPage
    fun recipient(grant:CollaborationGrant,draft:DiscordDraft):DiscordRecipient
    fun deliver(grant:CollaborationGrant,preview:DiscordPreview,authorized:()->Boolean):DiscordDelivery
}

internal fun AgentPrincipal.discordGrant(channel:String,thread:String?,access:String):CollaborationGrant {
    if(!has("discord:$access") || !snowflake(channel) || (thread!=null && !snowflake(thread))) denied()
    val grant=credential.discord.singleOrNull {it.channelId==channel && access in it.access} ?: denied()
    if(thread!=null && grant.threadIds.isNotEmpty() && thread !in grant.threadIds) denied()
    return grant
}

/**
 * Drafts stay in RAM for five minutes. A durable reservation precedes dispatch, including for
 * forum creation (no Discord nonce support). Unknown outcomes are never automatically resent.
 */
class DiscordReceipts(private val directory:Path,private val gateway:CollaborationGateway,
                      private val clock:()->Instant={Instant.now()}) {
    private val mapper=jacksonObjectMapper()
    private val pending=mutableMapOf<String,DiscordPreview>()
    private data class Record(val receiptHash:String,val parentId:String,val threadId:String?,val delivered:DiscordDelivery?=null,
        @get:JsonInclude(JsonInclude.Include.NON_NULL) val task:TaskRoute?=null,
        @get:JsonInclude(JsonInclude.Include.NON_NULL) val rejection:String?=null)
    private fun sender(p:AgentPrincipal,d:DiscordDraft):CollaborationGrant {
        val g=p.discordGrant(d.channelId,d.threadId,if(d.direct)"dm-send" else "send")
        if(d.direct!=g.direct() || g.threadIds.isNotEmpty() && d.threadId !in g.threadIds) denied()
        if(d.replyTo!=null) {
            if(!snowflake(d.replyTo)) denied()
            p.discordGrant(g.channelId,d.threadId,if(d.direct)"dm-read" else "events")
        }
        if(d.mentionId!=null && p.discordGrant(g.channelId,d.threadId,"mention").peer?.id!=d.mentionId) denied()
        if(d.attachment!=null) p.discordGrant(g.channelId,d.threadId,"attach")
        return g
    }
    fun identity(p:AgentPrincipal,channel:String,id:String):DiscordIdentity {
        val grant=p.credential.discord.singleOrNull {it.channelId==channel && it.peer?.id==id} ?: denied()
        throttle("identity:"+p.id,10)
        return gateway.member(grant.guildId,id).also {if(DiscordPeer(it.id,it.kind)!=grant.peer) denied()}
    }
    private fun hash(value:String)=MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).toHexString()
    private fun slot(p:AgentPrincipal,key:String):String {
        require(key.matches(Regex("[A-Za-z0-9_-]{8,80}"))) {"중복 방지 키는 영문·숫자·_- 8~80자입니다"}
        return hash(p.id+"."+key)
    }
    private fun conflict():Nothing=discordError(HttpStatus.CONFLICT,"receipt_conflict","키가 이미 사용됐거나 미리보기 확인 정보가 일치하지 않습니다")
    private fun unknown():Nothing=discordError(HttpStatus.CONFLICT,"delivery_unknown","전송 결과 미확정입니다. 재발송하지 말고 Discord에서 확인하세요")
    private val rates=mutableMapOf<String,MutableList<Instant>>()
    @Synchronized internal fun prune() {
        val now=clock()
        pending.entries.removeIf {
            val expired=!now.isBefore(Instant.parse(it.value.expiresAt))
            if(expired) it.value.payload=null
            expired
        }
        rates.values.removeIf {list->list.removeIf {it.plusSeconds(60)<=now};list.isEmpty()}
    }
    @Synchronized internal fun throttle(key:String,limit:Int) {
        prune()
        val ticks=rates.getOrPut(key){mutableListOf()}
        if(ticks.size>=limit) discordError(HttpStatus.TOO_MANY_REQUESTS,"collaboration_limit","잠시 후 다시 시도하세요")
        ticks.add(clock())
    }

    private fun taskFile(route:TaskRoute)=directory.resolve("task-"+hash(route.origin+"."+route.taskId))

    fun replies(p:AgentPrincipal,key:String,before:String?,limit:Int):DiscordPage {
        if(!p.has("discord:handoff")) denied()
        val file=directory.resolve(slot(p,key))
        if(!file.isRegularFile(java.nio.file.LinkOption.NOFOLLOW_LINKS)) denied()
        val record=mapper.readValue<Record>(file.readText())
        val route=record.task ?: denied()
        val result=record.delivered ?: denied()
        val g=p.discordGrant(record.parentId,record.threadId,"handoff")
        if(g.direct()!=result.direct || g.guildId!=result.guildId || g.peer?.id!=route.identity ||
            result.recipientId!=route.identity || result.threadId!=record.threadId ||
            !clock().isBefore(Instant.parse(route.expiresAt))) denied()
        if(g.direct()) p.discordGrant(record.parentId,null,"dm-replies")
        throttle("replies:"+p.id,15)
        return gateway.replies(g,route,result,before,limit).also {
            if(!clock().isBefore(Instant.parse(route.expiresAt))) denied()
        }
    }

    fun preview(p:AgentPrincipal,request:DiscordPreviewRequest):DiscordPreview {
        val id=slot(p,request.key)
        val grant=sender(p,request.draft)
        if(grant.peer!=null) throttle("peer:"+p.id,10)
        require(request.draft.attachment==null)
        val attachment=request.upload?.let {
            p.discordGrant(grant.channelId,request.draft.threadId,"attach")
            throttle("upload:"+p.id,8)
            try {it.checked()} catch(_:Exception) {throw IllegalArgumentException("invalid attachment")}
        }
        val input=request.draft.copy(attachment=attachment)
        require(!input.body.contains("LUONNOTAR/",true))
        if(request.task!=null) {
            p.discordGrant(grant.channelId,input.threadId,"handoff")
            require(input.body.isEmpty() && input.replyTo==null)
        }
        val recipient=gateway.recipient(grant,input)
        if(grant.peer!=recipient.identity?.let {DiscordPeer(it.id,it.kind)} || grant.direct()!=recipient.direct) denied()
        val task=request.task?.route(recipient,clock())
        val draft=if(task==null) input.labeled() else input.copy(body=task.content(requireNotNull(request.task))).labeled()
        synchronized(this) {
            prune()
            if(directory.resolve(id).exists() || task!=null && taskFile(task).exists()) conflict()
            pending[id]?.let { if(it.draft!=draft || it.recipient!=recipient) conflict() else return it }
            val total=pending.values.sumOf {it.payload?.size ?: 0}+(attachment?.size ?: 0)
            if(pending.size>=500 || total>16*1024*1024)
                discordError(HttpStatus.TOO_MANY_REQUESTS,"preview_limit","잠시 후 다시 시도하세요")
            val expires=minOf(clock().plusSeconds(300),task?.let {Instant.parse(it.expiresAt)} ?: Instant.MAX)
            return DiscordPreview(UUID.randomUUID().toString(),expires.toString(),recipient,draft,task=task).also {
                it.payload=request.upload?.bytes?.copyOf()
                pending[id]=it
            }
        }
    }

    fun confirm(p:AgentPrincipal,request:DiscordConfirmation,onDelivered:(DiscordDelivery)->Unit={},
                authorized:()->Boolean):DiscordDelivery {
        if(!(p.has("discord:send") || p.has("discord:dm-send")) || !authorized()) denied()
        val id=slot(p,request.key)
        val file=directory.resolve(id)
        require(request.receipt.length==36) {"미리보기 확인 번호가 필요합니다"}
        val receiptHash=hash(request.receipt)
        val preview=synchronized(this) {
            prune()
            if(file.exists(java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                if(!file.isRegularFile(java.nio.file.LinkOption.NOFOLLOW_LINKS)) unknown()
                val saved=runCatching {mapper.readValue<Record>(file.readText())}.getOrElse {unknown()}
                if(saved.receiptHash!=receiptHash) conflict()
                saved.rejection?.let {code->
                    p.discordGrant(saved.parentId,null,"dm-send")
                    discordError(HttpStatus.FORBIDDEN,code,"이미 거절된 DM입니다. 다시 전송하지 않았습니다")
                }
                val delivered=saved.delivered ?: unknown()
                val prior=p.discordGrant(saved.parentId,saved.threadId,if(delivered.direct)"dm-send" else "send")
                if(delivered.direct && prior.peer?.id!=delivered.recipientId) denied()
                if(prior.guildId!=delivered.guildId || (prior.threadIds.isNotEmpty() && delivered.threadId !in prior.threadIds)) denied()
                return delivered
            }
            pending[id]?.takeIf {it.receipt==request.receipt} ?: conflict()
        }
        val grant=sender(p,preview.draft)
        if(preview.draft.attachment!=null) require(preview.payload!=null)
        if(preview.task!=null) p.discordGrant(grant.channelId,preview.draft.threadId,"handoff")
        val record=Record(receiptHash,grant.channelId,preview.draft.threadId,task=preview.task)
        if(gateway.recipient(grant,preview.draft)!=preview.recipient) conflict()
        synchronized(this) {
            prune()
            if(pending[id]!=preview || !authorized()) conflict()
            throttle("send:"+p.id,10)
            if(grant.direct() || preview.draft.mentionId!=null) throttle("recipient:"+grant.peer!!.id,4)
            check(!Files.isSymbolicLink(directory))
            directory.createDirectories()
            preview.task?.let {
                try {Files.createFile(taskFile(it))} catch(_:java.nio.file.FileAlreadyExistsException) {conflict()}
            }
            Files.createFile(file)
            atomicText(file,mapper.writeValueAsString(record))
            pending.remove(id)
        }
        val result=try {
            gateway.deliver(grant,preview) {authorized() && clock().isBefore(Instant.parse(preview.expiresAt))}
        } catch(e:AgentApiException) {
            // Only explicit refusals have a known outcome. Never store exception or response text.
            if(grant.direct() && e.status==HttpStatus.FORBIDDEN && e.code in setOf("discord_cannot_dm",
                "discord_no_mutual_guild","discord_missing_access","discord_missing_permission",
                "discord_invalid_recipient","discord_peer_mismatch","discord_unknown_channel","discord_forbidden"))
                atomicText(file,mapper.writeValueAsString(record.copy(rejection=e.code)))
            throw e
        } finally {preview.payload=null}
        atomicText(file,mapper.writeValueAsString(record.copy(delivered=result)))
        onDelivered(result)
        return result
    }
}
