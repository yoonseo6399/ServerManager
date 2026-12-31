package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import java.io.InputStream
import java.net.URI
import java.net.http.*
import java.nio.file.Path
import java.security.*
import kotlin.io.path.*
import kotlin.test.*

class RunnerReleaseSelectionTest {
    @TempDir lateinit var home:Path
    private fun fixture(current:String,target:String,rollback:Boolean=false,bad:Boolean=false,recovery:Boolean=false):Pair<RunnerUpdater,MutableList<URI>> {
        val keys=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();val jar="disposable signed $target".toByteArray()
        val hash=MessageDigest.getInstance("SHA-256").digest(jar).joinToString(""){"%02x".format(it)}
        val manifest="protocol=1\nversion=$target\nfile=server-manager-$target.jar\nsize=${jar.size}\nsha256=$hash\n".toByteArray()
        val signature=Signature.getInstance("Ed25519").apply {initSign(keys.private);update(manifest)}.sign().also {if(bad)it[0]=(it[0].toInt() xor 1).toByte()}
        val catalog=jacksonObjectMapper().writeValueAsBytes(listOf(mapOf("tag_name" to "v$target","prerelease" to target.contains("-beta."),"draft" to false,"assets" to listOf("update.properties","update.sig","server-manager-$target.jar").map {mapOf("name" to it)})))
        val client=mock(HttpClient::class.java);val calls=mutableListOf<URI>()
        doAnswer {call->
            val uri=call.getArgument<HttpRequest>(0).uri();calls.add(uri)
            val bytes=when{uri.path.endsWith("/releases")->catalog;uri.path.endsWith("update.properties")->manifest;uri.path.endsWith("update.sig")->signature;else->jar}
            @Suppress("UNCHECKED_CAST") val response=mock(HttpResponse::class.java) as HttpResponse<InputStream>
            `when`(response.statusCode()).thenReturn(200);`when`(response.body()).thenReturn(bytes.inputStream());response
        }.`when`(client).send(any(HttpRequest::class.java) ?: HttpRequest.newBuilder(URI("https://github.com")).build(),any<HttpResponse.BodyHandler<InputStream>>() ?: HttpResponse.BodyHandlers.ofInputStream())
        return RunnerUpdater(home,current,client,keys.public.encoded,rollback,recovery) to calls
    }
    @Test fun `stable runner ignores automatic beta but manual consent downloads exact beta and preserves it`() {
        val (updater,calls)=fixture("0.6.2","0.7.0-beta.2")
        updater.check();assertFalse(updater.pending());assertEquals(1,calls.size)
        assertFails {updater.install("0.7.0-beta.2",false)};assertFalse(updater.pending())
        updater.install("0.7.0-beta.2",true);assertEquals("0.7.0-beta.2",home.resolve("updates/pending.txt").readText());assertTrue(updater.pending())
        val count=calls.size;updater.check();assertEquals(count,calls.size);assertEquals("0.7.0-beta.2",updater.status().latest)
    }
    @Test fun `rollback requires supported bootstrap stable target and explicit consent`() {
        val (unsupported,_)=fixture("0.7.0-beta.2","0.6.2");assertFails {unsupported.install("0.6.2",false,true)};assertFalse(unsupported.pending())
        val (supported,calls)=fixture("0.7.0-beta.2","0.6.2",true)
        assertFails {supported.install("0.6.2",false)};assertFalse(supported.pending())
        supported.install("0.6.2",false,true);assertTrue(supported.pending());assertEquals("0.6.2",home.resolve("updates/rollback-approved.txt").readText())
        val count=calls.size;supported.check();assertEquals(count,calls.size);assertEquals("0.6.2",supported.status().latest)
    }
    @Test fun `rollback still rejects bad signature and older beta`() {
        val (bad,_)=fixture("0.7.0-beta.2","0.6.2",true,true);assertFails {bad.install("0.6.2",false,true)};assertFalse(bad.pending());assertFalse(home.resolve("updates/rollback-approved.txt").exists())
        val (beta,_)=fixture("0.7.0-beta.2","0.7.0-beta.1",true);assertFails {beta.install("0.7.0-beta.1",true,true)};assertFalse(beta.pending())
    }
    @Test fun `manual approval markers never authorize another target or beta downgrade`() {
        home.resolve("updates").createDirectories();UpdateRollback.stageConsent(home,"0.6.2","0.7.0-beta.2",true,true)
        assertTrue(UpdateRollback.approved(home,"0.6.2","0.7.0-beta.2",true));assertFalse(UpdateRollback.approved(home,"0.6.1","0.7.0-beta.2",true));assertFalse(UpdateRollback.approved(home,"0.6.2","0.7.0-beta.2",false))
        assertFails {UpdateRollback.stageConsent(home,"0.7.0-beta.1","0.7.0-beta.2",true,true)}
        assertFails {UpdateRollback.stageConsent(home,"0.5.1","0.7.0-beta.2",true,true)}
    }
    @Test fun legacyHoldRequiresVerifiedRetry() {
        val from="0.7.0-beta.54";val to="0.7.0-beta.59"
        val (service,calls)=fixture(from,to,recovery=true)
        val failed=home.resolve("failed-update-version.txt")
        val updates=home.resolve("updates")
        service.install(to,true)
        updates.resolve("pending.txt").deleteExisting();failed.writeText(to)
        service.check();assertFalse(service.pending());assertEquals("LEGACY",service.status().recovery?.block)
        service.install(to,true);assertFalse(service.pending())
        assertFails {service.retryVerified(to,false,false)}
        assertFails {service.retryVerified("0.7.0-beta.60",true,false)}
        val (old,_)=fixture(from,to)
        assertFails {old.retryVerified(to,true,false)}
        service.retryVerified(to,true,false)
        assertTrue(service.pending());assertEquals(to,updates.resolve("retry-approved.txt").readText())
        assertEquals(to,failed.readText(),"only a successful trial can retire the legacy hold")
        assertEquals(1,calls.count {it.path.endsWith(".jar")})
    }
    @Test fun overtakenFailureRecordHoldsNothingBack() {
        val old="0.7.0-beta.59";val running="0.7.0-beta.67";val next="0.7.0-beta.68"
        val failed=home.resolve("failed-update-version.txt");failed.writeText(old)
        fun RunnerUpdater.hold()=status().recovery!!.let {listOf(it.blockedVersion,it.block,it.superseded)}
        // As reported by a computer with the previous installer: the newest release runs and the record of the failed one is still there.
        val (current,_)=fixture(running,running)
        current.check();assertEquals("CURRENT",current.status().phase);assertEquals(listOf(old,"LEGACY",true),current.hold())
        val (updater,_)=fixture(running,next)
        updater.check();assertEquals("READY",updater.status().phase);assertTrue(updater.pending());assertEquals(listOf(old,"LEGACY",true),updater.hold())
        assertEquals(next,home.resolve("updates/pending.txt").readText());assertEquals(old,failed.readText(),"the evidence stays")
        home.resolve("updates/pending.txt").deleteExisting()
        updater.install(next,true);assertTrue(updater.pending(),"also when somebody picks the newer release")
        // The same record still holds that version back on a computer that runs an earlier one.
        home.resolve("updates/pending.txt").deleteExisting()
        val (behind,_)=fixture("0.7.0-beta.54",old)
        behind.check();assertFalse(behind.pending());assertEquals("FAILED",behind.status().phase);assertEquals(listOf(old,"LEGACY",false),behind.hold())
    }
    @Test fun retryNeverRepairsOrOverridesChangedPackage() {
        val to="0.7.0-beta.59";val (service,calls)=fixture("0.7.0-beta.54",to,recovery=true)
        val updates=home.resolve("updates")
        service.install(to,true);updates.resolve("pending.txt").deleteExisting()
        home.resolve("failed-update-version.txt").writeText(to)
        val jar=updates.resolve("$to/server-manager-$to.jar");val original=jar.readBytes()
        jar.writeBytes(original.reversedArray())
        assertFails {service.retryVerified(to,true,false)}
        assertEquals("REJECTED",service.status().recovery?.block)
        assertEquals("HASH_MISMATCH",service.status().recovery?.rejection)
        assertFalse(service.pending());assertFalse(updates.resolve("retry-approved.txt").exists())
        jar.writeBytes(original)
        assertFails {service.retryVerified(to,true,false)}
        assertEquals(1,calls.count {it.path.endsWith(".jar")})
    }
}
