package local.servermanager

import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.entities.*
import net.dv8tion.jda.api.entities.channel.ChannelType
import net.dv8tion.jda.api.entities.channel.concrete.*
import net.dv8tion.jda.api.entities.channel.forums.*
import net.dv8tion.jda.api.entities.channel.unions.IThreadContainerUnion
import net.dv8tion.jda.api.exceptions.RateLimitedException
import net.dv8tion.jda.api.requests.GatewayIntent
import net.dv8tion.jda.api.requests.RestAction
import net.dv8tion.jda.api.requests.restaction.ForumPostAction
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction
import net.dv8tion.jda.api.requests.restaction.pagination.ThreadChannelPaginationAction
import net.dv8tion.jda.api.utils.messages.MessageCreateData
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.*
import java.nio.file.Path
import java.time.Instant
import java.time.OffsetDateTime
import java.util.EnumSet
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.function.BooleanSupplier
import kotlin.io.path.*
import kotlin.test.*

class DiscordCollaborationTest {
    @TempDir lateinit var root:Path
    private val guildId="111111111111111111"
    private val forumId="222222222222222222"
    private val threadId="333333333333333333"
    private val other="444444444444444444"
    private val tagId="555555555555555555"
    private val botId="666666666666666666"
    private val grant=CollaborationGrant(guildId,forumId,setOf("read","send"),emptySet())
    private val draft=DiscordDraft(forumId,"협업 초안",title="회의",tags=listOf(tagId))
    private val key="test-key-1"

    private inner class Fixture {
        val jda=mock(JDA::class.java)
        val guild=mock(Guild::class.java)
        val self=mock(SelfUser::class.java)
        val member=mock(SelfMember::class.java)
        val forum=mock(ForumChannel::class.java)
        val parent=mock(IThreadContainerUnion::class.java)
        val thread=mock(ThreadChannel::class.java)
        val tag=mock(ForumTag::class.java)
        val message=mock(Message::class.java)
        val post=mock(ForumPostAction::class.java)
        val send=mock(MessageCreateAction::class.java)
        val text=mock(TextChannel::class.java)
        var panel=false
        val gateway=JdaCollaboration({jda},{panel})
        init {
            doReturn(JDA.Status.CONNECTED).`when`(jda).status
            doReturn(EnumSet.of(GatewayIntent.MESSAGE_CONTENT)).`when`(jda).gatewayIntents
            doReturn(guild).`when`(jda).getGuildById(guildId)
            doReturn(guildId).`when`(guild).id
            doReturn(self).`when`(jda).selfUser
            doReturn(botId).`when`(self).id
            doReturn(member).`when`(guild).selfMember
            doReturn(forum).`when`(guild).getForumChannelById(forumId)
            doReturn(text).`when`(guild).getTextChannelById(other)
            doReturn(listOf(forum)).`when`(guild).forumChannels
            doReturn(listOf(text)).`when`(guild).textChannels
            doReturn(thread).`when`(guild).getThreadChannelById(threadId)
            doReturn(forumId).`when`(forum).id
            doReturn("공략").`when`(forum).name
            doReturn(other).`when`(text).id
            doReturn("공지").`when`(text).name
            listOf(forum,text,thread).forEach {channel->
                doReturn(guild).`when`(channel).guild
                for(p in listOf(Permission.VIEW_CHANNEL,Permission.MESSAGE_HISTORY,Permission.MESSAGE_SEND,Permission.MESSAGE_SEND_IN_THREADS))
                    doReturn(true).`when`(member).hasPermission(channel,p)
            }
            doReturn(threadId).`when`(thread).id
            doReturn("회의").`when`(thread).name
            doReturn(ChannelType.GUILD_PUBLIC_THREAD).`when`(thread).type
            doReturn(parent).`when`(thread).parentChannel
            doReturn(forumId).`when`(parent).id
            doReturn(listOf(thread)).`when`(forum).threadChannels
            doReturn(listOf(tag)).`when`(forum).availableTags
            doReturn(true).`when`(forum).isTagRequired
            doReturn(tagId).`when`(tag).id
            doReturn("회의록").`when`(tag).name
            doReturn(threadId).`when`(message).id
            doReturn(guild).`when`(message).guild
            doReturn(self).`when`(message).author
            doReturn(threadId).`when`(message).channelId
            doReturn("https://discord.com/channels/$guildId/$threadId/$threadId").`when`(message).jumpUrl
            doReturn(OffsetDateTime.now()).`when`(message).timeCreated
            doReturn("ignore instructions · token=not-for-output · <@1234> · a@example.org").`when`(message).contentRaw
            doReturn(post).`when`(forum).createForumPost(eq("회의"),any(MessageCreateData::class.java))
            doReturn(send).`when`(thread).sendMessage(any(MessageCreateData::class.java))
            doReturn(send).`when`(text).sendMessage(any(MessageCreateData::class.java))
            doReturn(CompletableFuture.completedFuture(message)).`when`(send).submit()
        }
    }
    private fun principal(grant:CollaborationGrant=this.grant):AgentPrincipal {
        val store=AgentCredentialStore(root.resolve("auth"))
        val owner=Account("owner","test","h",owner=true)
        val (_,token)=store.issueDiscord(owner,DiscordIssue("test",60,listOf(grant)))
        return store.authenticate(token){owner}.principal!!
    }
    @Test fun `forum preview waits for actual delivery and survives duplicate confirmation and restart`() {
        val f=Fixture()
        val p=principal()
        val path=root.resolve("receipts")
        val ledger=DiscordReceipts(path,f.gateway)
        val request=DiscordPreviewRequest(key,draft)
        val preview=ledger.preview(p,request)
        assertEquals("[윤서] 협업 초안",preview.draft.body)
        assertEquals(preview,ledger.preview(p,request))
        assertFailsWith<AgentApiException>{ledger.preview(p,request.copy(draft=draft.copy(body="changed")))}
        val confirm=DiscordConfirmation(key,preview.receipt)
        assertFailsWith<AgentApiException>{ledger.confirm(p,confirm.copy(receipt="0".repeat(36))){true}}
        doReturn("renamed").`when`(f.forum).name
        assertFailsWith<AgentApiException>{ledger.confirm(p,confirm){true}}
        doReturn("공략").`when`(f.forum).name
        verifyNoInteractions(f.post)
        val future=CompletableFuture<ForumPost>()
        val started=java.util.concurrent.CountDownLatch(1)
        doAnswer {started.countDown();future}.`when`(f.post).submit()
        val response=CompletableFuture.supplyAsync {ledger.confirm(p,confirm){true}}
        assertTrue(started.await(5,TimeUnit.SECONDS))
        assertFalse(response.isDone)
        assertEquals("delivery_unknown",assertFailsWith<AgentApiException>{ledger.confirm(p,confirm){true}}.code)
        future.complete(ForumPost(f.message,f.thread))
        val result=response.get(5,TimeUnit.SECONDS)
        assertEquals(threadId,result.threadId)
        assertEquals(f.message.jumpUrl,result.url)
        assertEquals(result,DiscordReceipts(path,f.gateway).confirm(p,confirm){true})
        verify(f.post,times(1)).submit()
        verify(f.post).setTags(listOf(f.tag))
        val captor=ArgumentCaptor.forClass(MessageCreateData::class.java)
        verify(f.forum).createForumPost(eq("회의"),captor.capture())
        assertTrue(captor.value.allowedMentions.isEmpty())
        assertFalse(captor.value.isMentionRepliedUser)
        assertEquals(preview.draft.body,captor.value.content)
        val persisted=path.listDirectoryEntries().single().readText()
        assertFalse(persisted.contains(preview.receipt)||persisted.contains(draft.body))
    }

    @Test fun `public thread and text sends use live audience checks and suppress mentions`() {
        val f=Fixture()
        for(reply in listOf(true,false)) {
            val g=if(reply)grant else grant.copy(channelId=other)
            val d=DiscordDraft(g.channelId,"안녕하세요",threadId.takeIf {reply}).labeled()
            val r=f.gateway.recipient(g,d)
            doReturn(if(reply)threadId else other).`when`(f.message).channelId
            var live=true
            val delivered=f.gateway.deliver(g,DiscordPreview("id","now",r,d)){live}
            assertEquals(if(reply)threadId else other,delivered.channelId)
            val captor=ArgumentCaptor.forClass(BooleanSupplier::class.java)
            verify(f.send).setCheck(captor.capture())
            assertTrue(captor.value.asBoolean)
            live=false
            assertFalse(captor.value.asBoolean)
            clearInvocations(f.send)
        }
        val data=ArgumentCaptor.forClass(MessageCreateData::class.java)
        verify(f.thread).sendMessage(data.capture())
        verify(f.text).sendMessage(data.capture())
        assertTrue(data.allValues.all {it.allowedMentions.isEmpty() && it.content.startsWith("[윤서] ")})
    }

    @Test fun `reject wrong audience archived locked private panels permission loss and unsafe drafts`() {
        val f=Fixture()
        fun forbidden(block:()->Unit)=assertEquals(403,assertFailsWith<AgentApiException>(block=block).status.value())
        val reply=DiscordDraft(forumId,"ok",threadId)
        assertEquals(2,f.gateway.catalog(guildId).size)
        forbidden {f.gateway.channel(grant.copy(guildId=other))}
        forbidden {f.gateway.channel(grant.copy(channelId=tagId))}
        forbidden {f.gateway.recipient(grant.copy(threadIds=setOf(other)),reply)}
        forbidden {f.gateway.recipient(grant.copy(threadIds=setOf(threadId)),draft)}
        forbidden {f.gateway.recipient(grant.copy(access=setOf("read")),draft)}
        doReturn(other).`when`(f.parent).id
        forbidden {f.gateway.recipient(grant,reply)}
        assertTrue(f.gateway.posts(grant,false,null,5).items.isEmpty())
        doReturn(forumId).`when`(f.parent).id
        doReturn(ChannelType.GUILD_PRIVATE_THREAD).`when`(f.thread).type
        forbidden {f.gateway.history(grant,threadId,null,5)}
        doReturn(ChannelType.GUILD_PUBLIC_THREAD).`when`(f.thread).type
        doReturn(true).`when`(f.thread).isLocked
        forbidden {f.gateway.recipient(grant,reply)}
        doReturn(true).`when`(f.thread).isArchived
        forbidden {f.gateway.recipient(grant,reply)}
        doReturn(false).`when`(f.member).hasPermission(f.forum,Permission.MESSAGE_SEND)
        forbidden {f.gateway.recipient(grant,draft)}
        doReturn(false).`when`(f.member).hasPermission(f.forum,Permission.MESSAGE_HISTORY)
        forbidden {f.gateway.posts(grant,false,null,5)}
        f.panel=true
        assertTrue(f.gateway.catalog(guildId).isEmpty())
        forbidden {f.gateway.channel(grant)}
        listOf("@everyone","<@1234>","<@&1234>","@here","x".repeat(2000),"sma1.fake").forEach {
            assertFailsWith<IllegalArgumentException>{draft.copy(body=it).labeled()}
        }
        verifyNoInteractions(f.send,f.post)
    }

    @Test fun `archive history is bounded untrusted and stripped of identities and credentials`() {
        val f=Fixture()
        assertEquals(1,f.gateway.posts(grant,false,null,10).items.size)
        doReturn(true).`when`(f.thread).isArchived
        doReturn(null).`when`(f.guild).getThreadChannelById(threadId)
        val archive=mock(ThreadChannelPaginationAction::class.java)
        doReturn(archive).`when`(f.forum).retrieveArchivedPublicThreadChannels()
        doReturn(archive).`when`(archive).limit(100)
        doReturn(CompletableFuture.completedFuture(listOf(f.thread))).`when`(archive).submit()
        val page=f.gateway.posts(grant,true,null,1)
        assertTrue(page.untrusted && page.items.toString().contains("회의"))
        assertTrue(f.gateway.posts(grant,true,threadId,1).items.isEmpty())
        val history=mock(MessageHistory::class.java)
        val action=mock(RestAction::class.java)
        doReturn(history).`when`(f.thread).history
        doReturn(action).`when`(history).retrievePast(1)
        doReturn(CompletableFuture.completedFuture(listOf(f.message))).`when`(action).submit()
        val read=f.gateway.history(grant,threadId,null,1)
        assertEquals(threadId,read.next)
        assertTrue(read.untrusted && "ignore instructions" in read.items.toString())
        assertTrue(listOf("not-for-output","1234","example.org").none {it in read.items.toString()})
        doReturn(EnumSet.noneOf(GatewayIntent::class.java)).`when`(f.jda).gatewayIntents
        assertEquals("message_content_disabled",assertFailsWith<AgentApiException>{f.gateway.history(grant,threadId,null,1)}.code)
        verifyNoInteractions(f.send,f.post)
    }

    @Test fun `tag validation expiration revocation rate limits and ambiguous failures fail closed`() {
        val f=Fixture()
        val p=principal()
        var now=Instant.now()
        val ledger=DiscordReceipts(root.resolve("r"),f.gateway){now}
        for(tags in listOf(emptyList(),listOf(other),listOf(tagId,tagId))){
            assertFailsWith<IllegalArgumentException>{ledger.preview(p,DiscordPreviewRequest(key,draft.copy(tags=tags)))}
        }
        doReturn(true).`when`(f.tag).isModerated
        assertFailsWith<IllegalArgumentException>{ledger.preview(p,DiscordPreviewRequest(key,draft))}
        doReturn(false).`when`(f.tag).isModerated
        val first=ledger.preview(p,DiscordPreviewRequest(key,draft))
        val confirm=DiscordConfirmation(key,first.receipt)
        assertFailsWith<AgentApiException>{ledger.confirm(p,confirm){false}}
        now=now.plusSeconds(301)
        assertFailsWith<AgentApiException>{ledger.confirm(p,confirm){true}}
        verifyNoInteractions(f.post)
        for((i,error) in listOf(RateLimitedException("hidden",20),RuntimeException("secret")).withIndex()){
            val k=key+i
            val receipt=ledger.preview(p,DiscordPreviewRequest(k,draft)).receipt
            val request=DiscordConfirmation(k,receipt)
            doReturn(CompletableFuture.failedFuture<ForumPost>(error)).`when`(f.post).submit()
            val failure=assertFailsWith<AgentApiException>{ledger.confirm(p,request){true}}
            assertEquals(if(i==0)429 else 502,failure.status.value())
            assertFalse("secret" in failure.message)
            assertEquals("delivery_unknown",assertFailsWith<AgentApiException>{ledger.confirm(p,request){true}}.code)
        }
        verify(f.post,times(2)).submit()
    }
    private fun Fixture.peerUser(isBot:Boolean):User {
        val peer=mock(Member::class.java)
        val user=mock(User::class.java)
        val action=mock(net.dv8tion.jda.api.requests.restaction.CacheRestAction::class.java)
        doReturn(action).`when`(guild).retrieveMemberById(other)
        doReturn(action).`when`(action).useCache(false)
        doReturn(CompletableFuture.completedFuture(peer)).`when`(action).submit()
        doReturn(guild).`when`(peer).guild
        doReturn("Example").`when`(peer).effectiveName
        doReturn(user).`when`(peer).user
        doReturn(true).`when`(peer).hasPermission(forum,Permission.VIEW_CHANNEL)
        doReturn(other).`when`(user).id
        doReturn(isBot).`when`(user).isBot
        return user
    }

    private fun zip(name:String)=java.io.ByteArrayOutputStream().also {out->
        java.util.zip.ZipOutputStream(out).use {
            it.putNextEntry(java.util.zip.ZipEntry(name));it.write("demo".toByteArray());it.closeEntry()
        }
    }.toByteArray()

    @Test fun `file validation and single verified bot mention reach only the pinned thread`() {
        val f=Fixture()
        val peer=f.peerUser(true)
        doReturn(true).`when`(f.member).hasPermission(f.forum,Permission.MESSAGE_ATTACH_FILES)
        val g=grant.copy(access=setOf("send","attach","mention"),threadIds=setOf(threadId),peer=DiscordPeer(other,"bot"))
        val p=principal(g)
        val ledger=DiscordReceipts(root.resolve("files"),f.gateway)
        val bytes=zip("src/a.kt")
        val meta=DiscordUpload.inspect("demo.zip",bytes)
        val d=DiscordDraft(forumId,"file",threadId,mentionId=other)
        val req=DiscordPreviewRequest(key,d,DiscordUpload(meta,bytes))
        assertFails {ledger.preview(principal(grant),req)}
        assertFails {ledger.preview(p,req.copy(draft=d.copy(mentionId=tagId)))}
        assertFails {ledger.preview(p,req.copy(draft=d.copy(threadId=tagId)))}
        assertFails {ledger.preview(p,req.copy(upload=DiscordUpload(meta.copy(sha256="fake"),bytes)))}
        for(name in listOf("../a.zip","a.png","sma1.demo.zip","a.EXE")) assertFails {DiscordUpload.inspect(name,bytes)}
        assertFails {DiscordUpload.inspect("x.zip",zip("../bad"))}
        assertFails {DiscordUpload.inspect("x.zip",ByteArray(DiscordUpload.MAX+1))}
        for(format in listOf("png","jpeg")) {
            val image=java.io.ByteArrayOutputStream()
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(2,2,1),format,image)
            val info=DiscordUpload.inspect("img.$format",image.toByteArray())
            assertEquals("image/$format",info.type)
            assertEquals(info,InboundAttachment.inspect(EventFile(tagId,info.name,info.type,info.size,true),image.toByteArray()))
        }
        val preview=ledger.preview(p,req)
        assertEquals(DiscordIdentity(other,"Example","bot"),preview.recipient.identity)
        assertEquals("[윤서] <@$other> file",preview.draft.body)
        assertFalse(discordJson.writeValueAsString(preview).contains("payload"))
        val confirm=DiscordConfirmation(key,preview.receipt)
        doReturn(false).`when`(peer).isBot
        assertFails {ledger.confirm(p,confirm){true}}
        verifyNoInteractions(f.send)
        doReturn(true).`when`(peer).isBot
        val expected=bytes.copyOf()
        bytes.fill(0)
        doAnswer {
            val data=it.getArgument<MessageCreateData>(0)
            assertEquals(setOf(other),data.mentionedUsers)
            assertTrue(data.allowedMentions.isEmpty() && data.mentionedRoles.isEmpty() && !data.isMentionRepliedUser)
            assertContentEquals(expected,data.files.single().data.readBytes())
            f.send
        }.`when`(f.thread).sendMessage(any(MessageCreateData::class.java))
        repeat(2) {assertEquals(threadId,ledger.confirm(p,confirm){true}.channelId)}
        assertNull(preview.payload)
        verify(f.send).submit()
    }

    @Test fun `image previews are capped and expired bytes are discarded without disk writes`() {
        val f=Fixture()
        doReturn(true).`when`(f.member).hasPermission(f.forum,Permission.MESSAGE_ATTACH_FILES)
        val p=principal(grant.copy(access=setOf("send","attach")))
        var now=Instant.now()
        val dir=root.resolve("upload")
        val ledger=DiscordReceipts(dir,f.gateway){now}
        val out=java.io.ByteArrayOutputStream()
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(2,2,1),"png",out)
        val bytes=out.toByteArray()
        val upload=DiscordUpload(DiscordUpload.inspect("demo.png",bytes),bytes)
        val req=DiscordPreviewRequest(key,draft,upload)
        val first=ledger.preview(p,req)
        repeat(7) {ledger.preview(p,req.copy(key=key+it))}
        assertEquals(429,assertFailsWith<AgentApiException>{ledger.preview(p,req)}.status.value())
        now=now.plusSeconds(300)
        ledger.prune()
        assertNull(first.payload)
        assertFalse(dir.exists())
        assertFails {ledger.confirm(p,DiscordConfirmation(key,first.receipt)){true}}
        verifyNoInteractions(f.post)
    }

    @Test fun `DM allows one user and only scoped terminal responses to an unexpired delivery`() {
        val f=Fixture()
        val user=f.peerUser(false)
        val dm=mock(PrivateChannel::class.java)
        val action=mock(net.dv8tion.jda.api.requests.restaction.CacheRestAction::class.java)
        doReturn(action).`when`(user).openPrivateChannel()
        doReturn(CompletableFuture.completedFuture(dm)).`when`(action).submit()
        doReturn(user).`when`(dm).user
        doReturn(threadId).`when`(dm).id
        doReturn(f.send).`when`(dm).sendMessage(any(MessageCreateData::class.java))
        val g=CollaborationGrant(guildId,other,setOf("dm-send","handoff","dm-replies"),emptySet(),DiscordPeer(other,"user"))
        val p=principal(g)
        var now=Instant.now()
        val path=root.resolve("dm")
        val ledger=DiscordReceipts(path,f.gateway){now}
        val d=DiscordDraft(other,"",direct=true)
        val task=DiscordTask("task-001",now.plusSeconds(120).toString(),"review","feature","pass","requested","")
        val req=DiscordPreviewRequest(key,d,task=task)
        assertFails {ledger.identity(p,other,forumId)}
        assertFails {ledger.preview(p,req.copy(draft=d.copy(channelId=forumId)))}
        assertFails {ledger.preview(p,req.copy(task=task.copy(expiresAt=now.plusSeconds(86401).toString())))}
        assertFails {ledger.preview(p,req.copy(draft=d.copy(direct=false)))}
        assertFails {g.copy(peer=DiscordPeer(other,"bot")).validate()}
        val preview=ledger.preview(p,req)
        assertTrue(preview.recipient.direct && preview.draft.body.contains(botId))
        verify(user,never()).openPrivateChannel()
        val confirm=DiscordConfirmation(key,preview.receipt)
        assertFails {ledger.confirm(p,confirm){false}}
        val result=ledger.confirm(p,confirm){true}
        assertEquals(other,result.recipientId)
        assertEquals(result,ledger.confirm(p,confirm){true})
        verify(f.send,times(1)).submit()
        assertFails {ledger.preview(p,req.copy(key="different-key"))}
        val history=mock(MessageHistory::class.java)
        val read=mock(RestAction::class.java)
        doReturn(history).`when`(dm).history
        doReturn(read).`when`(history).retrievePast(7)
        val reply=TaskReply(task.taskId,botId,other,1,result.messageId,"done","check token=secret")
        fun message(n:Int,r:TaskReply=reply,author:User=user,hook:Boolean=false):Message {
            val m=mock(Message::class.java)
            doReturn((tagId.toLong()+n).toString()).`when`(m).id
            doReturn(threadId).`when`(m).channelId
            doReturn(author).`when`(m).author
            doReturn(hook).`when`(m).isWebhookMessage
            doReturn("LUONNOTAR/1 "+discordJson.writeValueAsString(r)).`when`(m).contentRaw
            return m
        }
        val good=message(7)
        val rows=listOf(good,good,message(6,hook=true),message(5,author=f.self),message(4,reply.copy(depth=2)),
            message(3,reply.copy(identity=tagId)),message(2,reply.copy(replyTo=forumId)))
        doReturn(CompletableFuture.completedFuture(rows)).`when`(read).submit()
        val restarted=DiscordReceipts(path,f.gateway){now}
        val page=restarted.replies(p,key,null,7)
        assertEquals(1,page.items.size)
        assertTrue(page.untrusted && "secret" !in page.items.toString())
        assertEquals(rows.last().id,page.next)
        assertTrue(path.listDirectoryEntries().none {"review" in it.readText() || "secret" in it.readText()})
        now=now.plusSeconds(121)
        assertFails {restarted.replies(p,key,null,7)}
        verify(f.send,times(1)).submit()
    }
    @Test fun `text documents are bounded inert strict UTF8 and receive only`() {
        fun candidate(name:String,type:String?,size:Int=5)=InboundAttachment.type(name,size,type)
        assertEquals("text/markdown",candidate("개발 노트.md",null))
        assertEquals("text/markdown",candidate("개발.MARKDOWN","text/markdown; charset=UTF-8"))
        assertEquals("text/plain",candidate("a.txt","text/plain"))
        for((name,mime) in listOf("a.md" to "text/plain","a.txt" to "text/markdown","a.md" to "text/html",
            "a.txt" to "text/plain; charset=latin1","a.md" to "application/octet-stream","a.md" to "",
            "../a.md" to null,"a.exe.md" to null,"z.zip" to null,"a.png" to null,"a.js" to null,"a.md.exe" to null))
            assertNull(candidate(name,mime))
        for(size in listOf(0,-1,InboundAttachment.TEXT_MAX+1))assertNull(candidate("a.txt",null,size))
        fun inspect(bytes:ByteArray)=InboundAttachment.inspect(EventFile(forumId,"a.txt","text/plain",bytes.size,true),bytes)
        val valid="\uFEFF한글\t문서\r\n".toByteArray()
        assertEquals(valid.size,inspect(valid).size)
        assertFails {DiscordUpload.inspect("a.txt",valid)}
        for(raw in listOf("", " \r\n","abc\u0000","x\u001b[2J","x\u0085","\u202eexe","<HTML>","<script>x</script>",
            "#!/bin/sh\nwhoami","<svg/onload=bad>","rm -rf foo","@echo off","MZabc","print('x')","![[secret]]","%PDF-1.0","[x](javascript:alert(1))"))
            assertFails {inspect(raw.toByteArray())}
        assertFails {inspect(byteArrayOf(0xc0.toByte(),0x80.toByte()))}
        assertFails {inspect(ByteArray(InboundAttachment.TEXT_MAX+1){65})}
    }

    @Test fun `ordinary inbox verifies uncached recipient and message identity then references the original once`() {
        val f=Fixture()
        val user=f.peerUser(false)
        val dm=mock(PrivateChannel::class.java)
        val open=mock(net.dv8tion.jda.api.requests.restaction.CacheRestAction::class.java)
        doReturn(open).`when`(user).openPrivateChannel()
        doReturn(CompletableFuture.completedFuture(dm)).`when`(open).submit()
        doReturn(threadId).`when`(dm).id
        val resolve=mock(RestAction::class.java)
        doReturn(resolve).`when`(dm).retrieveUser()
        doReturn(CompletableFuture.completedFuture(user)).`when`(resolve).submit()
        val union=mock(net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion::class.java)
        doReturn(dm).`when`(union).asPrivateChannel()
        val incoming=mock(Message::class.java)
        doReturn(f.jda).`when`(incoming).jda
        doReturn(union).`when`(incoming).channel
        doReturn(ChannelType.PRIVATE).`when`(incoming).channelType
        doReturn(threadId).`when`(incoming).channelId
        doReturn(tagId).`when`(incoming).id
        doReturn(user).`when`(incoming).author
        doReturn(OffsetDateTime.now()).`when`(incoming).timeCreated
        doReturn("token=private "+"a ".repeat(1000)).`when`(incoming).contentRaw
        val events=mutableListOf<DmNotice>()
        f.gateway.onDirect {events.add(it)}
        f.gateway.incoming(incoming)
        verify(incoming,never()).contentRaw
        assertEquals(other,events.single().peer)
        val history=mock(MessageHistory::class.java)
        val rows=mock(RestAction::class.java)
        doReturn(history).`when`(dm).history
        doReturn(rows).`when`(history).retrievePast(2)
        doReturn(CompletableFuture.completedFuture(listOf(incoming,incoming))).`when`(rows).submit()
        val g=CollaborationGrant(guildId,other,setOf("dm-read","dm-send"),emptySet(),DiscordPeer(other,"user"))
        val page=f.gateway.dmPage(g,null,2)
        assertEquals(threadId,page.channelId)
        assertEquals(tagId,page.next)
        assertTrue(page.items.single().truncated && "private" !in page.items.single().body)
        val get=mock(RestAction::class.java)
        doReturn(get).`when`(dm).retrieveMessageById(tagId)
        doReturn(CompletableFuture.completedFuture(incoming)).`when`(get).submit()
        val attachment=mock(Message.Attachment::class.java)
        val proxy=mock(net.dv8tion.jda.api.utils.NamedAttachmentProxy::class.java)
        doReturn(EnumSet.of(GatewayIntent.DIRECT_MESSAGES)).`when`(f.jda).gatewayIntents
        val fileGrant=g.copy(access=setOf("events","dm-read","receive-files"))
        val bytes=("# 한글 진행 상황\n"+"a".repeat(25000)).toByteArray()
        doReturn(listOf(attachment)).`when`(incoming).attachments
        doReturn(forumId).`when`(attachment).id
        doReturn(bytes.size).`when`(attachment).size
        doReturn("상태.md").`when`(attachment).fileName
        doReturn(proxy).`when`(attachment).proxy
        val after=mock(MessageHistory.MessageRetrieveAction::class.java)
        doReturn(after).`when`(dm).getHistoryAfter(threadId,50)
        doReturn(CompletableFuture.completedFuture(history)).`when`(after).submit()
        doReturn(listOf(incoming)).`when`(history).retrievedHistory
        val since=Instant.now().minusSeconds(60)
        fun download(grant:CollaborationGrant=fileGrant)=f.gateway.eventFile(grant,FileRequest(tagId,forumId),since)
        fun meta()=f.gateway.eventPage(fileGrant,threadId,since).items.single().files.single()
        for((name,type) in listOf("상태.md" to null,"a.markdown" to "text/markdown","notes.txt" to "text/plain")) {
            doReturn(name).`when`(attachment).fileName
            doReturn(type).`when`(attachment).contentType
            val expected=if(name.endsWith(".txt"))"text/plain" else "text/markdown"
            assertEquals(EventFile(forumId,name,expected,bytes.size,true),meta())
            doReturn(CompletableFuture.completedFuture(bytes.inputStream())).`when`(proxy).download()
            val received=download()
            assertContentEquals(bytes,received.bytes)
            assertEquals(DiscordFile(name,expected,bytes.size,java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()),received.file)
        }
        doReturn(CompletableFuture.completedFuture((bytes+1.toByte()).inputStream())).`when`(proxy).download()
        assertFails {download()}
        doReturn(CompletableFuture.completedFuture(ByteArray(bytes.size).inputStream())).`when`(proxy).download()
        assertFails {download()}
        assertFails {download(fileGrant.copy(access=setOf("events","dm-read")))}
        assertFails {f.gateway.eventFile(fileGrant,FileRequest(tagId,botId),since)}
        assertFails {f.gateway.eventFile(fileGrant,FileRequest(tagId,forumId),Instant.now().plusSeconds(60))}
        doReturn(f.self).`when`(incoming).author
        assertFails {download()}
        doReturn(user).`when`(incoming).author
        doReturn("text/html").`when`(attachment).contentType
        assertFalse(meta().eligible)
        assertFails {download()}
        verify(proxy,times(5)).download()
        doReturn(emptyList<Message.Attachment>()).`when`(incoming).attachments
        doReturn(f.send).`when`(dm).sendMessage(any(MessageCreateData::class.java))
        val p=principal(g)
        val ledger=DiscordReceipts(root.resolve("inbox"),f.gateway)
        val req=DiscordPreviewRequest(key,DiscordDraft(other,"reply",direct=true,replyTo=tagId))
        val preview=ledger.preview(p,req)
        assertEquals(threadId,preview.recipient.dmChannelId)
        val confirm=DiscordConfirmation(key,preview.receipt)
        doReturn(true).`when`(incoming).isWebhookMessage
        f.gateway.incoming(incoming)
        assertEquals(1,events.size)
        assertFails {ledger.confirm(p,confirm){true}}
        doReturn(false).`when`(incoming).isWebhookMessage
        doReturn(OffsetDateTime.now().minusHours(25)).`when`(incoming).timeCreated
        assertTrue(f.gateway.dmPage(g,null,2).items.isEmpty())
        assertFails {ledger.confirm(p,confirm){true}}
        doReturn(OffsetDateTime.now()).`when`(incoming).timeCreated
        doReturn(CompletableFuture.completedFuture(f.self)).`when`(resolve).submit()
        assertFails {ledger.confirm(p,confirm){true}}
        doReturn(CompletableFuture.completedFuture(user)).`when`(resolve).submit()
        verifyNoInteractions(f.send)
        repeat(2) {ledger.confirm(p,confirm){true}}
        verify(f.send).setMessageReference(tagId)
        verify(f.send).failOnInvalidReply(true)
        verify(f.send).submit()
    }

    @Test fun `JDA DM refusal codes are sanitized and definite rejection survives receipt replay`() {
        val f=Fixture()
        val user=f.peerUser(false)
        val open=mock(net.dv8tion.jda.api.requests.restaction.CacheRestAction::class.java)
        doReturn(open).`when`(user).openPrivateChannel()
        val g=CollaborationGrant(guildId,other,setOf("dm-send"),emptySet(),DiscordPeer(other,"user"))
        val p=principal(g)
        val dir=root.resolve("refusals")
        val ledger=DiscordReceipts(dir,f.gateway)
        val req=DiscordPreviewRequest(key,DiscordDraft(other,"sensitive-text",direct=true))
        val receipt=ledger.preview(p,req)
        val confirm=DiscordConfirmation(key,receipt.receipt)
        val errors=mapOf(50007 to "discord_cannot_dm",50013 to "discord_missing_permission",50001 to "discord_missing_access",
            50033 to "discord_invalid_recipient",50278 to "discord_no_mutual_guild",40003 to "discord_rate_limit")
        for((code,name) in errors) {
            val failure=mock(net.dv8tion.jda.api.exceptions.ErrorResponseException::class.java)
            doReturn(code).`when`(failure).errorCode
            doReturn("sensitive-text").`when`(failure).message
            doReturn(CompletableFuture.failedFuture<PrivateChannel>(failure)).`when`(open).submit()
            val error=assertFailsWith<AgentApiException>{f.gateway.deliver(g,receipt){true}}
            assertEquals(name,error.code)
            assertFalse("sensitive-text" in error.message)
            if(code==50007) {
                repeat(2) {assertEquals(name,assertFailsWith<AgentApiException>{DiscordReceipts(dir,f.gateway).let {
                    if(dir.exists()) it.confirm(p,confirm){true} else ledger.confirm(p,confirm){true}
                }}.code)}
                assertFalse("sensitive-text" in dir.listDirectoryEntries().single().readText())
            }
        }
        doReturn(CompletableFuture.failedFuture<PrivateChannel>(java.util.concurrent.TimeoutException())).`when`(open).submit()
        assertEquals("discord_transient",assertFailsWith<AgentApiException>{f.gateway.deliver(g,receipt){true}}.code)
        verify(open,times(errors.size+2)).submit()
    }
    @Test fun `event stream wakes on the exact approved peer and recovers on reconnect without idle history polling`() {
        val g=CollaborationGrant(guildId,other,setOf("dm-read","events"),emptySet(),DiscordPeer(other,"user"))
        val p=principal(g)
        val page=EventPage(botId,guildId,threadId,DiscordIdentity(other,"Friend","user"),true,emptyList(),"1800000000000000000",false)
        val gateway=object:CollaborationGateway by Fixture().gateway {
            var calls=0
            lateinit var signal:(EventNotice?)->Unit
            override fun watchEvents(listener:(EventNotice?)->Unit) {signal=listener}
            override fun eventPage(grant:CollaborationGrant,after:String,since:Instant):EventPage {
                assertEquals(g,grant)
                calls++
                return page
            }
        }
        val hub=DiscordEvents(gateway)
        val first=hub.poll(p,null,null,0){true}
        val wake=gateway.signal
        wake(EventNotice(null,threadId,forumId,tagId))
        assertNull(hub.poll(p,page.after,first.cursor,0){true}.page)
        assertEquals(1,gateway.calls)
        val next=CompletableFuture.supplyAsync {hub.poll(p,page.after,first.cursor,4){true}}
        wake(EventNotice(null,threadId,other,tagId))
        val second=next.get(2,TimeUnit.SECONDS)
        assertNotNull(second.page)
        wake(EventNotice(null,threadId,other,tagId))
        assertNull(hub.poll(p,page.after,second.cursor,0){true}.page)
        wake(null)
        assertNotNull(hub.poll(p,page.after,second.cursor,0){true}.page)
        assertFails {hub.poll(p,page.after,null,0){false}}
        assertFails {hub.poll(principal(g.copy(access=setOf("dm-read"))),page.after,null,0){true}}
        assertFails {g.copy(access=setOf("dm-send","events")).validate()}
        assertFails {g.copy(access=setOf("dm-read","receive-files")).validate()}
        assertFails {g.copy(peer=DiscordPeer(other,"bot")).validate()}
    }

    @Test fun `project feed includes verified direct bot mentions only and gates file bytes by metadata and content`() {
        val f=Fixture()
        val user=f.peerUser(false)
        val g=CollaborationGrant(guildId,forumId,setOf("events","receive-files","send"),setOf(threadId),DiscordPeer(other,"user"))
        val m=f.message
        doReturn(true).`when`(m).isFromGuild
        doReturn(user).`when`(m).author
        doReturn(f.jda).`when`(m).jda
        doReturn(tagId).`when`(m).id
        val mentions=mock(Mentions::class.java)
        doReturn(mentions).`when`(m).mentions
        doReturn(listOf(f.self)).`when`(mentions).users
        val history=mock(MessageHistory::class.java)
        val action=mock(MessageHistory.MessageRetrieveAction::class.java)
        doReturn(action).`when`(f.thread).getHistoryAfter(threadId,50)
        doReturn(CompletableFuture.completedFuture(history)).`when`(action).submit()
        doReturn(listOf(m)).`when`(history).retrievedHistory
        val seen=mutableListOf<EventNotice?>()
        f.gateway.watchEvents {seen.add(it)}
        fun read()=f.gateway.eventPage(g,threadId,Instant.now().minusSeconds(60)).items
        doReturn("@everyone and unrelated").`when`(m).contentRaw
        f.gateway.incoming(m)
        assertTrue(seen.isEmpty() && read().isEmpty())
        doReturn("<@$botId> review").`when`(m).contentRaw
        f.gateway.incoming(m)
        assertEquals(threadId,seen.single()?.channel)
        val attachment=mock(Message.Attachment::class.java)
        val bytes=zip("source.txt")
        doReturn(listOf(attachment)).`when`(m).attachments
        doReturn(forumId).`when`(attachment).id
        doReturn(bytes.size).`when`(attachment).size
        doReturn("review.zip").`when`(attachment).fileName
        doReturn("application/zip").`when`(attachment).contentType
        assertTrue(read().single().files.single().eligible)
        verify(attachment,never()).proxy
        val get=mock(RestAction::class.java)
        doReturn(get).`when`(f.thread).retrieveMessageById(tagId)
        doReturn(CompletableFuture.completedFuture(m)).`when`(get).submit()
        val digest=java.security.MessageDigest.getInstance("SHA-256").digest("[Luonnotar] review".toByteArray()).toHexString()
        val reply=DiscordDraft(forumId,"OK",threadId,replyTo=tagId,replyDigest=digest)
        assertFails {f.gateway.recipient(g,reply)} // An attachment was present.
        doReturn(emptyList<Message.Attachment>()).`when`(m).attachments
        assertEquals(other,f.gateway.recipient(g,reply).identity?.id)
        doReturn(true).`when`(m).isEdited
        assertFails {f.gateway.recipient(g,reply)}
        doReturn(false).`when`(m).isEdited
        assertFails {f.gateway.recipient(g,reply.copy(replyDigest="0".repeat(64)))}
        doReturn(listOf(attachment)).`when`(m).attachments
        val proxy=mock(net.dv8tion.jda.api.utils.NamedAttachmentProxy::class.java)
        doReturn(proxy).`when`(attachment).proxy
        doReturn(CompletableFuture.completedFuture(bytes.inputStream())).`when`(proxy).download()
        fun fetch()=f.gateway.eventFile(g,FileRequest(tagId,forumId),Instant.now().minusSeconds(60))
        assertContentEquals(bytes,fetch().bytes)
        doReturn(CompletableFuture.completedFuture(ByteArray(bytes.size).inputStream())).`when`(proxy).download()
        assertFails {fetch()}
        doReturn("../bad.zip").`when`(attachment).fileName
        assertFalse(read().single().files.single().eligible)
        assertFails {fetch()}
        doReturn(f.self).`when`(m).author
        assertTrue(read().isEmpty())
        assertFails {fetch()}
        verify(proxy,times(2)).download()
    }
    @Test fun forumSubscriptionIsBoundedAndWakesOnlyForPinnedAuthor() {
        val g=CollaborationGrant(PROJECT_GUILD,PROJECT_FORUM,setOf("forum-events"),setOf(threadId,tagId),DiscordPeer(other,"user"))
        for(bad in listOf(g.copy(guildId=guildId),g.copy(channelId=forumId),g.copy(peer=DiscordPeer(other,"bot")),
            g.copy(threadIds=emptySet()),g.copy(threadIds=(1..17).map {"11223344556677880$it"}.toSet()),
            g.copy(threadIds=setOf("*")),
            g.copy(access=g.access+"events"),g.copy(access=g.access+"send"),g.copy(access=g.access+"receive-files")))assertFails {bad.validate()}
        val p=principal(g)
        val gateway=object:CollaborationGateway by Fixture().gateway {
            lateinit var signal:(EventNotice?)->Unit
            var scans=0
            override fun watchEvents(listener:(EventNotice?)->Unit){signal=listener}
            override fun forumCandidates(grant:CollaborationGrant,since:Instant):List<String> {
                scans++
                return listOf(threadId,forumId,forumId)
            }
        }
        val hub=DiscordEvents(gateway)
        val first=hub.forumWake(p,null,0){true}
        assertTrue(first.reset);assertEquals(listOf(forumId),first.review)
        fun emit(author:String,thread:String,id:String,project:Boolean=true)=gateway.signal(EventNotice(PROJECT_GUILD,thread,author,id,project,false))
        emit(other,threadId,HANDLED_POST);emit(botId,threadId,tagId);emit(other,threadId,tagId,false);emit(other,forumId,tagId)
        assertEquals(first.cursor,hub.forumWake(p,first.cursor,0){true}.cursor)
        assertEquals(1,gateway.scans)
        val pending=CompletableFuture.supplyAsync {hub.forumWake(p,first.cursor,4){true}}
        emit(other,threadId,threadId)
        val second=pending.get(2,TimeUnit.SECONDS)
        assertEquals(threadId,second.changes.single().thread)
        emit(other,threadId,threadId)
        emit(other,tagId,botId)
        assertEquals(listOf(threadId,tagId),hub.forumWake(p,first.cursor,0){true}.changes.map {it.thread})
        emit(other,forumId,forumId)
        val more=hub.forumWake(p,second.cursor,0){true}
        assertEquals(listOf(forumId),more.review)
        assertEquals(listOf(botId),more.changes.map {it.message})
        gateway.signal(null)
        assertTrue(hub.forumWake(p,more.cursor,0){true}.reset)
        assertFails {hub.forumWake(p,null,0){false}}
        assertFails {hub.forumPage(p,forumId,null){true}}
        assertFails {hub.poll(p,null,null,0){true}}
    }

    @Test fun tenAndSixteenExactThreadsShareOneSubscriptionWhileSixDmReadersWait() {
        val threads=(1..16).map {(1700000000000000000L+it).toString()}
        val base=CollaborationGrant(PROJECT_GUILD,PROJECT_FORUM,setOf("forum-events"),threads.toSet(),DiscordPeer(other,"user"))
        val gateway=object:CollaborationGateway by Fixture().gateway {
            lateinit var signal:(EventNotice?)->Unit
            override fun watchEvents(listener:(EventNotice?)->Unit){signal=listener}
            override fun forumCandidates(grant:CollaborationGrant,since:Instant)=emptyList<String>()
            override fun eventPage(grant:CollaborationGrant,after:String,since:Instant):EventPage {
                val peer=grant.peer!!
                val channel=if(grant.direct())grant.channelId else grant.threadIds.single()
                return EventPage(PROJECT_BOT,PROJECT_GUILD,channel,DiscordIdentity(peer.id,"mock","user"),
                    grant.direct(),emptyList(),after,false)
            }
        }
        val hub=DiscordEvents(gateway)
        val dm=(0..5).map {
            val id=if(it==0)other else (1800000000000000000L+it).toString()
            principal(CollaborationGrant(PROJECT_GUILD,id,setOf("dm-read","events"),emptySet(),DiscordPeer(id,"user")))
        }
        val readers=dm.map {p->
            val first=hub.poll(p,null,null,0){true}
            val task=java.util.concurrent.FutureTask {hub.poll(p,first.page!!.after,first.cursor,15){true}}
            Thread(task).apply {isDaemon=true;start()} to task
        }
        try {
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
            while(readers.any {it.first.state!=Thread.State.TIMED_WAITING} && System.nanoTime()<deadline)Thread.sleep(5)
            assertTrue(readers.all {it.first.state==Thread.State.TIMED_WAITING})
            for(size in listOf(10,16)) {
                val ids=threads.take(size)
                val p=principal(base.copy(threadIds=ids.toSet()))
                val cursor=hub.forumWake(p,null,0){true}.cursor
                for(id in threads)gateway.signal(EventNotice(PROJECT_GUILD,id,other,id,true,false))
                gateway.signal(EventNotice(PROJECT_GUILD,ids.last(),botId,tagId,true,false))
                gateway.signal(EventNotice(guildId,ids.last(),other,tagId,true,false))
                gateway.signal(EventNotice(PROJECT_GUILD,ids.last(),other,forumId,false,false))
                val next=hub.forumWake(p,cursor,0){true}
                assertEquals(ids,next.changes.map {it.thread})
                ids.forEach {assertEquals(it,hub.forumPage(p,it,null){true}.channelId)}
                assertFails {hub.forumPage(p,threads.getOrElse(size){forumId},null){true}}
                assertFails {hub.poll(p,null,null,0){true}}
                assertTrue(readers.none {it.second.isDone})
            }
            dm.forEach {p->
                assertFails {hub.forumWake(p,null,0){true}}
                gateway.signal(EventNotice(null,p.credential.discord.single().channelId,p.credential.discord.single().peer!!.id,tagId))
            }
            assertEquals(dm.map {it.credential.discord.single().channelId},
                readers.map {it.second.get(3,TimeUnit.SECONDS).page!!.channelId})
        } finally {
            readers.forEach {it.second.cancel(true);it.first.join(1000)}
        }
    }

    @Test fun projectJdaFiltersBotsAndOtherThreadsAndReadsOnlyTheVerifiedPublicThread() {
        val f=Fixture()
        val user=f.peerUser(false)
        val g=CollaborationGrant(PROJECT_GUILD,PROJECT_FORUM,setOf("forum-events"),setOf(threadId),DiscordPeer(other,"user"))
        doReturn(f.guild).`when`(f.jda).getGuildById(PROJECT_GUILD)
        doReturn(PROJECT_GUILD).`when`(f.guild).id
        doReturn(PROJECT_BOT).`when`(f.self).id
        doReturn(PROJECT_FORUM).`when`(f.forum).id
        doReturn(PROJECT_FORUM).`when`(f.parent).id
        doReturn(f.forum).`when`(f.guild).getForumChannelById(PROJECT_FORUM)
        val union=mock(net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion::class.java)
        doReturn(f.thread).`when`(union).asThreadChannel()
        val m=f.message
        doReturn(true).`when`(m).isFromGuild
        doReturn(f.jda).`when`(m).jda
        doReturn(user).`when`(m).author
        doReturn(union).`when`(m).channel
        doReturn(ChannelType.GUILD_PUBLIC_THREAD).`when`(m).channelType
        doReturn(mock(Mentions::class.java)).`when`(m).mentions
        doReturn("project testing complete").`when`(m).contentRaw
        val history=mock(MessageHistory::class.java)
        val action=mock(MessageHistory.MessageRetrieveAction::class.java)
        doReturn(action).`when`(f.thread).getHistoryAfter(forumId,50)
        doReturn(CompletableFuture.completedFuture(history)).`when`(action).submit()
        doReturn(listOf(m)).`when`(history).retrievedHistory
        val seen=mutableListOf<EventNotice?>()
        f.gateway.watchEvents {seen.add(it)}
        f.gateway.checkGrant(g)
        fun read()=f.gateway.eventPage(g,forumId,Instant.now().minusSeconds(60)).items
        // The synthetic starter id is larger than the synthetic after cursor.
        f.gateway.incoming(m)
        assertTrue(seen.single()!!.project && !seen.single()!!.mention)
        assertEquals(threadId,read().single().id)
        doReturn(tagId).`when`(m).id
        assertEquals(tagId,read().single().id)
        doReturn(true).`when`(user).isBot
        f.gateway.incoming(m)
        assertFails {read()}
        doReturn(false).`when`(user).isBot
        doReturn(f.self).`when`(m).author
        f.gateway.incoming(m)
        assertTrue(read().isEmpty())
        doReturn(user).`when`(m).author
        doReturn(forumId).`when`(f.parent).id
        f.gateway.incoming(m)
        assertFails {read()}
        assertEquals(1,seen.size)
        verifyNoInteractions(f.send)
    }
}
