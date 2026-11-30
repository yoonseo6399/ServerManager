package local.servermanager

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

class RelayIpGuardTest {
    private val a=InetAddress.getByName("203.0.113.1");private val b=InetAddress.getByName("203.0.113.2")

    @Test fun `handshake and stream limits are per address and released slots are reusable`() {
        val guard=RelayIpGuard(maxHandshakes=2,maxStreams=1)
        assertTrue(guard.tryHandshake(a));assertTrue(guard.tryHandshake(a));assertFalse(guard.tryHandshake(a))
        assertTrue(guard.tryHandshake(b),"another address is unaffected")
        guard.releaseHandshake(a);assertTrue(guard.tryHandshake(a))
        assertTrue(guard.tryStream(a));assertFalse(guard.tryStream(a));assertTrue(guard.tryStream(b))
        guard.releaseStream(a);assertTrue(guard.tryStream(a))
    }

    @Test fun `connect rate resets after the window and floods are reported once a minute`() {
        var now=0L
        val guard=RelayIpGuard(maxConnects=3,windowMillis=1000,nanoTime={now})
        repeat(3){assertTrue(guard.allowConnect(a))};assertFalse(guard.allowConnect(a));assertTrue(guard.allowConnect(b))
        now+=1_000_000_000L;assertTrue(guard.allowConnect(a))
        assertTrue(guard.shouldReport(a));assertFalse(guard.shouldReport(a))
        now+=61_000_000_000L;assertTrue(guard.shouldReport(a))
    }

    @Test fun `idle addresses are forgotten but addresses holding slots are kept`() {
        var now=0L
        val guard=RelayIpGuard(nanoTime={now})
        guard.allowConnect(a);assertTrue(guard.tryStream(b))
        now+=3*60_000_000_000L;guard.allowConnect(InetAddress.getByName("203.0.113.3"))
        assertEquals(2,guard.trackedAddresses(),"idle a dropped, b (open stream) and the new address kept")
    }
}

/** One source address flooding the public game port must not lock other players out of the relay. */
class DirectRelayIpGuardTest {
    private val closeables=mutableListOf<AutoCloseable>()
    private fun <T:AutoCloseable> T.track():T{closeables.add(this);return this}
    @AfterEach fun cleanup(){closeables.reversed().forEach {runCatching {it.close()}}}

    private val relayId=UUID.randomUUID().toString()
    private val agentId=UUID.randomUUID().toString()
    private val secret=DirectRelayCrypto.newSecret()
    private val host="play.example.com"
    private val attacker=InetAddress.getByName("127.0.0.1")
    private val victim=InetAddress.getByName("::1")

    private fun varint(out:ByteArrayOutputStream,value:Int){var v=value;while(true){if(v and 0x7f.inv()==0){out.write(v);return};out.write(v and 0x7f or 0x80);v=v ushr 7}}
    private fun handshake(tail:ByteArray):ByteArray {
        val body=ByteArrayOutputStream();varint(body,0);varint(body,767);val name=host.toByteArray();varint(body,name.size);body.write(name);body.write(0x63);body.write(0xdd);varint(body,2)
        val packet=ByteArrayOutputStream();varint(packet,body.size());body.writeTo(packet);packet.write(tail);return packet.toByteArray()
    }
    private class EchoGame:AutoCloseable {
        val server=ServerSocket(0)
        init {Thread.ofVirtual().start {while(!server.isClosed){val s=runCatching {server.accept()}.getOrNull() ?: break
            Thread.ofVirtual().start {runCatching {val b=ByteArray(4096);val i=s.getInputStream();val o=s.getOutputStream();while(true){val n=i.read(b);if(n<0)break;o.write(b,0,n);o.flush()}}}}}}
        override fun close(){server.close()}
    }
    private class Events:RelayEvents {
        val emitted=CopyOnWriteArrayList<Pair<String,Map<String,Any?>>>()
        override fun emit(event:String,fields:Map<String,Any?>){emitted.add(event to fields)}
    }

    private fun setup(guard:RelayIpGuard,events:RelayEvents=RelayEvents.NONE):DirectRelayHub {
        val game=EchoGame().track()
        // "::" is dual-stack, so 127.0.0.1 and ::1 arrive as two different source addresses.
        val hub=DirectRelayHub(relayId,secret,events=events).track().also {it.ipGuard=guard;check(it.listen(0,0,"::"))}
        hub.applyPolicy(RelayPolicy(1,mapOf(agentId to 1L),listOf(RelayRoute(host,agentId,"inst"))))
        val agent=DirectRelayAgent({RelayEndpoint("127.0.0.1",hub.securePort!!,DirectRelayCrypto.issue(secret,relayId,agentId,1,60_000))},
            {if(it=="inst")game.server.localPort else null},backoffMillis=longArrayOf(50,100)).track().also {it.start()}
        val end=System.currentTimeMillis()+5000
        while(!(agent.state==RelayAgentState.CONNECTED && hub.status().agents.isNotEmpty())){assertTrue(System.currentTimeMillis()<end,"agent connect");Thread.sleep(20)}
        return hub
    }
    private fun connect(hub:DirectRelayHub,from:InetAddress):Socket =
        Socket().track().also {it.connect(InetSocketAddress(from,hub.gamePort!!),3000);it.soTimeout=3000}
    private fun join(hub:DirectRelayHub,from:InetAddress,payload:String):Socket =
        connect(hub,from).also {it.getOutputStream().write(handshake(payload.toByteArray()));it.getOutputStream().flush()}
    private fun echoes(s:Socket,payload:String):Boolean {
        val out=ByteArrayOutputStream();val b=ByteArray(4096)
        return try {while(!out.toString(Charsets.UTF_8).contains(payload)){val n=s.getInputStream().read(b);if(n<0)return false;out.write(b,0,n)};true}
        catch(_:SocketTimeoutException){false} catch(_:java.io.IOException){false}
    }
    private fun closedByRelay(s:Socket):Boolean=try {s.getInputStream().read()<0} catch(_:SocketTimeoutException){false} catch(_:java.io.IOException){true}

    @Test fun `idle handshakes from one address cannot exhaust the shared handshake slots`() {
        val hub=setup(RelayIpGuard(maxHandshakes=4))
        val held=List(4){connect(hub,attacker)} // never send a handshake, like a slowloris
        Thread.sleep(200)
        assertTrue(closedByRelay(connect(hub,attacker)),"fifth idle handshake from the same address is refused")
        assertTrue(echoes(join(hub,victim,"victim-joins"),"victim-joins"),"another address still joins")
        assertTrue((hub.status().rejects["IP_TOO_MANY_HANDSHAKES"] ?: 0)>=1)
        held.forEach {it.close()}
    }

    @Test fun `stream cap is per address and the offending address is logged once`() {
        val events=Events()
        val hub=setup(RelayIpGuard(maxStreams=2),events)
        val first=join(hub,attacker,"a1");val second=join(hub,attacker,"a2")
        assertTrue(echoes(first,"a1") && echoes(second,"a2"))
        assertTrue(closedByRelay(join(hub,attacker,"a3")),"third stream from the same address is refused")
        assertTrue(closedByRelay(join(hub,attacker,"a4")))
        assertTrue(echoes(join(hub,victim,"v1"),"v1"),"another address is not affected")
        val limited=events.emitted.filter {it.first=="relay_ip_limited"}
        assertEquals(1,limited.size,"one log line per address per minute: $limited")
        assertEquals("IP_TOO_MANY_STREAMS",limited.single().second["reason"])
        assertEquals("127.0.0.1",limited.single().second["remote"])
        assertTrue(events.emitted.any {it.first=="stream_opened" && it.second["remote"]=="127.0.0.1"},"stream logs carry the source address")
        // A closed stream frees its slot for the same address.
        first.close();Thread.sleep(300)
        assertTrue(echoes(join(hub,attacker,"a5"),"a5"))
    }

    @Test fun `connect floods are rate limited per address`() {
        val hub=setup(RelayIpGuard(maxConnects=5,windowMillis=60_000))
        repeat(5){connect(hub,attacker).close()}
        Thread.sleep(200)
        assertTrue(closedByRelay(connect(hub,attacker)),"sixth connect in the window is refused")
        assertTrue(echoes(join(hub,victim,"still-ok"),"still-ok"))
        assertTrue((hub.status().rejects["IP_RATE_LIMITED"] ?: 0)>=1)
    }
}
