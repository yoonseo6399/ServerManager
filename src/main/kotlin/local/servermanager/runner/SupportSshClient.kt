package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI
import java.net.Socket
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.nio.file.Path
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

/** One dedicated outbound WSS connection carries one end-to-end encrypted SSH stream. */
class SupportSshClient(private val home:Path,private val managerUrl:String):AutoCloseable {
    private val scheduler=Executors.newSingleThreadScheduledExecutor {r->Thread(r,"support-ssh-expiry").apply {isDaemon=true}}
    private val worker=Executors.newSingleThreadExecutor {r->Thread(r,"support-ssh-pump").apply {isDaemon=true}}
    private var active:Connection?=null
    @Synchronized fun start(command:SupportSshCommand,runnerId:String,token:String) {
        stop()
        check(System.getenv("RUNNER_SUPPORT_SSH_DISABLED")!="true") {"실행기에서 SSH 진단을 차단했습니다"}
        require(java.util.UUID.fromString(command.sessionId).toString()==command.sessionId)
        require(command.validForMillis in 1..Duration.ofMinutes(30).toMillis())
        val localExpiresAt=System.currentTimeMillis()+command.validForMillis
        val started=System.nanoTime()
        val server=SupportSshServer(command.publicKey,localExpiresAt,home)
        val connection=Connection(command.sessionId,server);active=connection
        try {
            val base=URI(managerUrl)
            require(base.scheme=="https" || base.host in setOf("localhost","127.0.0.1"))
            val uri=URI((if(base.scheme=="https")"wss" else "ws")+"://"+base.rawAuthority+"/api/runners/support-ssh/socket/"+command.sessionId)
            connection.ws=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build().newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10)).header("X-SM-Runner-Id",runnerId).header("X-SM-Session",token)
                .buildAsync(uri,connection).get(15,TimeUnit.SECONDS)
            connection.ws!!.sendText(jacksonObjectMapper().writeValueAsString(mapOf("hostPublicKey" to server.hostPublicKey,"fingerprint" to server.fingerprint,"runnerHome" to home.toAbsolutePath().toString())),true).get(10,TimeUnit.SECONDS)
            connection.expiry=scheduler.schedule({connection.close()},maxOf(0,command.validForMillis-TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started)),TimeUnit.MILLISECONDS)
            connection.heartbeat=scheduler.scheduleAtFixedRate({runCatching {connection.ws?.sendPing(ByteBuffer.wrap(byteArrayOf(1)))?.get(10,TimeUnit.SECONDS)}.onFailure {connection.close()}},20,20,TimeUnit.SECONDS)
        } catch(e:Exception){connection.close();throw e}
    }
    @Synchronized fun stop(sessionId:String?=null){if(sessionId==null || active?.id==sessionId){active?.close();active=null}}
    override fun close(){stop();scheduler.shutdownNow();worker.shutdownNow()}
    private inner class Connection(val id:String,val server:SupportSshServer):WebSocket.Listener,AutoCloseable {
        val closed=AtomicBoolean()
        @Volatile var ws:WebSocket?=null
        @Volatile var socket:Socket?=null
        var expiry:ScheduledFuture<*>?=null
        var heartbeat:ScheduledFuture<*>?=null
        val bytes=ByteArrayOutputStream()
        override fun onOpen(webSocket:WebSocket){ws=webSocket;webSocket.request(1)}
        override fun onText(webSocket:WebSocket,data:CharSequence,last:Boolean):CompletionStage<*> {
            if(!last || data.toString()!="connect" || socket!=null){close();return CompletableFuture.completedFuture(null)}
            val local=Socket();socket=local
            try {
                local.connect(InetSocketAddress("127.0.0.1",server.port),5000)
                worker.submit {
                    try {val buffer=ByteArray(32768);val input=local.getInputStream()
                        while(!closed.get()){val n=input.read(buffer);if(n<0)break;webSocket.sendBinary(ByteBuffer.wrap(buffer.copyOf(n)),true).get(10,TimeUnit.SECONDS)}
                    } finally {close()}
                }
            } catch(e:Exception){close()}
            webSocket.request(1);return CompletableFuture.completedFuture(null)
        }
        override fun onBinary(webSocket:WebSocket,data:ByteBuffer,last:Boolean):CompletionStage<*> {
            if(socket==null || bytes.size()+data.remaining()>32768){close();return CompletableFuture.completedFuture(null)}
            val part=ByteArray(data.remaining());data.get(part);bytes.write(part)
            if(last) {
                val deadline=scheduler.schedule({close()},10,TimeUnit.SECONDS)
                try {socket!!.getOutputStream().write(bytes.toByteArray());bytes.reset()}catch(e:Exception){close()}finally {deadline.cancel(false)}
            }
            webSocket.request(1);return CompletableFuture.completedFuture(null)
        }
        override fun onPing(webSocket:WebSocket,message:ByteBuffer):CompletionStage<*> {webSocket.request(1);return webSocket.sendPong(message)}
        override fun onPong(webSocket:WebSocket,message:ByteBuffer):CompletionStage<*> {webSocket.request(1);return CompletableFuture.completedFuture(null)}
        override fun onClose(webSocket:WebSocket,statusCode:Int,reason:String):CompletionStage<*> {close();return CompletableFuture.completedFuture(null)}
        override fun onError(webSocket:WebSocket,error:Throwable){close()}
        override fun close(){if(closed.compareAndSet(false,true)){expiry?.cancel(false);heartbeat?.cancel(false);runCatching {socket?.close()};ws?.abort();runCatching {server.close()}}}
    }
}
