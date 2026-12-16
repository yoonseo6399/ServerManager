package local.servermanager

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** Real DRP1 peers and a loopback-only link that can hide a hub's FIN from the agent. */
class RelayHeartbeatTest {
    private val local=InetAddress.getByName("127.0.0.1")
    private val relay=UUID.randomUUID().toString()
    private val runner=UUID.randomUUID().toString()
    private val secret=DirectRelayCrypto.newSecret()
    private val host="game.example"
    private val resources=mutableListOf<AutoCloseable>()
    private fun <T:AutoCloseable> T.track()=also { resources.add(it) }
    @AfterEach fun cleanup()=resources.asReversed().forEach { it.close() }
    private fun listen()=ServerSocket(0,8,local).track().apply { soTimeout=5000 }
    private val calls=AtomicInteger()
    private val closed=CopyOnWriteArrayList<String>()
    private val events=RelayEvents { event,fields ->
        if(event=="tunnel_closed")closed.add(fields["reason"].toString())
    }
    private fun hub()=DirectRelayHub(relay,secret).track().apply {
        check(listen(0,0,local.hostAddress))
        check(applyPolicy(RelayPolicy(1,mapOf(runner to 1L),listOf(RelayRoute(host,runner,"game")))))
    }
    private fun agent(game:ServerSocket,port:()->Int)=DirectRelayAgent({
        calls.incrementAndGet()
        RelayEndpoint(local.hostAddress,port(),DirectRelayCrypto.issue(secret,relay,runner,1,60_000))
    },{game.localPort},backoffMillis=longArrayOf(50),events=events).track().apply {
        heartbeat=SecureChannel.Heartbeat(200,1000)
        start()
    }
    private fun await(message:String,ms:Long=5000,ok:()->Boolean) {
        val start=System.nanoTime()
        while(!ok()) {
            assertTrue(System.nanoTime()-start<ms*1_000_000,"$message (attempts=${calls.get()}, closed=$closed)")
            Thread.sleep(10)
        }
    }
    private fun pipe(from:Socket,to:Socket)=Thread.ofVirtual().start {
        // Deliberately leave the opposite socket open when this direction ends.
        runCatching { from.getInputStream().copyTo(to.getOutputStream()) }
    }
    private fun player(hub:DirectRelayHub):Socket {
        val name=host.toByteArray()
        val hello=byteArrayOf((name.size+7).toByte(),0,0xfb.toByte(),5,name.size.toByte())+name+
            byteArrayOf(0x1a,0x2c,1,1,0) // protocol 763, port 6700, status handshake and request
        return Socket(local,hub.gamePort!!).track().apply {
            soTimeout=4000
            getOutputStream().write(hello)
        }
    }
    private fun verifyStatus(hub:DirectRelayHub,game:ServerSocket) {
        val client=player(hub)
        val backend=game.accept().track().apply { soTimeout=4000 }
        val request=backend.getInputStream().readNBytes(host.length+10)
        assertEquals(host,String(request,5,host.length,Charsets.UTF_8))
        assertContentEquals(byteArrayOf(1,1,0),request.takeLast(3).toByteArray())
        val json="""{"version":{"name":"1.20.1","protocol":763}}""".toByteArray()
        val reply=byteArrayOf((json.size+2).toByte(),0,json.size.toByte())+json
        backend.getOutputStream().write(reply)
        assertContentEquals(reply,client.getInputStream().readNBytes(reply.size))
    }

    @Test fun `lost FIN after hub replacement recovers without restarting the game`() {
        val old=hub()
        val game=listen()
        val link=listen()
        val destination=AtomicInteger(link.localPort)
        val agent=agent(game) { destination.get() }
        val downstream=link.accept().track()
        val upstream=Socket(local,old.securePort!!).track()
        pipe(downstream,upstream)
        val returnPath=pipe(upstream,downstream)
        await("first tunnel") { agent.state==RelayAgentState.CONNECTED && old.status().agents.size==1 }
        val replacement=hub()
        destination.set(replacement.securePort!!)
        old.close()
        returnPath.join(2000)
        assertFalse(returnPath.isAlive)
        assertFalse(downstream.isClosed)
        await("no new tunnel after replacement") { replacement.status().agents.size==1 && agent.state==RelayAgentState.CONNECTED }
        assertEquals(2,calls.get())
        assertTrue("HEARTBEAT_TIMEOUT" in closed)
        verifyStatus(replacement,game)
    }

    @Test fun `healthy idle link and draining game keep their original tunnel`() {
        val hub=hub()
        val game=listen()
        val agent=agent(game) { hub.securePort!! }
        await("connected") { hub.status().agents.size==1 && agent.state==RelayAgentState.CONNECTED }
        // Idle for more than one deadline. The unmodified hub must answer the probes.
        Thread.sleep(1800)
        assertEquals(1,calls.get())
        val client=player(hub)
        val backend=game.accept().track().apply { soTimeout=3000 }
        backend.getInputStream().readNBytes(host.length+10)
        await("stream ready") { agent.streamCount()==1 }
        agent.drain(10_000)
        repeat(24) { n ->
            client.getOutputStream().write(n)
            assertEquals(n,backend.getInputStream().read())
            backend.getOutputStream().write(n+1)
            assertEquals(n+1,client.getInputStream().read())
            Thread.sleep(70)
        }
        assertEquals(1,calls.get())
        assertTrue(closed.isEmpty())
        client.close()
        await("drain finished") { hub.status().agents.isEmpty() && agent.state==RelayAgentState.IDLE }
        Thread.sleep(300)
        assertEquals(1,calls.get(),"drain must never re-dial")
    }

    @Test fun `clean EOF reconnects using the existing retry loop without a heartbeat timeout`() {
        val old=hub()
        val game=listen()
        val destination=AtomicInteger(old.securePort!!)
        val agent=agent(game) { destination.get() }
        await("first tunnel") { old.status().agents.size==1 && agent.state==RelayAgentState.CONNECTED }
        val replacement=hub()
        destination.set(replacement.securePort!!)
        old.close()
        await("clean reconnect") { replacement.status().agents.size==1 && agent.state==RelayAgentState.CONNECTED }
        assertEquals(2,calls.get())
        assertFalse("HEARTBEAT_TIMEOUT" in closed)
        verifyStatus(replacement,game)
    }

    @Test fun `authenticated replies reset liveness but a partial frame cannot keep a dead tunnel up`() {
        val game=listen()
        val link=listen()
        val destination=AtomicInteger(link.localPort)
        val agent=agent(game) { destination.get() }
        val socket=link.accept().track().apply { soTimeout=3500 }
        val peer=DirectRelayHandshake.server(socket,secret) { null }.first.track()
        repeat(6) { n ->
            val probe=assertNotNull(peer.receive())
            assertEquals(SecureChannel.PING,probe.type)
            assertEquals(0,probe.stream)
            assertTrue(probe.payload.isEmpty())
            if(n%2==0)peer.send(SecureChannel.PONG,0)
            else {
                peer.send(SecureChannel.READY_QUERY,0,"game".toByteArray())
                assertEquals(SecureChannel.READY,peer.receive()?.type)
            }
        }
        assertEquals(1,calls.get())
        val replacement=hub()
        destination.set(replacement.securePort!!)
        socket.getOutputStream().write(byteArrayOf(0,0,0,21,1))
        await("stalled read did not reconnect") { replacement.status().agents.size==1 && agent.state==RelayAgentState.CONNECTED }
        assertEquals(listOf("HEARTBEAT_TIMEOUT"),closed.toList())
        assertEquals(2,calls.get())
        verifyStatus(replacement,game)
    }
}
