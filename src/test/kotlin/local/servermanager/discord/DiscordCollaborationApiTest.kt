package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.core.env.MapPropertySource
import org.springframework.http.HttpMethod
import org.springframework.mock.web.MockHttpSession
import org.springframework.mock.web.MockServletContext
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext
import org.springframework.web.servlet.config.annotation.EnableWebMvc
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.*
import kotlin.test.*

class DiscordCollaborationApiTest {
    @TempDir lateinit var root:Path
    @Configuration @EnableWebMvc @EnableWebSecurity
    @Import(SecurityConfig::class,AgentApiConfig::class,AgentApi::class,AgentApiErrors::class,AgentCredentialAdminApi::class,
        DiscordCollaborationApi::class,DiscordCollaborationAdmin::class,DiscordCollaborationErrors::class,Errors::class)
    class Web
    private val mapper=jacksonObjectMapper()
    private val admin="/api/admin/discord/collaboration"
    private val api="/api/agent/v1/discord"
    private val guild="111111111111111111"
    private val forum="222222222222222222"
    private val thread="333333333333333333"
    private val other="444444444444444444"
    private val bot="555555555555555555"
    private val grant=CollaborationGrant(guild,forum,setOf("read","send"),emptySet())
    private val content="회의 자료"
    private val draft=DiscordDraft(forum,content,title="회의",tags=listOf(other))

    private inner class Fake:CollaborationGateway {
        var calls=0
        override fun catalog(guildId:String)=listOf(channel(grant))
        override fun checkGrant(grant:CollaborationGrant){if(grant.guildId!=guild || grant.channelId!=forum) denied()}
        override fun channel(grant:CollaborationGrant)=CollaborationChannel(forum,"포럼","forum",true,true,true,emptyList(),false)
        override fun posts(grant:CollaborationGrant,archived:Boolean,before:String?,limit:Int)=
            DiscordPage(listOf(mapOf("archived" to archived,"id" to thread)),thread)
        override fun history(grant:CollaborationGrant,threadId:String?,before:String?,limit:Int)=
            DiscordPage(listOf(mapOf("thread" to threadId,"limit" to limit,"before" to before)),null)
        override fun replies(grant:CollaborationGrant,route:TaskRoute,delivery:DiscordDelivery,before:String?,limit:Int):DiscordPage {
            check(grant.direct() && route.identity==other && route.taskId=="integration-3" && before==thread && limit==2)
            return DiscordPage(emptyList(),null)
        }
        override fun forumCandidates(grant:CollaborationGrant,since:java.time.Instant)=emptyList<String>()
        override fun eventInfo(grant:CollaborationGrant)=EventInfo(bot,guild,thread,member(guild,other),true)
        override fun eventPage(grant:CollaborationGrant,after:String,since:java.time.Instant):EventPage {
            if(grant.projectForum())return EventPage(PROJECT_BOT,PROJECT_GUILD,thread,member(guild,other),false,
                listOf(EventRow("1900000000000000000",other,java.time.Instant.now().toString(),"project",emptyList(),false)),
                "1900000000000000000",false)
            val row=EventRow("1800000000000000000",other,java.time.Instant.now().toString(),"private-event",emptyList(),false)
            return EventPage(bot,guild,thread,member(guild,other),true,listOf(row),row.id,false)
        }
        override fun eventFile(grant:CollaborationGrant,request:FileRequest,since:java.time.Instant):DiscordUpload {
            if(request!=FileRequest(thread,forum) || grant.peer?.id!=other || "receive-files" !in grant.access)denied()
            val bytes="문서 내용".toByteArray()
            return DiscordUpload(InboundAttachment.inspect(EventFile(forum,"report.md","text/markdown",bytes.size,true),bytes),bytes)
        }
        lateinit var signal:(DmNotice)->Unit
        override fun onDirect(listener:(DmNotice)->Unit) {signal=listener}
        override fun dmPage(grant:CollaborationGrant,before:String?,limit:Int):DmSnapshot {
            check(grant.channelId==other && "dm-read" in grant.access)
            val row=DmMessage(bot,other,java.time.Instant.now().toString(),"inbox-private",0,false)
            val rows=if(limit==0) emptyList() else listOf(row,row,row.copy(id=forum,authorId=bot))
            return DmSnapshot(member(guild,other),bot,thread,true,rows,if(before==null) bot else null)
        }
        override fun member(guildId:String,id:String)=DiscordIdentity(id,"Example","user")
        override fun recipient(grant:CollaborationGrant,draft:DiscordDraft)=DiscordRecipient(guild,grant.channelId,
            if(grant.direct()) "DM" else "포럼",draft.threadId,null,bot,grant.peer?.let {member(guild,it.id)},grant.direct(),thread.takeIf {draft.replyTo!=null})
        override fun deliver(grant:CollaborationGrant,preview:DiscordPreview,authorized:()->Boolean):DiscordDelivery {
            check(authorized())
            if(grant.direct()) {
                check((preview.task?.identity==other || preview.draft.replyTo==bot) && preview.draft.direct)
                calls++
                return DiscordDelivery(guild,thread,thread,"https://discord.com/channels/@me/$thread/$thread",recipientId=other,direct=true)
            }
            if(preview.draft.attachment!=null) {
                check(preview.payload!=null && preview.draft.mentionId==other && preview.draft.threadId==thread)
            } else check(preview.draft==draft.labeled())
            calls++
            return DiscordDelivery(guild,thread,thread,"https://discord.com/channels/$guild/$thread/$thread",thread)
        }
    }

    @Test fun `owner issues separately scoped credential and packaged CLI uses real security chains with mock Discord`() {
        root.resolve("security").createDirectories()
        val manager=mock(ServerManager::class.java)
        doReturn(root).`when`(manager).root
        val gateway=Fake()
        AnnotationConfigWebApplicationContext().use {context->
            context.servletContext=MockServletContext()
            context.environment.propertySources.addFirst(MapPropertySource("test",mapOf("server-manager.agent-api.enabled" to "true")))
            context.register(Web::class.java)
            context.addBeanFactoryPostProcessor {
                it.registerSingleton("manager",manager)
                it.registerSingleton("runners",mock(RunnerRegistry::class.java))
                it.registerSingleton("gateway",gateway)
            }
            context.refresh()
            val auth=context.getBean(AuthStore::class.java)
            val owner=auth.accounts().single()
            val member=auth.invitation(auth.invite("member",emptyMap()))!!.userId
            val store=context.getBean(AgentCredentialStore::class.java)
            val mvc=MockMvcBuilders.webAppContextSetup(context).apply<DefaultMockMvcBuilder>(springSecurity()).build()
            fun session(fresh:Boolean=true)=MockHttpSession().also {
                it.setAttribute("sm.epoch",0);it.setAttribute("sm.started",System.currentTimeMillis())
                if(fresh)it.setAttribute("sm.verified",System.currentTimeMillis())
            }
            fun issue(grants:List<CollaborationGrant> = listOf(grant),id:String=owner.id,fresh:Boolean=true)=
                post(admin).with(user(id)).session(session(fresh)).contentType("application/json")
                    .content(mapper.writeValueAsBytes(DiscordIssue("윤서",15,grants)))
            mvc.perform(issue()).andExpect(status().isForbidden)
            mvc.perform(issue(id=member).with(csrf())).andExpect(status().isForbidden)
            mvc.perform(issue(fresh=false).with(csrf())).andExpect(status().`is`(428))
            mvc.perform(get("$admin/channels?guildId=$guild").with(user(owner.id)).session(session(false))).andExpect(status().`is`(428))
            // A misspelled thread restriction must not implicitly authorize the entire forum.
            val malformed=mapper.writeValueAsString(DiscordIssue("test",15,listOf(grant))).replace("threadIds","threadId")
            mvc.perform(issue().content(malformed).with(csrf())).andExpect(status().isBadRequest)
            mvc.perform(issue(emptyList()).with(csrf())).andExpect(status().isBadRequest)
            mvc.perform(issue(listOf(grant.copy(guildId=other))).with(csrf())).andExpect(status().isForbidden)
            mvc.perform(issue(listOf(grant.copy(access=setOf("admin")))).with(csrf())).andExpect(status().isBadRequest)
            val permanent=DiscordIssue("persistent",null,listOf(grant),true,true)
            fun issueBody(request:DiscordIssue)=issue().content(mapper.writeValueAsBytes(request)).with(csrf())
            mvc.perform(issueBody(permanent.copy(ttlMinutes=60))).andExpect(status().isBadRequest)
            mvc.perform(issueBody(permanent.copy(acknowledgeNoExpiry=false))).andExpect(status().isBadRequest)
            mvc.perform(issueBody(permanent.copy(noExpiry="true"))).andExpect(status().isBadRequest)
            mvc.perform(issueBody(permanent)).andExpect(status().isOk).andExpect(jsonPath("$.credential.noExpiry").value(true))
            val result=mapper.readTree(mvc.perform(issue().with(csrf())).andExpect(status().isOk)
                .andExpect(header().string("Cache-Control","no-store")).andReturn().response.contentAsByteArray)
            val token=result["token"].asText()
            fun bearer(g:CollaborationGrant)="Bearer "+store.issueDiscord(owner,DiscordIssue("narrow",15,listOf(g))).second
            val read=bearer(grant.copy(access=setOf("read"),threadIds=setOf(thread)))
            val send=bearer(grant.copy(access=setOf("send")))
            val scoped=CollaborationGrant(PROJECT_GUILD,PROJECT_FORUM,setOf("forum-events"),setOf(thread),DiscordPeer(other,"user"))
            val (fv,secret)=store.issueDiscord(owner,DiscordIssue("project",15,listOf(scoped)))
            val project="Bearer $secret"
            mvc.perform(get("$api/forum-wake?wait=0").header("Authorization",read)).andExpect(status().isForbidden)
            mvc.perform(get("$api/forum-wake?wait=0").header("Authorization",project)).andExpect(status().isOk).andExpect(jsonPath("$.reset").value(true))
            mvc.perform(get("$api/forum-page?thread=$thread").header("Authorization",project)).andExpect(status().isOk).andExpect(jsonPath("$.page.items[0].body").value("project"))
            mvc.perform(get("$api/forum-page?thread=$other").header("Authorization",project)).andExpect(status().isForbidden)
            mvc.perform(get("$api/events?wait=0").header("Authorization",project)).andExpect(status().isForbidden)
            mvc.perform(get("$api/history?channel=$PROJECT_FORUM&thread=$thread").header("Authorization",project)).andExpect(status().isForbidden)
            mvc.perform(get("$api/channels").header("Authorization",project)).andExpect(status().isForbidden)
            mvc.perform(get("$api/identity?channel=$PROJECT_FORUM&member=$other").header("Authorization",project)).andExpect(status().isForbidden)
            store.revoke(fv.id,owner.id)
            mvc.perform(get("$api/forum-wake?wait=0").header("Authorization",project)).andExpect(status().isUnauthorized)
            val ordinary=store.issue(owner,AgentCredentialRequest("plan",scopes=setOf("import:plan")),{false},{false}).second
            assertFailsWith<IllegalArgumentException>{store.issue(owner,AgentCredentialRequest("mixed",scopes=setOf("discord:send","import:plan")),{true},{true})}
            mvc.perform(get("$api/channels")).andExpect(status().isUnauthorized)
            mvc.perform(get("$api/channels").with(user(owner.id)).session(session())).andExpect(status().isUnauthorized)
            mvc.perform(get("$api/channels").header("Authorization","Bearer $ordinary")).andExpect(status().isForbidden)
            mvc.perform(post("/api/agent/v1/local/manager-restart").header("Authorization","Bearer $token")).andExpect(status().isNotFound)
            mvc.perform(post("/api/admin/local/issue").with(user(owner.id)).session(session()).with(csrf())).andExpect(status().isNotFound)
            mvc.perform(get(admin).header("Authorization","Bearer $token")).andExpect(status().isUnauthorized)
            mvc.perform(get("/api/agent/v1/instances").header("Authorization","Bearer $token")).andExpect(status().isForbidden)
            mvc.perform(get("$api/history?channel=$forum&thread=$other").header("Authorization",read)).andExpect(status().isForbidden)
            mvc.perform(get("$api/posts?channel=$other").header("Authorization",read)).andExpect(status().isForbidden)
            mvc.perform(get("$api/posts?channel=$forum").header("Authorization",send)).andExpect(status().isForbidden)
            mvc.perform(get("$api/posts?channel=$forum&limit=51").header("Authorization",read)).andExpect(status().isBadRequest)
            mvc.perform(post("$api/preview").header("Authorization",read).contentType("application/json")
                .content(mapper.writeValueAsBytes(DiscordPreviewRequest("test-key",draft)))).andExpect(status().isForbidden)
            assertEquals(0,gateway.calls)
            val dmGrant=CollaborationGrant(guild,other,setOf("dm-send","dm-replies","handoff"),emptySet(),DiscordPeer(other,"user"))
            val pinned=grant.copy(access=setOf("send","mention","attach"),threadIds=setOf(thread),peer=DiscordPeer(other,"user"))
            mvc.perform(issue(listOf(dmGrant)).with(csrf())).andExpect(status().isBadRequest)
            val dm=store.issueDiscord(owner,DiscordIssue("dm",15,listOf(dmGrant)))
            val dmHeader="Bearer "+dm.second
            mvc.perform(get("$api/history?channel=$other").header("Authorization",dmHeader)).andExpect(status().isForbidden)
            mvc.perform(get("$api/identity?channel=$other&member=$bot").header("Authorization",dmHeader)).andExpect(status().isForbidden)
            val dmPreview=DiscordPreviewRequest("not-valid",DiscordDraft(other,content,direct=true))
            mvc.perform(post("$api/preview-v2").header("Authorization",send).contentType("application/json")
                .content(mapper.writeValueAsBytes(dmPreview))).andExpect(status().isForbidden)
            mvc.perform(post("$api/preview-v2").header("Authorization",dmHeader).contentType("application/json")
                .content(mapper.writeValueAsString(dmPreview).dropLast(1)+",\u0022path\u0022:\u0022/tmp/file\u0022}")).andExpect(status().isBadRequest)
            mvc.perform(post("$api/preview-v2").header("Authorization",dmHeader).contentType("application/json")
                .content(ByteArray(DiscordUpload.MAX_BODY+1))).andExpect(status().isPayloadTooLarge)
            val inbox=store.issueDiscord(owner,DiscordIssue("inbox",15,listOf(dmGrant.copy(access=dmGrant.access+setOf("dm-read","events")))))
            mvc.perform(get("$api/events?wait=0").header("Authorization",dmHeader)).andExpect(status().isForbidden)
            mvc.perform(get("$api/events?wait=0")).andExpect(status().isUnauthorized)
            mvc.perform(post("$api/event-file").header("Authorization","Bearer "+inbox.second).contentType("application/json")
                .content(mapper.writeValueAsBytes(FileRequest(thread,forum)))).andExpect(status().isForbidden)
            val reader=bearer(dmGrant.copy(access=setOf("dm-read","events","receive-files")))
            fun fetch(raw:String)=mvc.perform(post("$api/event-file").header("Authorization",reader).contentType("application/json").content(raw))
            val requestJson=mapper.writeValueAsString(FileRequest(thread,forum))
            val response=fetch(requestJson).andExpect(status().isOk).andExpect(header().string("Cache-Control","no-store")).andReturn().response
            val data=mapper.readTree(response.contentAsByteArray)
            assertEquals("text/markdown",data["file"]["type"].asText())
            assertContentEquals("문서 내용".toByteArray(),data["bytes"].binaryValue())
            fetch(" ".repeat(513)).andExpect(status().isPayloadTooLarge)
            fetch(requestJson.dropLast(1)+",\"path\":\"x\"}").andExpect(status().isBadRequest)
            fetch(requestJson.dropLast(1)+",\"message\":\"$thread\"}").andExpect(status().isBadRequest)
            fetch(requestJson.replace(thread,other)).andExpect(status().isForbidden)
            val inboxHeader="Bearer "+inbox.second
            val readOnly=bearer(dmGrant.copy(access=setOf("dm-read")))
            mvc.perform(get("$api/dm-inbox?peer=$other").header("Authorization",dmHeader)).andExpect(status().isForbidden)
            mvc.perform(get("$api/dm-inbox?peer=$bot").header("Authorization",inboxHeader)).andExpect(status().isForbidden)
            mvc.perform(get("$api/dm-inbox?peer=$other&limit=51").header("Authorization",inboxHeader)).andExpect(status().isBadRequest)
            mvc.perform(post("$api/preview-v2").header("Authorization",readOnly).contentType("application/json")
                .content(mapper.writeValueAsBytes(dmPreview))).andExpect(status().isForbidden)
            mvc.perform(post("$api/dm-read").header("Authorization",inboxHeader).contentType("application/json")
                .content(mapper.writeValueAsBytes(DmRead(other,bot)))).andExpect(status().isForbidden)
            gateway.signal(DmNotice(bot,other,thread,bot,java.time.Instant.now()))
            gateway.signal(DmNotice(bot,other,thread,forum,java.time.Instant.now()))
            exerciseCli(mvc,token,gateway,bearer(pinned).removePrefix("Bearer "),inbox.second)
            mvc.perform(get("$api/dm-inbox?peer=$other&unread=true").header("Authorization",readOnly))
                .andExpect(status().isOk).andExpect(jsonPath("$.unreadOnPage").value(1))
            store.revoke(inbox.first.id,owner.id)
            mvc.perform(get("$api/dm-inbox?peer=$other").header("Authorization",inboxHeader)).andExpect(status().isUnauthorized)
            assertFalse("inbox-private" in root.resolve("security/agent-cli/dm-read.json").readText())
            store.revoke(dm.first.id,owner.id)
            mvc.perform(get("$api/identity?channel=$other&member=$other").header("Authorization",dmHeader)).andExpect(status().isUnauthorized)
            val overview=mvc.perform(get(admin).with(user(owner.id)).session(session())).andExpect(status().isOk)
                .andReturn().response.contentAsByteArray.decodeToString()
            assertTrue("delivered" in overview && "tokenHash" !in overview && token !in overview)
            val log=root.resolve("security/audit.jsonl").readText()
            assertTrue("private-event" !in log && "inbox-private" !in log && inbox.second !in log)
            assertEquals(4,log.lines().count {"discord collaboration delivered" in it})
            assertTrue(token !in log && dm.second !in log && "sample.png" !in log && content !in log && "receipt" !in log)
            mvc.perform(delete("/api/admin/agent-credentials/"+result["credential"]["id"].asText())
                .with(user(owner.id)).session(session()).with(csrf())).andExpect(status().isOk)
            mvc.perform(get("$api/channels").header("Authorization","Bearer $token")).andExpect(status().isUnauthorized)
        }
    }

    // Loopback only. Forward the actual packaged client to MockMvc, never to the running manager.
    private fun exerciseCli(mvc:MockMvc,token:String,gateway:Fake,pinned:String,dm:String) {
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/api/agent/v1/"){exchange->
            exchange.use {
                val response=mvc.perform(request(HttpMethod.valueOf(it.requestMethod),it.requestURI)
                    .header("Authorization",it.requestHeaders.getFirst("Authorization"))
                    .contentType("application/json").content(it.requestBody.readBytes())).andReturn().response
                val bytes=response.contentAsByteArray
                it.sendResponseHeaders(response.status,bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
        try {
            val jar=Path.of("build/libs").listDirectoryEntries("server-manager-*.jar").filterNot {it.name.endsWith("-plain.jar")}.maxBy {it.getLastModifiedTime()}
            var active=token
            fun run(vararg args:String):com.fasterxml.jackson.databind.JsonNode {
                val command=if(System.getProperty("os.name").startsWith("Windows"))listOf("java","-jar",jar.toString(),"agent") else listOf("scripts/sm-agent")
                val process=ProcessBuilder(command+listOf("--url","http://127.0.0.1:${server.address.port}","--token-stdin","discord")+args).apply {
                    environment()["SM_AGENT_JAR"]=jar.toAbsolutePath().toString()
                }.start()
                process.outputStream.bufferedWriter().use {it.write(active+"\n")}
                assertTrue(process.waitFor(30,TimeUnit.SECONDS))
                val json=process.inputStream.bufferedReader().readText()
                assertFalse(active in json)
                assertEquals(0,process.exitValue(),json)
                return mapper.readTree(json)["data"]
            }
            assertEquals(forum,run("channels")["channels"][0]["id"].asText())
            assertTrue(run("posts",forum,"--archived")["items"][0]["archived"].asBoolean())
            val history=run("history",forum,"--thread",thread,"--limit","3","--before",other)
            assertEquals(other,history["items"][0]["before"].asText())
            assertEquals(3,history["items"][0]["limit"].asInt())
            val file=root.resolve("draft.txt").also {it.writeText(content+"\n")}
            val preview=run("preview",forum,"--key","integration-1","--title","회의","--tags",other,"--body-file",file.toString())
            assertEquals("[윤서] $content",preview["draft"]["body"].asText())
            assertTrue(preview["dryRun"].asBoolean())
            assertEquals(0,gateway.calls)
            repeat(2) {
                val delivery=run("confirm","--key","integration-1","--receipt",preview["receipt"].asText())
                assertEquals(thread,delivery["messageId"].asText())
            }
            assertEquals(1,gateway.calls)
            active=pinned
            val png=root.resolve("sample.png")
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(2,2,1),"png",png.toFile())
            val attachment=run("preview",forum,"--thread",thread,"--key","integration-2","--body-file",file.toString(),
                "--attachment",png.toString(),"--mention",other)
            assertEquals(DiscordUpload.fromCaller(png).file.sha256,attachment["draft"]["attachment"]["sha256"].asText())
            assertFalse("payload" in attachment.toString() || "bytes" in attachment.toString())
            assertEquals(other,attachment["recipient"]["identity"]["id"].asText())
            run("confirm","--key","integration-2","--receipt",attachment["receipt"].asText())
            active=dm
            assertEquals(other,run("identity",other,"--member",other)["identity"]["id"].asText())
            val task=root.resolve("task.json")
            task.writeText(mapper.writeValueAsString(DiscordTask("integration-3",java.time.Instant.now().plusSeconds(600).toString(),
                content,"feature","pass","requested","")))
            val dmDraft=run("dm-preview",other,"--key","integration-3","--handoff-file",task.toString())
            assertEquals(bot,dmDraft["task"]["origin"].asText())
            assertTrue(dmDraft["recipient"]["direct"].asBoolean())
            run("confirm","--key","integration-3","--receipt",dmDraft["receipt"].asText())
            assertTrue(run("replies","--key","integration-3","--before",thread,"--limit","2")["untrusted"].asBoolean())
            assertEquals(thread,run("event-info")["channelId"].asText())
            val event=run("events","--wait","0")
            assertEquals("private-event",event["page"]["items"][0]["body"].asText())
            val empty=run("events","--wait","0","--after",event["page"]["after"].asText(),"--cursor",event["cursor"].asText())
            assertTrue(empty["page"].isNull)
            val status=run("dm-status",other)
            assertEquals(bot,status["latestEventId"].asText())
            assertTrue(status["unreadEvent"].asBoolean())
            val inbox=run("dm-inbox",other,"--unread","--limit","3")
            assertEquals(1,inbox["items"].size())
            assertEquals("inbox-private",inbox["items"][0]["body"].asText())
            assertEquals(bot,inbox["next"].asText())
            assertEquals(0,run("dm-inbox",other,"--before",bot)["items"].size())
            assertEquals(bot,run("dm-read",other,"--through",bot)["readThrough"].asText())
            assertEquals(0,run("dm-inbox",other,"--unread")["items"].size())
            val reply=run("dm-preview",other,"--key","integration-4","--reply-to",bot,"--body-file",file.toString())
            assertEquals(thread,reply["recipient"]["dmChannelId"].asText())
            assertEquals(bot,reply["draft"]["replyTo"].asText())
            assertEquals(3,gateway.calls)
            repeat(2) {run("confirm","--key","integration-4","--receipt",reply["receipt"].asText())}
            assertEquals(4,gateway.calls)
        } finally {server.stop(0)}
    }
}
