package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.apache.sshd.client.SshClient
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.config.keys.KeyUtils
import org.mockito.Mockito.*
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.context.WebServerApplicationContext
import org.springframework.context.annotation.*
import org.springframework.web.socket.config.annotation.EnableWebSocket
import org.springframework.mock.web.MockHttpServletRequest
import java.nio.file.Path
import java.nio.file.Files
import java.net.Socket
import java.security.KeyPairGenerator
import java.time.Duration
import kotlin.test.*

class SupportSshTest {
    @TempDir lateinit var temp:Path
    private fun key()=KeyPairGenerator.getInstance("RSA").apply {initialize(2048)}.generateKeyPair()
    private val command get()=if(System.getProperty("os.name").startsWith("Windows"))"Write-Output support-ok" else "printf support-ok"
    private fun exec(session:org.apache.sshd.client.session.ClientSession):String {
        val output=java.io.ByteArrayOutputStream()
        session.createExecChannel(command).use {channel->
            channel.out=output;channel.err=output;channel.open().verify(Duration.ofSeconds(10))
            assertTrue(org.apache.sshd.client.channel.ClientChannelEvent.CLOSED in channel.waitFor(setOf(org.apache.sshd.client.channel.ClientChannelEvent.CLOSED),10000))
            assertEquals(0,channel.exitStatus)
        }
        return output.toString(Charsets.UTF_8)
    }
    @Test fun `SSH only admits the selected public key and disables forwarding`() {
        val allowed=key();val wrong=key()
        SupportSshServer(PublicKeyEntry.toString(allowed.public),System.currentTimeMillis()+60000,temp).use {server->
            SshClient.setUpDefaultClient().use {client->
                client.setServerKeyVerifier {_,_,actual->KeyUtils.getFingerPrint(actual)==server.fingerprint};client.start()
                client.connect("support","127.0.0.1",server.port).verify(Duration.ofSeconds(5)).session.use {session->
                    session.addPublicKeyIdentity(wrong);assertFails {session.auth().verify(Duration.ofSeconds(5))}
                }
                client.connect("support","127.0.0.1",server.port).verify(Duration.ofSeconds(5)).session.use {session->
                    session.addPublicKeyIdentity(allowed);session.auth().verify(Duration.ofSeconds(5))
                    assertEquals("support-ok",exec(session).trim())
                    assertFails {session.startLocalPortForwarding(org.apache.sshd.common.util.net.SshdSocketAddress("127.0.0.1",0),org.apache.sshd.common.util.net.SshdSocketAddress("127.0.0.1",server.port)).let {address->Socket("127.0.0.1",address.port).use {it.soTimeout=3000;assertTrue(it.getInputStream().read()>=0)}}}
                }
            }
        }
        assertFails {SupportSshServer("not a key",System.currentTimeMillis()+60000,temp)}
        assertFails {SupportSshServer(PublicKeyEntry.toString(allowed.public),System.currentTimeMillis()-1,temp)}
    }
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods=false)
    @EnableAutoConfiguration(exclude=[SecurityAutoConfiguration::class,UserDetailsServiceAutoConfiguration::class])
    @EnableWebSocket
    @Import(SupportSshSocketConfig::class)
    class App {
        @Bean fun gateway()=mock(RunnerGateway::class.java)
        @Bean fun devices()=mock(RunnerRegistry::class.java)
        @Bean fun audit()=mock(AuditLog::class.java)
        @Bean fun support(gateway:RunnerGateway,devices:RunnerRegistry,audit:AuditLog)=SupportSshGateway(gateway,devices,audit)
        @Bean fun securitySettings()=SecuritySettings("http://localhost",0,"127.0.0.1")
    }
    @Test fun `real outbound WebSocket bridges SSH and closing revokes it`() {
        val context=SpringApplicationBuilder(App::class.java).properties(mapOf("server.port" to "0","server.address" to "127.0.0.1","spring.main.banner-mode" to "off")).run()
        try {
            val port=(context as WebServerApplicationContext).webServer.port
            val gateway=context.getBean(RunnerGateway::class.java);val devices=context.getBean(RunnerRegistry::class.java);val support=context.getBean(SupportSshGateway::class.java)
            val runner="runner";val device=RunnerDevice(runner,"test","MAC","owner","key","now",version="0.7.0-beta.49")
            `when`(devices.active(runner)).thenReturn(device);`when`(gateway.connected(runner)).thenReturn(true);`when`(gateway.authorized(runner,"session")).thenReturn(true)
            `when`(gateway.send(anyString(),any(RunnerMessage::class.java) ?: RunnerMessage("test"))).thenReturn(true)
            val allowed=KeyPairGenerator.getInstance("Ed25519",org.bouncycastle.jce.provider.BouncyCastleProvider()).generateKeyPair();val status=support.start(runner,SupportSshRequest(PublicKeyEntry.toString(allowed.public),1))
            val captor=org.mockito.ArgumentCaptor.forClass(RunnerMessage::class.java);verify(gateway).send(eq(runner) ?: runner,captor.capture() ?: RunnerMessage("capture"))
            val request=com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().readValue(captor.value.detail,SupportSshCommand::class.java)
            assertFalse(support.authorize(request.sessionId,runner,"wrong-session"))
            SupportSshClient(temp,"http://localhost:$port").use {remote->
                assertFails {remote.start(request,runner){"wrong-session"}}
                remote.start(request,runner){"session"}
                val deadline=System.nanoTime()+Duration.ofSeconds(10).toNanos()
                while(support.status(runner)["stage"]!="READY"){check(System.nanoTime()<deadline);Thread.sleep(20)}
                val fingerprint=support.status(runner)["fingerprint"]
                SshClient.setUpDefaultClient().use {client->
                    client.setServerKeyVerifier {_,_,actual->KeyUtils.getFingerPrint(actual)==fingerprint};client.start()
                    repeat(3) {
                        val reconnectDeadline=System.nanoTime()+Duration.ofSeconds(12).toNanos()
                        while(support.status(runner)["stage"]!="READY"){check(System.nanoTime()<reconnectDeadline);Thread.sleep(20)}
                        assertEquals(fingerprint,support.status(runner)["fingerprint"])
                        client.connect("support","127.0.0.1",status["port"] as Int).verify(Duration.ofSeconds(10)).session.use {session->
                            session.addPublicKeyIdentity(allowed);session.auth().verify(Duration.ofSeconds(10))
                            assertEquals("support-ok",exec(session).trim())
                        }
                    }
                    support.stop(runner)
                    assertEquals("CLOSED",support.status(runner)["stage"])
                }
                assertFails {Socket("127.0.0.1",status["port"] as Int).close()}
            }
            val expiring=support.start(runner,SupportSshRequest(PublicKeyEntry.toString(allowed.public),1))
            val starts=org.mockito.ArgumentCaptor.forClass(RunnerMessage::class.java)
            verify(gateway,atLeastOnce()).send(eq(runner) ?: runner,starts.capture() ?: RunnerMessage("capture"))
            val latest=starts.allValues.last {it.type=="support-ssh-start"}
            val expiryCommand=com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().readValue(latest.detail,SupportSshCommand::class.java).copy(validForMillis=4000)
            SupportSshClient(temp,"http://localhost:$port").use {remote->
                remote.start(expiryCommand,runner){"session"}
                val end=System.nanoTime()+Duration.ofSeconds(12).toNanos()
                while(support.status(runner)["stage"]!="RECONNECTING"){check(System.nanoTime()<end);Thread.sleep(50)}
                support.stop(runner)
                assertFails {Socket("127.0.0.1",expiring["port"] as Int).close()}
            }
            val api=SupportSshApi(support,context.getBean(AuditLog::class.java))
            assertFails {api.start(runner,SupportSshRequest(PublicKeyEntry.toString(allowed.public)),MockHttpServletRequest())}
        } finally {context.close()}
    }
}
