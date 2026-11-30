package local.servermanager

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertTrue

/**
 * Keepalive-style latency through hub -> tunnel -> agent while the backend streams bulk (chunk-like) data and the
 * player keeps sending small movement packets, like a real Minecraft session. Small writes must not wait behind
 * Nagle/delayed-ACK on any relay socket.
 */
class DirectRelayLatencyTest {
    private val closeables=mutableListOf<AutoCloseable>()
    private fun <T:AutoCloseable> T.track():T{closeables.add(this);return this}
    @AfterEach fun cleanup(){closeables.reversed().forEach {runCatching {it.close()}}}

    private val relayId=UUID.randomUUID().toString()
    private val agentId=UUID.randomUUID().toString()
    private val secret=DirectRelayCrypto.newSecret()
    private val host="play.example.com"

    private fun varint(out:ByteArrayOutputStream,value:Int){var v=value;while(true){if(v and 0x7f.inv()==0){out.write(v);return};out.write(v and 0x7f or 0x80);v=v ushr 7}}
    private fun handshake():ByteArray {
        val body=ByteArrayOutputStream();varint(body,0);varint(body,767);val name=host.toByteArray();varint(body,name.size);body.write(name);body.write(0x63);body.write(0xdd);varint(body,2)
        val packet=ByteArrayOutputStream();varint(packet,body.size());body.writeTo(packet);return packet.toByteArray()
    }

    private companion object {const val BULK=1;const val PING=2;const val MOVE=3}

    /** Fake game: skips the forwarded handshake, streams bulk frames, echoes PING frames immediately. */
    private class StreamingGame(val skip:Int):AutoCloseable {
        val server=ServerSocket(0)
        init {Thread.ofVirtual().start {while(!server.isClosed){val s=runCatching {server.accept()}.getOrNull() ?: break;s.tcpNoDelay=true
            val out=DataOutputStream(s.getOutputStream())
            fun frame(type:Int,payload:ByteArray)=synchronized(out){out.writeByte(type);out.writeInt(payload.size);out.write(payload);out.flush()}
            Thread.ofVirtual().start {runCatching {val bulk=ByteArray(8*1024);while(!s.isClosed){frame(BULK,bulk);Thread.sleep(2)}}}
            Thread.ofVirtual().start {runCatching {
                val input=DataInputStream(s.getInputStream());input.readFully(ByteArray(skip))
                while(true){val type=input.readUnsignedByte();val payload=ByteArray(input.readInt());input.readFully(payload);if(type==PING)frame(PING,payload)}
            }}
        }}}
        override fun close(){server.close()}
    }

    @Test fun `keepalive round trip stays low while bulk data and movement packets share the relay`() {
        val hs=handshake()
        val game=StreamingGame(hs.size).track()
        val hub=DirectRelayHub(relayId,secret).track().also {check(it.listen(0,0,"127.0.0.1"))}
        hub.applyPolicy(RelayPolicy(1,mapOf(agentId to 1L),listOf(RelayRoute(host,agentId,"inst"))))
        val agent=DirectRelayAgent({RelayEndpoint("127.0.0.1",hub.securePort!!,DirectRelayCrypto.issue(secret,relayId,agentId,1,60_000))},
            {if(it=="inst")game.server.localPort else null},backoffMillis=longArrayOf(50,100)).track().also {it.start()}
        val end=System.currentTimeMillis()+5000
        while(!(agent.state==RelayAgentState.CONNECTED && hub.status().agents.isNotEmpty())){assertTrue(System.currentTimeMillis()<end,"agent connect");Thread.sleep(20)}

        // Like a Minecraft client: Netty sets TCP_NODELAY on the player side too.
        val player=Socket().track();player.tcpNoDelay=true;player.connect(InetSocketAddress("127.0.0.1",hub.gamePort!!),3000);player.soTimeout=5000
        val out=DataOutputStream(player.getOutputStream())
        fun frame(type:Int,payload:ByteArray)=synchronized(out){out.writeByte(type);out.writeInt(payload.size);out.write(payload);out.flush()}
        synchronized(out){out.write(hs);out.flush()}
        val rtts=CopyOnWriteArrayList<Double>()
        val reader=Thread.ofVirtual().start {runCatching {
            val input=DataInputStream(player.getInputStream())
            while(true){val type=input.readUnsignedByte();val payload=ByteArray(input.readInt());input.readFully(payload)
                if(type==PING)rtts.add((System.nanoTime()-java.nio.ByteBuffer.wrap(payload).long)/1_000_000.0)}
        }}
        // The hub-side player socket is what carries keepalives to the client; Nagle must be off there.
        val hubPlayers={
            val tunnels=DirectRelayHub::class.java.getDeclaredField("tunnels").apply {isAccessible=true}.get(hub) as Map<*,*>
            tunnels.values.flatMap {t->(t!!.javaClass.getDeclaredField("players").apply {isAccessible=true}.get(t) as Map<*,*>).values.map {it as Socket}}
        }
        val wait=System.currentTimeMillis()+3000
        while(hubPlayers().isEmpty()){assertTrue(System.currentTimeMillis()<wait,"hub player stream");Thread.sleep(10)}
        assertTrue(hubPlayers().all {it.tcpNoDelay},"hub player sockets must disable Nagle")
        val mover=Thread.ofVirtual().start {runCatching {while(!player.isClosed){frame(MOVE,ByteArray(40));Thread.sleep(5)}}}
        Thread.sleep(500) // let bulk flow start
        repeat(120){frame(PING,java.nio.ByteBuffer.allocate(8).putLong(System.nanoTime()).array());Thread.sleep(25)}
        val deadline=System.currentTimeMillis()+5000
        while(rtts.size<120 && System.currentTimeMillis()<deadline)Thread.sleep(20)
        player.close();mover.join(1000);reader.join(1000)

        val sorted=rtts.sorted()
        assertTrue(sorted.size>=100,"too few pings answered: ${sorted.size}")
        fun pct(p:Double)=sorted[minOf(sorted.size-1,(sorted.size*p).toInt())]
        val summary="relay keepalive rtt ms: n=${sorted.size} min=%.1f med=%.1f p95=%.1f max=%.1f".format(sorted.first(),pct(0.5),pct(0.95),sorted.last())
        println(summary)
        assertTrue(pct(0.5)<15.0 && pct(0.95)<40.0,summary)
    }
}
