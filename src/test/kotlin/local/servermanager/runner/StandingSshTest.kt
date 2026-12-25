package local.servermanager

import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.util.UUID
import kotlin.io.path.*
import kotlin.test.*

class StandingSshTest {
    @TempDir lateinit var root:Path
    private fun publicKey()=PublicKeyEntry.toString(KeyPairGenerator.getInstance("RSA").apply {initialize(2048)}.generateKeyPair().public)
    @Test fun consentIsBoundToLocalIdentityAndGeneration(){
        val id=UUID.randomUUID().toString();val home=root.resolve("runner");val key=publicKey()
        val store=StandingSshConsentStore(home,id,"https://manager.test")
        assertNull(store.read());val fp=store.allow(key);val original=store.read()!!
        assertEquals(fp,original.fingerprint)
        assertEquals(original,StandingSshConsentStore(home,id,"https://manager.test").read())
        assertNull(StandingSshConsentStore(home,UUID.randomUUID().toString(),"https://manager.test").read())
        assertNull(StandingSshConsentStore(home,id,"https://other.test").read())
        store.revoke();assertNull(store.read())
        store.allow(key);assertNotEquals(original.consentId,store.read()!!.consentId)
    }
    @Test fun durableGrantAndPrivateLocalInfoExpireOrRevoke(){
        val id=UUID.randomUUID().toString();val wrong=UUID.randomUUID().toString();val key=publicKey();val host=publicKey()
        val grant=StandingSshGrant(id,"fixture-runner-identity",key,standingFingerprint(key),"owner",0,UUID.randomUUID().toString(),System.currentTimeMillis())
        val store=StandingSshStore(root);store.allow(grant)
        val info=StandingSshInfo(id,27001,hostPublicKey=host,fingerprint=standingFingerprint(host),expiresAt=System.currentTimeMillis()+60000,grantFingerprint=grant.fingerprint)
        store.publish(info);assertEquals(info,StandingSshStore(root,false).localInfo(id));assertNull(store.localInfo(wrong))
        assertFails {store.publish(info.copy(host="0.0.0.0"))}
        store.publish(info.copy(expiresAt=1));assertNull(store.localInfo(id))
        store.publish(info);val restarted=StandingSshStore(root);assertEquals(grant,restarted.grant(id));assertNull(restarted.localInfo(id))
        restarted.publish(info);restarted.revoke(id);assertNull(restarted.grant(id));assertNull(restarted.localInfo(id))
        assertFails {restarted.localInfo("../other")}
    }
}
