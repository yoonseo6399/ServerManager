package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPairGenerator
import java.time.Instant
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.*

/**
 * Seeds an isolated profile for a manual end-to-end run of the packaged app plus `sm-agent`. Skipped unless
 * AGENT_CLI_E2E_DIR is set. Stands in for the owner's passkey-gated web issuance, which a script cannot perform.
 * Run it while the app is stopped, after one start has created the owner account. Tokens go only to 0600 files.
 */
class AgentCliE2EFixture {
    @Test fun seed() {
        val base=System.getenv("AGENT_CLI_E2E_DIR")?.let(Path::of);assumeTrue(base!=null)
        val data=base!!.resolve("data");val tokens=base.resolve("tokens").createDirectories()
        Files.setPosixFilePermissions(tokens,PosixFilePermissions.fromString("rwx------"))
        val mapper=jacksonObjectMapper()
        val node=mapper.readTree(data.resolve("security/accounts.json").toFile()).path("accounts").first {it.path("owner").asBoolean()}
        val owner=Account(node.path("id").asText(),node.path("displayName").asText(),node.path("handle").asText(),owner=true,enabled=node.path("enabled").asBoolean(),epoch=node.path("epoch").asInt())
        fun instance(id:String,name:String,port:Int,runner:String?) {
            val dir=data.resolve(id).createDirectories();dir.resolve("server").createDirectories()
            dir.resolve("instance.json").writeText(mapper.writeValueAsString(Instance(id,name,loaderVersion="21.1.77",port=port,memoryMb=2048,javaPath=System.getProperty("java.home")+"/bin/java",runnerId=runner)))
        }
        instance("e2e-alpha","E2E Alpha",25565,null);instance("e2e-bravo","E2E Bravo",25566,"runner-e2e-2")
        data.resolve("e2e-alpha/console.log").writeText("[12:00:00] [Server thread/INFO]: Done (3.2s)! For help, type \"help\"\n[12:00:05] [Server thread/INFO]: Steve[/198.51.100.23:50211] logged in\n[12:00:06] [Server thread/INFO]: rcon.password=hunter2-fixture\n[12:00:07] [Server thread/WARN]: config at /Users/fixtureuser/server\n")
        fun key()=Base64.getUrlEncoder().withoutPadding().encodeToString(KeyPairGenerator.getInstance("Ed25519").generateKeyPair().public.encoded)
        val now=Instant.now().toString()
        val devices=mapOf("runner-e2e-1" to RunnerDevice("runner-e2e-1","E2E Mac","MAC",owner.id,key(),now,"0.7.0",true,setOf("e2e-alpha")),
            "runner-e2e-2" to RunnerDevice("runner-e2e-2","E2E Win","WINDOWS",owner.id,key(),now,"0.7.0",true,setOf("e2e-bravo")))
        val runners=data.resolve("security/runners").createDirectories();Files.setPosixFilePermissions(runners,PosixFilePermissions.fromString("rwx------"))
        runners.resolve("devices.json").writeText(mapper.writeValueAsString(devices))
        val store=AgentCredentialStore(data.resolve("security/agent-cli"))
        val yes={_:String->true}
        fun save(name:String,token:String) {val f=tokens.resolve("$name.token");f.deleteIfExists();Files.createFile(f,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));f.writeText(token+"\n")}
        save("reader",store.issue(owner,AgentCredentialRequest("e2e-reader",60,setOf(AgentScopes.INSTANCES_READ,AgentScopes.RUNNERS_READ),setOf("e2e-alpha"),setOf("runner-e2e-1")),yes,yes).second)
        save("planner",store.issue(owner,AgentCredentialRequest("e2e-planner",60,setOf(AgentScopes.LOGS_READ,AgentScopes.IMPORT_PLAN),setOf("e2e-alpha"),setOf("runner-e2e-1")),yes,yes).second)
        val (revoked,revokedToken)=store.issue(owner,AgentCredentialRequest("e2e-revoked",60,instanceIds=setOf("e2e-alpha")),yes,yes)
        store.revoke(revoked.id,owner.id);save("revoked",revokedToken)
        store.clock={Instant.now().minusSeconds(7200)}
        save("expired",store.issue(owner,AgentCredentialRequest("e2e-expired",5,instanceIds=setOf("e2e-alpha")),yes,yes).second)
        ZipOutputStream(base.resolve("new-server.zip").outputStream()).use {zip->
            zip.putNextEntry(ZipEntry("srv/server.properties"));zip.write("server-port=25570\nlevel-name=world\n".toByteArray());zip.closeEntry()
            zip.putNextEntry(ZipEntry("srv/mods/example.jar"));zip.write(ByteArray(64));zip.closeEntry()
        }
    }
}
