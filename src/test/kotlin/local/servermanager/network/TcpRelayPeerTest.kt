package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

class TcpRelayPeerTest {
    @Test @Timeout(15) fun `relay forwards opaque bidirectional bytes and stops accepting when disabled`() {
        ServerSocket(0).use {target->
            val pool=Executors.newSingleThreadExecutor()
            val bytes=ByteArray(128*1024) {(it%251).toByte()}
            val echo=pool.submit {
                target.accept().use {socket->socket.soTimeout=5000;val actual=socket.getInputStream().readNBytes(bytes.size);assertContentEquals(bytes,actual);socket.getOutputStream().write(actual);socket.getOutputStream().flush()}
            }
            lateinit var ingress:TcpRelayPeer;lateinit var central:TcpRelayPeer
            ingress=TcpRelayPeer({message->when(message.type) {"relay-open"->central.open(message.streamId!!,target.localPort);"relay-closed"->central.end(message.streamId!!)};true},{id,data,count->central.receive(id,data.copyOf(count));true})
            central=TcpRelayPeer({message->when(message.type) {"relay-opened"->ingress.ready(message.streamId!!);"relay-closed"->ingress.end(message.streamId!!)};true},{id,data,count->ingress.receive(id,data.copyOf(count));true})
            val port=ServerSocket(0).use {it.localPort}
            try {
                ingress.listen(port);ingress.listen(port)
                Socket("127.0.0.1",port).use {client->client.soTimeout=5000;client.getOutputStream().write(bytes);assertContentEquals(bytes,client.getInputStream().readNBytes(bytes.size))}
                echo.get(5,TimeUnit.SECONDS)
                ingress.listen(null)
                assertLoopbackListenerClosed(port)
            } finally {ingress.close();central.close();pool.shutdownNow()}
        }
    }
    @Test @Timeout(20) fun `an endpoint that stopped reading does not hold up the session and accepted data still arrives before the end`() {
        ServerSocket(0).use {stuck->ServerSocket(0).use {fine->
            val opened=java.util.concurrent.CountDownLatch(2)
            TcpRelayPeer({if(it.type=="relay-opened")opened.countDown();true},{_,_,_->true}).use {peer->
                peer.open(-1,stuck.localPort);peer.open(-2,fine.localPort);stuck.accept().use {fine.accept().use {player->
                    assertTrue(opened.await(5,TimeUnit.SECONDS));val finished=java.util.concurrent.CountDownLatch(1)
                    kotlin.concurrent.thread(isDaemon=true) {repeat(256){peer.receive(-1,ByteArray(64*1024))};peer.receive(-2,"kicked".toByteArray());peer.end(-2);finished.countDown()}
                    assertTrue(finished.await(8,TimeUnit.SECONDS),"the shared session waits for the stuck endpoint")
                    player.soTimeout=3000;assertEquals("kicked",String(player.getInputStream().readAllBytes()));assertEquals(1,peer.streamCount())
                }}
            }
        }}
    }
    @Test @Timeout(25) fun `disable and close wait for native accept exit before returning`() {
        val peer=TcpRelayPeer({true},{_,_,_->true})
        val port=ServerSocket(0).use {it.localPort}
        peer.use {
            repeat(256) {
                peer.listen(port)
                // Give the accept worker a chance to enter native accept, then disable.
                if(it%2==0)Thread.sleep(1)
                peer.listen(null)
                assertLoopbackListenerClosed(port)
                assertFalse(peer.busy())
            }
            peer.listen(port)
            Thread.sleep(2)
            peer.close()
            assertLoopbackListenerClosed(port)
        }
    }
    @Test @Timeout(10) fun `unknown streams cannot write and occupied ports fail without closing another listener`() {
        val peer=TcpRelayPeer({true},{_,_,_->true})
        ServerSocket(0).use {occupied->
            try {assertFails {peer.listen(occupied.localPort)};peer.receive(-22,byteArrayOf(1));assertFalse(peer.busy());peer.open(1,occupied.localPort);assertFalse(peer.busy())}
            finally {peer.close()}
            assertFalse(occupied.isClosed)
        }
    }
}
