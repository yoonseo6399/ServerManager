package local.servermanager

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PrintWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.withLock
import kotlin.io.path.*

/**
 * Resident game host. It owns the Minecraft processes (and their stdin/stdout) so the replaceable control layer
 * (runner agent or desktop manager) can restart, update or crash without touching a game.
 *
 * Wire format: newline-delimited JSON over a loopback socket. The first message is a server challenge; the client
 * proves possession of the local secret (HMAC) before any command is processed. Exactly one controller may be attached.
 */
object GameHostProtocol {
    const val VERSION=1
    /** Oldest controller protocol this host still serves. Raising it forces the "wait for idle" path for host updates. */
    const val MIN_COMPATIBLE=1
    const val MAX_LINE=256*1024
    /** Command and capability name. Only hosts that can send a real normal termination signal announce it. */
    const val TERMINATE="terminate"
    fun hmac(secret:ByteArray,vararg parts:ByteArray):ByteArray=Mac.getInstance("HmacSHA256").run {init(SecretKeySpec(secret,"HmacSHA256"));parts.forEach(::update);doFinal()}
}

data class ReplacementState(val ready:Boolean,val state:String,val streams:Int)
data class HostEndpoint(val port:Int,val secret:String,val pid:Long,val version:String,val protocol:Int,val minCompatible:Int,val startMillis:Long=0)
data class HostInstanceStatus(val id:String,val pid:Long,val startMillis:Long,val alive:Boolean,val exitCode:Int?,val exitAcked:Boolean,val lastSeq:Long,val managed:Boolean,val reason:String?=null,val ready:Boolean=false)
private data class PersistedInstance(val id:String,val pid:Long,val startMillis:Long,val exitCode:Int?=null,val exitAcked:Boolean=false)
private data class PersistedHost(val instances:List<PersistedInstance> =emptyList())

class GameHostService(private val home:Path,private val version:String,private val ringSize:Int=5000,private val pingMillis:Long=5000,private val leaseMillis:Long=15000,
        private val protocol:Int=GameHostProtocol.VERSION,private val minCompatible:Int=GameHostProtocol.MIN_COMPATIBLE,
        private val replacementLeaseMillis:Long=120_000,private val normalTermination:Boolean=ProcessHandle.current().supportsNormalTermination()):AutoCloseable {
    private val mapper=jacksonObjectMapper()
    private val dir=home.resolve("host")
    private val endpointFile=dir.resolve("endpoint.json")
    private val stateFile=dir.resolve("state.json")
    private val random=SecureRandom()
    private val secret=ByteArray(32).also(random::nextBytes)
    private val io=Executors.newCachedThreadPool {r->Thread(r,"game-host-io").apply {isDaemon=true}}
    private lateinit var lockChannel:FileChannel
    private var lock:FileLock?=null
    private lateinit var server:ServerSocket
    @Volatile private var closed=false

    private inner class Game(val id:String,val process:Process?,val pid:Long,val startMillis:Long) {
        val ring=java.util.ArrayDeque<Pair<Long,String>>();val seq=AtomicLong()
        @Volatile var exitCode:Int?=null;@Volatile var exitAcked=false;@Volatile var ready=false
        val seenCommands=object:LinkedHashMap<String,Boolean>(){override fun removeEldestEntry(e:MutableMap.MutableEntry<String,Boolean>)=size>1000}
        val managed get()=process!=null
        @Volatile var stopping=false;@Volatile var stopRequested=false;@Volatile var port:Int?=null
        fun alive()=if(process!=null)process.isAlive else ProcessHandle.of(pid).map {it.isAlive && it.info().startInstant().map {s->s.toEpochMilli()}.orElse(-1)==startMillis}.orElse(false)
    }
    private val games=ConcurrentHashMap<String,Game>()
    private var controller:Controller?=null
    private val relayInbox=java.util.concurrent.atomic.AtomicReference<((JsonNode)->Unit)?>(null)
    /** Extension point: the host also owns relay sockets. The relay role hands outbound control messages here. */
    @Volatile var relayHandler:((String)->Unit)?=null
    @Volatile var onRelayMessage:((String)->Unit)?=null

    private inner class Controller(val socket:Socket,val id:String) {
        private val outbox=LinkedBlockingQueue<String>(ringSize*2+2000)
        @Volatile private var ended=false
        /** Monotonic, so a computer waking from sleep does not find every lease expired. */
        @Volatile var lastPong=System.nanoTime()
        fun leaseExpired()=System.nanoTime()-lastPong>TimeUnit.MILLISECONDS.toNanos(leaseMillis)
        /**
         * Never waits for the controller. The callers drain a game's output or check leases, so a controller that stopped reading
         * would otherwise freeze the game itself. It is dropped instead and can attach again; the ring still has its lines.
         */
        fun send(node:Map<String,Any?>):Boolean {
            if(ended)return false
            if(outbox.offer(mapper.writeValueAsString(node)))return true
            close();return false
        }
        fun writeLoop() {
            try {
                val out=socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
                while(!ended) {
                    var next:String?=outbox.poll(1,TimeUnit.SECONDS) ?: continue
                    while(next!=null){out.write(next);out.write("\n");next=outbox.poll()}
                    out.flush()
                }
            } catch(_:Exception) {} finally {close()}
        }
        fun close(){ended=true;outbox.clear();runCatching {socket.close()}}
    }

    fun port():Int=server.localPort
    fun endpoint()=HostEndpoint(server.localPort,Base64.getUrlEncoder().withoutPadding().encodeToString(secret),ProcessHandle.current().pid(),version,protocol,minCompatible,ProcessHandle.current().info().startInstant().map {it.toEpochMilli()}.orElse(0))

    /** Returns false when another resident host already owns [home]; never starts a second host. */
    fun start():Boolean {
        dir.createDirectories();runCatching {Files.setPosixFilePermissions(dir,PosixFilePermissions.fromString("rwx------"))}
        lockChannel=FileChannel.open(dir.resolve("service.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE)
        lock=try {lockChannel.tryLock()} catch(_:java.nio.channels.OverlappingFileLockException){null} // same-JVM duplicate; another process yields null
        if(lock==null){lockChannel.close();return false}
        recoverState()
        server=ServerSocket();server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"),0),8)
        writeEndpoint()
        io.submit {acceptLoop()}
        io.submit {pingLoop()}
        return true
    }
    private fun writeEndpoint() {
        val tmp=Files.createTempFile(dir,".endpoint-",".tmp")
        try {
            tmp.writeBytes(mapper.writeValueAsBytes(endpoint()))
            runCatching {Files.setPosixFilePermissions(tmp,PosixFilePermissions.fromString("rw-------"))}
            Files.move(tmp,endpointFile,ATOMIC_MOVE,REPLACE_EXISTING)
        } finally {tmp.deleteIfExists()}
    }
    /** After a host restart the previous Process handles are gone. A still-alive game is reported as unmanaged and never duplicated. */
    private fun recoverState() {
        val persisted=runCatching {mapper.readValue(stateFile.readText(),PersistedHost::class.java)}.getOrNull() ?: return
        persisted.instances.forEach {p->
            val game=Game(p.id,null,p.pid,p.startMillis).also {g->g.exitCode=p.exitCode;g.exitAcked=p.exitAcked}
            if(p.exitCode!=null || game.alive())games[p.id]=game
        }
        persist()
    }
    @Synchronized private fun persist() {
        val body=PersistedHost(games.values.map {PersistedInstance(it.id,it.pid,it.startMillis,it.exitCode,it.exitAcked)})
        val tmp=Files.createTempFile(dir,".state-",".tmp")
        try {tmp.writeBytes(mapper.writeValueAsBytes(body));Files.move(tmp,stateFile,ATOMIC_MOVE,REPLACE_EXISTING)} finally {tmp.deleteIfExists()}
    }
    private fun acceptLoop() {
        while(true) {
            val socket=server.nextConnection {!closed} ?: break
            io.submit {serve(socket)}
        }
    }
    @Volatile private var relayRole:DirectRelayRunnerRole?=null
    /**
     * The direct relay (hub and agent tunnels) lives here so established player connections survive control-layer updates.
     * Control messages travel through whichever controller is attached; without one, new tickets cannot be fetched
     * but existing tunnels keep carrying traffic.
     */
    @Synchronized private fun relay():DirectRelayRunnerRole=relayRole ?: DirectRelayRunnerRole(home,
        {message->controller?.send(mapOf("t" to "relay","body" to mapper.writeValueAsString(message))) ?: false},
        {id->games[id]?.takeIf {it.alive() && it.ready && !it.stopping}?.port},
        {id->games[id]?.let {it.alive() && it.ready && !it.stopping}==true},diagnosticName="relay-host").also {
        relayRole=it
        io.submit {while(!closed){try {Thread.sleep(1000)} catch(_:InterruptedException){break};runCatching {it.tick()}}}
    }
    private fun pingLoop() {
        while(!closed) {
            try {Thread.sleep(pingMillis)} catch(_:InterruptedException){return}
            runCatching {expireReplacement()}
            val c=controller ?: continue
            if(c.leaseExpired()){c.close();continue}
            c.send(mapOf("t" to "ping"))
        }
    }
    private fun readLine(reader:BufferedReader):String? {
        val sb=StringBuilder()
        while(true) {
            val ch=reader.read();if(ch<0)return if(sb.isEmpty())null else sb.toString()
            if(ch=='\n'.code)return sb.toString()
            if(sb.length>=GameHostProtocol.MAX_LINE)throw java.io.IOException("line too long")
            sb.append(ch.toChar())
        }
    }
    private fun serve(socket:Socket) {
        var me:Controller?=null
        try {
            socket.soTimeout=10000;socket.tcpNoDelay=true
            val reader=BufferedReader(InputStreamReader(socket.getInputStream(),Charsets.UTF_8))
            val writer=PrintWriter(socket.getOutputStream().bufferedWriter(Charsets.UTF_8),false)
            fun raw(map:Map<String,Any?>){synchronized(writer){writer.println(mapper.writeValueAsString(map));writer.flush()}}
            val nonce=ByteArray(24).also(random::nextBytes)
            raw(mapOf("t" to "challenge","nonce" to Base64.getEncoder().encodeToString(nonce),"protocol" to protocol,"minCompatible" to minCompatible,"version" to version,"pid" to ProcessHandle.current().pid()))
            val hello=mapper.readTree(readLine(reader) ?: return)
            val proof=runCatching {Base64.getDecoder().decode(hello.path("proof").asText())}.getOrNull() ?: ByteArray(0)
            // Authenticate before revealing anything else; a wrong proof gets a generic refusal.
            if(hello.path("t").asText()!="hello" || !MessageDigest.isEqual(proof,GameHostProtocol.hmac(secret,"gh-hello".toByteArray(),nonce))){raw(mapOf("t" to "reject","reason" to "AUTH_FAILED"));return}
            val clientProtocol=hello.path("protocol").asInt(0);val clientMin=hello.path("minHost").asInt(1)
            if(clientProtocol<minCompatible || clientMin>protocol){raw(mapOf("t" to "reject","reason" to "PROTOCOL_INCOMPATIBLE","protocol" to protocol,"minCompatible" to minCompatible));return}
            val controllerId=hello.path("controller").asText("").take(64)
            synchronized(this) {
                val existing=controller
                if(existing!=null && !existing.socket.isClosed && !existing.leaseExpired()){raw(mapOf("t" to "reject","reason" to "CONTROLLER_ACTIVE"));return}
                existing?.close()
                // From here on only the controller's own queue writes. The greeting is its first entry: a game may print at any moment.
                // One that ends meanwhile is in the greeting or reported after it: pump() takes this lock, in persist(), before it reports an end.
                me=Controller(socket,controllerId).also {next->
                    next.send(mapOf("t" to "welcome","protocol" to protocol,"version" to version,"pid" to ProcessHandle.current().pid(),"java" to System.getProperty("java.runtime.version"),"caps" to capabilities(),"instances" to statuses()))
                    controller=next;io.execute {next.writeLoop()}
                }
            }
            val c=me!!;socket.soTimeout=0
            while(!closed) {
                val line=readLine(reader) ?: break
                c.lastPong=System.nanoTime()
                val msg=mapper.readTree(line)
                handle(c,msg)
            }
        } catch(_:Exception) {} finally {
            me?.let {m->synchronized(this){if(controller===m)controller=null};m.close()}
            runCatching {socket.close()}
        }
    }
    private fun capabilities()=listOf("replace-drain","udp-port-reservations","exact-exit-ack")+(if(normalTermination)listOf(GameHostProtocol.TERMINATE) else emptyList())
    fun statuses():List<HostInstanceStatus> =games.values.sortedBy {it.id}.map {
        HostInstanceStatus(it.id,it.pid,it.startMillis,it.alive(),it.exitCode,it.exitAcked,it.seq.get(),it.managed,if(!it.managed && it.alive())"ORPHAN_ALIVE_NOT_CONTROLLABLE" else null,it.ready)
    }
    fun anyAlive()=games.values.any {it.alive()}
    fun controllerAttached()=controller?.socket?.isClosed==false

    @Volatile private var replacementPrepared=false
    @Volatile private var replacementSince=0L
    /**
     * Starts blocking new work for a host replacement. Refused while any game is alive; the check and the flag are one step under
     * the same lock a game start uses, so a start can never slip in between. New relay players are stopped, established ones drain.
     */
    private fun beginReplacement():Boolean {
        synchronized(games) {
            if(anyAlive())return false
            if(!replacementPrepared){replacementPrepared=true;replacementSince=System.currentTimeMillis()}
        }
        relayRole?.pauseNewWork()
        return true
    }
    private fun cancelReplacement() {
        synchronized(games){replacementPrepared=false;replacementSince=0}
        relayRole?.resumeNewWork()
    }
    /** A controller that vanished mid-replacement must not leave the relay closed and starts refused forever. */
    private fun expireReplacement() {
        if(replacementPrepared && System.currentTimeMillis()-replacementSince>replacementLeaseMillis)cancelReplacement()
    }
    @Synchronized private fun handle(c:Controller,m:JsonNode) {
        val req=m.path("req").asText("")
        fun ok(extra:Map<String,Any?> =emptyMap()){c.send(mapOf("t" to "ok","req" to req)+extra)}
        fun fail(reason:String,extra:Map<String,Any?> =emptyMap()){c.send(mapOf("t" to "error","req" to req,"reason" to reason)+extra)}
        when(m.path("t").asText()) {
            "pong" -> {}
            "status" -> ok(mapOf("instances" to statuses()))
            "udp-port-reservations" -> ok(mapOf("ports" to relay().reservedUdpPorts()))
            "start" -> if(replacementPrepared)fail("HOST_REPLACEMENT_PENDING") else start(c,m,::ok,::fail)
            "attach" -> {
                val id=m.path("id").asText();val after=m.path("afterSeq").asLong(0)
                val game=games[id] ?: return fail("NO_SUCH_INSTANCE")
                val replay:List<Pair<Long,String>>;val first:Long
                synchronized(game.ring){replay=game.ring.filter {it.first>after};first=game.ring.firstOrNull()?.first ?: (game.seq.get()+1)}
                val gap=if(after+1<first && game.seq.get()>after)mapOf("gapFrom" to after+1,"gapTo" to first-1) else emptyMap()
                ok(mapOf("pid" to game.pid,"startMillis" to game.startMillis,"alive" to game.alive(),"exitCode" to game.exitCode,"lastSeq" to game.seq.get(),"ready" to game.ready)+gap)
                replay.forEach {(s,l)->c.send(mapOf("t" to "console","id" to id,"seq" to s,"line" to l.take(8192),"replay" to true))}
                c.send(mapOf("t" to "attached","id" to id,"lastSeq" to game.seq.get()))
            }
            "stdin" -> {
                val game=games[m.path("id").asText()] ?: return fail("NO_SUCH_INSTANCE")
                val expect=m.path("expectPid").asLong(0)
                if(expect!=0L && expect!=game.pid)return fail("WRONG_PROCESS")
                val cmd=m.path("cmdId").asText("");val line=m.path("line").asText()
                if(line.isBlank() || line.length>4096 || line.contains('\n') || line.contains('\r'))return fail("BAD_COMMAND")
                if(game.process==null || !game.process.isAlive)return fail(if(game.alive())"NOT_CONTROLLABLE" else "NOT_RUNNING")
                if(line.trim()=="stop")game.stopRequested=true
                if(cmd.isNotEmpty()) synchronized(game.seenCommands){if(game.seenCommands.put(cmd,true)!=null)return ok(mapOf("duplicate" to true))}
                runCatching {synchronized(game.process){game.process.outputStream.write((line+"\n").toByteArray());game.process.outputStream.flush()}}.onFailure {return fail("WRITE_FAILED")}
                ok()
            }
            "stop","kill" -> {
                val game=games[m.path("id").asText()] ?: return fail("NO_SUCH_INSTANCE")
                val expect=m.path("expectPid").asLong(0)
                if(expect<=0 || expect!=game.pid)return fail("WRONG_PROCESS")
                val p=game.process ?: return fail("NOT_CONTROLLABLE")
                if(!p.isAlive)return fail("NOT_RUNNING")
                game.stopping=true;game.stopRequested=true
                if(m.path("t").asText()=="stop")runCatching {synchronized(p){p.outputStream.write("stop\n".toByteArray());p.outputStream.flush()}}
                else {p.descendants().use {s->s.forEach {runCatching {it.destroyForcibly()}}};p.destroyForcibly()}
                ok()
            }
            // Ends only the child this host started, and only after a stop was delivered to it. Its Process handle cannot point to a reused PID.
            GameHostProtocol.TERMINATE -> {
                val game=games[m.path("id").asText()] ?: return fail("NO_SUCH_INSTANCE")
                if(m.path("expectPid").asLong(0)!=game.pid || m.path("expectStart").asLong(-1)!=game.startMillis)return fail("WRONG_PROCESS")
                val p=game.process ?: return fail("NOT_CONTROLLABLE")
                if(!normalTermination || !p.supportsNormalTermination())return fail("UNSUPPORTED")
                if(!p.isAlive)return fail("NOT_RUNNING")
                if(!game.stopRequested)return fail("STOP_NOT_REQUESTED")
                game.stopping=true;p.destroy();ok()
            }
            "ack-exit" -> {
                val game=games[m.path("id").asText()] ?: return ok()
                if(game.pid!=m.path("pid").asLong() || game.alive() || game.exitCode==null && game.managed)return fail("NOT_EXITED")
                if(m.has("startMillis") && (m.path("startMillis").asLong()!=game.startMillis || game.exitCode==null || m.path("exitCode").asInt(Int.MIN_VALUE)!=game.exitCode))return fail("WRONG_PROCESS")
                game.exitAcked=true;games.remove(game.id,game);persist();ok()
            }
            "prepare-replacement" -> {
                // Idempotent: the controller polls until established relay streams have drained. Nothing is ever cut to make progress.
                if(!beginReplacement())return fail("GAME_RUNNING")
                val streams=relayRole?.streamTotal() ?: 0
                if(streams>0)return ok(mapOf("prepared" to false,"state" to "DRAINING","streams" to streams))
                // Nothing was running when the flag went up and nothing new can start; a final look closes the remaining window.
                if(anyAlive()){cancelReplacement();return fail("GAME_RUNNING")}
                ok(mapOf("prepared" to true,"state" to "READY","streams" to 0))
            }
            "cancel-replacement" -> {cancelReplacement();ok()}
            "relay" -> {
                if(replacementPrepared)return fail("HOST_REPLACEMENT_PENDING")
                val message=runCatching {mapper.readValue(m.path("body").asText(),RunnerMessage::class.java)}.getOrNull() ?: return
                relay().onMessage(message)
            }
            "relay-session" -> if(replacementPrepared)fail("HOST_REPLACEMENT_PENDING") else relay().onSession()
            "relay-busy" -> ok(mapOf("busy" to (relayRole?.busy()==true)))
            "prepare-direct-sable" -> {
                if(replacementPrepared)return fail("HOST_REPLACEMENT_PENDING")
                val instance=runCatching {mapper.treeToValue(m.path("instance"),Instance::class.java)}.getOrNull() ?: return fail("BAD_REQUEST")
                val directory=runCatching {Path.of(m.path("directory").asText())}.getOrNull() ?: return fail("BAD_REQUEST")
                if(!instance.id.matches(Regex("[A-Za-z0-9-]{1,64}")) || !directory.isDirectory())return fail("BAD_REQUEST")
                ok(mapOf("environment" to relay().prepareSable(instance,directory)))
            }
            else -> fail("UNKNOWN_COMMAND")
        }
    }
    private fun start(c:Controller,m:JsonNode,ok:(Map<String,Any?>)->Unit,fail:(String,Map<String,Any?>)->Unit) {
        val id=m.path("id").asText()
        if(!id.matches(Regex("[A-Za-z0-9-]{1,64}")))return fail("BAD_ID",emptyMap())
        val command=m.path("command").map {it.asText()};val directory=Path.of(m.path("dir").asText())
        if(command.isEmpty() || !directory.isDirectory())return fail("BAD_REQUEST",emptyMap())
        val game=synchronized(games) {
            if(replacementPrepared)return fail("HOST_REPLACEMENT_PENDING",emptyMap())
            val existing=games[id]
            if(existing!=null) {
                // Never start a second process for the same server.
                if(existing.alive())return ok(mapOf("duplicate" to true,"pid" to existing.pid,"startMillis" to existing.startMillis,"managed" to existing.managed))
                if(!existing.exitAcked)return fail("EXIT_UNACKED",mapOf("pid" to existing.pid,"exitCode" to existing.exitCode))
                games.remove(id)
            }
            try {relay().prepareVoicechat(id,directory)} catch(e:Exception){return fail("VOICECHAT_CONFIG_FAILED",mapOf("detail" to (e.message ?: "음성 설정 실패").take(200)))}
            val builder=ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true)
            val env=m.path("env");if(env.isObject)builder.environment().apply {clear();env.fields().forEach {(k,v)->put(k,v.asText())}}
            val process=try {builder.start()} catch(e:Exception) {
                val text=e.message ?: e.javaClass.simpleName
                return fail("START_FAILED",mapOf("detail" to if("spawn helper" in text)"새 설치가 상주 서비스의 Java를 바꿔 프로그램을 시작할 수 없습니다. 실행 중인 서버를 모두 종료한 뒤 다시 시작하세요" else text.take(300)))
            }
            val started=process.toHandle().info().startInstant().map {it.toEpochMilli()}.orElse(System.currentTimeMillis())
            Game(id,process,process.pid(),started).also {it.port=m.path("port").takeIf {p->p.isInt}?.asInt();games[id]=it}
        }
        persist()
        ok(mapOf("pid" to game.pid,"startMillis" to game.startMillis,"duplicate" to false))
        io.submit {pump(game)}
    }
    private fun pump(game:Game) {
        val process=game.process!!
        try {
            BufferedReader(InputStreamReader(process.inputStream,Charsets.UTF_8)).useLines {lines->lines.forEach {line->
                val s=game.seq.incrementAndGet()
                if(!game.ready && line.contains("Done (") && line.contains("For help"))game.ready=true
                synchronized(game.ring){game.ring.addLast(s to line);while(game.ring.size>ringSize)game.ring.removeFirst()}
                controller?.send(mapOf("t" to "console","id" to game.id,"seq" to s,"line" to line.take(8192)))
            }}
        } catch(_:Exception) {}
        val code=runCatching {process.waitFor()}.getOrDefault(-1)
        game.exitCode=code;relayRole?.stopped(game.id);persist()
        controller?.send(mapOf("t" to "exit","id" to game.id,"pid" to game.pid,"code" to code))
    }
    override fun close() {
        closed=true;runCatching {server.close()};controller?.close();runCatching {relayRole?.close()};io.shutdownNow()
        runCatching {lock?.release()};runCatching {lockChannel.close()}
        // Games deliberately keep running: closing the host handle never kills a game.
    }
}

/** Process view of a game owned by the resident host, so existing runner code can treat it like a normal Process. */
class HostedProcess(connection:GameHostClient,val id:String,private val pid:Long,internal val startMillis:Long):Process() {
    /** Replaced after a reconnect to the host, so everyone holding this process keeps its console, commands and exit. */
    @Volatile internal var client=connection
    private val exit=CountDownLatch(1)
    private val console=QueueInputStream()
    @Volatile private var code:Int?=null
    /** True when the game had already finished starting at the moment this controller attached. */
    @Volatile var readyAtAttach=false
    private val stdin=object:OutputStream() {
        private val buffer=java.io.ByteArrayOutputStream()
        override fun write(b:Int){buffer.write(b)}
        override fun flush(){val text=buffer.toString(Charsets.UTF_8).also {buffer.reset()};text.split('\n').filter {it.isNotBlank()}.forEach {client.stdin(id,pid,it)}}
    }
    private val pendingSeqs=java.util.ArrayDeque<Long>()
    /** Highest console sequence the consumer has fully handled (for example written to its log file). */
    @Volatile var writtenSeq=0L;private set
    /** Highest console sequence received from the host; a new connection continues after it. */
    @Volatile internal var fedSeq=0L;private set
    internal fun feed(seq:Long,line:String){fedSeq=seq;synchronized(pendingSeqs){pendingSeqs.addLast(seq)};console.put((line+"\n").toByteArray())}
    /** Call once per line read from [getInputStream], after that line has been persisted. */
    fun markWritten(){synchronized(pendingSeqs){pendingSeqs.pollFirst()?.let {writtenSeq=it}}}
    fun savePosition(file:Path){runCatching {file.parent?.createDirectories();file.writeText(writtenSeq.toString())}}
    @Synchronized internal fun finished(exitCode:Int){if(code!=null)return;code=exitCode;console.finish();exit.countDown()}
    private fun handle()=ProcessHandle.of(pid).orElse(null)
    private fun startOf(handle:ProcessHandle?)=handle?.info()?.startInstant()?.map {it.toEpochMilli()}?.orElse(null)
    /** For a game no host can report on: ends this view once the operating system shows that exact process is gone. */
    internal fun finishIfGone():Boolean {
        if(!isAlive)return true
        val handle=handle()
        if(HostLifecycle.possiblySameProcess(handle?.isAlive==true,startMillis,startOf(handle)))return false
        finished(-1);return true
    }
    override fun getOutputStream():OutputStream=stdin
    override fun getInputStream():InputStream=console
    override fun getErrorStream():InputStream=InputStream.nullInputStream()
    override fun waitFor():Int{exit.await();return code!!}
    override fun waitFor(timeout:Long,unit:TimeUnit):Boolean=exit.await(timeout,unit)
    override fun exitValue():Int=code ?: throw IllegalThreadStateException("process hasn't exited")
    override fun isAlive():Boolean=exit.count>0
    override fun destroy(){client.stop(id,pid)}
    /** Unlike [destroy], which types `stop` again, this asks the host to send the operating system's normal termination signal. */
    fun terminate():StopSignal=client.terminate(id,pid,startMillis)
    /** A restarted host refuses to control games it did not start, and a lost one cannot answer; a forced stop must still work then. */
    override fun destroyForcibly():Process {
        if(client.kill(id,pid).isSuccess || !isAlive)return this
        val handle=handle() ?: return this
        if(startOf(handle)!=startMillis)return this
        handle.descendants().use {children->children.forEach {runCatching {it.destroyForcibly()}}}
        runCatching {handle.destroyForcibly()}
        return this
    }
    override fun pid():Long=pid
    override fun toHandle():ProcessHandle=ProcessHandle.of(pid).orElseThrow()
    override fun info():ProcessHandle.Info=toHandle().info()
}

class GameHostRejected(val reason:String,detail:String=""):java.io.IOException(listOf(reason,detail).filter {it.isNotBlank()}.joinToString(": "))

/** Controller side. A new client attaches after a controller update; it never restarts or duplicates a game. */
class GameHostClient private constructor(private val socket:Socket,private val reader:BufferedReader,private val controllerId:String):AutoCloseable {
    private val mapper=jacksonObjectMapper().configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,false) // a newer host may add fields
    private val writer=PrintWriter(socket.getOutputStream().bufferedWriter(Charsets.UTF_8),false)
    private val pending=ConcurrentHashMap<String,java.util.concurrent.CompletableFuture<JsonNode>>()
    private val processes=ConcurrentHashMap<String,HostedProcess>()
    private val counter=AtomicLong()
    @Volatile var hostVersion="";private set
    @Volatile var hostProtocol=0;private set
    @Volatile var hostPid=0L;private set
    /** The Java the host runs on; hosts older than 0.7.0-beta.67 do not name it. */
    @Volatile var hostJava="";private set
    /** Features of the connected host. Hosts older than the drain protocol send none. */
    @Volatile var hostCaps:Set<String> =emptySet();private set
    @Volatile var initial:List<HostInstanceStatus> =emptyList();private set
    /** An older host lacks later fixes, and one whose Java was replaced by an installation cannot start any program. */
    fun outdated(version:String)=hostVersion!=version || hostJava.isNotEmpty() && hostJava!=System.getProperty("java.runtime.version")
    @Volatile var disconnected=false;private set
    /** Delivers every console line exactly once in order per instance; replays are de-duplicated by sequence number. */
    var onConsole:(String,Long,String)->Unit={_,_,_->}
    @Volatile var onRelay:(String)->Unit={}
    var onExit:(String,Long,Int)->Unit={_,_,_->}
    private val lastSeq=ConcurrentHashMap<String,Long>()
    /** Live output and the exit of a game whose earlier lines are still being replayed; both are handed on after the replay. */
    private class Replay {
        val done=CountDownLatch(1);val live=ArrayList<Pair<Long,String>>();var exit:JsonNode?=null
        var released=false;@Volatile var complete=false
    }
    private val replays=ConcurrentHashMap<String,Replay>()
    /** Relay output waits for the manager connection. The reader must stay free to answer the host's pings meanwhile. */
    private val relayOut=java.util.concurrent.ThreadPoolExecutor(1,1,30,TimeUnit.SECONDS,LinkedBlockingQueue(1000),
        {r->Thread(r,"game-host-relay-out").apply {isDaemon=true}},java.util.concurrent.ThreadPoolExecutor.DiscardPolicy()).apply {allowCoreThreadTimeOut(true)}

    companion object {
        fun readEndpoint(home:Path):HostEndpoint? {
            val file=home.resolve("host/endpoint.json");if(!file.isRegularFile())return null
            return runCatching {jacksonObjectMapper().readValue(file.readText(),HostEndpoint::class.java)}.getOrNull()
        }
        /** [minHost] is the oldest host protocol this controller can talk to. */
        fun connect(home:Path,controllerId:String,protocol:Int=GameHostProtocol.VERSION,minHost:Int=1,retryMillis:Long=0):GameHostClient {
            val end=System.currentTimeMillis()+retryMillis
            while(true) {
                try {return connectOnce(home,controllerId,protocol,minHost)}
                catch(e:GameHostRejected){if(e.reason!="CONTROLLER_ACTIVE" || System.currentTimeMillis()>=end)throw e}
                catch(e:java.io.IOException){if(System.currentTimeMillis()>=end)throw e}
                Thread.sleep(200)
            }
        }
        private fun connectOnce(home:Path,controllerId:String,protocol:Int,minHost:Int):GameHostClient {
            val endpoint=readEndpoint(home) ?: throw java.io.IOException("상주 게임 서비스가 실행 중이 아닙니다")
            val socket=Socket();socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"),endpoint.port),3000);socket.soTimeout=10000;socket.tcpNoDelay=true
            try {
                val reader=BufferedReader(InputStreamReader(socket.getInputStream(),Charsets.UTF_8));val mapper=jacksonObjectMapper()
                val challenge=mapper.readTree(reader.readLine() ?: throw java.io.IOException("서비스 응답 없음"))
                if(challenge.path("t").asText()!="challenge")throw java.io.IOException("서비스 프로토콜 오류")
                val nonce=Base64.getDecoder().decode(challenge.path("nonce").asText())
                val proof=GameHostProtocol.hmac(Base64.getUrlDecoder().decode(endpoint.secret),"gh-hello".toByteArray(),nonce)
                val out=socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
                out.write(mapper.writeValueAsString(mapOf("t" to "hello","protocol" to protocol,"minHost" to minHost,"controller" to controllerId,"proof" to Base64.getEncoder().encodeToString(proof))));out.write("\n");out.flush()
                fun answer()=mapper.readTree(reader.readLine() ?: throw GameHostRejected("CLOSED"))
                // Hosts up to 0.7.0-beta.67 can send output of a running game or a ping ahead of the greeting. Taken for the greeting, it
                // left this side without the version, protocol and features of the host. The replay and the status requests have it again.
                val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);var reply=answer()
                while(reply.path("t").asText() !in setOf("welcome","reject")) {
                    if(System.nanoTime()>end)throw java.io.IOException("서비스 응답 시간 초과")
                    reply=answer()
                }
                if(reply.path("t").asText()=="reject")throw GameHostRejected(reply.path("reason").asText("REJECTED"))
                socket.soTimeout=0
                return GameHostClient(socket,reader,controllerId).also {it.accept(reply)}
            } catch(e:Exception){runCatching {socket.close()};throw e}
        }
    }
    private fun accept(welcome:JsonNode) {
        hostVersion=welcome.path("version").asText();hostProtocol=welcome.path("protocol").asInt()
        hostPid=welcome.path("pid").asLong(0);hostJava=welcome.path("java").asText("");hostCaps=welcome.path("caps").map {it.asText()}.toSet()
        initial=welcome.path("instances").map {mapper.treeToValue(it,HostInstanceStatus::class.java)}
        Thread({readLoop()},"game-host-client").apply {isDaemon=true;start()}
    }
    private fun send(map:Map<String,Any?>):Boolean=synchronized(writer) {writer.println(mapper.writeValueAsString(map));writer.flush();!writer.checkError()}
    private fun request(map:Map<String,Any?>,timeoutMillis:Long=10000):JsonNode {
        val req="r"+counter.incrementAndGet();val future=java.util.concurrent.CompletableFuture<JsonNode>();pending[req]=future
        try {
            if(!send(map+("req" to req)))throw java.io.IOException("서비스 연결이 끊겼습니다")
            // The reader fails every request it knows of when it ends; one registered just after that would wait in vain.
            if(disconnected)future.completeExceptionally(java.io.IOException("서비스 연결이 끊겼습니다"))
            val reply=future.get(timeoutMillis,TimeUnit.MILLISECONDS)
            if(reply.path("t").asText()=="error")throw GameHostRejected(reply.path("reason").asText("ERROR"),reply.path("detail").asText(""))
            return reply
        } catch(e:java.util.concurrent.TimeoutException){throw java.io.IOException("서비스 응답 시간 초과")}
        catch(e:java.util.concurrent.ExecutionException){throw e.cause as? java.io.IOException ?: java.io.IOException(e.cause)} finally {pending.remove(req)}
    }
    private fun readLoop() {
        try {
            while(true) {
                val line=reader.readLine() ?: break
                val m=mapper.readTree(line)
                when(m.path("t").asText()) {
                    "ping" -> send(mapOf("t" to "pong"))
                    "ok","error" -> pending[m.path("req").asText()]?.complete(m)
                    "console" -> {
                        val id=m.path("id").asText();val seq=m.path("seq").asLong();val text=m.path("line").asText()
                        // A live line can overtake the replay that belongs before it; counting it first would discard the rest of the replay.
                        val held=!m.path("replay").asBoolean() && hold(id) {it.live.add(seq to text)}
                        if(!held)deliver(id,seq,text)
                    }
                    "attached" -> {val id=m.path("id").asText();replays[id]?.let {it.complete=true;release(id,it)}}
                    "exit" -> {val id=m.path("id").asText();if(!hold(id) {it.exit=m})ended(id,m)}
                    "relay" -> {val body=m.path("body").asText();relayOut.execute {runCatching {onRelay(body)}}}
                }
            }
        } catch(_:Exception) {}
        disconnected=true
        pending.values.forEach {it.completeExceptionally(java.io.IOException("서비스 연결이 끊겼습니다"))}
        replays.values.forEach {it.done.countDown()}
        relayOut.shutdown()
    }
    private fun hold(id:String,keep:(Replay)->Unit):Boolean {
        val replay=replays[id] ?: return false
        return synchronized(replay) {if(replay.released)false else {keep(replay);true}}
    }
    private fun deliver(id:String,seq:Long,text:String) {
        val process=processes[id] ?: return // not taken over yet: the replay that comes with it contains this line
        val fresh=synchronized(lastSeq){val prev=lastSeq[id] ?: 0;if(seq>prev){lastSeq[id]=seq;true}else false}
        if(fresh){process.feed(seq,text);onConsole(id,seq,text)}
    }
    private fun ended(id:String,m:JsonNode) {
        val pid=m.path("pid").asLong();val code=m.path("code").asInt()
        processes[id]?.takeIf {it.pid()==pid}?.finished(code);onExit(id,pid,code)
    }
    private fun release(id:String,replay:Replay) {
        synchronized(replay) {
            if(!replay.released) {
                replay.released=true
                replay.live.forEach {(seq,text)->deliver(id,seq,text)};replay.exit?.let {ended(id,it)}
            }
        }
        replays.remove(id,replay);replay.done.countDown()
    }
    fun reservedUdpPorts():Set<Int> = if("udp-port-reservations" !in hostCaps)emptySet() else
        request(mapOf("t" to "udp-port-reservations")).path("ports").map {it.asInt()}.filter {it in 1024..65535}.toSet()
    fun status():List<HostInstanceStatus> =request(mapOf("t" to "status")).path("instances").map {mapper.treeToValue(it,HostInstanceStatus::class.java)}
    class StartResult(val process:HostedProcess,val duplicate:Boolean)
    fun start(id:String,command:List<String>,dir:Path,env:Map<String,String>,port:Int?=null):StartResult {
        val replay=Replay().also {replays[id]=it}
        try {
            val reply=request(mapOf("t" to "start","id" to id,"command" to command,"dir" to dir.toString(),"env" to env)+(if(port!=null)mapOf("port" to port) else emptyMap()),30000)
            val pid=reply.path("pid").asLong();val startMillis=reply.path("startMillis").asLong();val duplicate=reply.path("duplicate").asBoolean()
            val known=processes[id]?.takeIf {duplicate && it.pid()==pid && it.startMillis==startMillis && it.isAlive}
            val process=known ?: HostedProcess(this,id,pid,startMillis)
            attachInternal(id,if(duplicate)lastSeq[id] ?: 0 else 0,process,replay)
            return StartResult(process,duplicate)
        } finally {release(id,replay)}
    }
    /** Reconnect to a game that survived a controller update. Missed console output is replayed from [afterSeq]. */
    fun adopt(id:String,afterSeq:Long=0):HostedProcess? {
        val info=status().firstOrNull {it.id==id && it.managed && it.alive} ?: return null
        val process=HostedProcess(this,id,info.pid,info.startMillis)
        attach(id,afterSeq,process);return process
    }
    /**
     * Takes over a process object from an earlier connection, continuing its console after the last line it received.
     * False when this host does not control that exact process, for example because the host itself was restarted.
     */
    internal fun resume(process:HostedProcess):Boolean {
        val row=status().firstOrNull {it.id==process.id && it.pid==process.pid() && it.startMillis==process.startMillis} ?: return false
        if(!row.managed) {
            if(row.alive || row.exitCode==null)return false
            process.finished(row.exitCode);return true
        }
        process.client=this
        attach(process.id,process.fedSeq,process);return true
    }
    private fun attach(id:String,afterSeq:Long,process:HostedProcess) {
        val replay=Replay().also {replays[id]=it}
        try {attachInternal(id,afterSeq,process,replay)} finally {release(id,replay)}
    }
    private fun attachInternal(id:String,afterSeq:Long,process:HostedProcess,replay:Replay) {
        processes[id]=process
        synchronized(lastSeq){if(afterSeq>0)lastSeq[id]=afterSeq else lastSeq.remove(id)}
        val reply=request(mapOf("t" to "attach","id" to id,"afterSeq" to afterSeq))
        process.readyAtAttach=reply.path("ready").asBoolean()
        if(!replay.done.await(10,TimeUnit.SECONDS) || !replay.complete)throw java.io.IOException("콘솔 재생이 끝나지 않았습니다")
        // Only now: the final lines of a game that ended early are part of the replay.
        if(!reply.path("alive").asBoolean())reply.path("exitCode").takeIf {it.isInt}?.let {process.finished(it.asInt())}
    }
    fun stdin(id:String,pid:Long,line:String)=request(mapOf("t" to "stdin","id" to id,"expectPid" to pid,"cmdId" to java.util.UUID.randomUUID().toString(),"line" to line))
    fun stdinWithId(id:String,pid:Long,cmdId:String,line:String)=request(mapOf("t" to "stdin","id" to id,"expectPid" to pid,"cmdId" to cmdId,"line" to line))
    fun stop(id:String,pid:Long)=runCatching {request(mapOf("t" to "stop","id" to id,"expectPid" to pid))}
    fun kill(id:String,pid:Long)=runCatching {request(mapOf("t" to "kill","id" to id,"expectPid" to pid))}
    /** Hosts that were started by an older version keep running with their game and do not know this request. */
    fun terminate(id:String,pid:Long,startMillis:Long):StopSignal {
        if(GameHostProtocol.TERMINATE !in hostCaps)return StopSignal.UNSUPPORTED
        return try {request(mapOf("t" to GameHostProtocol.TERMINATE,"id" to id,"expectPid" to pid,"expectStart" to startMillis),3000);StopSignal.SENT}
        catch(e:GameHostRejected){if(e.reason=="UNSUPPORTED")StopSignal.UNSUPPORTED else StopSignal.REFUSED}
        catch(_:Exception){StopSignal.UNCONFIRMED}
    }
    fun ackExit(id:String,pid:Long)=request(mapOf("t" to "ack-exit","id" to id,"pid" to pid))
    fun ackExactExit(id:String,pid:Long,startMillis:Long,exitCode:Int):Boolean {check("exact-exit-ack" in hostCaps) {"상주 서비스 정확한 종료 승인 기능이 필요합니다"};request(mapOf("t" to "ack-exit","id" to id,"pid" to pid,"startMillis" to startMillis,"exitCode" to exitCode));return true}
    /** Direct-relay control traffic (manager messages for the relay role that lives in the host). */
    fun relayForward(json:String)=send(mapOf("t" to "relay","body" to json))
    fun relaySession()=send(mapOf("t" to "relay-session"))
    fun prepareDirectSable(instance:Instance,directory:Path):Map<String,String> = request(mapOf("t" to "prepare-direct-sable","instance" to instance,"directory" to directory.toString()),15000).path("environment").fields().asSequence().associate {it.key to it.value.asText()}
    fun relayBusy():Boolean=runCatching {request(mapOf("t" to "relay-busy")).path("busy").asBoolean(true)}.getOrDefault(true)
    fun prepareReplacement():Boolean=prepareReplacementState().ready
    /** One poll of the drain procedure. Hosts without the `state` field are the old all-or-nothing kind: `prepared` alone decides. */
    fun prepareReplacementState():ReplacementState {
        val reply=request(mapOf("t" to "prepare-replacement"))
        val prepared=reply.path("prepared").asBoolean(false)
        return ReplacementState(prepared,reply.path("state").asText(if(prepared)"READY" else "UNKNOWN"),reply.path("streams").asInt(0))
    }
    fun cancelReplacement()=runCatching {request(mapOf("t" to "cancel-replacement"))}.isSuccess
    /** Detach without touching any game. The host immediately accepts the next controller. */
    override fun close(){runCatching {socket.close()}}
}

/**
 * Unbounded in-memory stream: the host connection's reader must never block on a slow console consumer.
 * A lock, not a monitor: on JDK 21 a virtual thread that waits inside a monitor keeps its carrier, and there are only as many
 * carriers as processors. A few waiting readers would stop every other virtual thread of the process.
 */
class QueueInputStream:InputStream() {
    private val queue=LinkedBlockingQueue<ByteArray>()
    private val eof=ByteArray(0)
    private val reading=ReentrantLock()
    private var current=ByteArray(0);private var pos=0;private var ended=false
    fun put(bytes:ByteArray){if(bytes.isNotEmpty())queue.put(bytes)}
    fun finish(){queue.put(eof)}
    private fun fill():Boolean {
        while(pos>=current.size) {
            if(ended)return false
            val next=queue.take()
            if(next===eof){ended=true;return false}
            current=next;pos=0
        }
        return true
    }
    override fun read():Int=reading.withLock {if(fill())current[pos++].toInt() and 0xff else -1}
    override fun read(b:ByteArray,off:Int,len:Int):Int=reading.withLock {
        if(len==0)return 0
        if(!fill())return -1
        val n=minOf(len,current.size-pos);System.arraycopy(current,pos,b,off,n);pos+=n;n
    }
    override fun available():Int=reading.withLock {current.size-pos}
}

object ConsolePosition {
    fun load(file:Path):Long=runCatching {file.readText().trim().toLong()}.getOrDefault(0L)
}
