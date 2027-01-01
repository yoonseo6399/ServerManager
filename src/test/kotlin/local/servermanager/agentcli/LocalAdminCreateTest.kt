package local.servermanager

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import kotlin.io.path.*
import kotlin.test.*

/** Real socket, client, command table, importers and server records. Only the official downloads and the installer are replaced. */
@EnabledOnOs(OS.MAC,OS.LINUX)
class LocalAdminCreateTest {
    /** The installer waits for [gate], then ends as [outcome] says. */
    class FakeManager:ServerManager() {
        @Volatile var gate=CountDownLatch(0)
        @Volatile var outcome:String?=null
        @Volatile var catalog:()->List<String> = {listOf("1.21.1")}
        override fun versionCatalog(refresh:Boolean,loader:String,minecraft:String)=VersionListing(if(loader=="Fabric")listOf("0.16.0") else catalog(),"2026-12-31T00:00:00Z")
        override fun minecraftVersions(loader:String,refresh:Boolean)=VersionListing(catalog(),"2026-12-31T00:00:00Z")
        override fun requiredJava(minecraft:String)=21
        override fun install(id:String) {
            val r=runtime(id)
            synchronized(r) {check(r.state in setOf("NEW","FAILED")) {"설치할 수 없는 상태입니다"};r.state="INSTALLING"}
            thread(isDaemon=true) {
                gate.await()
                synchronized(r) {if(outcome==null) {root.resolve(id).resolve("installed.ok").writeText("x");r.state="STOPPED"} else {r.state="FAILED";r.event("error",outcome!!)}}
            }
        }
    }
    @TempDir lateinit var temp:Path
    private val json=jacksonObjectMapper()
    private val dir get()=temp.toRealPath().resolve("admin")
    private val manager=FakeManager()
    private val before=manager.list().map {(it["config"] as Instance).id}.toSet()
    private lateinit var auth:AuthStore
    private lateinit var audit:AuditLog
    private lateinit var archives:ServerArchiveImporter
    private lateinit var packs:MrpackImporter
    private lateinit var jobs:LocalAdminJobs
    private lateinit var socket:LocalAdminSocket
    private lateinit var store:AgentCredentialStore
    private val runners=mock(RunnerRegistry::class.java)
    private val network=mock(GameNetwork::class.java)
    private val relay=mock(DirectRelayService::class.java)
    private val ssh=mock(SupportSshGateway::class.java)
    private val tag=UUID.randomUUID().toString().take(8)
    private lateinit var owner:String

    private fun jobs()=LocalAdminJobs(manager,archives,packs,auth,runners,network,audit).also {it.pollMillis=20}
    @BeforeEach fun open() {
        Files.createDirectory(dir,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        manager.root.resolve("local-jobs").deleteTree()
        doReturn(GameNetworkConfig()).`when`(network).config()
        doReturn(mock(DirectRelayManager::class.java)).`when`(relay).core
        auth=AuthStore(temp.resolve("security"));audit=AuditLog(temp.resolve("audit.jsonl"));store=AgentCredentialStore(temp.resolve("agent"))
        archives=ServerArchiveImporter(manager);packs=MrpackImporter(manager,ModrinthCatalog())
        jobs=jobs();serve()
        owner=auth.accounts().single().let {"${it.id}@${it.epoch}"}
    }
    private fun serve() {
        val desktop=mock(DesktopLifecycle::class.java);doReturn(ReentrantReadWriteLock()).`when`(desktop).gate
        val operations=LocalAdminOperations(manager,auth,store,audit,SystemLogs(),runners,relay,ssh,mock(RunnerTransferApi::class.java),network,jobs)
        val commands=LocalAdminCommands(auth,store,AgentApiSettings(true),audit,mock(CollaborationGateway::class.java),mock(DiscordBot::class.java),manager,runners,desktop,mock(AppUpdates::class.java),operations)
        socket=LocalAdminSocket(dir) {commands.execute(dir,it)}.also {it.start()}
    }
    @AfterEach fun close() {
        manager.gate.countDown();socket.close();jobs.close();archives.shutdown();packs.shutdown();manager.shutdown();auth.close()
        manager.list().map {(it["config"] as Instance).id}.filter {it !in before}.forEach {manager.root.resolve(it).deleteTree()}
        manager.root.resolve("local-jobs").deleteTree()
        manager.root.resolve("deleted-instances").takeIf {it.exists()}?.listDirectoryEntries()?.filter {tag in runCatching {it.resolve("instance.json").readText()}.getOrDefault("")}?.forEach {it.deleteTree()}
    }
    private fun cli(exit:Int,vararg args:String):JsonNode {
        var text="";val code=AgentCli.run(arrayOf("local",*args),mapOf(LocalFiles.ENV to dir.toString()),out={assertEquals("",text,"one JSON object only");text=it})
        assertEquals(exit,code,"${args.toList()} -> $text")
        return json.readTree(text).also {assertEquals(exit==0,it["ok"].asBoolean())}
    }
    private fun owned(exit:Int,command:String,vararg args:String)=cli(exit,command,"--owner",owner,*args)
    private fun vanilla(name:String,vararg more:String)=arrayOf("--name","$name-$tag","--loader","Vanilla","--minecraft","1.21.1","--loader-version","1.21.1",*more)
    private fun servers()=manager.list().map {it["config"] as Instance}.filter {it.id !in before}
    private fun zip(name:String,files:Map<String,ByteArray>):Pair<Path,String> {
        val file=temp.resolve(name)
        ZipOutputStream(file.outputStream()).use {out->files.forEach {(n,data)->out.putNextEntry(ZipEntry(n));out.write(data);out.closeEntry()}}
        return file to MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
    }
    private val ready=mapOf("server.properties" to "level-name=world\nmotd=kept\n".toByteArray(),"server.jar" to byteArrayOf(1),"world/level.dat" to byteArrayOf(7,8),
        "server-manager-runtime.json" to """{"loader":"Vanilla","minecraft":"1.21.1","loaderVersion":"1.21.1","requiredJava":21}""".toByteArray())

    @Test fun `help and typing mistakes need no manager and never reach it`() {
        socket.close()
        val help=cli(0,"help")["data"]
        assertEquals(LocalCommands.all.map {it.name},help["commands"].map {it["name"].asText()})
        assertEquals("--accept-eula",cli(0,"help","create")["data"]["options"].map {it["name"].asText()}.single {it.startsWith("--accept")})
        assertEquals(cli(0,"help","job"),cli(0,"job","--help"))
        listOf(arrayOf("bogus"),arrayOf("create","--owner",owner),arrayOf("create","--owner",owner,*vanilla("x"),"--java-path","/tmp/java"),arrayOf("stop","--owner",owner,"--id","a","--force"),
            arrayOf("job","--owner",owner,"--id"),arrayOf("job","--owner",owner,"--id","a","--id","b"),arrayOf("start","--owner",owner,"--id","a","--wait","5"),arrayOf("job","--owner",owner,"--id","a","--wait","0"))
            .forEach {assertEquals("usage",cli(2,*it)["error"].asText())}
        assertEquals("local_admin_unavailable",cli(7,"owners")["error"].asText())
    }

    @Test fun `a socket left by a killed manager is replaced but a live one or a foreign file is not`() {
        val path=dir.resolve("admin.sock")
        assertFails {LocalAdminSocket(dir) {error("no")}.start()}
        cli(0,"owners")
        socket.close()
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use {it.bind(UnixDomainSocketAddress.of(path))}
        Files.setPosixFilePermissions(path,LocalFiles.privateMode);assertTrue(path.exists())
        cli(7,"owners");serve();cli(0,"owners")
        socket.close()
        path.writeText("mine");Files.setPosixFilePermissions(path,LocalFiles.privateMode)
        assertFails {serve()};assertEquals("mine",path.readText());path.deleteExisting()
        // An older manager holds no lock but answers.
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use {
            it.bind(UnixDomainSocketAddress.of(path));Files.setPosixFilePermissions(path,LocalFiles.privateMode)
            assertFails {serve()};assertTrue(path.exists())
        }
    }

    @Test fun `create plans first needs the EULA flag and installs through a job that can be waited for`() {
        val plan=owned(0,"create",*vanilla("alpha","--plan","--install"))["data"]
        assertFalse(plan["executed"].asBoolean());assertEquals(listOf("--accept-eula"),plan["requires"].map {it.asText()})
        assertTrue(plan["checks"].all {it["ok"].asBoolean()});assertEquals(21,plan["proposal"]["java"].asInt())
        assertEquals("eula_required",owned(6,"create",*vanilla("alpha","--install"))["error"].asText())
        assertTrue(servers().isEmpty())

        val made=owned(0,"create",*vanilla("alpha","--install","--accept-eula","--memory","1024","--wait","20"))["data"]["job"]
        assertEquals("SUCCEEDED",made["state"].asText());assertTrue(made["installed"].asBoolean());assertEquals(listOf("start"),made["next"].map {it.asText()})
        val server=servers().single()
        assertEquals(1024,server.memoryMb);assertNull(server.runnerId);assertTrue(manager.eulaAccepted(server.id));assertEquals("STOPPED",manager.runtime(server.id).state)
        assertNull(manager.runtime(server.id).process)

        // The same request again, for example after a lost answer, must not make a second server.
        val again=owned(6,"create",*vanilla("ALPHA","--accept-eula"))
        assertEquals("plan_failed",again["error"].asText());assertTrue("name_unused" in again["message"].asText());assertEquals(1,servers().size)
        assertEquals("conflict",owned(6,"job-discard","--id",made["id"].asText(),"--confirm",server.name)["error"].asText())
        val log=temp.resolve("audit.jsonl").readText()
        assertTrue("create name=alpha-$tag Vanilla 1.21.1" in log && "eula=accepted" in log && "local job create ${made["id"].asText()} SUCCEEDED" in log)
    }

    @Test fun `bad values are refused with the failing check and nothing is created`() {
        fun failed(vararg args:String):String {
            val reply=owned(6,"create",*args,"--accept-eula")
            assertFalse(reply["data"]["executed"].asBoolean())
            return reply["data"]["checks"].filter {it["ok"].isBoolean && !it["ok"].asBoolean()}.joinToString {it["check"].asText()}
        }
        assertEquals("port",failed(*vanilla("b","--port","80")))
        assertEquals("memory",failed(*vanilla("b","--memory","99999999")))
        assertEquals("java",failed(*vanilla("b","--java","7")))
        assertEquals("name",failed(*vanilla("b".repeat(90))))
        assertEquals("version",failed("--name","b-$tag","--loader","Spigot","--minecraft","1.21.1","--loader-version","1"))
        manager.catalog={listOf("1.20.1")};assertEquals("version",failed(*vanilla("b")))
        manager.catalog={error("offline")}
        val offline=owned(0,"create",*vanilla("b","--plan"))["data"]["checks"].single {it["check"].asText()=="version"}
        assertTrue(offline["ok"].isNull)
        assertEquals("catalog_unavailable",owned(7,"versions","--loader","Paper")["error"].asText())
        assertEquals("invalid_request",owned(6,"create",*vanilla("b","--port","abc"))["error"].asText())
        assertTrue(servers().isEmpty())
    }

    @Test fun `failed install keeps the server for a retry or a confirmed discard`() {
        manager.outcome="설치기가 실패했습니다 token=hunter2"
        val failed=owned(6,"create",*vanilla("c","--install","--accept-eula","--wait","20"))
        assertEquals("job_failed",failed["error"].asText())
        val job=failed["data"]["job"];val id=job["instanceId"].asText()
        assertTrue("설치기가 실패했습니다" in failed["message"].asText());assertFalse("hunter2" in failed.toString())
        assertEquals(listOf("install","job-discard"),job["next"].map {it.asText()})
        assertFalse("hunter2" in owned(0,"job","--id",job["id"].asText(),"--log","50").toString())

        manager.outcome=null
        assertEquals("SUCCEEDED",owned(0,"install","--id",id,"--wait","20")["data"]["job"]["state"].asText())
        assertEquals("conflict",owned(6,"install","--id",id)["error"].asText())

        manager.outcome="again"
        val other=owned(6,"create",*vanilla("d","--install","--accept-eula","--wait","20"))["data"]["job"]
        assertEquals("confirm_mismatch",owned(6,"job-discard","--id",other["id"].asText(),"--confirm","wrong")["error"].asText())
        assertTrue(owned(0,"job-discard","--id",other["id"].asText(),"--confirm","d-$tag")["data"]["job"]["discarded"].asBoolean())
        assertEquals(listOf(id),servers().map {it.id})
        verify(runners).removeInstance(other["instanceId"].asText())
    }

    @Test fun `wait can run out while the job goes on and parallel jobs are limited`() {
        manager.gate=CountDownLatch(1)
        val slow=owned(9,"create",*vanilla("e","--install","--accept-eula","--wait","1"))
        assertEquals("still_running",slow["error"].asText());val id=slow["data"]["job"]["id"].asText()
        assertEquals("conflict",owned(6,"job-cancel","--id",id)["error"].asText())
        repeat(2) {owned(0,"create",*vanilla("e$it","--install","--accept-eula"))}
        val refused=owned(6,"create",*vanilla("e9","--install","--accept-eula"))
        assertTrue("limit" in refused["message"].asText());assertEquals(3,servers().size)
        manager.gate.countDown()
        assertEquals("SUCCEEDED",owned(0,"job","--id",id,"--wait","20")["data"]["job"]["state"].asText())
        assertEquals(3,owned(0,"jobs")["data"]["jobs"].size())
    }

    @Test fun `archive import copies a staged file checks its hash and keeps world and settings`() {
        val (file,sha)=zip("srv.zip",ready)
        val staged=cli(0,"stage","--from",file.toString())["data"]
        assertEquals(sha,staged["sha256"].asText());LocalFiles.file(dir.resolve("imports/srv.zip"))
        assertEquals("already_exists",cli(6,"stage","--from",file.toString())["error"].asText())
        val plan=owned(0,"import-archive","--file","srv.zip","--name","f-$tag","--plan")["data"]
        assertEquals(listOf("--accept-eula","--sha256"),plan["requires"].map {it.asText()});assertEquals("Vanilla",plan["proposal"]["loader"].asText())
        assertEquals("consent_required",owned(6,"import-archive","--file","srv.zip","--name","f-$tag","--accept-eula")["error"].asText())

        val wrong=owned(6,"import-archive","--file","srv.zip","--name","f-$tag","--accept-eula","--sha256","0".repeat(64),"--wait","20")
        assertTrue("SHA-256" in wrong["message"].asText());assertTrue(servers().isEmpty())
        assertTrue(uploads().isEmpty(),"a refused copy must not block an upload slot")

        val done=owned(0,"import-archive","--file","srv.zip","--name","f-$tag","--accept-eula","--sha256",sha,"--wait","20")["data"]["job"]
        val id=done["instanceId"].asText();val root=manager.serverDir(id)
        assertTrue(done["installed"].asBoolean());assertContentEquals(byteArrayOf(7,8),root.resolve("world/level.dat").readBytes())
        assertTrue("motd=kept" in root.resolve("server.properties").readText());assertTrue(manager.eulaAccepted(id))
        assertEquals("STOPPED",manager.runtime(id).state);assertTrue(uploads().isEmpty())
        assertTrue(file.exists() && dir.resolve("imports/srv.zip").exists(),"inputs are left alone")
        cli(0,"stage","--remove","srv.zip");assertEquals(0,cli(0,"stage","--list")["data"]["files"].size())
    }
    private fun uploads()=manager.root.resolve("archive-uploads").listDirectoryEntries()

    @Test fun `an archive without a launcher asks for install and an accepted EULA wins over the one in the file`() {
        val (file,sha)=zip("bare.zip",mapOf("server.properties" to ByteArray(0),"eula.txt" to "eula=false".toByteArray(),"world/level.dat" to byteArrayOf(1)))
        cli(0,"stage","--from",file.toString())
        assertTrue("version" in owned(6,"import-archive","--file","bare.zip","--name","g-$tag","--plan")["message"].asText())
        val typed=arrayOf("--file","bare.zip","--loader","Vanilla","--minecraft","1.21.1","--loader-version","1.21.1","--accept-eula","--sha256",sha,"--wait","20")
        val bare=owned(0,"import-archive",*typed,"--name","g-$tag")["data"]["job"]
        assertFalse(bare["installed"].asBoolean());assertEquals(listOf("install","job-discard"),bare["next"].map {it.asText()});assertTrue(manager.eulaAccepted(bare["instanceId"].asText()))
        assertTrue(owned(0,"import-archive",*typed,"--name","h-$tag","--install")["data"]["job"]["installed"].asBoolean())
    }

    @Test fun `unsafe archives and unsafe staging are refused before anything is created`() {
        val evil=zip("evil.zip",ready+("../outside.txt" to byteArrayOf(1)))
        cli(0,"stage","--from",evil.first.toString())
        assertEquals("invalid_archive",owned(6,"import-archive","--file","evil.zip","--name","i-$tag","--accept-eula","--sha256",evil.second)["error"].asText())
        val good=zip("ok.zip",ready).first
        val secret=temp.resolve("secret.zip").also {Files.copy(good,it);Files.setPosixFilePermissions(it,emptySet())}
        assertEquals("io_error",cli(1,"stage","--from",secret.toString())["error"].asText())
        val link=temp.resolve("link.zip").also {Files.createSymbolicLink(it,good)}
        assertEquals("invalid_file",cli(6,"stage","--from",link.toString())["error"].asText())
        assertEquals("invalid_file",cli(6,"stage","--from",good.toString(),"--as","../x.zip")["error"].asText())
        val imports=dir.resolve("imports")
        Files.createSymbolicLink(imports.resolve("sym.zip"),good)
        Files.copy(good,imports.resolve("open.zip"));Files.setPosixFilePermissions(imports.resolve("open.zip"),PosixFilePermissions.fromString("rw-r--r--"))
        listOf("sym.zip","open.zip").forEach {assertEquals("unsafe_file",owned(6,"import-archive","--file",it,"--name","i-$tag","--plan")["error"].asText())}
        listOf("../ok.zip","/etc/passwd","ok.mrpack",".hidden.zip").forEach {assertEquals("invalid_file",owned(6,"import-archive","--file",it,"--plan")["error"].asText())}
        assertEquals("not_found",owned(5,"import-archive","--file","none.zip","--plan")["error"].asText())
        assertTrue(servers().isEmpty())
    }

    @Test fun `the first staged files may arrive at the same time`() {
        val file=zip("many.zip",ready).first;val codes=java.util.concurrent.ConcurrentLinkedQueue<Int>()
        val go=CountDownLatch(1)
        (1..6).map {n->thread {go.await();codes+=AgentCli.run(arrayOf("local","stage","--from",file.toString(),"--as","n$n.zip"),mapOf(LocalFiles.ENV to dir.toString()),out={})}}.also {go.countDown()}.forEach {it.join()}
        assertEquals(List(6) {0},codes.toList());assertEquals(6,cli(0,"stage","--list")["data"]["files"].size())
    }

    @Test fun `cancel during an archive import removes the half made server`() {
        // Incompressible data keeps the extraction busy long enough to be stopped.
        val big=ByteArray(24*1024*1024).also {java.util.Random(1).nextBytes(it)}
        val (file,sha)=zip("big.zip",ready+(1..8).associate {"world/r$it.mca" to big})
        cli(0,"stage","--from",file.toString())
        val job=owned(0,"import-archive","--file","big.zip","--name","j-$tag","--accept-eula","--sha256",sha)["data"]["job"]["id"].asText()
        val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(20)
        while(servers().isEmpty() && System.nanoTime()<end)Thread.sleep(2)
        assertTrue(owned(0,"job-cancel","--id",job)["data"]["cancelRequested"].asBoolean())
        val stopped=owned(6,"job","--id",job,"--wait","30")
        assertEquals("job_cancelled",stopped["error"].asText());assertTrue(stopped["data"]["job"]["discarded"].asBoolean())
        assertTrue(servers().isEmpty());assertTrue(uploads().isEmpty())
        assertEquals("conflict",owned(6,"job-cancel","--id",job)["error"].asText())
    }

    @Test fun `modpack import needs its hash and a failed download leaves an explained failure`() {
        fun pack(name:String,files:String)=zip(name,mapOf("modrinth.index.json" to """{"formatVersion":1,"game":"minecraft","versionId":"1","name":"Pack-$tag","dependencies":{"minecraft":"1.21.1","fabric-loader":"0.16.0"},"files":[$files]}""".toByteArray(),
            "overrides/config/a.txt" to "x".toByteArray()))
        val (file,sha)=pack("p.mrpack","")
        cli(0,"stage","--from",file.toString())
        val plan=owned(0,"import-pack","--file","p.mrpack","--plan")["data"]["proposal"]
        assertEquals("Pack-$tag",plan["name"].asText());assertEquals("Fabric",plan["loader"].asText());assertTrue(plan["excludeClientOnly"].asBoolean())
        val wrong=owned(6,"import-pack","--file","p.mrpack","--accept-eula","--sha256","1".repeat(64),"--wait","20")
        assertTrue("SHA-256" in wrong["message"].asText());assertTrue(servers().isEmpty())
        val done=owned(0,"import-pack","--file","p.mrpack","--accept-eula","--sha256",sha,"--wait","30")["data"]["job"]
        assertTrue(done["installed"].asBoolean());assertEquals("x",manager.serverDir(done["instanceId"].asText()).resolve("config/a.txt").readText())
        val (bad,badSha)=pack("q.mrpack","""{"path":"mods/a.jar","fileSize":1,"hashes":{"sha1":"${"0".repeat(40)}","sha512":"${"0".repeat(128)}"},"downloads":["https://example.invalid/a.jar"]}""")
        cli(0,"stage","--from",bad.toString())
        assertEquals("invalid_archive",owned(6,"import-pack","--file","q.mrpack","--name","k-$tag","--accept-eula","--sha256",badSha)["error"].asText())
    }

    @Test fun `a restarted manager keeps job records and never repeats the work`() {
        manager.gate=CountDownLatch(1)
        val id=owned(0,"create",*vanilla("l","--install","--accept-eula"))["data"]["job"]["id"].asText()
        // Cut it off during the installation, not before the job has got that far.
        val started=System.nanoTime()+TimeUnit.SECONDS.toNanos(10)
        while(manager.runtime(servers().single().id).state!="INSTALLING") {assertTrue(System.nanoTime()<started,"the installation did not start");Thread.sleep(5)}
        socket.close();jobs.close()
        // The work that was cut off must have ended, or this only tests which of the two is faster.
        val workers=LocalAdminJobs::class.java.getDeclaredField("workers").also {it.isAccessible=true}.get(jobs) as java.util.concurrent.ExecutorService
        assertTrue(workers.awaitTermination(10,TimeUnit.SECONDS))
        jobs=jobs();serve()
        val cut=owned(0,"job","--id",id)["data"]["job"]
        assertEquals("INTERRUPTED",cut["state"].asText());assertEquals("INSTALLING",cut["instanceState"].asText());assertEquals(1,servers().size)
        manager.gate.countDown();val server=servers().single().id
        val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);while(manager.runtime(server).state!="STOPPED" && System.nanoTime()<end)Thread.sleep(10)
        assertEquals(listOf("start"),owned(0,"job","--id",id)["data"]["job"]["next"].map {it.asText()})
        assertEquals("rw-------",PosixFilePermissions.toString(Files.getPosixFilePermissions(manager.root.resolve("local-jobs/$id.json"))))
    }

    @Test fun `an owner who changed while the file was copied gets no server`() {
        val (file,sha)=zip("srv.zip",ready);cli(0,"stage","--from",file.toString())
        val account=auth.accounts().single()
        val stale=account.copy(epoch=account.epoch-1)
        val job=jobs.importArchive(stale,LocalImport(dir.resolve("imports/srv.zip"),sha,"m-$tag",null,1024,System.getProperty("java.home")+"/bin/java"),"Vanilla","1.21.1","1.21.1",null,21,false)
        val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);while(jobs.find(account.id,job.id).state=="RUNNING" && System.nanoTime()<end)Thread.sleep(10)
        assertTrue("소유자" in jobs.find(account.id,job.id).message);assertTrue(servers().isEmpty())
        val member=auth.invitation(auth.invite("viewer",emptyMap()))!!.userId
        assertEquals("denied_or_invalid",cli(4,"create","--owner","$member@0",*vanilla("m","--accept-eula"))["error"].asText())
        assertEquals("not_found",assertFailsWith<LocalAdminError> {jobs.find(member,job.id)}.code)
    }

    @Test fun `cut commands use the existing rules and are audited`() {
        val account=auth.accounts().single()
        val view=RunnerView("runner-1","Mac","MAC",account.id,"2026-12-31T00:00:00Z","0.7.0",true,emptySet(),true,null)
        doReturn(listOf(view)).`when`(runners).views(account.id)
        doReturn(RunnerDevice("runner-1","Mac","MAC",account.id,"key","2026-12-31T00:00:00Z")).`when`(runners).device("runner-1")
        doReturn(mapOf("stage" to "OFF")).`when`(ssh).status("runner-1");doReturn(mapOf("stage" to "OFF")).`when`(ssh).standingStatus("runner-1")
        val server=owned(0,"create",*vanilla("n","--accept-eula","--wait","20"))["data"]["job"]["instanceId"].asText()
        val (issued,_)=store.issue(account,AgentCredentialRequest("x",60,setOf("instances:read"),setOf(server),emptySet()),{true},{true})
        assertEquals("invalid_request",owned(6,"revoke-all","--confirm","no")["error"].asText())
        assertEquals(1,owned(0,"revoke-all","--confirm","yes")["data"]["revoked"].asInt())
        assertNotEquals("ACTIVE",store.list().single {it.id==issued.id}.status)
        owned(0,"relay-cut","--runner","runner-1");verify(relay.core).cut("runner-1")
        owned(0,"ssh-close","--runner","runner-1");verify(ssh).stop("runner-1")
        owned(0,"ssh-revoke","--runner","runner-1");verify(ssh).revokeStanding("runner-1",account.id)
        assertEquals("confirm_mismatch",owned(6,"runner-revoke","--runner","runner-1","--confirm","Other")["error"].asText())
        doThrow(IllegalStateException("배정된 서버가 있습니다")).doNothing().`when`(runners).revoke(account.id,"runner-1")
        assertEquals("배정된 서버가 있습니다",owned(6,"runner-revoke","--runner","runner-1","--confirm","Mac")["message"].asText())
        owned(0,"runner-revoke","--runner","runner-1","--confirm","Mac")
        owned(0,"runner-disallow","--runner","runner-1","--id",server);verify(runners).allow(account.id,"runner-1",server,false)
        assertEquals("runner_not_allowed",owned(4,"assign","--id",server,"--runner","runner-1")["error"].asText())
        assertEquals("not_found",owned(5,"relay-cut","--runner","other")["error"].asText())
        val actions=owned(0,"audit","--limit","100")["data"].map {it["action"].asText()}
        listOf("revoke-all","relay-cut runner=runner-1","ssh-close runner=runner-1","ssh-revoke runner=runner-1","runner-revoke runner=runner-1","runner-disallow runner=runner-1 instance=$server").forEach {assertTrue("local accepted $it" in actions,it)}
        assertTrue("local rejected runner-revoke runner=runner-1" in actions)
    }

    @Test fun `lookups answer over the real socket without private values`() {
        val made=owned(0,"create",*vanilla("o","--accept-eula","--wait","20"))["data"]["job"]["instanceId"].asText()
        val texts=listOf(arrayOf("instances"),arrayOf("instance","--id",made),arrayOf("logs","--id",made),arrayOf("runners"),arrayOf("credentials"),arrayOf("audit"),
            arrayOf("system-logs","--limit","20"),arrayOf("transfer-alerts"),arrayOf("capacity"),arrayOf("jobs"),arrayOf("versions","--loader","Vanilla")).map {it[0] to owned(0,it[0],*it.drop(1).toTypedArray()).toString()}
        assertTrue("o-$tag" in texts.single {it.first=="instance"}.second);assertTrue("1.21.1" in texts.last().second)
        texts.forEach {(name,text)->assertFalse(temp.toString() in text || System.getProperty("user.home") in text,"$name prints a private path: ${text.take(400)}")}
        listOf("instance","logs").forEach {assertNotEquals(0,AgentCli.run(arrayOf("local",it,"--owner",owner,"--id","missing"),mapOf(LocalFiles.ENV to dir.toString()),out={}))}
    }

    @Test fun `parallel requests get different ports and one name makes one server`() {
        val codes=java.util.concurrent.ConcurrentLinkedQueue<Int>();val go=CountDownLatch(1)
        fun ask(name:String)=thread {go.await();codes+=AgentCli.run(arrayOf("local","create","--owner",owner,*vanilla(name,"--accept-eula")),mapOf(LocalFiles.ENV to dir.toString()),out={})}
        val calls=listOf("p1","p2","p3","same","same","same").map(::ask);go.countDown();calls.forEach {it.join()}
        val made=servers();val names=made.map {it.name}
        assertEquals(names.size,names.toSet().size);assertEquals(made.size,made.map {it.port}.toSet().size)
        assertEquals(made.size,codes.count {it==0});assertTrue(codes.all {it==0 || it==6},codes.toString())
        // Only the limit of three jobs at once may turn a different name away.
        assertTrue(names.count {it=="same-$tag"}<=1 && made.size>=3,names.toString())
    }

    @Test fun `lookups keep working while servers are made and removed`() {
        val stop=java.util.concurrent.atomic.AtomicBoolean();val faults=java.util.concurrent.ConcurrentLinkedQueue<String>()
        val readers=(1..3).map {thread {while(!stop.get())runCatching {manager.list();jobs.freePort()}.onFailure {faults+=it.toString()}}}
        val java=System.getProperty("java.home")+"/bin/java"
        repeat(150) {
            val id=(manager.create(CreateRequest(name="r$it-$tag",loader="Vanilla",minecraft="1.21.1",loaderVersion="1.21.1",port=30000+it,memoryMb=1024,javaPath=java))["config"] as Instance).id
            manager.deleteInstance(id)
        }
        stop.set(true);readers.forEach {it.join()}
        assertEquals(emptyList(),faults.distinct());assertTrue(servers().isEmpty())
    }

    @Test fun `a slow lookup does not hold up an emergency command`() {
        val hold=CountDownLatch(1);manager.catalog={hold.await();listOf("1.21.1")}
        val slow=thread {runCatching {AgentCli.run(arrayOf("local","versions","--owner",owner,"--loader","Paper"),mapOf(LocalFiles.ENV to dir.toString()),out={})}}
        Thread.sleep(200)
        val started=System.nanoTime();owned(0,"revoke-all","--confirm","yes")
        assertTrue(System.nanoTime()-started<TimeUnit.SECONDS.toNanos(5));assertTrue(slow.isAlive)
        hold.countDown();slow.join(10_000)
    }
}
