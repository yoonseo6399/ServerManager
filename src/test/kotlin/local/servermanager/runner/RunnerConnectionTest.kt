package local.servermanager

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.io.path.*
import kotlin.test.*

/** One connection carries every server of a computer, so trouble with one server or one player must stay with that server or player. */
class RunnerConnectionTest {
    @TempDir lateinit var home:Path
    private val id="55555555-5555-5555-5555-555555555555"
    private val mapper=jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,false)
    private val closing=mutableListOf<AutoCloseable>()
    private val connections=mutableListOf<Thread>()
    private val agents=mutableListOf<RunnerAgent>()
    /** Losing the connection makes the agent write its log once more. That must be over before JUnit deletes the folder. */
    @AfterEach fun cleanup() {
        closing.reversed().forEach {runCatching {it.close()}}
        connections.forEach {it.join(5000)}
        agents.forEach {agent->
            agent.read<DirectRelayRunnerRole>("directRelay").close()
            agent.read<java.util.concurrent.ExecutorService>("workers").let {it.shutdown();it.awaitTermination(5,TimeUnit.SECONDS)}
        }
    }
    private fun <T:AutoCloseable> T.track():T{closing.add(this);return this}
    private fun await(message:String,seconds:Long=8,condition:()->Boolean){val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds);while(!condition()){assertTrue(System.nanoTime()<end,message);Thread.sleep(20)}}
    private fun field(name:String)=RunnerAgent::class.java.getDeclaredField(name).also {it.isAccessible=true}
    @Suppress("UNCHECKED_CAST") private fun <T> RunnerAgent.read(name:String)=field(name).get(this) as T
    private val key by lazy {Base64.getUrlEncoder().withoutPadding().encodeToString(KeyPairGenerator.getInstance("Ed25519").generateKeyPair().private.encoded)}
    private fun agent(url:String,home:Path=this.home)=RunnerAgent(home,RunnerIdentity(url,"device","fixture",key,"MAC")).also {agents.add(it)}

    /**
     * A manager that starts again uses its old port. A process that the agent starts in that moment (it asks every Java for its version)
     * has a copy of the listener that was just closed, and gives it up some milliseconds later.
     */
    private fun listener(port:Int):ServerSocket {
        val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
        while(true)try {return ServerSocket(port,1,InetAddress.getLoopbackAddress())} catch(e:BindException){if(System.nanoTime()>end)throw e;Thread.sleep(5)}
    }

    /** The manager's end of the connection, reduced to what the tests need. */
    private inner class Manager(port:Int=0):AutoCloseable {
        private val server=listener(port);val port=server.localPort
        val url="ws://127.0.0.1:${server.localPort}"
        val received=CopyOnWriteArrayList<RunnerMessage>()
        val ended=CountDownLatch(1)
        @Volatile var reading=true
        @Volatile var answering=true
        @Volatile private var socket:Socket?=null
        init {thread(isDaemon=true,name="fixture-manager") {try {serve()} catch(_:Exception) {} finally {ended.countDown()}}}
        private fun serve() {
            val client=server.accept();val input=DataInputStream(client.getInputStream().buffered());var secret=""
            while(true) {
                val line=buildString {while(true){val c=input.readUnsignedByte();if(c==10)break;if(c!=13)append(c.toChar())}}
                if(line.isEmpty())break
                if(line.startsWith("Sec-WebSocket-Key:",true))secret=line.substringAfter(':').trim()
            }
            val accept=Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((secret+"258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
            client.getOutputStream().write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
            socket=client
            val text=ByteArrayOutputStream()
            while(true) {
                while(!reading)Thread.sleep(10)
                val head=input.readUnsignedByte();val size=input.readUnsignedByte() and 127
                val length=when(size){126->input.readUnsignedShort();127->input.readLong().toInt();else->size}
                val mask=ByteArray(4).also(input::readFully);val body=ByteArray(length).also(input::readFully)
                for(i in body.indices)body[i]=(body[i].toInt() xor mask[i%4].toInt()).toByte()
                if(head and 15==8)return
                if(head and 15>1)continue
                text.write(body);if(head and 128==0)continue
                val message=mapper.readValue<RunnerMessage>(text.toByteArray());text.reset();received.add(message)
                if(message.type=="heartbeat" && answering)send(RunnerMessage("heartbeat-ack"))
            }
        }
        fun send(message:RunnerMessage)=frame(129,mapper.writeValueAsBytes(message))
        @Synchronized fun frame(head:Int,body:ByteArray) {
            val frame=ByteArrayOutputStream()
            frame.write(head);if(body.size<126)frame.write(body.size) else {frame.write(126);frame.write(body.size shr 8);frame.write(body.size and 255)}
            frame.write(body);socket!!.getOutputStream().write(frame.toByteArray())
        }
        fun connected()=socket!=null
        override fun close(){runCatching {socket?.close()};server.close()}
    }
    /** Runs the agent's connection the way its main loop does and keeps how it ended. */
    private inner class Connection(agent:RunnerAgent) {
        val failure=AtomicReference<Throwable?>()
        private val worker=thread(isDaemon=true){try {agent.connectLoop()} catch(e:Throwable){failure.set(e)}}.also {connections.add(it)}
        fun open()=worker.isAlive
    }

    @Test @Timeout(30) fun `a damaged stopped copy of one server does not end the connection for the others`() {
        val copy=home.resolve("instances/$id/stopped-snapshots/${"%019d".format(1)}-$id").createDirectories()
        copy.resolve("server").createDirectory().resolve("world.dat").writeText("kept")
        copy.resolve("ready.json").writeText("") // What a power failure right after the copy leaves behind.
        home.resolve("instances/$id/instance.json").writeText(mapper.writeValueAsString(Instance(id,"damaged",loaderVersion="21.1.249",port=25565,memoryMb=512,javaPath="java",runnerId="device",fileSyncEnabled=true)))
        val manager=Manager().track();val agent=agent(manager.url)
        // Already known from an earlier connection, so the first pass looks for files to hand over.
        field("sessionToken").set(agent,"fixture-session")
        val connection=Connection(agent)
        await("connected"){manager.connected() || !connection.open()}
        manager.send(RunnerMessage("session",token="fixture-session"))
        await("the damaged copy is reported for its own server: ${connection.failure.get()}"){manager.received.any {it.type=="log" && it.instanceId==id && it.detail?.contains("정보 파일이 손상")==true}}
        await("capabilities of the session"){manager.received.any {it.type=="llm-context-capability"}}
        assertTrue(connection.open(),"connection ended: ${connection.failure.get()}");assertEquals(1,manager.ended.count)
        assertEquals("kept",copy.resolve("server/world.dat").readText())
    }

    @Test @Timeout(30) fun `a manager that no longer answers is noticed and every waiting sender is released`() {
        val manager=Manager().track();val agent=agent(manager.url);val connection=Connection(agent)
        await("connected"){manager.connected()}
        await("first answer"){agent.read<Boolean>("heartbeatAnswered") && agent.read<Long?>("unansweredSince")==null}
        assertFalse(agent.dropSilentConnection(0),"an answered heartbeat is not silence")
        // Like a computer that woke up elsewhere: nothing is read or answered any more, and nobody closed the connection.
        manager.answering=false;manager.reading=false
        val send=RunnerAgent::class.java.getDeclaredMethod("send",RunnerMessage::class.java).also {it.isAccessible=true}
        val sent=java.util.concurrent.atomic.AtomicLong();val done=CountDownLatch(1)
        thread(isDaemon=true){while(send.invoke(agent,RunnerMessage("log",id,"output",detail="x".repeat(4096)))==true)sent.incrementAndGet();done.countDown()}
        var last=-1L;await("a console reader is stuck in its send",20){Thread.sleep(400);val now=sent.get();(now==last && now>0).also {last=now}}
        field("unansweredSince").set(agent,System.nanoTime()-TimeUnit.SECONDS.toNanos(30))
        assertFalse(agent.dropSilentConnection(),"half a minute may still be a slow network");assertTrue(connection.open())
        field("unansweredSince").set(agent,System.nanoTime()-TimeUnit.SECONDS.toNanos(46))
        assertTrue(agent.dropSilentConnection())
        assertTrue(done.await(3,TimeUnit.SECONDS),"the stuck sender must return")
        await("the connection is given up so that a new one can be made",3){!connection.open()}
        assertNull(connection.failure.get());assertFalse(agent.dropSilentConnection(0),"no connection is left to drop")
    }

    @Test @Timeout(30) fun `a message cut off by a lost connection does not spoil the first one of the next connection`() {
        // The first piece of a long text and of a long binary message. The rest never arrives.
        for((head,buffer) in listOf(1 to "textBuffer",2 to "binaryBuffer")) {
            val first=Manager().track();val agent=agent(first.url,home.resolve(buffer));val connection=Connection(agent);await("connected"){first.connected()}
            fun size()=agent.read<Any>(buffer).let {if(it is StringBuilder)it.length else (it as ByteArrayOutputStream).size()}
            first.frame(head,ByteArray(2000){'x'.code.toByte()});await("a piece has arrived"){size()==2000}
            first.close();await("the connection has ended"){!connection.open()}
            val second=Manager(first.port).track();Connection(agent);await("connected again"){second.connected()}
            second.send(RunnerMessage("session",token="next"));await("the session is set up"){second.received.any {it.type=="workspace-capability"}}
            assertEquals(0,size())
        }
    }

    @Test @Timeout(30) fun `a lost connection takes its unfinished upload and its unanswered requests with it`() {
        val base=home.resolve("instances/$id/server").createDirectories();val kept=base.resolve("kept.txt").also {it.writeText("kept")};val history=home.resolve("instances/$id/file-history")
        val manager=Manager().track();val agent=agent(manager.url);val connection=Connection(agent);await("connected"){manager.connected()}
        val config=Instance(id,"fixture",loaderVersion="21.1.249",port=25565,memoryMb=512,javaPath="java",runnerId="device",fileSyncEnabled=false)
        fun ask(token:String,op:String,path:String="")=manager.send(RunnerMessage("workspace",id,token=token,detail=mapper.writeValueAsString(WorkspaceRequest(op,config,path))))
        fun answered(token:String)=manager.received.any {it.type=="workspace-result" && it.token==token && it.state=="OK"}
        ask("begin","WRITE_BEGIN","world.zip");await("the upload has begun"){answered("begin")}
        val workspace=agent.read<ConcurrentHashMap<String,RunnerWorkspace>>("workspaces").getValue(id)
        assertTrue(workspace.busy(),"a server is not started while one of its files arrives");assertEquals(1,history.listDirectoryEntries(".remote-upload-*").size)
        synchronized(agent.read<ConcurrentHashMap<String,Any>>("operationLocks").computeIfAbsent(id){Any()}) {
            ask("delete","DELETE","kept.txt");ask("list","LIST");await("reads do not wait"){answered("list")}
            manager.close();await("the connection has ended"){!connection.open()}
        }
        assertFalse(workspace.busy(),"nobody can continue this upload, so it must not hold up the server");assertTrue(history.listDirectoryEntries(".remote-upload-*").isEmpty())
        Thread.sleep(300);assertEquals("kept",kept.readText(),"the manager has reported this request as failed")
    }

    @Test fun `a request the manager gave up is neither carried out nor answered`() {
        val agent=agent("https://localhost:1");val socket=mock(WebSocket::class.java);val sent=CopyOnWriteArrayList<RunnerMessage>()
        doAnswer {sent.add(mapper.readValue(it.arguments[0].toString()));CompletableFuture.completedFuture(socket)}.`when`(socket).sendText(any(CharSequence::class.java),anyBoolean())
        agent.read<AtomicReference<WebSocket?>>("connection").set(socket);val base=home.resolve("instances/$id/server").createDirectories()
        val config=Instance(id,"fixture",loaderVersion="21.1.249",port=25565,memoryMb=512,javaPath="java",runnerId="device",fileSyncEnabled=false)
        val method=RunnerAgent::class.java.getDeclaredMethod("workspace",String::class.java,String::class.java,String::class.java,Function0::class.java).also {it.isAccessible=true}
        fun ask(op:String,wanted:Boolean,upload:String?=null)=method.invoke(agent,id,op,mapper.writeValueAsString(WorkspaceRequest(op,config,"new",uploadId=upload)),{wanted})
        ask("MKDIR",false);assertFalse(base.resolve("new").exists());assertTrue(sent.isEmpty())
        ask("WRITE_BEGIN",true);val upload=mapper.readTree(sent.single().detail).path("uploadId").asText()
        val workspace=agent.read<ConcurrentHashMap<String,RunnerWorkspace>>("workspaces").getValue(id);assertTrue(workspace.busy())
        ask("WRITE_ABORT",false,upload);assertFalse(workspace.busy(),"giving up an upload is always carried out")
        ask("MKDIR",true);assertTrue(base.resolve("new").isDirectory())
    }

    @Test @Timeout(30) fun `a manager from before the heartbeat answer is not mistaken for a silent one`() {
        val manager=Manager().track();manager.answering=false;val agent=agent(manager.url);val connection=Connection(agent)
        await("heartbeat"){manager.received.any {it.type=="heartbeat"}}
        field("unansweredSince").set(agent,System.nanoTime()-TimeUnit.HOURS.toNanos(1))
        assertFalse(agent.dropSilentConnection());assertTrue(connection.open())
    }

    @Test @Timeout(30) fun `a game that stopped reading holds up neither other players nor its own forced stop`() {
        val agent=agent("https://localhost:1");val socket=mock(WebSocket::class.java);val sent=CopyOnWriteArrayList<RunnerMessage>()
        doAnswer {sent.add(mapper.readValue(it.arguments[0].toString()));CompletableFuture.completedFuture(socket)}.`when`(socket).sendText(any(CharSequence::class.java),anyBoolean())
        doAnswer {CompletableFuture.completedFuture(socket)}.`when`(socket).sendBinary(any(ByteBuffer::class.java),anyBoolean())
        agent.read<AtomicReference<WebSocket?>>("connection").set(socket)
        val stuck=ServerSocket(0,5,InetAddress.getLoopbackAddress()).track();val fine=ServerSocket(0,5,InetAddress.getLoopbackAddress()).track()
        val process=mock(Process::class.java);`when`(process.isAlive).thenReturn(true);`when`(process.pid()).thenReturn(77L);`when`(process.destroyForcibly()).thenReturn(process)
        doAnswer {java.util.stream.Stream.empty<ProcessHandle>()}.`when`(process).descendants()
        listOf("stuck" to stuck,"fine" to fine).forEach {(name,server)->
            agent.read<ConcurrentHashMap<String,Process>>("processes")[name]=process
            agent.read<MutableMap<String,Instance>>("configs")[name]=Instance(name,name,loaderVersion="21.1.249",port=server.localPort,memoryMb=512,javaPath="java",runnerId="device")
            agent.read<MutableSet<String>>("ready").add(name)
        }
        fun request(message:RunnerMessage)=agent.onText(socket,mapper.writeValueAsString(message),true)
        fun data(stream:Int,bytes:ByteArray)=agent.onBinary(socket,ByteBuffer.allocate(4+bytes.size).putInt(stream).put(bytes).flip(),true)
        request(RunnerMessage("open",instanceId="stuck",streamId=1));stuck.accept().track()
        request(RunnerMessage("open",instanceId="fine",streamId=2));val player=fine.accept().track()
        await("both games are connected"){sent.count {it.type=="opened"}==2}
        val finished=CountDownLatch(1)
        thread(isDaemon=true) {
            repeat(256){data(1,ByteArray(64*1024))} // 16 MiB for a game that takes none of it.
            data(2,"hello".toByteArray());request(RunnerMessage("force-stop",instanceId="stuck",pid=77));finished.countDown()
        }
        assertTrue(finished.await(8,TimeUnit.SECONDS),"the listener waits for the stuck game")
        player.soTimeout=3000;assertEquals("hello",String(player.getInputStream().readNBytes(5)));verify(process).destroyForcibly()
        // What was already accepted still reaches the game when the player leaves right after it.
        data(2,"bye".toByteArray());request(RunnerMessage("close",instanceId="fine",streamId=2))
        assertEquals("bye",String(player.getInputStream().readAllBytes()))
    }
}
