package local.servermanager

import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.test.*

class RelayConsentRemoteTest {
    @Test fun `manager changes are recorded with their source and the owner's locks win`() {
        val store=RelayConsentStore(Files.createTempDirectory("consent")) {null}
        assertTrue(store.setRemote(true,"admin user").allowed)
        assertEquals("manager:adminuser",store.read().source)
        assertFalse(store.setRemote(false,"admin").allowed)
        val local=RelayConsentStore(Files.createTempDirectory("consent-local")) {if(it=="RUNNER_RELAY_CONSENT_LOCAL_ONLY")"true" else null}
        assertTrue(local.read().localOnly)
        assertEquals("LOCAL_ONLY",assertFailsWith<IllegalStateException> {local.setRemote(true,"admin")}.message)
        assertTrue(local.set(true,"local-cli").allowed,"the owner can still decide locally")
        val forced=RelayConsentStore(Files.createTempDirectory("consent-env")) {if(it=="RUNNER_TCP_RELAY_ENABLED")"true" else null}
        assertEquals("ENVIRONMENT_LOCKED",assertFailsWith<IllegalStateException> {forced.setRemote(false,"admin")}.message)
    }
    @Test fun `older managers still parse the consent report unless the owner locked it`() {
        val strict=com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
        assertFalse("localOnly" in strict.writeValueAsString(RelayConsentState(true,"manager:x")))
        assertTrue("localOnly" in strict.writeValueAsString(RelayConsentState(true,"x",localOnly=true)))
    }
}
