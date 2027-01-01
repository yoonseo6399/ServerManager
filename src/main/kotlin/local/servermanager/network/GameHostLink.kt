package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant
import kotlin.io.path.*

/**
 * Whether this computer runs games through the resident host.
 *  LEGACY                – games are children of the control layer (pre-split behaviour).
 *  PENDING_NORMAL_STOP   – a game started by the old layout is still alive; it is never killed or force-adopted.
 *                          The split is applied after its next normal stop.
 *  SERVICE               – games are owned by the host and survive control-layer updates.
 */
data class HostModeState(val mode:String="LEGACY",val reason:String?=null,val since:String="",val legacyGames:List<String> =emptyList())

class HostModeStore(private val home:Path,private val env:(String)->String?={System.getenv(it)}) {
    private val mapper=jacksonObjectMapper()
    private val file=home.resolve("host-mode.json")
    @Synchronized fun read():HostModeState=runCatching {mapper.readValue(file.readText(),HostModeState::class.java)}.getOrNull() ?: HostModeState(since=Instant.now().toString())
    @Synchronized private fun write(state:HostModeState):HostModeState {
        home.createDirectories()
        val tmp=Files.createTempFile(home,".host-mode-",".tmp")
        try {tmp.writeText(mapper.writeValueAsString(state));Files.move(tmp,file,ATOMIC_MOVE,REPLACE_EXISTING)} finally {tmp.deleteIfExists()}
        return state
    }
    /** The operator can pin the old layout (`SERVER_MANAGER_GAME_HOST=off`); that is reported, never silent. */
    fun disabled()=env("SERVER_MANAGER_GAME_HOST")?.lowercase() in setOf("off","false","0")
    /**
     * Decides the mode at control-layer start. [legacyGamesAlive] are servers still running from the previous layout
     * (their processes belong to a dead or old controller). They are left alone; the switch waits for their normal stop.
     */
    @Synchronized fun evaluate(legacyGamesAlive:List<String>):HostModeState {
        val now=Instant.now().toString();val current=read()
        return when {
            disabled() -> write(HostModeState("LEGACY","운영자가 SERVER_MANAGER_GAME_HOST=off 로 상주 서비스를 끔",now))
            legacyGamesAlive.isNotEmpty() -> write(HostModeState("PENDING_NORMAL_STOP","이전 방식으로 실행 중인 게임이 정상 종료될 때까지 서비스 분리를 보류합니다",current.since.ifEmpty {now},legacyGamesAlive.sorted()))
            current.mode=="SERVICE" -> current
            else -> write(HostModeState("SERVICE",null,now))
        }
    }
    @Synchronized fun fallback(reason:String)=write(HostModeState("LEGACY",reason.take(300),Instant.now().toString()))
}

/** What the control layer needs from the host, independent of whether it is the desktop manager or a runner. */
interface LocalGameLauncher {
    /** A process owned by the resident host, or null when the legacy in-process launch must be used. */
    fun launch(id:String,command:List<String>,dir:Path,env:Map<String,String>,port:Int?=null):Process?
    /** A still-running game owned by the host, for re-attachment after a controller update. */
    fun adopt(id:String,afterSeq:Long=0):Process?
    fun adoptable():List<String>
    /** Games that ended while no controller was attached. The host refuses to start such a server again until its exit is [released]. */
    fun exited():List<HostInstanceStatus> =emptyList()
    fun released(id:String,pid:Long)
}

class HostedGames(private val home:Path,private val controllerId:String,private val spawn:()->Boolean,
        private val retryMillis:Long=15000,private val minHost:Int=1,private val renewTo:String?=null):LocalGameLauncher,AutoCloseable {
    @Volatile private var client:GameHostClient?=null
    /** The latest process of each server handed to the control layer. A new connection takes over the ones still running. */
    private val followed=java.util.concurrent.ConcurrentHashMap<String,HostedProcess>()
    private var follower:Thread?=null
    @Volatile private var closed=false
    @Volatile private var relayOutput:(String)->Unit={}
    @Volatile var lastError:String?=null;private set
    @Synchronized fun connection():GameHostClient? {
        client?.takeIf {!it.disconnected}?.let {return it}
        client=null
        return try {
            if(GameHostClient.readEndpoint(home)==null || !reachable())spawn()
            GameHostClient.connect(home,controllerId,minHost=minHost,retryMillis=retryMillis).also {next->
                next.onRelay=relayOutput;client=next;lastError=null
                followed.values.filter {it.isAlive}.forEach {process->runCatching {next.resume(process)}}
            }
        } catch(e:Exception) {lastError=(e.message ?: e.javaClass.simpleName).take(200);null}
    }
    private fun follow(process:HostedProcess):HostedProcess {
        followed[process.id]=process
        synchronized(followed) {if(follower==null && !closed)follower=Thread({keepFollowing()},"game-host-follow").apply {isDaemon=true;start()}}
        return process
    }
    /**
     * Nothing else asks for a connection while a server simply runs. Without this, losing the connection once would hide that
     * server's console and exit until the control layer restarts.
     */
    private fun keepFollowing() {
        while(!closed) {
            try {Thread.sleep(2000)} catch(_:InterruptedException){return}
            runCatching {
                val running=followed.values.filter {it.isAlive}
                if(running.isEmpty())return@runCatching
                // A host that is up but does not accept us yet still knows how its games ended, so nothing is concluded without it.
                val current=client?.takeIf {!it.disconnected} ?: if(reachable())connection() ?: return@runCatching else null
                running.filter {it.client!==current}.forEach {it.finishIfGone()}
            }
        }
    }
    private fun reachable():Boolean {
        val endpoint=GameHostClient.readEndpoint(home) ?: return false
        return runCatching {java.net.Socket().use {it.connect(java.net.InetSocketAddress("127.0.0.1",endpoint.port),1000)};true}.getOrDefault(false)
    }
    var onConsole:(String,Long,String)->Unit={_,_,_->}
    /** With [renewTo], an idle host of another version or on a replaced Java is exchanged before the next game starts. One with games is kept. */
    private fun renewed(current:GameHostClient):GameHostClient {
        if(renewTo==null || !current.outdated(renewTo))return current
        if(!HostLifecycle.replaceIdleHost(home,current).done){runCatching {current.cancelReplacement()};return current}
        return connection() ?: throw java.io.IOException("상주 서비스를 다시 시작하지 못했습니다: $lastError")
    }
    override fun launch(id:String,command:List<String>,dir:Path,env:Map<String,String>,port:Int?):Process? {
        val c=renewed(connection() ?: return null)
        c.onConsole=onConsole
        // An acknowledgement sent on a failing connection is lost, and the host then refuses every later start of this server.
        followed[id]?.takeIf {!it.isAlive}?.let {ended->runCatching {c.ackExit(id,ended.pid())}}
        val result=try {c.start(id,command,dir,env,port)} catch(e:java.io.IOException) {
            // A refusal is definite, a missing answer is not: the game may have started and must not run unwatched.
            if(e is GameHostRejected)throw e
            return adopt(id,0) ?: throw e
        }
        check(!result.duplicate) {"이미 상주 서비스가 이 서버의 프로세스를 소유하고 있습니다 (PID ${result.process.pid()})"}
        return follow(result.process)
    }
    override fun exited():List<HostInstanceStatus> {val c=connection() ?: return emptyList();return runCatching {c.status().filter {!it.alive && !it.exitAcked && (it.exitCode!=null || !it.managed)}}.getOrDefault(emptyList())}
    override fun adopt(id:String,afterSeq:Long):Process? {val c=connection() ?: return null;c.onConsole=onConsole;return c.adopt(id,afterSeq)?.let(::follow)}
    override fun adoptable():List<String> {val c=connection() ?: return emptyList();return runCatching {c.status().filter {it.managed && it.alive}.map {it.id}}.getOrDefault(emptyList())}
    override fun released(id:String,pid:Long){runCatching {client?.ackExit(id,pid)}}
    /** Lets the host forget exactly this ended process; false while it still lists it. The host itself refuses while the process lives. */
    fun release(row:HostInstanceStatus):Boolean {
        val c=connection() ?: error("상주 서비스 연결 필요")
        if(row.exitCode!=null && "exact-exit-ack" in c.hostCaps)c.ackExactExit(row.id,row.pid,row.startMillis,row.exitCode) else c.ackExit(row.id,row.pid)
        return c.status().none {it.id==row.id && it.pid==row.pid && it.startMillis==row.startMillis}
    }
    fun acknowledgeExactExit(proof:HostedExitProof):Boolean=(connection() ?: error("상주 서비스 연결 필요")).ackExactExit(proof.instanceId,proof.pid,proof.startMillis,proof.exitCode)
    fun verifiedHostStatus():List<HostInstanceStatus> = (connection() ?: error("상주 서비스 상태를 확인하지 못했습니다")).status()
    fun hostStatus():List<HostInstanceStatus> =runCatching {connection()?.status()}.getOrNull() ?: emptyList()
    /** Relay control traffic goes to the role that lives in the host; manager-bound output comes back through [onRelay]. */
    fun relayForward(json:String):Boolean=connection()?.relayForward(json) ?: false
    fun relaySession():Boolean=connection()?.relaySession() ?: false
    fun prepareDirectSable(instance:Instance,directory:Path)=connection()?.prepareDirectSable(instance,directory) ?: error("상주 서비스에 연결하지 못했습니다")
    fun onRelay(handler:(String)->Unit){relayOutput=handler;connection()?.onRelay=handler}
    fun reservedUdpPorts():Set<Int> = (connection() ?: error("상주 서비스에 연결하지 못했습니다")).reservedUdpPorts()
    fun hostProtocol():Int?=client?.takeIf {!it.disconnected}?.hostProtocol
    fun hostVersion():String?=client?.takeIf {!it.disconnected}?.hostVersion
    fun outdated(version:String):Boolean=client?.takeIf {!it.disconnected}?.outdated(version)==true
    /** Detaches the controller. Games keep running; this is what an update or a shutdown must call. */
    override fun close(){closed=true;synchronized(followed){follower?.interrupt()};client?.close();client=null}
}

object GameHostMain {
    fun packagedJar(type:Class<*>):String? {val location=runCatching {type.protectionDomain.codeSource.location.toString()}.getOrNull() ?: return null;return resolveJarLocation(location)}
    fun resolveJarLocation(location:String):String? {
        val raw=location.removePrefix("jar:")
        val file=if(raw.startsWith("nested:"))"file:"+raw.removePrefix("nested:").substringBefore("/!") else raw.substringBefore("!")
        return runCatching {Path.of(java.net.URI(file))}.getOrNull()?.takeIf {it.isRegularFile() && it.toString().endsWith(".jar")}?.toString()
    }
    /** `--game-host`: runs until the process is terminated. Games are never stopped when the host handle goes away. */
    fun run(home:Path,version:String) {
        System.setOut(java.io.PrintStream(System.out,true,Charsets.UTF_8))
        val service=GameHostService(home,version)
        if(!service.start()){println("상주 게임 서비스가 이미 실행 중입니다");return}
        println("상주 게임 서비스 시작 · 프로토콜 ${GameHostProtocol.VERSION} · 포트 ${service.port()}")
        Thread.currentThread().join()
    }
    private fun quote(value:String)="\"" + value.replace("\"","\\\"") + "\""
    internal fun launchLabel(home:Path)="local.servermanager.game-host."+java.security.MessageDigest.getInstance("SHA-256").digest(home.toAbsolutePath().normalize().toString().toByteArray()).take(12).joinToString(""){"%02x".format(it)}
    /** Remove only this home's launchd job, whose current PID must match the authenticated host. */
    internal fun removeLaunchdHost(home:Path,pid:Long):String? {
        if(!System.getProperty("os.name").startsWith("Mac"))return null
        val label=launchLabel(home)
        return try {
            val query=ProcessBuilder("/bin/launchctl","list",label).redirectErrorStream(true).start()
            if(!query.waitFor(5,java.util.concurrent.TimeUnit.SECONDS)){query.destroyForcibly();return "HOST_SERVICE_QUERY_TIMEOUT"}
            if(query.exitValue()==113)return null // this host was not launched by launchd
            if(query.exitValue()!=0)return "HOST_SERVICE_QUERY_FAILED"
            val text=query.inputStream.use {it.readNBytes(65536).toString(Charsets.UTF_8)}
            val actual=Regex("\"PID\"\\s*=\\s*(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull()
            if(actual!=pid)return "HOST_SERVICE_IDENTITY_MISMATCH"
            val remove=ProcessBuilder("/bin/launchctl","remove",label).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            if(!remove.waitFor(5,java.util.concurrent.TimeUnit.SECONDS)){remove.destroyForcibly();return "HOST_SERVICE_REMOVE_TIMEOUT"}
            if(remove.exitValue()!=0)"HOST_SERVICE_REMOVE_FAILED" else null
        } catch(_:Exception){"HOST_SERVICE_REMOVE_FAILED"}
    }
    /** A stale endpoint or an endpoint from an old auto-respawned JVM is never start confirmation. */
    internal fun waitForEndpoint(home:Path,previousPid:Long?,expectedVersion:String?,waitMillis:Long=30000):Boolean {
        val end=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(waitMillis)
        do {
            val endpoint=GameHostClient.readEndpoint(home)
            if(endpoint!=null && endpoint.pid!=previousPid && (expectedVersion==null || endpoint.version==expectedVersion)) {
                val process=ProcessHandle.of(endpoint.pid).orElse(null)
                val identified=process?.isAlive==true && endpoint.startMillis>0 && process.info().startInstant().map {it.toEpochMilli()}.orElse(-1)==endpoint.startMillis
                if(identified && runCatching {java.net.Socket().use {it.connect(java.net.InetSocketAddress("127.0.0.1",endpoint.port),200)};true}.getOrDefault(false))return true
            }
            if(System.nanoTime()>=end)return false
            Thread.sleep(100)
        } while(true)
    }
    private fun jarVersion(jar:String):String?=runCatching {java.util.jar.JarFile(jar).use {z->z.getJarEntry("BOOT-INF/classes/app-version.txt")?.let {entry->z.getInputStream(entry).use {it.readNBytes(128).toString(Charsets.UTF_8).trim().takeIf {v->v.length in 1..100}}}}}.getOrNull()
    /**
     * Starts the host so that it outlives the process (and login-task job) that launched it.
     * macOS: an independent transient launchd job (not a child of the controller job). Windows: a WMI-created process, which is not part of a Task Scheduler job.
     */
    fun spawnDetached(home:Path,javaBin:String,jar:String,windows:Boolean,extraEnv:Map<String,String> =emptyMap(),waitMillis:Long=30000):Boolean {
        home.createDirectories()
        val log=home.resolve("host.log")
        val args=listOf(javaBin,"-jar",jar,"--game-host")
        val previousPid=GameHostClient.readEndpoint(home)?.pid
        val expectedVersion=jarVersion(jar)
        val mac=System.getProperty("os.name").startsWith("Mac")
        val builder=if(mac) {
            // nohup only ignores SIGHUP; launchd can still terminate a controller's entire process group.
            // A separately submitted job gives the host its own process group and lifetime.
            if(HostLifecycle.endpointHostMayBeAlive(home))return false
            if(HostLifecycle.liveGames(home).isNotEmpty())return false
            val label=launchLabel(home)
            val removed=ProcessBuilder("/bin/launchctl","remove",label).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            if(!removed.waitFor(5,java.util.concurrent.TimeUnit.SECONDS)){removed.destroyForcibly();return false}
            val inherited=System.getenv("RUNNER_TCP_RELAY_ENABLED")?.let {mapOf("RUNNER_TCP_RELAY_ENABLED" to it)} ?: emptyMap()
            val env=(inherited+extraEnv).entries.map {it.key+"="+it.value}
            atomicText(home.resolve("host-launch-label.txt"),label)
            ProcessBuilder(listOf("/bin/launchctl","submit","-l",label,"-o",log.toString(),"-e",log.toString(),"--","/usr/bin/env")+env+args+listOf("--host-home="+home.toString()))
        } else if(windows) {
            val command=args.joinToString(" ") {quote(it)}+" --host-home="+quote(home.toString())
            ProcessBuilder("powershell","-NoProfile","-NonInteractive","-Command",
                "\$r=Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{CommandLine='"+command.replace("'","''")+"'};if(\$r.ReturnValue -ne 0){exit 1}")
        } else {
            val shell=args.joinToString(" ") {"'"+it.replace("'","'\\''")+"'"}+" --host-home='"+home.toString().replace("'","'\\''")+"' >>'"+log.toString().replace("'","'\\''")+"' 2>&1 &"
            ProcessBuilder("/bin/sh","-c","nohup $shell")
        }
        builder.environment().putAll(extraEnv)
        builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
        val process=builder.start()
        val started=process.waitFor(20,java.util.concurrent.TimeUnit.SECONDS) && process.exitValue()==0 && waitForEndpoint(home,previousPid,expectedVersion,waitMillis)
        if(!started && mac)discardFailedLaunch(home)
        return started
    }
    /** launchd restarts a submitted job for ever, so one whose host never came up must not stay behind. A running host or game is left alone. */
    private fun discardFailedLaunch(home:Path) {
        if(HostLifecycle.endpointHostMayBeAlive(home) || HostLifecycle.liveGames(home).isNotEmpty())return
        runCatching {
            val remove=ProcessBuilder("/bin/launchctl","remove",launchLabel(home)).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            if(!remove.waitFor(5,java.util.concurrent.TimeUnit.SECONDS))remove.destroyForcibly()
        }
    }
}

/** Desktop manager side: puts local Minecraft processes under the resident host when running from the installed JAR. */
@org.springframework.stereotype.Service
class HostedLocalGamesService(private val manager:ServerManager) {
    private val logger=org.slf4j.LoggerFactory.getLogger(HostedLocalGamesService::class.java)
    @Volatile var modeState=HostModeState()
    private var games:HostedGames?=null
    private fun jar()=GameHostMain.packagedJar(HostedLocalGamesService::class.java)
    @jakarta.annotation.PostConstruct fun attach() {
        // Only the installed JAR can start a separate host JVM; development and test runs keep the in-process layout.
        val jar=jar() ?: run {modeState=HostModeState("LEGACY","설치된 JAR가 아닌 개발·테스트 실행");return}
        val home=manager.root.resolve("game-host")
        val store=HostModeStore(home)
        val state=store.evaluate(emptyList())
        modeState=state
        if(state.mode!="SERVICE")return
        val windows=System.getProperty("os.name").startsWith("Windows")
        val java=Path.of(System.getProperty("java.home"),"bin",if(windows)"java.exe" else "java").toString()
        val hosted=HostedGames(home,"desktop-manager",{GameHostMain.spawnDetached(home,java,jar,windows)},renewTo=RunnerAgent.version())
        if(hosted.connection()==null){
            check(HostLifecycle.liveGames(home).isEmpty() && !HostLifecycle.endpointHostMayBeAlive(home)) {"실행 중인 게임의 상주 서비스에 재접속하지 못했습니다. 새 버전 시작을 중단합니다."}
            modeState=store.fallback("상주 서비스를 시작하지 못해 이전 방식으로 실행합니다: ${hosted.lastError}")
            logger.warn("Game host unavailable: {}",hosted.lastError);return
        }
        games=hosted;manager.localLauncher=hosted
        val adopted=manager.adoptHostedGames()
        if(adopted.isNotEmpty())logger.info("Re-attached {} hosted game(s)",adopted.size)
    }
    @jakarta.annotation.PreDestroy fun detach(){manager.localLauncher=null;games?.close()}
}

/** Safe replacement of the resident host itself: only when it owns no live game, never by guessing. */
object HostLifecycle {
    private val mapper=jacksonObjectMapper()
    /**
     * Whether the process named by host/endpoint.json may still be that host. Only a proven PID reuse (the endpoint recorded
     * its start time, the OS reports one, and they differ) counts as gone; an endpoint without a start time or a process
     * whose start time the OS will not report stays possibly-alive and protected.
     */
    fun endpointHostMayBeAlive(home:Path):Boolean {
        val endpoint=GameHostClient.readEndpoint(home) ?: return false
        val handle=ProcessHandle.of(endpoint.pid).orElse(null)
        return possiblySameProcess(handle?.isAlive==true,endpoint.startMillis,handle?.info()?.startInstant()?.map {it.toEpochMilli()}?.orElse(null))
    }
    internal fun possiblySameProcess(alive:Boolean,recordedStart:Long,actualStart:Long?):Boolean =
        alive && (recordedStart<=0 || actualStart==null || actualStart==recordedStart)
    private data class StateRow(val id:String,val pid:Long,val startMillis:Long,val exitCode:Int?=null,val exitAcked:Boolean=false)
    private data class StateFile(val instances:List<StateRow> =emptyList())
    /** Live games recorded by the host, verified by PID and start time so a recycled PID is never mistaken for a game. */
    fun liveGames(home:Path):List<String> {
        val file=home.resolve("host/state.json");if(!file.isRegularFile())return emptyList()
        val state=runCatching {mapper.readValue(file.readText(),StateFile::class.java)}.getOrNull() ?: return listOf("<unreadable-state>")
        return state.instances.filter {row->row.exitCode==null && ProcessHandle.of(row.pid).map {h->h.isAlive && h.info().startInstant().map {s->s.toEpochMilli()}.orElse(-1)==row.startMillis}.orElse(false)}.map {it.id}
    }
    /**
     * Terminates the host for [home] only if it records no live game. Returns null on success or the refusal reason.
     * Used for service updates and for hosts whose protocol this controller cannot speak.
     */
    fun replaceIfIdle(home:Path):String? {
        val live=liveGames(home)
        if(live.isNotEmpty())return "GAME_RUNNING"
        val endpoint=GameHostClient.readEndpoint(home) ?: return null
        val handle=ProcessHandle.of(endpoint.pid).orElse(null) ?: return null
        // Identity check: the PID must still be a host JVM, not an unrelated process that reused it.
        // Exact start time recorded by the host itself; the command line is only a fallback for endpoints written by older hosts.
        val identified=if(endpoint.startMillis>0)handle.info().startInstant().map {it.toEpochMilli()}.orElse(-1)==endpoint.startMillis
            else (handle.info().commandLine().orElse("")+handle.info().arguments().map {it.joinToString(" ")}.orElse("")).contains("--game-host")
        if(!identified)return "NOT_A_HOST_PROCESS"
        val client=try {GameHostClient.connect(home,"host-replacement",retryMillis=1000)} catch(e:GameHostRejected){return e.reason} catch(_:Exception){return "HOST_UNREACHABLE"}
        try {
            val state=client.prepareReplacementState()
            if(!state.ready){client.cancelReplacement();return if(state.state=="DRAINING")"RELAY_STREAMS_ACTIVE" else "HOST_NOT_PREPARED"}
        } catch(e:GameHostRejected){return e.reason} catch(_:Exception){return "HOST_UNREACHABLE"} finally {client.close()}
        GameHostMain.removeLaunchdHost(home,endpoint.pid)?.let {return it}
        if(handle.isAlive)handle.destroy()
        if(!runCatching {handle.onExit().get(10,java.util.concurrent.TimeUnit.SECONDS)}.isSuccess)return "HOST_DID_NOT_EXIT"
        if(GameHostClient.readEndpoint(home)?.pid==endpoint.pid)runCatching {home.resolve("host/endpoint.json").deleteIfExists()}
        return null
    }
    private fun hostIdentified(endpoint:HostEndpoint,handle:ProcessHandle):Boolean {
        // Exact start time recorded by the host itself; the command line is only a fallback for endpoints written by older hosts.
        return if(endpoint.startMillis>0)handle.info().startInstant().map {it.toEpochMilli()}.orElse(-1)==endpoint.startMillis
            else (handle.info().commandLine().orElse("")+handle.info().arguments().map {it.joinToString(" ")}.orElse("")).contains("--game-host")
    }
    /** [done] means the host exited and its endpoint was cleared. Otherwise [reason] says why it was not replaced; [streams] counts relay players still draining. */
    data class Replacement(val done:Boolean,val reason:String?=null,val streams:Int=0)
    /**
     * One non-blocking step of a host replacement through the controller's own connection (a second connection would be refused
     * as CONTROLLER_ACTIVE). The host refuses while a game is alive, blocks new starts and relay players, and reports READY only
     * after established relay streams ended on their own. The PID must match the authenticated host and its recorded start time.
     */
    fun replaceIdleHost(home:Path,client:GameHostClient):Replacement {
        fun back(reason:String):Replacement {client.cancelReplacement();return Replacement(false,reason)}
        if(liveGames(home).isNotEmpty())return back("GAME_RUNNING")
        val endpoint=GameHostClient.readEndpoint(home) ?: return Replacement(false,"HOST_ENDPOINT_MISSING")
        if(client.hostPid>0 && client.hostPid!=endpoint.pid)return Replacement(false,"HOST_IDENTITY_MISMATCH")
        val handle=ProcessHandle.of(endpoint.pid).orElse(null) ?: return Replacement(false,"HOST_PROCESS_MISSING")
        if(!hostIdentified(endpoint,handle))return Replacement(false,"NOT_A_HOST_PROCESS")
        val state=try {client.prepareReplacementState()} catch(e:GameHostRejected){return Replacement(false,e.reason)} catch(_:Exception){return Replacement(false,"HOST_UNREACHABLE")}
        if(!state.ready)return Replacement(false,if(state.state=="DRAINING")"RELAY_STREAMS_ACTIVE" else state.state,state.streams)
        // The flag is up, so nothing new can start; verify once more from the outside before ending the process.
        if(liveGames(home).isNotEmpty())return back("GAME_RUNNING")
        if(!hostIdentified(endpoint,handle) || !handle.isAlive)return back("NOT_A_HOST_PROCESS")
        GameHostMain.removeLaunchdHost(home,endpoint.pid)?.let {return back(it)}
        client.close()
        if(handle.isAlive)handle.destroy()
        if(!runCatching {handle.onExit().get(10,java.util.concurrent.TimeUnit.SECONDS)}.isSuccess)return Replacement(false,"HOST_DID_NOT_EXIT")
        // Only the endpoint that still names the process that just exited is removed.
        if(GameHostClient.readEndpoint(home)?.pid==endpoint.pid)runCatching {home.resolve("host/endpoint.json").deleteIfExists()}
        return Replacement(true)
    }
    data class Preflight(val ok:Boolean,val reason:String?=null,val detail:String?=null)
    /**
     * Run before the control layer reports itself healthy. If it cannot talk to a host that owns a live game, it must not
     * come up (the supervisor then rolls back to the previous version) instead of leaving the game uncontrolled.
     */
    fun preflight(home:Path,protocol:Int=GameHostProtocol.VERSION,minHost:Int=1,retryMillis:Long=20_000):Preflight {
        if(GameHostClient.readEndpoint(home)==null)return Preflight(true)
        return try {
            GameHostClient.connect(home,"preflight",protocol,minHost,retryMillis).close();Preflight(true)
        } catch(e:GameHostRejected) {
            when(e.reason) {
                "PROTOCOL_INCOMPATIBLE" -> Preflight(false,"HOST_PROTOCOL_INCOMPATIBLE","기존 상주 서비스의 게임·중계 유휴 상태를 인증해 확인할 수 없어 새 제어 계층 시작을 보류합니다")
                "CONTROLLER_ACTIVE" -> Preflight(false,"CONTROLLER_ACTIVE","이전 제어 계층이 아직 종료되지 않았습니다")
                else -> Preflight(false,e.reason)
            }
        } catch(e:java.io.IOException) {
            // Endpoint file without a listening host: stale, nothing to protect unless a game process is recorded alive.
            if(liveGames(home).isEmpty() && !endpointHostMayBeAlive(home))Preflight(true,"STALE_ENDPOINT") else Preflight(false,"HOST_UNREACHABLE_WITH_LIVE_GAME","기존 상주 서비스의 유휴 상태를 확인하지 못했습니다")
        }
    }
}
