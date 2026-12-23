package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.*
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.core.env.MapPropertySource
import org.springframework.mock.web.MockHttpSession
import org.springframework.mock.web.MockServletContext
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext
import org.springframework.web.servlet.config.annotation.EnableWebMvc
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import kotlin.io.path.*
import kotlin.test.*

/** The explicit no-expiry policy: owner-confirmed, read-only diagnostic scopes, finite allow-lists, still revocable and owner-bound. */
class AgentCredentialNoExpiryTest {
    @TempDir lateinit var root:Path
    @Configuration @EnableWebMvc @EnableWebSecurity
    @Import(SecurityConfig::class,AgentApiConfig::class,AgentApi::class,AgentApiErrors::class,AgentCredentialAdminApi::class,Errors::class)
    class Web

    private fun owner(epoch:Int=0)=Account("owner-1","소유자","h",owner=true,epoch=epoch)
    private val yes={_:String->true}
    private fun never(name:String="mini",scopes:Set<String> = setOf(AgentScopes.INSTANCES_READ,AgentScopes.RUNNERS_READ,AgentScopes.LOGS_READ),
        instances:Set<String> = setOf("i1"),runners:Set<String> = setOf("r1"),ack:Any?=true,ttl:Int?=null,flag:Any?=true)=
        AgentCredentialRequest(name,ttl,scopes,instances,runners,noExpiry=flag,acknowledgeNoExpiry=ack)

    @Test fun `no-expiry issuance needs explicit unambiguous confirmation and only read-only scopes with finite allow-lists`() {
        var now=Instant.parse("2026-12-23T00:00:00Z")
        val store=AgentCredentialStore(root.resolve("s")) {now}
        fun rejected(request:AgentCredentialRequest,account:Account=owner(),instanceOk:(String)->Boolean=yes,runnerOk:(String)->Boolean=yes)=
            assertFailsWith<IllegalArgumentException> {store.issue(account,request,instanceOk,runnerOk)}.message!!
        assertContains(rejected(never(ack=null)),"acknowledgeNoExpiry")
        assertContains(rejected(never(ack=false)),"acknowledgeNoExpiry")
        assertContains(rejected(never(ttl=60)),"함께 지정할 수 없습니다")
        assertContains(rejected(never(ttl=60,flag=false)),"noExpiry=true일 때만")
        // Only literal JSON booleans count; coercible look-alikes are refused instead of being read as consent.
        listOf<Any>("true",1,"yes").forEach {assertContains(rejected(never(flag=it)),"JSON true/false");assertContains(rejected(never(ack=it)),"JSON true/false")}
        assertContains(rejected(never(scopes=setOf(AgentScopes.INSTANCES_READ,AgentScopes.IMPORT_PLAN))),"조회 권한")
        assertContains(rejected(never(scopes=setOf("admin:*"))),"알 수 없는 권한")
        assertContains(rejected(never(scopes=setOf("console:write"))),"알 수 없는 권한")
        assertContains(rejected(never(instances=emptySet())),"서버 허용 목록이 필요")
        assertContains(rejected(never(runners=emptySet())),"실행기 허용 목록이 필요")
        assertContains(rejected(never(instances=setOf("*"))),"50개까지")
        assertContains(rejected(never(runners=setOf("*"))),"20개까지")
        assertContains(rejected(never(),instanceOk={false}),"접근할 수 없거나 없는 서버")
        assertContains(rejected(never(),runnerOk={false}),"접근할 수 없거나 폐기된 실행기")
        assertContains(rejected(never(),account=owner().copy(owner=false)),"소유자만")
        assertTrue(store.list().isEmpty(),"nothing may be stored by a rejected request")

        val (view,token)=store.issue(owner(),never(),yes,yes)
        assertNull(view.expiresAt);assertTrue(view.noExpiry);assertEquals("ACTIVE",view.status)
        assertEquals(setOf(AgentScopes.INSTANCES_READ,AgentScopes.RUNNERS_READ,AgentScopes.LOGS_READ),view.scopes)
        val stored=root.resolve("s/credentials.json").readText()
        assertFalse(stored.contains(token.substringAfterLast('.')),"only the hash is stored")
        val record=jacksonObjectMapper().readTree(stored).path("credentials").single()
        assertTrue(record.path("noExpiry").asBoolean());assertTrue(record.path("expiresAt").isNull,"explicit null, not a sentinel date")

        val accounts={_:String->owner()}
        now=now.plusSeconds(100L*365*86400)
        assertNotNull(store.authenticate(token,accounts).principal,"no expiry even a century later")
        assertEquals("credential_owner_changed",store.authenticate(token) {owner(epoch=1)}.reason)
        assertEquals("credential_owner_changed",store.authenticate(token) {owner().copy(owner=false)}.reason)
        assertEquals("credential_owner_changed",store.authenticate(token) {owner().copy(enabled=false)}.reason)
        assertEquals("credential_owner_changed",store.authenticate(token) {null}.reason)
        // Retention never drops a live no-expiry record, even when a later issue prunes old ones.
        store.issue(owner(),AgentCredentialRequest("later",ttlMinutes=5,instanceIds=setOf("i1")),yes,yes)
        assertTrue(store.list().any {it.id==view.id && it.status=="ACTIVE" && it.noExpiry})
        assertTrue(store.revoke(view.id,"owner-1"))
        assertEquals("revoked",store.authenticate(token,accounts).reason)
        assertEquals("revoked",AgentCredentialStore(root.resolve("s")) {now}.authenticate(token,accounts).reason)
    }

    @Test fun `finite default is unchanged and no-expiry credentials count toward the active limit`() {
        val now=Instant.parse("2026-12-23T00:00:00Z")
        val store=AgentCredentialStore(root.resolve("s")) {now}
        val (legacy,_)=store.issue(owner(),AgentCredentialRequest("old-client",instanceIds=setOf("i1")),yes,yes)
        assertEquals(now.plusSeconds(60*60).toString(),legacy.expiresAt);assertFalse(legacy.noExpiry)
        assertFailsWith<IllegalArgumentException> {store.issue(owner(),AgentCredentialRequest("x",ttlMinutes=4,instanceIds=setOf("i1")),yes,yes)}
        assertFailsWith<IllegalArgumentException> {store.issue(owner(),AgentCredentialRequest("x",ttlMinutes=1441,instanceIds=setOf("i1")),yes,yes)}
        repeat(9) {store.issue(owner(),never("n$it"),yes,yes)}
        repeat(10) {store.issue(owner(),AgentCredentialRequest("f$it",ttlMinutes=30,instanceIds=setOf("i1")),yes,yes)}
        assertEquals(20,store.list().count {it.status=="ACTIVE"})
        assertContains(assertFailsWith<IllegalArgumentException> {store.issue(owner(),never("one-more"),yes,yes)}.message!!,"20개까지")
        assertEquals(20,store.revokeAll("owner-1"));assertTrue(store.list().all {it.status=="REVOKED"})
    }

    @Test fun `existing finite records load unchanged and inconsistent expiry fails closed`() {
        val dir=root.resolve("s").createDirectories()
        fun sha(s:String)=MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") {"%02x".format(it)}
        val secret="A".repeat(43);val secret2="B".repeat(43);val secret3="C".repeat(43)
        val id="0123456789abcdef0123456789abcdef";val bad1="1".repeat(32);val bad2="2".repeat(32)
        // Exactly the pre-change file format: no noExpiry field at all.
        dir.resolve("credentials.json").writeText("""{"credentials":[
            {"id":"$id","name":"legacy","tokenHash":"${sha(secret)}","createdBy":"owner-1","creatorEpoch":0,"createdAt":"2026-12-22T23:50:00Z",
             "expiresAt":"2026-12-23T00:20:00Z","scopes":["instances:read"],"instanceIds":["i1"],"runnerIds":[],"revokedAt":null,"revokedBy":null},
            {"id":"$bad1","name":"bad-null","tokenHash":"${sha(secret2)}","createdBy":"owner-1","creatorEpoch":0,"createdAt":"2026-12-22T23:50:00Z",
             "expiresAt":null,"scopes":["instances:read"],"instanceIds":["i1"],"runnerIds":[]},
            {"id":"$bad2","name":"bad-both","tokenHash":"${sha(secret3)}","createdBy":"owner-1","creatorEpoch":0,"createdAt":"2026-12-22T23:50:00Z",
             "expiresAt":"2099-01-01T00:00:00Z","noExpiry":true,"scopes":["instances:read"],"instanceIds":["i1"],"runnerIds":[]}]}""")
        var now=Instant.parse("2026-12-23T00:00:00Z")
        val store=AgentCredentialStore(dir) {now}
        val accounts={_:String->owner()}
        val views=store.list().associateBy {it.name}
        assertEquals("ACTIVE",views.getValue("legacy").status);assertEquals("2026-12-23T00:20:00Z",views.getValue("legacy").expiresAt);assertFalse(views.getValue("legacy").noExpiry)
        assertEquals("EXPIRED",views.getValue("bad-null").status);assertEquals("EXPIRED",views.getValue("bad-both").status)
        assertNotNull(store.authenticate("sma1.$id.$secret",accounts).principal)
        assertEquals("expired",store.authenticate("sma1.$bad1.$secret2",accounts).reason,"missing expiry without the explicit flag is not 'never'")
        assertEquals("expired",store.authenticate("sma1.$bad2.$secret3",accounts).reason)
        // A rewrite (new issue) keeps the legacy record's finite expiry and records it explicitly as finite.
        store.issue(owner(),AgentCredentialRequest("new",ttlMinutes=30,instanceIds=setOf("i1")),yes,yes)
        val legacy=jacksonObjectMapper().readTree(dir.resolve("credentials.json").toFile()).path("credentials").first {it.path("id").asText()==id}
        assertEquals("2026-12-23T00:20:00Z",legacy.path("expiresAt").asText());assertFalse(legacy.path("noExpiry").asBoolean())
        now=Instant.parse("2026-12-23T00:20:00Z")
        assertEquals("expired",store.authenticate("sma1.$id.$secret",accounts).reason)
    }

    @Test fun `owner endpoint enforces owner CSRF fresh passkey and strict JSON, and the token stays read-only and revocable`() {
        val profile=root.resolve("profile").createDirectories();profile.resolve("security").createDirectories()
        val manager=mock(ServerManager::class.java);`when`(manager.root).thenReturn(profile)
        val a=Instance("inst-a","Alpha",loaderVersion="21.1.77",port=25565,memoryMb=2048,javaPath="/secret/java",runnerId="runner-1")
        `when`(manager.instance(anyString())).thenThrow(IllegalArgumentException("인스턴스를 찾을 수 없습니다"))
        doReturn(a).`when`(manager).instance("inst-a")
        val failed=FolderImportProgress("FAILED",files=3,totalFiles=10,bytes=300,totalBytes=1000,message="종료 복사본 준비 실패: /Users/alice/srv 198.51.100.8 연결 끊김",direction="TO_MANAGER",step="종료 복사본",stepNo=1,stepTotal=2)
        val row=mapOf("config" to a,"state" to "SYNC_FAILED","pid" to null,"players" to null,"directory" to "/secret/dir","fileTransfer" to failed,"folderImport" to null)
        doReturn(row).`when`(manager).view("inst-a");doReturn(listOf(row)).`when`(manager).list()
        doReturn(profile.resolve("inst-a").createDirectories()).`when`(manager).profileDir("inst-a")
        doReturn(mapOf("events" to listOf(Event(1,"2026-12-23T00:00:00Z","error","파일 전송 복구 실패: 연결 끊김 203.0.113.4"),Event(2,"2026-12-23T00:00:01Z","input","op someone"))))
            .`when`(manager).eventPage("inst-a",null,null,100)
        doReturn(emptySet<Int>()).`when`(manager).configuredGamePorts(any(),any())
        val runners=mock(RunnerRegistry::class.java)
        doReturn(RunnerDevice("runner-1","Mac mini","MAC","owner","k",Instant.now().toString())).`when`(runners).active("runner-1")
        AnnotationConfigWebApplicationContext().use {context->
            context.servletContext=MockServletContext()
            context.environment.propertySources.addFirst(MapPropertySource("test",mapOf("server-manager.agent-api.enabled" to "true")))
            context.register(Web::class.java);context.addBeanFactoryPostProcessor {it.registerSingleton("manager",manager);it.registerSingleton("runners",runners)};context.refresh()
            val auth=context.getBean(AuthStore::class.java);val ownerAccount=auth.accounts().single()
            doReturn(listOf(RunnerView("runner-1","Mac mini","MAC","owner",Instant.now().toString(),"0.7",true,setOf("inst-a"),true,null))).`when`(runners).views(ownerAccount.id)
            val member=auth.invitation(auth.invite("member",mapOf("inst-a" to "VIEWER")))!!.userId
            val mvc=MockMvcBuilders.webAppContextSetup(context).apply<org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder>(springSecurity()).build()
            fun session(verified:Boolean,age:Long=0)=MockHttpSession().also {it.setAttribute("sm.epoch",auth.account(ownerAccount.id)!!.epoch);it.setAttribute("sm.started",System.currentTimeMillis())
                if(verified)it.setAttribute("sm.verified",System.currentTimeMillis()-age)}
            val mapper=jacksonObjectMapper()
            val base="""{"name":"mini-diag","scopes":["instances:read","runners:read","logs:read"],"instanceIds":["inst-a"],"runnerIds":["runner-1"]"""
            val body="$base,\"noExpiry\":true,\"acknowledgeNoExpiry\":true}"
            fun issue(content:String,actor:String=ownerAccount.id,s:MockHttpSession=session(true),withCsrf:Boolean=true)=
                mvc.perform(post("/api/admin/agent-credentials").with(user(actor)).session(s).let {if(withCsrf)it.with(csrf()) else it}.contentType("application/json").content(content))

            issue(body,actor=member).andExpect(status().isForbidden)
            issue(body,withCsrf=false).andExpect(status().isForbidden)
            issue(body,s=session(false)).andExpect(status().`is`(428))
            issue(body,s=session(true,age=6*60*1000)).andExpect(status().`is`(428))
            mvc.perform(post("/api/admin/agent-credentials").contentType("application/json").content(body)).andExpect(status().is4xxClientError)
            for(bad in listOf("$base,\"noExpiry\":true}","$base,\"noExpiry\":true,\"acknowledgeNoExpiry\":false}","$base,\"noExpiry\":true,\"acknowledgeNoExpiry\":\"true\"}",
                "$base,\"noExpiry\":\"true\",\"acknowledgeNoExpiry\":true}","$base,\"noExpiry\":1,\"acknowledgeNoExpiry\":true}","$base,\"noExpiry\":true,\"acknowledgeNoExpiry\":true,\"ttlMinutes\":60}",
                "$base,\"acknowledgeNoExpiry\":true}",body.replace("\"logs:read\"","\"import:plan\""),body.replace("\"inst-a\"","\"*\""),body.replace("\"inst-a\"","\"inst-missing\""),
                body.replace("\"runner-1\"","\"runner-other\""),body.replace("\"instanceIds\":[\"inst-a\"]","\"instanceIds\":[]")))
                issue(bad).andExpect(status().isBadRequest)
            assertTrue(context.getBean(AgentCredentialStore::class.java).list().isEmpty(),"refused requests store nothing")

            // Existing finite clients are untouched: explicit ttl, and the default when omitted.
            val finite=mapper.readTree(issue("$base,\"ttlMinutes\":30}").andExpect(status().isOk).andReturn().response.contentAsString).path("credential")
            assertFalse(finite.path("noExpiry").asBoolean());assertTrue(finite.path("expiresAt").isTextual)
            val dflt=mapper.readTree(issue("$base,\"name\":\"dflt\"}".replace("\"name\":\"mini-diag\",","")).andExpect(status().isOk).andReturn().response.contentAsString).path("credential")
            assertEquals(60L,java.time.Duration.between(Instant.parse(dflt.path("createdAt").asText()),Instant.parse(dflt.path("expiresAt").asText())).toMinutes())

            val issued=mapper.readTree(issue(body).andExpect(status().isOk).andExpect(header().string("Cache-Control","no-store")).andReturn().response.contentAsString)
            val token=issued.path("token").asText();val id=issued.path("credential").path("id").asText();val secret=token.substringAfterLast('.')
            assertTrue(issued.path("credential").path("noExpiry").asBoolean());assertTrue(issued.path("credential").path("expiresAt").isNull)
            val list=mvc.perform(get("/api/admin/agent-credentials").with(user(ownerAccount.id)).session(session(false))).andExpect(status().isOk)
                .andExpect(jsonPath("$.noExpiryScopes.length()").value(3)).andReturn().response.contentAsString
            assertFalse(list.contains(secret) || list.contains("tokenHash"),"the token is never retrievable again")
            val row0=mapper.readTree(list).path("credentials").first {it.path("id").asText()==id}
            assertTrue(row0.path("noExpiry").asBoolean());assertTrue(row0.path("expiresAt").isNull);assertEquals("ACTIVE",row0.path("status").asText())
            fun agent(b:org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder,t:String=token)=mvc.perform(b.header("Authorization","Bearer $t"))

            val who=mapper.readTree(agent(get("/api/agent/v1/whoami")).andExpect(status().isOk).andReturn().response.contentAsString)
            assertTrue(who.path("noExpiry").asBoolean());assertTrue(who.path("readOnly").asBoolean());assertTrue(who.has("expiresAt") && who.path("expiresAt").isNull)
            assertEquals(listOf("runner-1"),who.path("runnerIds").map {it.asText()})
            agent(get("/api/agent/v1/runners")).andExpect(status().isOk).andExpect(jsonPath("$[0].id").value("runner-1"))
            val logs=agent(get("/api/agent/v1/instances/inst-a/logs")).andExpect(status().isOk).andExpect(jsonPath("$.source").value("events")).andReturn().response.contentAsString
            assertContains(logs,"파일 전송 복구 실패");assertFalse(logs.contains("203.0.113.4") || logs.contains("op someone"),logs)
            // Transfer failure details are readable under the existing instances:read scope, redacted, without new access.
            val status=mapper.readTree(agent(get("/api/agent/v1/instances/inst-a")).andExpect(status().isOk).andReturn().response.contentAsString)
            assertEquals("SYNC_FAILED",status.path("state").asText());assertEquals("FAILED",status.path("fileTransfer").path("phase").asText())
            assertEquals(10,status.path("fileTransfer").path("totalFiles").asInt());assertTrue(status.path("folderImport").isNull)
            val failure=status.path("fileTransfer").path("message").asText()
            assertContains(failure,"종료 복사본 준비 실패");assertFalse(failure.contains("alice") || failure.contains("198.51.100.8"),failure)
            assertFalse(status.toString().contains("/secret"),"no directories or java paths")
            agent(post("/api/agent/v1/import-plan").contentType("application/json").content("""{"name":"New","loader":"NeoForge","minecraft":"1.21.1","loaderVersion":"21.1.77"}""")).andExpect(status().isForbidden).andExpect(jsonPath("$.error").value("missing_scope"))
            // No write surface: mutating verbs on agent paths do not exist, and the bearer token reaches no human endpoint.
            for(b in listOf(post("/api/agent/v1/instances/inst-a/start"),post("/api/agent/v1/instances/inst-a/command").content("stop"),put("/api/agent/v1/instances/inst-a"),
                delete("/api/agent/v1/instances/inst-a"),post("/api/agent/v1/instances/inst-a/files"),put("/api/agent/v1/runners/runner-1")))
                assertFalse(agent(b).andReturn().response.status in 200..299)
            for(b in listOf(post("/api/instances/inst-a/start"),post("/api/instances/inst-a/command"),get("/api/instances"),get("/api/admin/agent-credentials"),post("/api/admin/agent-credentials").content(body)))
                assertTrue(agent(b).andReturn().response.status in setOf(401,403))
            val mutating=setOf("create","assignRunner","start","startAs","stop","restartAs","command","deleteInstance","install","writeFile","beginArchiveImport")
            assertTrue(mockingDetails(manager).invocations.none {it.method.name in mutating},"no mutating manager call")

            // Per-credential rate limit still applies (the earlier calls above count toward the same minute).
            var limited=false
            repeat(125) {if(agent(get("/api/agent/v1/whoami")).andReturn().response.status==429)limited=true}
            assertTrue(limited,"120 req/min limit must still apply to no-expiry tokens")

            mvc.perform(delete("/api/admin/agent-credentials/$id").with(user(ownerAccount.id)).session(session(false)).with(csrf())).andExpect(status().isOk)
            agent(get("/api/agent/v1/whoami")).andExpect(status().isUnauthorized).andExpect(jsonPath("$.error").value("revoked"))
            // Owner session epoch change ends a second no-expiry credential too.
            val second=mapper.readTree(issue(body.replace("mini-diag","mini-2")).andExpect(status().isOk).andReturn().response.contentAsString).path("token").asText()
            agent(get("/api/agent/v1/whoami"),second).andExpect(status().isOk)
            auth.revokeSessions(ownerAccount.id)
            agent(get("/api/agent/v1/whoami"),second).andExpect(status().isUnauthorized).andExpect(jsonPath("$.error").value("credential_owner_changed"))

            val audit=profile.resolve("security/audit.jsonl").readText()
            assertContains(audit,"agent credential issued $id");assertContains(audit,"expires=never");assertContains(audit,"agent credential revoked $id")
            assertFalse(audit.contains(secret) || audit.contains(second.substringAfterLast('.')),"audit must not contain secrets")
        }
    }
}
