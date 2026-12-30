package local.servermanager

import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** One authenticated WSS session. Negative IDs keep relay traffic separate from game streams. */
class TcpRelayPeer(private val text:(RunnerMessage)->Boolean,private val binary:(Int,ByteArray,Int)->Boolean):AutoCloseable {
    /** Data for one player is queued, so an endpoint that stopped reading cannot hold up the shared session for everyone else. */
    private inner class Stream(val id:Int,val socket:Socket) {
        val ready=CountDownLatch(1)
        val writer=RelaySocketWriter(socket,budget,RelayEvents.NONE,emptyMap(),{end(id,true)},MAX_BACKLOG)
    }
    private val budget=RelayByteBudget()
    private val streams=ConcurrentHashMap<Int,Stream>()
    private val slots=Semaphore(32)
    private val ids=AtomicInteger(-1)
    fun busy()=streams.isNotEmpty()
    fun streamCount()=streams.size
    private val workers=Executors.newCachedThreadPool()
    @Volatile private var listener:ServerSocket?=null
    // The accept gate is independent of the serialized control methods. A control thread
    // can wait for the old accept task without deadlocking an already accepted socket.
    private val listenerGate=Any()
    private var acceptTask:Future<*>?=null
    @Volatile private var closed=false
    private fun stopListener() {
        synchronized(listenerGate) {
            val old=listener
            listener=null
            old?.close()
        }
        val task=acceptTask ?: return
        try {
            // On Linux, ServerSocket.close() may return before a blocked native accept
            // releases its socket reference. Do not report OFF/rebind until it has exited.
            task.get(3,TimeUnit.SECONDS)
        } catch(e:InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("TCP relay listener shutdown interrupted",e)
        } finally {
            if(task.isDone)acceptTask=null
        }
    }
    @Synchronized fun listen(port:Int?) {
        check(!closed)
        require(port==null || port in 1024..65535)
        if(listener?.localPort==port && listener?.isClosed==false)return
        try {stopListener()}
        finally {streams.keys.toList().forEach {end(it,true)}}
        if(port==null)return
        val server=ServerSocket()
        try {server.bind(InetSocketAddress("0.0.0.0",port),32)} catch(e:Exception) {server.close();throw e}
        synchronized(listenerGate) {listener=server}
        acceptTask=workers.submit {
            while(true) {
                val socket=server.nextConnection {!closed && listener===server} ?: break
                synchronized(listenerGate) {
                    if(closed || listener!==server || !slots.tryAcquire())socket.close()
                    else {
                        val id=ids.getAndDecrement()
                        if(id>=0){slots.release();socket.close()}
                        else {
                            socket.tcpNoDelay=true
                            val stream=Stream(id,socket);streams[id]=stream
                            workers.submit {pump(id,stream,true)}
                        }
                    }
                }
            }
        }
    }
    @Synchronized fun open(id:Int,port:Int) {
        if(closed || id>=0 || streams.containsKey(id) || !slots.tryAcquire()) {text(RunnerMessage("relay-closed",streamId=id));return}
        val stream=Stream(id,Socket());streams[id]=stream
        workers.submit {
            try {
                stream.socket.connect(InetSocketAddress("127.0.0.1",port),3000);stream.socket.tcpNoDelay=true
                stream.ready.countDown()
                if(!text(RunnerMessage("relay-opened",streamId=id)))return@submit
                pump(id,stream,false)
            } catch(_:Exception) {} finally {end(id,true)}
        }
    }
    fun ready(id:Int) {streams[id]?.ready?.countDown()}
    fun receive(id:Int,bytes:ByteArray) {
        streams[id]?.writer?.offer(bytes)
    }
    private fun pump(id:Int,stream:Stream,request:Boolean) {
        try {
            if(request && (!text(RunnerMessage("relay-open",streamId=id)) || !stream.ready.await(5,TimeUnit.SECONDS)))return
            stream.socket.soTimeout=60000
            val buffer=ByteArray(64*1024)
            val input=stream.socket.getInputStream()
            while(!closed) {val count=input.read(buffer);if(count<0 || !binary(id,buffer,count))break}
        } catch(_:Exception) {} finally {end(id,true)}
    }
    /** The other side's close follows its data, so what was already accepted is still written; an end on this side has nothing left to say. */
    fun end(id:Int,notify:Boolean=false) {
        val stream=streams.remove(id) ?: return
        stream.ready.countDown()
        if(notify || closed)stream.writer.close("LOCAL_CLOSE") else stream.writer.finish("REMOTE_CLOSE")
        slots.release()
        if(notify)text(RunnerMessage("relay-closed",streamId=id))
    }
    @Synchronized override fun close() {
        if(closed)return
        closed=true
        try {stopListener()}
        finally {streams.keys.toList().forEach {end(it)};workers.shutdownNow()}
    }
    private companion object {const val MAX_BACKLOG=32*1024*1024}
}
