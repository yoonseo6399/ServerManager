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
import org.springframework.mock.web.*
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext
import org.springframework.web.servlet.config.annotation.EnableWebMvc
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.*
import kotlin.test.*

class AgentCliAccessTest {
    @TempDir lateinit var root:Path
    @Configuration @EnableWebMvc @EnableWebSecurity
    @Import(SecurityConfig::class,AgentApiConfig::class,AgentApi::class,AgentApiErrors::class,AgentCredentialAdminApi::class,Errors::class)
    class Web

    private fun owner(epoch:Int=0)=Account("owner-1","소유자","h",owner=true,epoch=epoch)

    @Test fun `store issues only bounded owner grants and reports expiry revocation and owner changes`() {
        var now=Instant.parse("2026-12-15T00:00:00Z")
        val store=AgentCredentialStore(root.resolve("s")) {now}
        val yes={_:String->true};val no={_:String->false}
        assertFailsWith<IllegalArgumentException> {store.issue(owner().copy(owner=false),AgentCredentialRequest("a",instanceIds=setOf("i1")),yes,yes)}
        assertFailsWith<IllegalArgumentException> {store.issue(owner(),AgentCredentialRequest("a",ttlMinutes=2*24*60,instanceIds=setOf("i1")),yes,yes)}
        assertFailsWith<IllegalArgumentException> {store.issue(owner(),AgentCredentialRequest("a",scopes=setOf("admin:*"),instanceIds=setOf("i1")),yes,yes)}
        assertFailsWith<IllegalArgumentException> {store.issue(owner(),AgentCredentialRequest("a",instanceIds=emptySet()),yes,yes)}
        assertFailsWith<IllegalArgumentException> {store.issue(owner(),AgentCredentialRequest("a",instanceIds=setOf("i1")),no,yes)}
        assertFailsWith<IllegalArgumentException> {store.issue(owner(),AgentCredentialRequest("a",scopes=setOf(AgentScopes.RUNNERS_READ),runnerIds=setOf("r1")),yes,no)}
        val (view,token)=store.issue(owner(),AgentCredentialRequest("ci",ttlMinutes=30,instanceIds=setOf("i1")),yes,yes)
        assertEquals(setOf(AgentScopes.INSTANCES_READ),view.scopes)
        assertFalse(root.resolve("s/credentials.json").readText().contains(token.substringAfterLast('.')),"secret must not be stored")
        val accounts={_:String->owner()}
        assertNotNull(store.authenticate(token,accounts).principal)
        assertEquals("invalid_token",store.authenticate(token.dropLast(1)+(if(token.last()=='A')'B' else 'A'),accounts).reason)
        assertEquals("invalid_token",store.authenticate("garbage",accounts).reason)
        assertEquals("credential_owner_changed",store.authenticate(token) {owner(epoch=1)}.reason)
        assertEquals("credential_owner_changed",store.authenticate(token) {owner().copy(enabled=false)}.reason)
        now=now.plusSeconds(31*60)
        assertEquals("expired",store.authenticate(token,accounts).reason)
        now=now.minusSeconds(31*60)
        assertTrue(store.revoke(view.id,"owner-1"))
        assertEquals("revoked",store.authenticate(token,accounts).reason)
        // A fresh store reading the same file keeps the revocation.
        assertEquals("revoked",AgentCredentialStore(root.resolve("s")) {now}.authenticate(token,accounts).reason)
    }

    @Test fun `log redaction removes secrets addresses and user names`() {
        val out=AgentLogRedactor.line("\u001B[31mPlayer joined from 203.0.113.9:51234 rcon.password=hunter2 token: abc Bearer xyz.abc mail a@b.io /Users/alice/x sma1.0123456789abcdef0123456789abcdef.AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
        listOf("203.0.113.9","hunter2","abc ","xyz.abc","a@b.io","alice","sma1.0123","\u001B").forEach {assertFalse(out.contains(it),"leaked '$it' in $out")}
        assertTrue(out.contains("[IP]") && out.contains("[EMAIL]") && out.contains("/Users/[USER]"))
        assertTrue(AgentLogRedactor.line("x".repeat(5000)).length<1100)
    }

    @Test fun `agent chain accepts only scoped live bearer tokens and keeps human session flow separate`() {
        val profile=root.resolve("profile").createDirectories();profile.resolve("security").createDirectories()
        val manager=mock(ServerManager::class.java);`when`(manager.root).thenReturn(profile)
        val a=Instance("inst-a","Alpha",loaderVersion="21.1.77",port=25565,memoryMb=2048,javaPath="/secret/java",runnerId=null)
        val b=Instance("inst-b","Bravo",loaderVersion="21.1.77",port=25566,memoryMb=2048,javaPath="/secret/java",runnerId="runner-2")
        `when`(manager.instance(anyString())).thenThrow(IllegalArgumentException("인스턴스를 찾을 수 없습니다"))
        doReturn(a).`when`(manager).instance("inst-a");doReturn(b).`when`(manager).instance("inst-b")
        fun row(i:Instance)=mapOf("config" to i,"state" to "STOPPED","pid" to null,"players" to null,"directory" to "/secret/dir")
        doReturn(row(a)).`when`(manager).view("inst-a");doReturn(row(b)).`when`(manager).view("inst-b")
        doReturn(listOf(row(a),row(b))).`when`(manager).list()
        val dirA=profile.resolve("inst-a").createDirectories()
        dirA.resolve("console.log").writeText("[Server] Done\n[Server] Player joined from 198.51.100.7\n[Server] rcon.password=hunter2\n")
        doReturn(dirA).`when`(manager).profileDir("inst-a")
        doReturn(emptySet<Int>()).`when`(manager).configuredGamePorts(any(),any())
        val runners=mock(RunnerRegistry::class.java)
        fun rv(id:String,name:String)=RunnerView(id,name,"MAC","owner",Instant.now().toString(),"0.9",true,setOf("inst-a","inst-b"),true,null)
        val device=RunnerDevice("runner-1","Mac","MAC","owner","k",Instant.now().toString())
        doReturn(device).`when`(runners).active("runner-1");doReturn(device.copy(id="runner-2")).`when`(runners).active("runner-2")
        val relayCore=mock(DirectRelayManager::class.java);val relays=mock(DirectRelayService::class.java);doReturn(relayCore).`when`(relays).core
        doReturn(RunnerRelayDiagnostics("HUB",true,1765000000000,true,false,RelayHubDiagnostics(false,false,0,0,"bind 0.0.0.0:25565 failed for 203.0.113.50",mapOf("bad_secret" to 2L)),
            listOf(RelayLinkDiagnostics("runner-2","UNREACHABLE","connect to 198.51.100.9:443 timed out",0,null),RelayLinkDiagnostics("runner-1","CONNECTED",null,3,1765000000000))))
            .`when`(relayCore).diagnostics("runner-1")
        AnnotationConfigWebApplicationContext().use {context->
            context.servletContext=MockServletContext()
            context.environment.propertySources.addFirst(MapPropertySource("test",mapOf("server-manager.agent-api.enabled" to "true")))
            context.register(Web::class.java);context.addBeanFactoryPostProcessor {it.registerSingleton("manager",manager);it.registerSingleton("runners",runners);it.registerSingleton("relays",relays)};context.refresh()
            val auth=context.getBean(AuthStore::class.java);val ownerAccount=auth.accounts().single()
            val recovery=RunnerRecovery("0.7.0-beta.54","KNOWN_GOOD","READY",0,"0.7.0-beta.54","0.7.0-beta.59","LEGACY",true)
            doReturn(listOf(rv("runner-1","Mac").copy(update=RunnerUpdateStatus(recovery=recovery)),rv("runner-2","Win"))).`when`(runners).views(ownerAccount.id)
            val member=auth.invitation(auth.invite("member",mapOf("inst-a" to "VIEWER")))!!.userId
            val store=context.getBean(AgentCredentialStore::class.java)
            val mvc=MockMvcBuilders.webAppContextSetup(context).apply<org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder>(springSecurity()).build()
            fun session(verified:Boolean)=MockHttpSession().also {it.setAttribute("sm.epoch",0);it.setAttribute("sm.started",System.currentTimeMillis());if(verified)it.setAttribute("sm.verified",System.currentTimeMillis())}
            val mapper=jacksonObjectMapper()

            // Issuing: owner only, CSRF, and a fresh passkey check.
            val req="""{"name":"ci-agent","ttlMinutes":30,"scopes":["instances:read","runners:read"],"instanceIds":["inst-a"],"runnerIds":["runner-1"]}"""
            mvc.perform(post("/api/admin/agent-credentials").with(user(member)).session(session(true)).with(csrf()).contentType("application/json").content(req)).andExpect(status().isForbidden)
            mvc.perform(post("/api/admin/agent-credentials").with(user(ownerAccount.id)).session(session(true)).contentType("application/json").content(req)).andExpect(status().isForbidden)
            mvc.perform(post("/api/admin/agent-credentials").with(user(ownerAccount.id)).session(session(false)).with(csrf()).contentType("application/json").content(req)).andExpect(status().`is`(428))
            mvc.perform(post("/api/admin/agent-credentials").with(user(ownerAccount.id)).session(session(true)).with(csrf()).contentType("application/json").content(req.replace("inst-a","inst-missing"))).andExpect(status().isBadRequest)
            val issued=mapper.readTree(mvc.perform(post("/api/admin/agent-credentials").with(user(ownerAccount.id)).session(session(true)).with(csrf()).contentType("application/json").content(req))
                .andExpect(status().isOk).andExpect(header().string("Cache-Control","no-store")).andReturn().response.contentAsString)
            val token=issued.path("token").asText();val id=issued.path("credential").path("id").asText()
            assertTrue(token.startsWith("sma1."))
            mvc.perform(get("/api/admin/agent-credentials").with(user(ownerAccount.id)).session(session(false))).andExpect(status().isOk).andExpect(jsonPath("$.credentials[0].id").value(id))
                .andExpect(jsonPath("$.credentials[0].tokenHash").doesNotExist())
            fun bearer(t:String=token)="Bearer $t"

            // Authentication: no token, a human session, a token in the URL are all refused.
            mvc.perform(get("/api/agent/v1/whoami")).andExpect(status().isUnauthorized).andExpect(jsonPath("$.error").value("missing_token"))
            mvc.perform(get("/api/agent/v1/whoami").with(user(ownerAccount.id)).session(session(true))).andExpect(status().isUnauthorized)
            mvc.perform(get("/api/agent/v1/whoami?token=$token")).andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("token_in_url"))
            // And the agent token never reaches a human endpoint.
            mvc.perform(get("/api/instances").header("Authorization",bearer())).andExpect(status().isUnauthorized)
            mvc.perform(get("/api/admin/agent-credentials").header("Authorization",bearer())).andExpect(status().isUnauthorized)

            mvc.perform(get("/api/agent/v1/whoami").header("Authorization",bearer())).andExpect(status().isOk).andExpect(jsonPath("$.credentialId").value(id)).andExpect(jsonPath("$.readOnly").value(true))
            mvc.perform(get("/api/agent/v1/instances").header("Authorization",bearer())).andExpect(status().isOk)
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].id").value("inst-a")).andExpect(jsonPath("$[0].javaPath").doesNotExist()).andExpect(jsonPath("$[0].directory").doesNotExist())
            // Cross-instance: another server and a nonexistent one look the same.
            mvc.perform(get("/api/agent/v1/instances/inst-b").header("Authorization",bearer())).andExpect(status().isForbidden).andExpect(jsonPath("$.error").value("instance_not_permitted"))
            mvc.perform(get("/api/agent/v1/instances/nope").header("Authorization",bearer())).andExpect(status().isForbidden).andExpect(jsonPath("$.error").value("instance_not_permitted"))
            mvc.perform(get("/api/agent/v1/runners").header("Authorization",bearer())).andExpect(status().isOk).andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].id").value("runner-1"))
                .andExpect(jsonPath("$[0].allowedInstanceIds.length()").value(1))
            val runnerJson=mvc.perform(get("/api/agent/v1/runners").header("Authorization",bearer())).andExpect(status().isOk)
                .andExpect(jsonPath("$[0].update.recovery.block").value("LEGACY"))
                .andExpect(jsonPath("$[0].update.recovery.blockedVersion").value("0.7.0-beta.59"))
                .andExpect(jsonPath("$[0].relay.mode").value("HUB")).andExpect(jsonPath("$[0].relay.links[0].relay").value("other")).andExpect(jsonPath("$[0].relay.links[0].state").value("UNREACHABLE"))
                .andExpect(jsonPath("$[0].relay.links[1].relay").value("runner-1")).andExpect(jsonPath("$[0].relay.hub.rejects.bad_secret").value(2)).andReturn().response.contentAsString
            listOf("203.0.113.50","198.51.100.9","runner-2","Bravo","inst-b","/secret").forEach {assertFalse(runnerJson.contains(it),"runner view leaked '$it': $runnerJson")}
            // Scope: logs and import planning were not granted.
            mvc.perform(get("/api/agent/v1/instances/inst-a/logs").header("Authorization",bearer())).andExpect(status().isForbidden).andExpect(jsonPath("$.error").value("missing_scope"))
            mvc.perform(post("/api/agent/v1/import-plan").header("Authorization",bearer()).contentType("application/json").content("""{"name":"New","loader":"NeoForge","minecraft":"1.21.1","loaderVersion":"21.1.77"}"""))
                .andExpect(status().isForbidden).andExpect(jsonPath("$.error").value("missing_scope"))

            // A second credential with logs + import:plan.
            val (_,planner)=store.issue(auth.account(ownerAccount.id)!!,AgentCredentialRequest("planner",30,setOf(AgentScopes.LOGS_READ,AgentScopes.IMPORT_PLAN),setOf("inst-a"),setOf("runner-1")),{true},{true})
            val logs=mvc.perform(get("/api/agent/v1/instances/inst-a/logs?limit=10").header("Authorization",bearer(planner))).andExpect(status().isOk).andExpect(jsonPath("$.redacted").value(true)).andReturn().response.contentAsString
            assertFalse(logs.contains("198.51.100.7") || logs.contains("hunter2"),logs);assertTrue(logs.contains("Done"))
            val archive=""","archive":{"filename":"s.zip","size":10,"files":2,"bytes":20}"""
            mvc.perform(post("/api/agent/v1/import-plan").header("Authorization",bearer(planner)).contentType("application/json").content("""{"name":"New","loader":"NeoForge","minecraft":"1.21.1","loaderVersion":"21.1.77","runnerId":"runner-2"$archive}"""))
                .andExpect(status().isForbidden).andExpect(jsonPath("$.error").value("runner_not_permitted"))
            mvc.perform(post("/api/agent/v1/import-plan").header("Authorization",bearer(planner)).contentType("application/json").content("""{"name":"alpha","loader":"NeoForge","minecraft":"1.21.1","loaderVersion":"21.1.77"$archive}"""))
                .andExpect(status().isOk).andExpect(jsonPath("$.ok").value(false)).andExpect(jsonPath("$.executed").value(false))
            mvc.perform(post("/api/agent/v1/import-plan").header("Authorization",bearer(planner)).contentType("application/json").content("""{"name":"New","loader":"NeoForge","minecraft":"1.21.1","loaderVersion":"21.1.77","runnerId":"runner-1","port":25570$archive}"""))
                .andExpect(status().isOk).andExpect(jsonPath("$.ok").value(true)).andExpect(jsonPath("$.dryRun").value(true)).andExpect(jsonPath("$.proposal.overwritesExisting").value(false)).andExpect(jsonPath("$.proposal.autoStart").value(false))
            val mutating=setOf("create","assignRunner","startAs","restartAs","beginArchiveImport","finishArchiveImport","deleteInstance","command","install")
            assertTrue(mockingDetails(manager).invocations.none {it.method.name in mutating},"dry-run must not call mutating manager methods")

            // Expiry, revocation and owner session revocation.
            val realClock=store.clock
            store.clock={Instant.now().plusSeconds(3600)}
            mvc.perform(get("/api/agent/v1/whoami").header("Authorization",bearer())).andExpect(status().isUnauthorized).andExpect(jsonPath("$.error").value("expired"))
            store.clock=realClock
            mvc.perform(delete("/api/admin/agent-credentials/$id").with(user(ownerAccount.id)).session(session(false)).with(csrf())).andExpect(status().isOk)
            mvc.perform(get("/api/agent/v1/whoami").header("Authorization",bearer())).andExpect(status().isUnauthorized).andExpect(jsonPath("$.error").value("revoked"))
            auth.revokeSessions(ownerAccount.id)
            mvc.perform(get("/api/agent/v1/whoami").header("Authorization",bearer(planner))).andExpect(status().isUnauthorized).andExpect(jsonPath("$.error").value("credential_owner_changed"))

            val audit=profile.resolve("security/audit.jsonl").readText()
            assertTrue(audit.contains("agent:$id") && audit.contains("agent credential issued $id") && audit.contains("agent credential revoked $id"))
            assertFalse(audit.contains(token.substringAfterLast('.')) || audit.contains(planner.substringAfterLast('.')),"audit must not contain secrets")
        }
    }

    @Test fun `disabled agent API refuses every request`() {
        val filter=AgentTokenFilter(AgentApiSettings(false),AgentCredentialStore(root.resolve("s")),mock(AuthStore::class.java),AuditLog(root.resolve("audit.jsonl")))
        val res=MockHttpServletResponse()
        filter.doFilter(MockHttpServletRequest("GET","/api/agent/v1/whoami").also {it.addHeader("Authorization","Bearer x")},res,MockFilterChain())
        assertEquals(503,res.status);assertTrue(res.contentAsString.contains("agent_api_disabled"))
    }

    @Test fun `CLI refuses argv tokens loose token files and insecure URLs without contacting a server`() {
        val outputs=mutableListOf<String>()
        fun run(vararg a:String,env:Map<String,String> = emptyMap())=AgentCli.run(arrayOf(*a),env,{""},{outputs+=it})
        assertEquals(AgentCli.USAGE,run("--token","sma1.x","whoami"));assertTrue(outputs.last().contains("token_in_argv"))
        assertEquals(AgentCli.USAGE,run("--token=sma1.x","whoami"))
        val loose=root.resolve("loose.token").also {it.writeText("sma1.0123456789abcdef0123456789abcdef.AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")}
        java.nio.file.Files.setPosixFilePermissions(loose,java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"))
        assertEquals(AgentCli.USAGE,run("--token-file",loose.toString(),"whoami"));assertTrue(outputs.last().contains("token_file_permissions"))
        java.nio.file.Files.setPosixFilePermissions(loose,java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
        assertEquals(AgentCli.USAGE,run("--url","http://example.com","--token-file",loose.toString(),"whoami"));assertTrue(outputs.last().contains("insecure_url"))
        assertEquals(AgentCli.USAGE,run("frobnicate"))
        assertEquals(AgentCli.UNAVAILABLE,run("--url","http://127.0.0.1:9","--token-file",loose.toString(),"whoami"))
        assertTrue(outputs.none {it.contains("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")},"token must never be printed")
        assertEquals(AgentCli.OK,run("help"))
    }
}
