package local.servermanager

import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.entities.Member
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.channel.ChannelType
import net.dv8tion.jda.api.entities.channel.concrete.ForumChannel
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel
import java.time.Instant
import net.dv8tion.jda.api.exceptions.ErrorResponseException
import net.dv8tion.jda.api.exceptions.PermissionException
import net.dv8tion.jda.api.exceptions.RateLimitedException
import net.dv8tion.jda.api.requests.GatewayIntent
import net.dv8tion.jda.api.requests.RestAction
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

@Configuration
class CollaborationConfig {
    @Bean fun collaborationGateway(bot:DiscordBot):CollaborationGateway=bot.collaboration
}

/** One JDA connection. Private messages never enter the command router. */
internal class JdaCollaboration(private val current:()->JDA?,private val panel:(String)->Boolean):CollaborationGateway {
    private fun client()=current()?.takeIf {it.status==JDA.Status.CONNECTED}
        ?: discordError(HttpStatus.SERVICE_UNAVAILABLE,"discord_offline","봇이 연결되지 않았습니다")
    private fun guild(id:String)=client().getGuildById(id)?.takeIf {it.id==id} ?: denied()
    private fun allowed(c:GuildChannel,p:Permission)=c.guild.selfMember.hasPermission(c,p)
    private fun visible(c:GuildChannel)=!panel(c.id) && allowed(c,Permission.VIEW_CHANNEL)
    private fun parent(g:CollaborationGrant):GuildChannel {
        val guild=guild(g.guildId)
        val c=guild.getTextChannelById(g.channelId) ?: guild.getForumChannelById(g.channelId) ?: denied()
        if(c.id!=g.channelId || c.guild.id!=g.guildId || !visible(c)) denied()
        return c
    }
    private fun describe(c:GuildChannel,grant:CollaborationGrant?=null):CollaborationChannel {
        val forum=c as? ForumChannel
        val send=grant==null || "send" in grant.access
        return CollaborationChannel(c.id,safe(c.name),if(forum==null)"text" else "forum",
            (grant==null || "read" in grant.access) && allowed(c,Permission.MESSAGE_HISTORY),
            send && grant?.threadIds.isNullOrEmpty() && allowed(c,Permission.MESSAGE_SEND),
            send && forum!=null && allowed(c,Permission.MESSAGE_SEND_IN_THREADS),
            forum?.availableTags.orEmpty().filterNot {it.isModerated}.map {DiscordTag(it.id,safe(it.name))},
            forum?.isTagRequired==true)
    }
    override fun catalog(guildId:String):List<CollaborationChannel> {
        val guild=guild(guildId)
        return (guild.textChannels+guild.forumChannels).filter {it.guild.id==guildId && visible(it)}.map {describe(it)}
    }
    override fun channel(grant:CollaborationGrant)=describe(parent(grant),grant)
    private fun lookup(guildId:String,id:String):Member {
        if(!snowflake(guildId) || !snowflake(id) || id==client().selfUser.id) denied()
        val member=request(guild(guildId).retrieveMemberById(id).useCache(false))
        if(member.guild.id!=guildId || member.user.id!=id || member.user.isSystem) denied()
        return member
    }
    private fun identity(m:Member)=
        DiscordIdentity(m.user.id,safe(m.effectiveName),if(m.user.isBot)"bot" else "user")
    override fun member(guildId:String,id:String)=identity(lookup(guildId,id))
    private fun peer(g:CollaborationGrant):Member {
        val expected=g.peer ?: denied()
        val m=lookup(g.guildId,expected.id)
        if(identity(m).kind!=expected.kind || (!g.direct() && !m.hasPermission(parent(g),Permission.VIEW_CHANNEL))) denied()
        return m
    }
    override fun checkGrant(grant:CollaborationGrant) {
        grant.validate()
        if(grant.peer!=null) peer(grant)
        if(grant.direct()) return
        val c=parent(grant)
        if(grant.projectForum()) {
            if(c !is ForumChannel || client().selfUser.id!=PROJECT_BOT || !allowed(c,Permission.MESSAGE_HISTORY) ||
                GatewayIntent.MESSAGE_CONTENT !in client().gatewayIntents) denied()
            grant.threadIds.forEach {thread(c,grant,it,false)}
            return
        }
        val view=describe(c,grant)
        if("read" in grant.access && !view.read || "send" in grant.access && !view.send && !view.reply) denied()
        if("attach" in grant.access && !allowed(c,Permission.MESSAGE_ATTACH_FILES)) denied()
        if("events" in grant.access && c is ForumChannel && grant.threadIds.size!=1) denied()
        if(("handoff" in grant.access || "events" in grant.access) &&
            (!allowed(c,Permission.MESSAGE_HISTORY) || GatewayIntent.MESSAGE_CONTENT !in client().gatewayIntents)) denied()
        grant.threadIds.forEach {thread(c as? ForumChannel ?: denied(),grant,it,false)}
    }

    private fun safe(raw:String)=AgentLogRedactor.line(raw.replace(Regex("<@!?[0-9]+>"),"[user]")
        .replace(Regex("[\\w-]{20,}\\.[\\w-]{6,}\\.[\\w-]{20,}"),"[REDACTED]"))
    private fun <T> request(action:RestAction<T>):T {
        try {
            // Bound both queued work and the servlet wait. Only report a completed Discord result.
            action.timeout(8,TimeUnit.SECONDS)
            return action.submit().get(10,TimeUnit.SECONDS)
        } catch(e:Exception) {
            if(e is InterruptedException) Thread.currentThread().interrupt()
            val cause=if(e is ExecutionException) e.cause else e
            val error=cause as? ErrorResponseException
            val status=error?.response?.code
            val code=error?.errorCode
            when {
                cause is RateLimitedException || status==429 || code in setOf(40003,40062) ->
                    discordError(HttpStatus.TOO_MANY_REQUESTS,"discord_rate_limit","Discord 요청 제한에 도달했습니다")
                code==50278 -> discordError(HttpStatus.FORBIDDEN,"discord_no_mutual_guild","공통 Discord 서버가 없습니다 (50278)")
                code==50007 -> discordError(HttpStatus.FORBIDDEN,"discord_cannot_dm","Discord가 이 사용자에게 메시지를 보낼 수 없다고 응답했습니다 (50007). 원인은 공개되지 않습니다")
                code==50001 -> discordError(HttpStatus.FORBIDDEN,"discord_missing_access","Discord 접근 권한이 없습니다 (50001)")
                code==50013 || cause is PermissionException ->
                    discordError(HttpStatus.FORBIDDEN,"discord_missing_permission","Discord 작업 권한이 없습니다")
                code==10007 || code==10013 || code==50033 ->
                    discordError(HttpStatus.FORBIDDEN,"discord_invalid_recipient","Discord 회원 또는 수신자를 확인할 수 없습니다")
                code==10003 -> discordError(HttpStatus.FORBIDDEN,"discord_unknown_channel","해당 Discord 채널을 확인할 수 없습니다")
                code==10008 -> discordError(HttpStatus.NOT_FOUND,"discord_unknown_message","원본 메시지를 확인할 수 없습니다")
                code==40004 || code==40006 || (status ?: 0)>=500 || cause is java.util.concurrent.TimeoutException ||
                    cause is java.io.IOException -> discordError(HttpStatus.BAD_GATEWAY,"discord_transient","Discord 일시 오류입니다. 전송 결과가 불명확하면 재발송하지 마세요")
                status==403 -> discordError(HttpStatus.FORBIDDEN,"discord_forbidden","Discord가 요청을 거절했습니다 (403)")
                status==404 -> discordError(HttpStatus.NOT_FOUND,"discord_not_found","Discord에서 대상을 찾지 못했습니다")
                else -> discordError(HttpStatus.BAD_GATEWAY,"discord_unconfirmed","Discord 응답을 확인하지 못했습니다. 전송했다면 새 키로 재전송하지 마세요")
            }
        }
    }

    private fun privateChannel(member:Member):PrivateChannel {
        val user=member.user
        if(user.isBot || user.isSystem || user.id==client().selfUser.id) denied()
        val dm=request(user.openPrivateChannel())
        // Light caches may omit PrivateChannel.user. Resolve this exact channel, never guess.
        val actual=dm.user ?: request(dm.retrieveUser())
        if(actual.id!=user.id || actual.isBot || actual.isSystem || !snowflake(dm.id))
            discordError(HttpStatus.FORBIDDEN,"discord_peer_mismatch","DM 상대를 확인할 수 없습니다")
        return dm
    }
    @Volatile private var listener:((DmNotice)->Unit)?=null
    override fun onDirect(listener:(DmNotice)->Unit) {this.listener=listener}

    @Volatile private var notifyEvent:((EventNotice?)->Unit)?=null
    override fun watchEvents(listener:(EventNotice?)->Unit) {notifyEvent=listener}
    internal fun reconnected() {notifyEvent?.invoke(null)}

    private fun mentioned(m:Message,bot:String)=m.mentions.users.any {it.id==bot} &&
        ("<@$bot>" in m.contentRaw || "<@!$bot>" in m.contentRaw)

    internal fun incoming(message:Message) {
        val bot=client()
        if(message.jda!==bot || message.isWebhookMessage ||
            message.author.isBot || message.author.isSystem || message.author.id==bot.selfUser.id) return
        if(message.isFromGuild) {
            val mention=mentioned(message,bot.selfUser.id)
            val project=bot.selfUser.id==PROJECT_BOT && message.guild.id==PROJECT_GUILD &&
                message.channelType==ChannelType.GUILD_PUBLIC_THREAD &&
                message.channel.asThreadChannel().parentChannel.id==PROJECT_FORUM
            if(mention || project)
                notifyEvent?.invoke(EventNotice(message.guild.id,message.channelId,message.author.id,message.id,project,mention))
            return
        }
        if(message.channelType!=ChannelType.PRIVATE) return
        val channel=message.channel.asPrivateChannel()
        if(channel.id!=message.channelId || channel.user?.id?.let {it!=message.author.id}==true) return
        // Never resolve users, read content or call REST on the gateway thread.
        notifyEvent?.invoke(EventNotice(null,channel.id,message.author.id,message.id))
        listener?.invoke(DmNotice(bot.selfUser.id,message.author.id,channel.id,message.id,message.timeCreated.toInstant()))
    }

    private fun inbound(m:Message,channel:String,user:String):Boolean =
        m.channelType==ChannelType.PRIVATE && m.channelId==channel && !m.isWebhookMessage &&
            !m.author.isBot && !m.author.isSystem && m.author.id==user &&
            m.timeCreated.toInstant().isAfter(java.time.Instant.now().minusSeconds(DM_WINDOW))

    override fun dmPage(grant:CollaborationGrant,before:String?,limit:Int):DmSnapshot {
        if(!grant.direct() || limit !in 0..50 || limit>0 && "dm-read" !in grant.access) denied()
        val bot=client()
        val member=peer(grant)
        val snapshot=DmSnapshot(identity(member),bot.selfUser.id,null,GatewayIntent.DIRECT_MESSAGES in bot.gatewayIntents)
        if("dm-read" !in grant.access) return snapshot
        val channel=privateChannel(member)
        val messages=when {
            limit==0 -> emptyList()
            before==null -> request(channel.history.retrievePast(limit))
            else -> request(channel.getHistoryBefore(before,limit)).retrievedHistory
        }.take(limit).sortedByDescending {it.id.toULong()}
        if(client()!==bot) denied()
        val rows=messages.distinctBy {it.id}.filter {inbound(it,channel.id,grant.channelId)}.map {m->
            DmMessage(m.id,m.author.id,m.timeCreated.toInstant().toString(),safe(m.contentRaw.take(4000)),
                m.attachments.size,m.contentRaw.length>AgentLogRedactor.MAX_LINE)
        }
        val next=messages.lastOrNull()?.takeIf {messages.size==limit &&
            it.timeCreated.toInstant()>java.time.Instant.now().minusSeconds(DM_WINDOW) &&
            (before==null || it.id.toULong()<before.toULong())}?.id
        return snapshot.copy(channelId=channel.id,items=rows,next=next)
    }

    private data class EventTarget(val bot:JDA,val channel:MessageChannel,val author:DiscordIdentity)
    private fun eventTarget(g:CollaborationGrant):EventTarget {
        if(g.projectForum()) {
            g.validate()
            if(client().selfUser.id!=PROJECT_BOT) denied()
        } else if("events" !in g.access || g.peer?.kind!="user") denied()
        val bot=client()
        val member=peer(g)
        val channel=if(g.direct()) {
            if("dm-read" !in g.access || GatewayIntent.DIRECT_MESSAGES !in bot.gatewayIntents) denied()
            privateChannel(member)
        } else {
            val c=parent(g)
            if(!allowed(c,Permission.MESSAGE_HISTORY) || GatewayIntent.MESSAGE_CONTENT !in bot.gatewayIntents) denied()
            when(c) {
                is TextChannel->if(g.threadIds.isEmpty()) c else denied()
                is ForumChannel->thread(c,g,g.threadIds.singleOrNull() ?: denied(),false)
                else->denied()
            }
        }
        return EventTarget(bot,channel,identity(member))
    }
    private fun eligible(m:Message,g:CollaborationGrant,t:EventTarget,since:Instant):Boolean {
        if(m.channelId!=t.channel.id || m.isWebhookMessage || m.author.id!=t.author.id ||
            m.author.isSystem || m.author.isBot || m.author.id==t.bot.selfUser.id ||
            m.timeCreated.toInstant()<since) return false
        return if(g.direct()) m.channelType==ChannelType.PRIVATE
            else m.isFromGuild && m.guild.id==g.guildId &&
                (if(g.projectForum()) m.channelType==ChannelType.GUILD_PUBLIC_THREAD && m.id!=HANDLED_POST
                 else mentioned(m,t.bot.selfUser.id))
    }
    private fun eventText(m:Message,bot:String)=m.contentRaw
        .replace("<@$bot>","[Luonnotar]").replace("<@!$bot>","[Luonnotar]")

    private fun verifyReference(m:Message,draft:DiscordDraft) {
        val digest=draft.replyDigest ?: return
        val raw=eventText(m,client().selfUser.id)
        if(m.attachments.isNotEmpty() || m.embeds.isNotEmpty() || m.stickers.isNotEmpty() || m.isEdited ||
            raw.isBlank() || raw!=safe(raw) || m.timeCreated.toInstant()<Instant.now().minusSeconds(900) ||
            java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).toHexString()!=digest) denied()
    }

    private fun metadata(a:Message.Attachment,g:CollaborationGrant):EventFile {
        val name=safe(a.fileName).take(128)
        val type=InboundAttachment.type(a.fileName,a.size,a.contentType)
        return EventFile(a.id,name,type,a.size,"receive-files" in g.access && name==a.fileName && type!=null)
    }

    override fun forumCandidates(grant:CollaborationGrant,since:Instant):List<String> {
        if(!grant.projectForum()) denied()
        grant.validate()
        val bot=client()
        val forum=parent(grant) as? ForumChannel ?: denied()
        if(bot.selfUser.id!=PROJECT_BOT || !allowed(forum,Permission.MESSAGE_HISTORY) ||
            GatewayIntent.MESSAGE_CONTENT !in bot.gatewayIntents) denied()
        val author=peer(grant).user.id
        // Cache-only starter IDs. No title, history or implicit enrolment of an unknown thread.
        return forum.threadChannels.asSequence().filter {
            it.type==ChannelType.GUILD_PUBLIC_THREAD && it.guild.id==grant.guildId && it.parentChannel.id==grant.channelId &&
            !it.isArchived && !it.isLocked && it.id !in grant.threadIds && it.ownerId==author &&
            it.timeCreated.toInstant()>=since && it.id!=HANDLED_POST
        }.take(16).map {it.id}.toList().also {if(client()!==bot)denied()}
    }

    override fun eventInfo(grant:CollaborationGrant):EventInfo {
        val t=eventTarget(grant)
        return EventInfo(t.bot.selfUser.id,grant.guildId,t.channel.id,t.author,grant.direct())
    }

    override fun eventPage(grant:CollaborationGrant,after:String,since:Instant):EventPage {
        val t=eventTarget(grant)
        val messages=request(t.channel.getHistoryAfter(after,50)).retrievedHistory
            .filter {it.id.toULong()>after.toULong()}.sortedBy {it.id.toULong()}.take(50)
        val rows=messages.filter {eligible(it,grant,t,since)}.map {
            EventRow(it.id,it.author.id,it.timeCreated.toInstant().toString(),safe(eventText(it,t.bot.selfUser.id).take(4000)),
                it.attachments.take(10).map {a->metadata(a,grant)},
                it.contentRaw.length>AgentLogRedactor.MAX_LINE || it.attachments.size>10 ||
                    grant.projectForum() && (it.isEdited || it.embeds.isNotEmpty() || it.stickers.isNotEmpty() ||
                        it.messageReference!=null && it.messageReference?.channelId!=it.channelId))
        }
        if(client()!==t.bot) denied()
        return EventPage(t.bot.selfUser.id,grant.guildId,t.channel.id,t.author,grant.direct(),rows,
            messages.lastOrNull()?.id ?: after,messages.size==50)
    }

    override fun eventFile(grant:CollaborationGrant,request:FileRequest,since:Instant):DiscordUpload {
        if("receive-files" !in grant.access) denied()
        val t=eventTarget(grant)
        val original=request(t.channel.retrieveMessageById(request.message))
        if(original.id!=request.message || !eligible(original,grant,t,since)) denied()
        val a=original.attachments.take(10).singleOrNull {it.id==request.attachment} ?: denied()
        val meta=metadata(a,grant)
        if(!meta.eligible) denied()
        // Only a JDA-provided attachment proxy. Never accept a remote URL or local path.
        val future=a.proxy.download()
        val bytes=try {
            future.get(10,TimeUnit.SECONDS).use {it.readNBytes(meta.size+1)}
        } catch(_:Exception) {
            future.thenAccept {runCatching {it.close()}}
            discordError(HttpStatus.BAD_GATEWAY,"attachment_unavailable","첨부를 가져올 수 없습니다")
        }
        if(bytes.size!=meta.size || client()!==t.bot) denied()
        val info=try {InboundAttachment.inspect(meta,bytes)} catch(_:Exception) {denied()}
        return DiscordUpload(info,bytes)
    }

    private fun child(t:ThreadChannel,g:CollaborationGrant)=t.type==ChannelType.GUILD_PUBLIC_THREAD &&
        t.guild.id==g.guildId && t.parentChannel.id==g.channelId && (g.threadIds.isEmpty() || t.id in g.threadIds)

    // Archived threads are absent from the gateway cache. Resolve only via this exact public forum.
    private fun archived(forum:ForumChannel)=request(forum.retrieveArchivedPublicThreadChannels().limit(100))
    private fun thread(forum:ForumChannel,g:CollaborationGrant,id:String,allowArchived:Boolean):ThreadChannel {
        if(g.threadIds.isNotEmpty() && id !in g.threadIds) denied()
        val t=forum.guild.getThreadChannelById(id)
            ?: if(allowArchived) archived(forum).singleOrNull {it.id==id} else null
        if(t==null || t.id!=id || !child(t,g) || !allowArchived && (t.isArchived || t.isLocked)) denied()
        return t
    }
    private fun readable(g:CollaborationGrant)=parent(g).also {
        if("read" !in g.access || !allowed(it,Permission.MESSAGE_HISTORY)) denied()
    }
    override fun posts(grant:CollaborationGrant,archived:Boolean,before:String?,limit:Int):DiscordPage {
        val forum=readable(grant) as? ForumChannel ?: denied()
        val source=if(archived) archived(forum) else forum.threadChannels.sortedByDescending {it.id.toULong()}
        val rows=source.filter {it.isArchived==archived && child(it,grant)}
        val start=if(before==null) 0 else rows.indexOfFirst {it.id==before}.takeIf {it>=0}?.plus(1) ?: denied()
        val page=rows.drop(start).take(limit)
        readable(grant)
        return DiscordPage(page.map {mapOf("id" to it.id,"title" to safe(it.name),"archived" to it.isArchived,
            "tags" to it.appliedTags.map {tag->tag.id})},page.lastOrNull()?.id?.takeIf {start+page.size<rows.size},
            truncated=archived && source.size==100)
    }
    override fun history(grant:CollaborationGrant,threadId:String?,before:String?,limit:Int):DiscordPage {
        val parent=readable(grant)
        if(GatewayIntent.MESSAGE_CONTENT !in client().gatewayIntents)
            discordError(HttpStatus.FORBIDDEN,"message_content_disabled","봇에 Message Content 권한이 없습니다")
        val channel:GuildMessageChannel=if(threadId==null) parent as? TextChannel ?: denied()
            else thread(parent as? ForumChannel ?: denied(),grant,threadId,true)
        val messages=if(before==null) request(channel.history.retrievePast(limit))
            else request(channel.getHistoryBefore(before,limit)).retrievedHistory
        readable(grant)
        val rows=messages.take(limit).map {
            if(it.channelId!=channel.id || it.guild.id!=grant.guildId) denied()
            mapOf("id" to it.id,"content" to safe(it.contentRaw),"starter" to (it.id==threadId),
                "time" to it.timeCreated.toString())
        }
        return DiscordPage(rows,messages.lastOrNull()?.id?.takeIf {messages.size==limit})
    }

    override fun replies(grant:CollaborationGrant,route:TaskRoute,delivery:DiscordDelivery,before:String?,limit:Int):DiscordPage {
        val member=peer(grant)
        if("handoff" !in grant.access || client().selfUser.id!=route.origin || member.user.id!=route.identity ||
            delivery.direct!=grant.direct() || delivery.guildId!=grant.guildId || limit !in 1..50) denied()
        val channel:net.dv8tion.jda.api.entities.channel.middleman.MessageChannel=if(grant.direct()) {
            if("dm-replies" !in grant.access || member.user.isBot) denied()
            privateChannel(member)
        } else {
            val forum=parent(grant) as? ForumChannel ?: denied()
            if(!allowed(forum,Permission.MESSAGE_HISTORY) || GatewayIntent.MESSAGE_CONTENT !in client().gatewayIntents) denied()
            thread(forum,grant,delivery.threadId ?: denied(),false)
        }
        if(channel.id!=delivery.channelId) denied()
        val messages=(if(before==null) request(channel.history.retrievePast(limit))
            else request(channel.getHistoryBefore(before,limit)).retrievedHistory).take(limit)
        val rows=messages.distinctBy {it.id}.mapNotNull {m->
            if(m.channelId!=delivery.channelId || m.isFromGuild==grant.direct() ||
                !grant.direct() && m.guild.id!=grant.guildId || m.isWebhookMessage ||
                m.author.id==route.origin || m.author.id!=route.identity || m.author.isBot!=member.user.isBot ||
                m.id.toULong()<=delivery.messageId.toULong()) return@mapNotNull null
            val reply=route.parse(m.contentRaw,delivery.messageId) ?: return@mapNotNull null
            mapOf("id" to m.id,"author" to m.author.id,"reply" to reply.copy(output=safe(reply.output)))
        }
        return DiscordPage(rows,messages.lastOrNull()?.id?.takeIf {messages.size==limit && it.toULong()>delivery.messageId.toULong()})
    }

    private data class Target(val parent:GuildChannel,val thread:ThreadChannel?,val recipient:DiscordRecipient)
    private fun target(g:CollaborationGrant,d:DiscordDraft):Target {
        if("send" !in g.access || d.channelId!=g.channelId) denied()
        val c=parent(g)
        val t=d.threadId?.let {thread(c as? ForumChannel ?: denied(),g,it,false)}
        if(t==null && g.threadIds.isNotEmpty()) denied()
        if(!allowed(c,if(t==null) Permission.MESSAGE_SEND else Permission.MESSAGE_SEND_IN_THREADS)) denied()
        if(d.attachment!=null && ("attach" !in g.access || !allowed(c,Permission.MESSAGE_ATTACH_FILES))) denied()
        if(c is ForumChannel && t==null) {
            require(d.title!=null && (!c.isTagRequired || d.tags.isNotEmpty()))
            require(d.tags.all {id->c.availableTags.any {it.id==id && !it.isModerated}})
        } else require(d.title==null && d.tags.isEmpty())
        return Target(c,t,DiscordRecipient(g.guildId,c.id,safe(c.name),t?.id,t?.name?.let(::safe),client().selfUser.id))
    }
    override fun recipient(grant:CollaborationGrant,draft:DiscordDraft):DiscordRecipient {
        if(grant.direct()!=draft.direct || draft.channelId!=grant.channelId) denied()
        if(draft.mentionId!=null && ("mention" !in grant.access || draft.mentionId!=grant.peer?.id)) denied()
        val member=grant.peer?.let {peer(grant)}
        val who=member?.let(::identity)
        if(grant.direct()) {
            if(who==null || who.id!=draft.channelId || who.kind!="user") denied()
            if("dm-send" !in grant.access) denied()
            val channelId=draft.replyTo?.let {id->
                if("dm-read" !in grant.access || !snowflake(id)) denied()
                val dm=privateChannel(member)
                val original=request(dm.retrieveMessageById(id))
                if(original.id!=id || !inbound(original,dm.id,who.id)) denied()
                verifyReference(original,draft)
                dm.id
            }
            return DiscordRecipient(grant.guildId,who.id,"DM",null,null,client().selfUser.id,who,true,channelId)
        }
        draft.replyTo?.let {id->
            if("events" !in grant.access || !snowflake(id)) denied()
            val t=eventTarget(grant)
            val m=request(t.channel.retrieveMessageById(id))
            if(m.id!=id || t.channel.id!=(draft.threadId ?: draft.channelId) ||
                !eligible(m,grant,t,Instant.now().minusSeconds(DM_WINDOW))) denied()
            verifyReference(m,draft)
        }
        return target(grant,draft).recipient.copy(identity=who)
    }
    override fun deliver(grant:CollaborationGrant,preview:DiscordPreview,authorized:()->Boolean):DiscordDelivery {
        val d=preview.draft
        val bot=client()
        val recipient=preview.recipient
        if(!authorized() || recipient.botId!=bot.selfUser.id || recipient.direct!=grant.direct()) denied()
        val target=if(!grant.direct()) target(grant,d) else null
        val parent=target?.parent
        val thread=target?.thread
        if(target!=null && target.recipient!=recipient.copy(identity=null)) denied()
        val member=grant.peer?.let {peer(grant)}
        if(member?.let(::identity)!=recipient.identity) denied()
        val builder=MessageCreateBuilder().setContent(d.body).setAllowedMentions(emptyList())
            .mentionRepliedUser(false).setSuppressEmbeds(true)
        d.mentionId?.let {
            if(grant.direct() || "mention" !in grant.access || recipient.identity?.id!=it) denied()
            builder.mentionUsers(listOf(it))
        }
        d.attachment?.let {file->
            val bytes=requireNotNull(preview.payload)
            require(file.size==bytes.size && file.sha256==java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
            builder.addFiles(net.dv8tion.jda.api.utils.FileUpload.fromData(bytes,file.name))
        }
        builder.build().use {data->
            val check=java.util.function.BooleanSupplier {
                authorized() && runCatching {
                    client()===bot && (if(grant.direct()) guild(grant.guildId).id==grant.guildId
                        else target(grant,d).recipient==recipient.copy(identity=null))
                }.getOrDefault(false)
            }
            val message:Message
            val destination:String
            if(grant.direct()) {
                if(member==null || member.user.isBot || member.user.id!=d.channelId || !check.asBoolean) denied()
                val dm=privateChannel(member)
                if(!check.asBoolean) denied()
                if("dm-send" !in grant.access || d.replyTo!=null &&
                    ("dm-read" !in grant.access || recipient.dmChannelId!=dm.id)) denied()
                val action=dm.sendMessage(data)
                d.replyTo?.let {action.setMessageReference(it);action.failOnInvalidReply(true)}
                action.setCheck(check)
                message=request(action)
                if(message.isFromGuild || message.channelId!=dm.id || message.author.id!=recipient.botId) denied()
                return DiscordDelivery(grant.guildId,dm.id,message.id,message.jumpUrl,recipientId=d.channelId,direct=true)
            } else if(parent is ForumChannel && thread==null) {
                val tags=d.tags.map {id->parent.availableTags.single {it.id==id && !it.isModerated}}
                val action=parent.createForumPost(requireNotNull(d.title),data)
                action.setTags(tags)
                action.setCheck(check)
                val post=request(action)
                if(!child(post.threadChannel,grant)) denied()
                message=post.message
                destination=post.threadChannel.id
            } else {
                val channel=thread ?: (parent as? TextChannel ?: denied())
                val action=channel.sendMessage(data)
                d.replyTo?.let {
                    if("events" !in grant.access) denied()
                    action.setMessageReference(it)
                    action.failOnInvalidReply(true)
                }
                action.setCheck(check)
                message=request(action)
                destination=channel.id
            }
            if(message.guild.id!=grant.guildId || message.channelId!=destination || message.author.id!=recipient.botId) denied()
            return DiscordDelivery(grant.guildId,destination,message.id,message.jumpUrl,destination.takeIf {parent is ForumChannel},recipient.identity?.id)
        }
    }
}
