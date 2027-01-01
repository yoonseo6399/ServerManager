package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import jdk.net.ExtendedSocketOptions
import jdk.net.UnixDomainPrincipal
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.GroupPrincipal
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.io.path.*
import kotlin.test.*

@EnabledOnOs(OS.MAC,OS.LINUX)
class LocalAdminTest {
    @TempDir lateinit var temp:Path
    private val json=jacksonObjectMapper()
    private val dir get()=temp.toRealPath()
    private fun mode(path:Path,permissions:String)=Files.setPosixFilePermissions(path,PosixFilePermissions.fromString(permissions))
    private fun cli(vararg args:String,ok:Boolean=true):String {
        var output=""
        val exit=AgentCli.run(arrayOf("local",*args),mapOf(LocalFiles.ENV to dir.toString()),out={output=it})
        assertEquals(ok,exit==0,args.first())
        assertFalse("sma1." in output || "tokenHash" in output)
        return output
    }
    @Test fun `real local socket and packaged client issue private scoped tokens and audit normal lifecycle`() {
        mode(dir,"rwx------")
        AuthStore(dir.resolve("security")).use {auth->
            val store=AgentCredentialStore(dir.resolve("agent"))
            val audit=AuditLog(dir.resolve("audit.jsonl"))
            val desktop=mock(DesktopLifecycle::class.java)
            doReturn(ReentrantReadWriteLock()).`when`(desktop).gate
            val gateway=mock(CollaborationGateway::class.java)
            val manager=mock(ServerManager::class.java)
            val instance=Instance("inst","Game",loaderVersion="21.1",port=25565,memoryMb=2048,javaPath="/java")
            doReturn(instance).`when`(manager).instance("inst")
            doReturn(mapOf("config" to instance,"state" to "STOPPED")).`when`(manager).view("inst")
            val updates=mock(AppUpdates::class.java)
            doReturn("0.7.0-beta.60").`when`(updates).current
            val commands=LocalAdminCommands(auth,store,AgentApiSettings(true),audit,gateway,mock(DiscordBot::class.java),
                manager,mock(RunnerRegistry::class.java),desktop,updates)
            val guild="111111111111111111"
            val channel="222222222222222222"
            val selected=auth.accounts().single().id+"@0"
            LocalAdminSocket(dir){commands.execute(dir,it)}.use {server->
                server.start()
                assertTrue(selected in cli("owners"))
                val args=listOf("local","issue-discord","--owner",selected,"--name","test","--guild",guild,
                    "--grants","$channel:read+send","--no-expiry","--out","discord.token")
                val jar=Path.of("build/libs").listDirectoryEntries("server-manager-*.jar").filterNot {it.name.endsWith("-plain.jar")}.maxBy {it.getLastModifiedTime()}
                val process=ProcessBuilder(listOf("scripts/sm-agent")+args).apply {
                    environment()[LocalFiles.ENV]=dir.toString()
                    environment()["SM_AGENT_JAR"]=jar.absolutePathString()
                }.start()
                assertTrue(process.waitFor(25,TimeUnit.SECONDS))
                val result=process.inputStream.bufferedReader().readText()
                assertEquals(0,process.exitValue())
                assertFalse("sma1." in result || "tokenHash" in result)
                val issued=json.readTree(result)["data"]["credential"]
                val id=issued["id"].asText()
                assertTrue(issued["noExpiry"].asBoolean() && issued["expiresAt"].isNull)
                val file=dir.resolve("discord.token")
                LocalFiles.file(file)
                val secret=file.readText().trim()
                store.clock={Instant.now().plusSeconds(86400L*365)}
                val principal=store.authenticate(secret,auth::account).principal!!
                assertEquals(setOf("discord:read","discord:send"),principal.credential.scopes)
                verify(gateway).checkGrant(CollaborationGrant(guild,channel,setOf("read","send"),emptySet()))
                cli(*args.drop(1).toTypedArray(),ok=false)
                assertEquals(1,store.list().size)
                val common=arrayOf("--owner",selected)
                assertTrue(id in cli("credentials",*common))
                val dm=arrayOf("issue-dm",*common,"--guild",guild,"--recipient",channel,"--kind","user",
                    "--scopes","dm-send","--name","one","--out","one.token","--no-expiry")
                cli(*dm,ok=false)
                cli(*dm,"--consent","no",ok=false)
                val dmId=json.readTree(cli(*dm,"--consent","yes"))["data"]["credential"]["id"].asText()
                val dmFile=dir.resolve("one.token")
                LocalFiles.file(dmFile)
                val token=dmFile.readText().trim()
                val peer=DiscordPeer(channel,"user")
                assertEquals(peer,store.authenticate(token,auth::account).principal!!.credential.discord.single().peer)
                val disk=json.readTree(dir.resolve("agent/credentials.json").readText())["credentials"]
                    .single {it["id"].asText()==dmId}["discord"].single()
                assertEquals(setOf("guildId","channelId","threadIds","access"),disk.fieldNames().asSequence().toSet())
                assertTrue(disk["access"].all {it.asText().startsWith("v2:")})
                val reopened=AgentCredentialStore(dir.resolve("agent"))
                assertEquals(store.authenticate(token,auth::account).principal,reopened.authenticate(token,auth::account).principal)
                assertNotNull(reopened.authenticate(secret,auth::account).principal)
                verify(gateway).checkGrant(CollaborationGrant(guild,channel,setOf("dm-send"),emptySet(),peer))
                assertTrue(store.dmReaders(channel,auth).isEmpty())
                val inboxArgs=dm.map {when(it) {"dm-send"->"dm-read";"one.token"->"inbox.token";else->it}}
                val readId=json.readTree(cli(*inboxArgs.toTypedArray(),"--consent","yes"))["data"]["credential"]["id"].asText()
                val reopenedInbox=AgentCredentialStore(dir.resolve("agent"))
                assertEquals(listOf(readId),reopenedInbox.dmReaders(channel,auth))
                assertTrue(reopenedInbox.dmReaders(guild,auth).isEmpty())
                cli("revoke",*common,"--id",readId)
                assertTrue(store.dmReaders(channel,auth).isEmpty())
                cli("revoke",*common,"--id",dmId)
                assertEquals("revoked",store.authenticate(token,auth::account).reason)
                cli("issue-discord",*common,"--guild",guild,"--peer",channel,"--kind","bot","--consent","yes",
                    "--grants","$channel:send+mention+attach+handoff:$guild","--name","pinned","--out","pinned.token")
                val threads=(1..16).map {(1700000000000000000L+it).toString()}.toSet()
                val forumArgs=arrayOf("issue-discord",*common,"--guild",PROJECT_GUILD,"--peer",channel,"--kind","user",
                    "--grants","$PROJECT_FORUM:forum-events:${threads.joinToString("+")}","--name","project","--out","project.token")
                cli(*forumArgs,ok=false)
                val fid=json.readTree(cli(*forumArgs,"--consent","yes"))["data"]["credential"]["id"].asText()
                val project=dir.resolve("project.token").readText().trim()
                val loaded=AgentCredentialStore(dir.resolve("agent")).authenticate(project,auth::account).principal!!
                assertEquals(setOf("discord:forum-events"),loaded.credential.scopes)
                val scoped=CollaborationGrant(PROJECT_GUILD,PROJECT_FORUM,setOf("forum-events"),threads,peer)
                assertEquals(scoped,loaded.credential.discord.single())
                verify(gateway).checkGrant(scoped)
                assertTrue("v5:user:$channel:forum-events" in dir.resolve("agent/credentials.json").readText())
                val small=scoped.copy(threadIds=threads.take(8).toSet())
                val (legacy,legacySecret)=store.issueDiscord(auth.accounts().single(),DiscordIssue("small",60,listOf(small)))
                assertTrue("v4:user:$channel:forum-events" in dir.resolve("agent/credentials.json").readText())
                val restored=AgentCredentialStore(dir.resolve("agent"))
                assertEquals(small,restored.authenticate(legacySecret,auth::account).principal!!.credential.discord.single())
                assertEquals(scoped,restored.authenticate(project,auth::account).principal!!.credential.discord.single())
                cli("revoke",*common,"--id",legacy.id)
                cli("revoke",*common,"--id",fid)
                assertEquals("revoked",store.authenticate(project,auth::account).reason)
                assertTrue("peer=$channel" in dir.resolve("audit.jsonl").readText())
                cli("credentials","--owner",selected.dropLast(1)+"1",ok=false)
                val member=auth.invitation(auth.invite("viewer",emptyMap()))!!.userId
                cli("credentials","--owner","$member@0",ok=false)
                cli("issue-diagnostic",*common,"--name","diag","--scopes","instances:read","--instances","inst",
                    "--out","diag.token","--no-expiry")
                cli("issue-diagnostic",*common,"--name","bad","--scopes","discord:send","--out","bad.token",ok=false)
                assertFalse(dir.resolve("bad.token").exists())
                cli("edit",*common,"--id","inst","--memory","3072")
                verify(manager).update("inst",CreateRequest("Game","21.1",25565,3072,"/java"))
                cli("edit",*common,"--id","inst","--javaPath","/tmp/other",ok=false)
                cli("stop",*common,"--id","inst","--force","true",ok=false)
                cli("stop",*common,"--id","inst")
                verify(manager).stop("inst",false)
                cli("start",*common,"--id","inst")
                cli("restart",*common,"--id","inst")
                verify(manager).startAs("inst",StartActor("LOCAL","로컬 관리자"))
                verify(manager).restartAs("inst",StartActor("LOCAL","로컬 관리자"))
                cli("manager-update",*common,"--version","../invalid",ok=false)
                cli("manager-update",*common,"--version","0.7.0-beta.61")
                verify(updates).installLocal(dir,"0.7.0-beta.61")
                cli("revoke",*common,"--id",id)
                assertEquals("revoked",store.authenticate(secret,auth::account).reason)
                val diag=dir.resolve("diag.token").readText().trim()
                auth.recoverOwner()
                assertEquals("credential_owner_changed",store.authenticate(diag,auth::account).reason)
                cli("instances",*common,ok=false)
                val log=dir.resolve("audit.jsonl").readText()
                assertTrue(listOf(channel,"revoke $id","edit instance=inst","manager-update 0.7.0-beta.61").all {it in log})
                assertFalse("sma1." in log || "tokenHash" in log)
            }
            assertFalse(dir.resolve("admin.sock").exists())
        }
    }

    @Test fun `forty active credentials and a stated reason for every refused issue`() {
        mode(dir,"rwx------")
        AuthStore(dir.resolve("security")).use {auth->
            val store=AgentCredentialStore(dir.resolve("agent"))
            val desktop=mock(DesktopLifecycle::class.java)
            doReturn(ReentrantReadWriteLock()).`when`(desktop).gate
            doReturn(mock(UpdateCoordinator::class.java)).`when`(desktop).updates
            val gateway=mock(CollaborationGateway::class.java)
            val updates=mock(AppUpdates::class.java)
            doReturn("0.7.0-beta.71").`when`(updates).current
            fun commands(enabled:Boolean)=LocalAdminCommands(auth,store,AgentApiSettings(enabled),AuditLog(dir.resolve("audit.jsonl")),gateway,
                mock(DiscordBot::class.java),mock(ServerManager::class.java),mock(RunnerRegistry::class.java),desktop,updates)
            var current=commands(true)
            val guild="111111111111111111"
            val channel="222222222222222222"
            val user=auth.accounts().single()
            val owner=arrayOf("--owner",user.id+"@0")
            fun issue(out:String,vararg more:String)=arrayOf("issue-discord",*owner,"--name","n","--guild",guild,"--grants","$channel:read","--out","$out.token",*more)
            fun reason(vararg args:String):String {
                val reply=json.readTree(cli(*args,ok=false))
                assertEquals("denied_or_invalid" to 4,reply["error"].asText() to reply["exit"].asInt())
                assertTrue(reply["message"].asText().any {it in '가'..'힣'})
                return reply["data"]["reason"].asText()
            }
            LocalAdminSocket(dir){current.execute(dir,it)}.use {server->
                server.start()
                assertEquals(40,json.readTree(cli("status",*owner))["data"]["credentialLimit"].asInt())
                val first=json.readTree(cli(*issue("first")))["data"]["credential"]["id"].asText()
                assertEquals("output_exists",reason(*issue("first")))
                repeat(39) {store.issueDiscord(user,DiscordIssue("more $it",60,listOf(CollaborationGrant(guild,channel,setOf("read"),emptySet()))))}
                val full=json.readTree(cli(*issue("full"),ok=false))
                assertEquals("credential_limit" to 40,full["data"]["reason"].asText() to full["data"]["limit"].asInt())
                assertTrue("40개" in full["message"].asText())
                assertFalse(dir.resolve("full.token").exists())
                // A restart with all forty keeps every one of them, and one that ended makes room for exactly one.
                val reopened=AgentCredentialStore(dir.resolve("agent"))
                assertEquals(40,reopened.list().count {it.status=="ACTIVE"})
                assertNotNull(reopened.authenticate(dir.resolve("first.token").readText().trim(),auth::account).principal)
                cli("revoke",*owner,"--id",first)
                doThrow(AgentApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"discord_offline","봇이 연결되지 않았습니다"))
                    .doNothing().`when`(gateway).checkGrant(CollaborationGrant(guild,channel,setOf("read"),emptySet()))
                assertEquals("discord_offline",reason(*issue("next")))
                cli(*issue("next"))
                assertEquals("credential_limit",reason(*issue("last")))
                current=commands(false)
                assertEquals("agent_api_disabled",reason(*issue("last")))
                // Without a text for people it stays as short as before, and the owner is still checked first.
                current=commands(true)
                val plain=json.readTree(cli(*issue("last","--peer","1"),ok=false))
                assertEquals("denied_or_invalid",plain["error"].asText())
                assertTrue(plain.path("data").isMissingNode)
                val stranger=json.readTree(cli("issue-discord","--owner",user.id+"@1",*issue("last").drop(3).toTypedArray(),ok=false))
                assertTrue(stranger.path("data").isMissingNode)
            }
        }
    }

    @Test fun `wrong permissions symlinks foreign peer and unavailable socket fail closed`() {
        mode(dir,"rwxr-x---")
        assertFails {LocalAdminSocket(dir){true}.start()}
        mode(dir,"rwx------")
        val alias=dir.resolve("alias")
        Files.createSymbolicLink(alias,dir)
        assertFails {LocalAdminSocket(alias){true}.start()}
        Files.createSymbolicLink(dir.resolve("bad.token"),dir.resolve("outside"))
        assertFails {LocalFiles.token(dir,"bad.token",{fail("must not issue")},{})}
        assertFalse(dir.resolve("outside").exists())
        assertFails {LocalFiles.token(dir,"../unsafe.token",{fail("must not issue")},{})}
        val socket=dir.resolve("admin.sock")
        Files.createSymbolicLink(socket,dir.resolve("target"))
        assertFails {LocalAdminSocket(dir){true}.start()}
        assertTrue(socket.isSymbolicLink());socket.deleteExisting()
        LocalAdminSocket(dir){true}.use {
            it.start()
            val wrong=mock(SocketChannel::class.java)
            doReturn(UnixDomainPrincipal(UserPrincipal {"other"},GroupPrincipal {"group"})).`when`(wrong).getOption(ExtendedSocketOptions.SO_PEERCRED)
            assertFails {LocalFiles.peer(dir,wrong)}
            mode(socket,"rw-rw----");cli("owners",ok=false)
            mode(socket,"rw-------");mode(dir,"rwxr-x---");cli("owners",ok=false)
        }
        assertEquals(AgentCli.UNAVAILABLE,AgentCli.run(arrayOf("local","owners"),emptyMap(),out={}))
    }

    @Test fun `only verified newer private update is queued with host compatibility and busy safety`() {
        mode(dir,"rwx------")
        val home=dir.resolve("home").createDirectory()
        val desktop=mock(DesktopLifecycle::class.java)
        doReturn(home).`when`(desktop).home
        doReturn(true).`when`(desktop).supervised
        doReturn(UpdateCoordinator(home)).`when`(desktop).updates
        doReturn(UpdateDecision(false,"TRANSFER_ACTIVE")).`when`(desktop).updateDecision(1,2)
        val current="0.7.0-beta.60"
        val v="0.7.0-beta.61"
        val source=dir.resolve("releases/$v").createDirectories()
        mode(source.parent,"rwx------");mode(source,"rwx------")
        val pair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val bytes="test only".toByteArray()
        val hash=MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        val jar="server-manager-$v.jar"
        val manifest="protocol=1\nversion=$v\nfile=$jar\nsize=${bytes.size}\nsha256=$hash\ncontroller.minHost=1\ncontroller.maxHost=2\n".toByteArray()
        val sig=Signature.getInstance("Ed25519").run {initSign(pair.private);update(manifest);sign()}
        fun put(name:String,content:ByteArray) {val f=source.resolve(name);f.writeBytes(content);mode(f,"rw-------")}
        fun stage()=LocalAdminUpdate.stage(desktop,dir,v,current,pair.public.encoded)
        put(jar,bytes);put("update.properties",manifest);put("update.sig",ByteArray(64))
        assertFails {stage()}
        put("update.sig",sig);put(jar,"tampered".toByteArray())
        assertFails {stage()}
        put(jar,bytes);mode(source.resolve(jar),"rw-r--r--")
        assertFails {stage()}
        mode(source.resolve(jar),"rw-------")
        assertFalse(home.resolve("updates/pending.txt").exists())
        verify(desktop,never()).restartWhenIdle()
        assertEquals("TRANSFER_ACTIVE",stage().waitReason)
        assertEquals(v,home.resolve("updates/pending.txt").readText())
        assertContentEquals(bytes,home.resolve("updates/$v/$jar").readBytes())
        assertFails {stage()}
        verify(desktop,times(1)).restartWhenIdle()
    }
}
