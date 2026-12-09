package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Each SSH connection gets a fresh transport. The grant and its host key survive transport loss. */
class SupportSshClient(private val home:Path,private val managerUrl:String):AutoCloseable {
    private val scheduler=Executors.newScheduledThreadPool(2) {r->Thread(r,"support-ssh-timer").apply {isDaemon=true}}
    private val worker=Executors.newSingleThreadExecutor {r->Thread(r,"support-ssh-pump").apply {isDaemon=true}}
    private val client by lazy {HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()}
    private var active:Grant?=null

    @Synchronized fun start(command:SupportSshCommand,runnerId:String,token:()->String?) {
        stop()
        check(System.getenv("RUNNER_SUPPORT_SSH_DISABLED")!="true") {"실행기에서 SSH 진단을 차단했습니다"}
        require(UUID.fromString(command.sessionId).toString()==command.sessionId)
        require(command.validForMillis in 1..Duration.ofMinutes(30).toMillis())
        val base=URI(managerUrl)
        require(base.scheme=="https" || base.host in setOf("localhost","127.0.0.1"))
        val uri=URI((if(base.scheme=="https")"wss" else "ws")+"://"+base.rawAuthority+"/api/runners/support-ssh/socket/"+command.sessionId)
        val grant=Grant(command,runnerId,token,uri)
        active=grant
        try {grant.start()} catch(e:Exception){stop(command.sessionId);throw e}
    }

    @Synchronized fun stop(sessionId:String?=null) {
        if(sessionId==null || active?.id==sessionId){active?.close();active=null}
    }

    override fun close(){stop();scheduler.shutdownNow();worker.shutdownNow()}

    private inner class Grant(command:SupportSshCommand,val runnerId:String,val token:()->String?,val uri:URI):AutoCloseable {
        val id=command.sessionId
        val deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(command.validForMillis)
        val server=SupportSshServer(command.publicKey,System.currentTimeMillis()+command.validForMillis,home)
        val closed=AtomicBoolean()
        val current=AtomicReference<Transport?>()
        val ready=jacksonObjectMapper().writeValueAsString(mapOf(
            "hostPublicKey" to server.hostPublicKey,"fingerprint" to server.fingerprint,"runnerHome" to home.toAbsolutePath().toString()
        ))
        @Volatile var expiry:ScheduledFuture<*>?=null

        fun start(){
            expiry=scheduler.schedule({close()},maxOf(0,deadline-System.nanoTime()),TimeUnit.NANOSECONDS)
            connect()
        }

        fun connect(){
            if(closed.get() || System.nanoTime()>=deadline)return
            val session=token() ?: error("실행기 연결이 없습니다")
            val link=Transport(this)
            if(!current.compareAndSet(null,link))return
            try {
                check(!closed.get())
                val ws=client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10))
                    .header("X-SM-Runner-Id",runnerId).header("X-SM-Session",session)
                    .buildAsync(uri,link).get(12,TimeUnit.SECONDS)
                ws.sendText(ready,true).get(10,TimeUnit.SECONDS)
                link.keepAlive=scheduler.scheduleAtFixedRate({link.ping()},10,10,TimeUnit.SECONDS)
                if(link.closed.get())link.keepAlive?.cancel(false)
            } catch(e:Exception){link.close();throw e}
        }

        fun retry(){
            if(closed.get() || System.nanoTime()>=deadline)return
            scheduler.schedule({
                if(token()==null)retry()
                else runCatching {connect()}
            },1,TimeUnit.SECONDS)
        }

        override fun close(){
            if(!closed.compareAndSet(false,true))return
            expiry?.cancel(false)
            current.getAndSet(null)?.close()
            runCatching {server.close()}
        }
    }

    private inner class Transport(val grant:Grant):WebSocket.Listener,AutoCloseable {
        val closed=AtomicBoolean()
        @Volatile var ws:WebSocket?=null
        @Volatile var socket:Socket?=null
        @Volatile var keepAlive:ScheduledFuture<*>?=null
        private val bytes=ByteArrayOutputStream()
        @Volatile private var lastPong=System.nanoTime()

        override fun onOpen(webSocket:WebSocket){
            ws=webSocket
            if(closed.get() || grant.closed.get())webSocket.abort() else webSocket.request(1)
        }

        override fun onText(webSocket:WebSocket,data:CharSequence,last:Boolean):CompletionStage<*> {
            if(!last || data.toString()!="connect" || socket!=null){close();return CompletableFuture.completedFuture(null)}
            val local=Socket()
            socket=local
            try {
                check(!closed.get())
                local.connect(InetSocketAddress("127.0.0.1",grant.server.port),5000)
                worker.submit {
                    try {
                        val buffer=ByteArray(32768)
                        val input=local.getInputStream()
                        while(!closed.get()){
                            val n=input.read(buffer)
                            if(n<0)break
                            webSocket.sendBinary(ByteBuffer.wrap(buffer.copyOf(n)),true).get(10,TimeUnit.SECONDS)
                        }
                    } finally {close()}
                }
            } catch(_:Exception){close()}
            webSocket.request(1)
            return CompletableFuture.completedFuture(null)
        }

        override fun onBinary(webSocket:WebSocket,data:ByteBuffer,last:Boolean):CompletionStage<*> {
            val local=socket
            if(local==null || bytes.size()+data.remaining()>32768){close();return CompletableFuture.completedFuture(null)}
            val part=ByteArray(data.remaining())
            data.get(part)
            bytes.write(part)
            if(last) {
                val deadline=scheduler.schedule({close()},10,TimeUnit.SECONDS)
                try {local.getOutputStream().write(bytes.toByteArray());bytes.reset()}
                catch(_:Exception){close()} finally {deadline.cancel(false)}
            }
            webSocket.request(1)
            return CompletableFuture.completedFuture(null)
        }

        fun ping(){
            if(closed.get())return
            if(System.nanoTime()-lastPong>TimeUnit.SECONDS.toNanos(35)){close();return}
            ws?.sendPing(ByteBuffer.wrap(byteArrayOf(1)))?.orTimeout(8,TimeUnit.SECONDS)?.exceptionally {
                // The JDK rejects an overlapping control write. That is not a dead transport.
                if(it !is IllegalStateException || ws?.isOutputClosed==true)close()
                null
            }
        }

        override fun onPong(webSocket:WebSocket,message:ByteBuffer):CompletionStage<*> {
            lastPong=System.nanoTime()
            webSocket.request(1)
            return CompletableFuture.completedFuture(null)
        }

        override fun onClose(webSocket:WebSocket,statusCode:Int,reason:String):CompletionStage<*> {
            close()
            return CompletableFuture.completedFuture(null)
        }

        override fun onError(webSocket:WebSocket,error:Throwable){close()}

        override fun close(){
            if(!closed.compareAndSet(false,true))return
            keepAlive?.cancel(false)
            runCatching {socket?.close()}
            ws?.abort()
            if(grant.current.compareAndSet(this,null))grant.retry()
        }
    }
}
