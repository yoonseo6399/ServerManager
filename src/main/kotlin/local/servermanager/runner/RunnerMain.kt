package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.net.Socket
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicLong
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.*

data class RunnerIdentity(val managerUrl:String,val id:String,val name:String,val privateKey:String,val platform:String)

object RunnerMain {
    private val mapper=jacksonObjectMapper()
    private val home=Path.of(System.getenv("SERVER_MANAGER_RUNNER_HOME") ?: Path.of(System.getProperty("user.home"),".servermanager-runner").toString()).toAbsolutePath().normalize()
    // Keep the channel strongly reachable for the entire lifetime, including orphaned operation.
    private var controllerLease:java.nio.channels.FileLock?=null
    private val identityFile=home.resolve("identity.json")
    private fun privateFile(path:Path,bytes:ByteArray) {
        path.parent.createDirectories()
        val temp=Files.createTempFile(path.parent,".runner-",".tmp")
        try {
            temp.writeBytes(bytes)
            if(!System.getProperty("os.name").startsWith("Windows")) Files.setPosixFilePermissions(temp,PosixFilePermissions.fromString("rw-------"))
            replaceDurably(temp,path)
        } finally { temp.deleteIfExists() }
    }
    fun run(args:Array<String>) {
        // Background log files and first-run prompts must not inherit an ASCII
        // process locale and replace Korean text with question marks.
        System.setOut(PrintStream(System.out,true,StandardCharsets.UTF_8))
        System.setErr(PrintStream(System.err,true,StandardCharsets.UTF_8))
        when {
            "--runner-pair" in args -> pair(args)
            args.any {it.startsWith("--runner-relay-consent=")} -> relayConsent(args.first {it.startsWith("--runner-relay-consent=")}.substringAfter('='))
            args.any {it.startsWith("--runner-standing-ssh-consent=")} -> standingSshConsent(args)
            "--runner-status" in args -> {
                val identity=if(identityFile.exists()) mapper.readValue<RunnerIdentity>(identityFile.readText()) else null
                println(identity?.let { "${it.name} (${it.id}) · ${it.managerUrl}" } ?: "등록되지 않은 실행기")
                println(mapper.writeValueAsString(RunnerRecovery.read(home,RunnerAgent.version(),
                    home.resolve("updates/recovery.txt").isRegularFile())))
            }
            else -> {
                home.createDirectories()
                val lease=java.nio.channels.FileChannel.open(home.resolve("controller.lock"),java.nio.file.StandardOpenOption.CREATE,java.nio.file.StandardOpenOption.WRITE)
                controllerLease=lease.tryLock() ?: error("실행기 제어 계층이 이미 동작 중입니다")
                println("Server Manager 실행기 대기 시작")
                if(!identityFile.exists()) println("이 컴퓨터는 아직 등록되지 않았습니다. 관리 웹의 ‘서버 실행기’에서 패스키로 코드를 발급하고 pair.command / pair.cmd로 등록하세요.")
                // A control layer that cannot talk to a host owning a live game must not report healthy; the supervisor
                // retries this controller before considering a verified fallback for a trial.
                val preflight=HostLifecycle.preflight(home)
                if(!preflight.ok) {
                    UpdateCoordinator(home).update(UpdateComponents.RUNNER_CONTROL,RunnerAgent.version(),null,"FAILED",error=preflight.detail ?: preflight.reason)
                    System.err.println("상주 게임 서비스 연결 확인 실패: ${preflight.reason}");kotlin.system.exitProcess(3)
                }
                fun ready(){System.getenv("SERVER_MANAGER_RUNNER_READY_FILE")?.let { Path.of(it).writeText("ready") }}
                var agent:RunnerAgent?=null
                var currentId:String?=null
                Runtime.getRuntime().addShutdownHook(Thread { agent?.shutdownGracefully() })
                while(true) {
                    val identity=if(identityFile.exists()) runCatching { mapper.readValue<RunnerIdentity>(identityFile.readText()) }.getOrNull() else null
                    if(identity==null) { ready();Thread.sleep(10000);continue }
                    if(currentId!=identity.id) {
                        val next=RunnerAgent(home,identity)
                        try {next.initializeController(::ready)} catch(e:Exception) {System.err.println("상주 서비스 초기화 실패: ${e.javaClass.simpleName}");kotlin.system.exitProcess(3)}
                        agent=next;currentId=identity.id
                    }
                    val connecting=System.nanoTime()
                    try {
                        agent!!.connectLoop()
                        // A manager that ends each new connection at once must not be called again without a pause.
                        if(System.nanoTime()-connecting<TimeUnit.SECONDS.toNanos(5))Thread.sleep(2000)
                    }
                    catch(e:Exception) { System.err.println("${java.time.Instant.now()} 중앙 서버 연결 대기: ${relayError(e)}");Thread.sleep(5000) }
                    if(agent!!.restartForUpdate()) kotlin.system.exitProcess(75)
                }
            }
        }
    }
    /** Local, file-free way to grant or withdraw "management web owner may use this computer as a TCP relay". A running runner applies it within ~10 seconds. */
    private fun relayConsent(action:String) {
        val store=RelayConsentStore(home)
        val state=when(action) {
            "allow" -> store.set(true,"cli")
            "revoke" -> store.set(false,"cli-revoke")
            "status" -> store.read()
            else -> error("allow, revoke, status 중 하나를 지정하세요")
        }
        println("관리 웹 소유자의 게임 중계 사용 허용 (TCP / Sable UDP): "+(if(state.allowed)"허용" else "허용 안 함")+" (출처: "+state.source+(state.migratedFrom?.let {", 이전된 기존 설정: $it"} ?: "")+(if(state.environmentLocked)", 환경변수로 고정" else "")+")")
    }
    private fun standingSshConsent(args:Array<String>) {
        val identity=mapper.readValue<RunnerIdentity>(identityFile.readText())
        val store=StandingSshConsentStore(home,identity.id,identity.managerUrl)
        when(args.first {it.startsWith("--runner-standing-ssh-consent=")}.substringAfter('=')){
            "allow" -> {
                val path=Path.of(args.firstOrNull {it.startsWith("--public-key-file=")}?.substringAfter('=') ?: error("--public-key-file=경로가 필요합니다"))
                require(path.isRegularFile(LinkOption.NOFOLLOW_LINKS) && path.fileSize()<=8192)
                val key=path.readText().trim();val fp=standingFingerprint(key)
                println("관리 서버 ${identity.managerUrl} · 실행기 ${identity.name}: 지정 공개키 $fp 에 이 실행기 계정의 셸 접근을 상시 허용합니다. 관리자 권한을 추가하지 않으며 철회할 수 있습니다.")
                println("동의하려면 ALLOW $fp 를 입력하세요.")
                require(System.`in`.bufferedReader().readLine()?.trim()=="ALLOW $fp") {"동의하지 않았습니다."}
                println("상시 SSH 동의 저장: "+store.allow(key))
            }
            "revoke" -> {store.revoke();println("상시 SSH 동의 철회")}
            "status" -> println(store.fingerprint() ?: "상시 SSH 허용 안 됨")
            else -> error("allow, revoke, status 중 하나를 지정하세요")
        }
    }
    private fun pair(args:Array<String>) {
        val url=args.firstOrNull { it.startsWith("--manager-url=") }?.substringAfter('=')?.trimEnd('/') ?: error("--manager-url=https://관리주소 를 지정하세요")
        val uri=URI(url)
        require(uri.scheme=="https" && uri.host!=null && uri.userInfo==null && uri.query==null && uri.fragment==null && uri.path.isNullOrEmpty()) { "HTTPS 관리 주소를 입력하세요" }
        require(!identityFile.exists()) { "이미 등록된 실행기입니다. 등록을 폐기한 뒤 다시 등록하세요" }
        val console=System.console()
        if(console==null) { print("실행기 등록 코드: ");System.out.flush() }
        val code=console?.readPassword("실행기 등록 코드: ")?.concatToString()
            ?: System.`in`.bufferedReader().readLine()?.trim()
            ?: error("등록 코드를 입력하세요")
        require(code.length in 30..100)
        val pair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val publicKey=Base64.getUrlEncoder().withoutPadding().encodeToString(pair.public.encoded)
        val platform=if(System.getProperty("os.name").startsWith("Windows")) "WINDOWS" else "MAC"
        val version=RunnerAgent.version()
        val body=mapper.writeValueAsBytes(RunnerPairRequest(code,publicKey,platform,version))
        val client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NEVER).build()
        val response=client.send(HttpRequest.newBuilder(URI("$url/api/runners/pair")).timeout(Duration.ofSeconds(30)).header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),HttpResponse.BodyHandlers.ofByteArray())
        check(response.statusCode()==200) { "실행기 등록 실패: HTTP ${response.statusCode()}" }
        val result=mapper.readValue<Map<String,String>>(response.body())
        val identity=RunnerIdentity(url,result.getValue("id"),result.getValue("name"),Base64.getUrlEncoder().withoutPadding().encodeToString(pair.private.encoded),platform)
        privateFile(identityFile,mapper.writeValueAsBytes(identity))
        println("실행기 등록 완료: ${identity.name}. --runner 로 연결을 시작하세요.")
    }
}

class RunnerAgent(private val home:Path,private val identity:RunnerIdentity,updateService:RunnerUpdater?=null,private val supervisedRestart:Boolean=System.getenv("RUNNER_BOOTSTRAP_PROTOCOL")?.toIntOrNull()?.let {it>=1}==true):WebSocket.Listener {
    private val serviceBootId=UUID.randomUUID().toString()
    internal var restartProcess:()->Unit={kotlin.system.exitProcess(75)}
    /**
     * Exit 75 is only a handoff if the supervisor that launched this layer is still waiting for it. On Windows the supervisor
     * can disappear while this child keeps running (observed: parent PID gone, child alive); exiting then leaves the computer
     * offline and the next cold start runs the old version. The launching parent is captured once: macOS/Linux reparent an
     * orphan to launchd/init (a live parent()), while the captured handle's isAlive also compares start time against PID reuse.
     */
    internal var supervisorAlive:()->Boolean=ProcessHandle.current().parent().orElse(null).let {launcher->{launcher?.isAlive==true}}
    // A newer manager may add fields to messages and instances; ignore them instead of dropping the whole command.
    private val mapper=jacksonObjectMapper().configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,false)
    private val client=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(15)).build()
    private val workers=Executors.newCachedThreadPool()
    @Volatile private var updatePauseRequested=false
    @Volatile private var pauseAfterDownload=false
    private val preparing=ConcurrentHashMap.newKeySet<String>()
    private val lifecycle=Any()
    private val updater=updateService ?: if(System.getenv("RUNNER_PACKAGE_HOME")!=null) RunnerUpdater(home,version()) {state->
        if(state.phase=="READY" && pauseAfterDownload && supervisorAlive())updatePauseRequested=true
        send(RunnerMessage("update-status",detail=mapper.writeValueAsString(state)))
        // Mirror into the component status; the current waitReason (if any) is kept by the coordinator on WAITING.
        val stage=when(state.phase){"CHECKING"->"CHECKING";"DOWNLOADING"->"DOWNLOADING";"VERIFYING"->"VERIFYING";"READY","WAITING","PAUSING"->"WAITING";"FAILED"->"FAILED";"CURRENT","IDLE"->"IDLE";else->null}
        if(stage!=null){
            val previous=coordinator.current(UpdateComponents.RUNNER_CONTROL)
            val reason=if(stage=="WAITING")(previous?.waitReason ?: if(state.phase=="READY")"APPLY_WHEN_SAFE" else "CONDITIONS")else null
            val held=state.recovery?.takeIf {it.blockedVersion!=null && it.blockedVersion==state.latest}
            val error=when {
                stage!="FAILED" -> null
                held!=null -> "실행기 적용 보류 · "+(held.rejection ?: held.block)
                else -> "업데이트 확인·다운로드·검증 실패 (상세는 실행기 로그)"
            }
            coordinator.update(UpdateComponents.RUNNER_CONTROL,version(),state.latest,stage,waitReason=reason,error=error)
            reportUpdateDetail()
        }
    } else null
    @Volatile private var lastUpdateCheck=0L
    internal val javaRuntimes:JavaRuntimes by lazy {JavaRuntimes(Path.of(javaBin()),identity.platform=="WINDOWS")}
    @Volatile private var lastRuntimeReport=0L
    private val connection=AtomicReference<WebSocket?>()
    @Volatile private var closed=CountDownLatch(1)
    private val textBuffer=StringBuilder()
    private val binaryBuffer=ByteArrayOutputStream()
    private val sendLock=Any()
    private val tcpRelayAllowed=System.getenv("RUNNER_TCP_RELAY_ENABLED")=="true" || home.resolve("tcp-relay-enabled").let {it.isRegularFile() && it.readText().trim()=="true"}
    private val llmAllowed=System.getenv("RUNNER_LLM_ENABLED")=="true" || home.resolve("llm-enabled").let {it.isRegularFile() && it.readText().trim()=="true"}
    private val llmBusy=java.util.concurrent.atomic.AtomicBoolean()
    private val llmTasks=ConcurrentHashMap<String,java.util.concurrent.FutureTask<Unit>>()
    private fun cancelLlmTasks(){llmTasks.values.forEach {it.cancel(true)};llmTasks.clear()}
    private fun submitLlm(message:RunnerMessage){
        val key=message.token ?: return
        val task=java.util.concurrent.FutureTask<Unit> {llmChat(key,message.state.orEmpty(),message.command.orEmpty(),message.detail=="THINK");Unit}
        if(llmTasks.putIfAbsent(key,task)!=null)return
        workers.submit {try{task.run()}finally{llmTasks.remove(key,task)}}
    }
    @Volatile private var tcpRelay:TcpRelayPeer?=null
    private val standingSshConsent=StandingSshConsentStore(home,identity.id,identity.managerUrl)
    private val supportSsh=SupportSshClient(home,identity.managerUrl,standingSshConsent::read)
    @Volatile private var sessionToken:String?=null
    /** Direct relay (DRP1) survives manager disconnects; only local consent withdrawal or process exit tears it down. */
    @Volatile private var directSable=false
    private val directRelay=DirectRelayRunnerRole(home,::send,{id->configs[id]?.takeIf {processes[id]?.isAlive==true && id in ready && id !in stopping}?.port},{id->processes[id]?.isAlive==true && id in ready && id !in stopping},diagnosticName="relay-runner")
    private val processes=ConcurrentHashMap<String,Process>()
    private val gameStreams=ConcurrentHashMap<Int,Socket>()
    private val configs=ConcurrentHashMap<String,Instance>()
    private val uploading=ConcurrentHashMap.newKeySet<String>()
    private val operationLocks=ConcurrentHashMap<String,Any>()
    private val editPublisher=DeferredWorkspaceEdits(warning={id,e->send(RunnerMessage("log",id,"warn",version(),"파일 변경 복사본 준비 대기: "+e.message.orEmpty().take(300)))})
    private fun publishEdits(id:String) {
        editPublisher.mark(id) {
            synchronized(operationLocks.computeIfAbsent(id){Any()}) {
                val config=configs[id]
                if(config==null || !config.syncEnabled() || !localEdits(id).exists())true
                else if(processes[id]?.isAlive==true || orphanAlive(id) || dirty(id).exists() || workspaces[id]?.busy()==true || preparing.contains(id))false
                else {
                    val revision=localEdits(id).readText()
                    // A ready copy left by a prior failed announcement is re-announced, not duplicated.
                    val snapshot=snapshots(id).list().firstOrNull {it.ready.editOnly && it.ready.localRevision==revision}
                        ?: snapshots(id).capture(serverDir(id),null,null,revision,editOnly=true)
                    val response=announceSnapshot(id,snapshot.ready)
                    // A rejected edit revision was never enqueued centrally. Do not let that private copy block newer edits.
                    if(response.statusCode()==409)snapshots(id).remove(snapshot)
                    transferResponse(response,"파일 변경 복사본 접수 대기")
                    workers.submit {uploadSnapshots(id)};true
                }
            }
        }
    }
    private val stopMonitors=ConcurrentHashMap<String,StopMonitor>()
    private val stopTimeouts=ConcurrentHashMap.newKeySet<String>()
    private val idleStops=ConcurrentHashMap.newKeySet<String>()
    private val stopping=ConcurrentHashMap.newKeySet<String>()
    private val forcedStops=ConcurrentHashMap.newKeySet<String>()
    private val ready=ConcurrentHashMap.newKeySet<String>()
    private val activity=ConcurrentHashMap<String,AtomicLong>()
    private val query=MinecraftQuery()
    private val queryPorts=ConcurrentHashMap<String,Int>()
    private val sableRegistrations=ConcurrentHashMap<String,CompletableFuture<Boolean>>()
    private val sable by lazy { SableRunner(client,identity.managerUrl,{udpHeaders()},
        {port->gameStreams.entries.firstOrNull {it.value.localPort==port && !it.value.isClosed}?.let {entry->streamInstances[entry.key]?.let {it to entry.key}}},
        {stream->streamInstances[stream]?.let {id->configs[id]?.takeIf {processes[id]?.isAlive==true && id in ready && id !in stopping}?.port}},
        {id,stream,token->
            val result=CompletableFuture<Boolean>();sableRegistrations[token]=result
            try {send(RunnerMessage("sable-register",id,streamId=stream,token=token)) && result.get(1200,TimeUnit.MILLISECONDS)}catch(_:Exception){false}finally{sableRegistrations.remove(token)}
        }) }
    private val streamInstances=ConcurrentHashMap<Int,String>()
    /** Player data is queued per connection. A game that stopped reading must not block the listener that also delivers its forced stop. */
    private val gameWriters=ConcurrentHashMap<Int,RelaySocketWriter>()
    private val gameWriteBudget=RelayByteBudget()
    private fun udpHeaders():Map<String,String> {
        val timestamp=System.currentTimeMillis();val nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(24).also {SecureRandom().nextBytes(it)})
        val bytes="sm-runner-udp-v1\n${identity.id}\n$timestamp\n$nonce\n".toByteArray()
        val signature=Signature.getInstance("Ed25519").apply {initSign(signingKey());update(bytes)}.sign()
        return mapOf("X-SM-Runner-Id" to identity.id,"X-SM-Timestamp" to timestamp.toString(),"X-SM-Nonce" to nonce,"X-SM-Signature" to Base64.getUrlEncoder().withoutPadding().encodeToString(signature))
    }

    private val metrics=ProcessMetrics()
    private val folders=RunnerFolders(home)
    private fun instanceRoot(id:String)=home.resolve("instances").resolve(id)
    private fun diagnosticRoot(id:String)=configs[id]?.diagnosticSession?.let {sid->
        require(UUID.fromString(sid).toString()==sid);instanceRoot(id).resolve("diagnostics").resolve(sid)
    }
    private val workspaces=ConcurrentHashMap<String,RunnerWorkspace>()
    private val installationProcesses=ConcurrentHashMap<String,Process>()
    private fun serverDir(id:String)=diagnosticRoot(id)?.resolve("server") ?: folders.directory(id)
    private fun dirty(id:String)=instanceRoot(id).resolve("dirty")
    private fun markDirty(id:String,process:Process) {
        val started=(process as? HostedProcess)?.startMillis ?: process.info().startInstant().orElse(Instant.now()).toEpochMilli()
        atomicText(dirty(id),"${process.pid()}|$started")
    }
    private fun orphanAlive(id:String):Boolean {
        val marker=dirty(id)
        if(!marker.exists() || processes[id]?.isAlive==true)return false
        val parts=runCatching { marker.readText().trim().split('|') }.getOrNull() ?: return true
        // Without a PID, as after a power failure, the marker cannot answer. Never assume the world is idle only because of that.
        val pid=parts[0].toLongOrNull()?.takeIf {parts.size==2} ?: return !nothingRuns(id,marker)
        val started=parts[1].toLongOrNull() ?: return !nothingRuns(id,marker)
        val process=ProcessHandle.of(pid).orElse(null) ?: return false
        return process.isAlive && process.info().startInstant().orElse(null)?.toEpochMilli()==started
    }
    /**
     * For a [marker] that does not name its process any more: true only when the resident host keeps no living game for this server, nobody
     * holds its world, and no Java program of this user that is old enough to be that game still runs.
     */
    private fun nothingRuns(id:String,marker:Path):Boolean=runCatching {
        if(hosted?.verifiedHostStatus()?.any {it.id==id && it.alive}==true)return@runCatching false
        if(!folders.worldFree(id))return@runCatching false
        val written=marker.getLastModifiedTime().toInstant().plusSeconds(60)
        val own=ProcessHandle.current();val user=own.info().user().orElse(null)
        val known=setOfNotNull(own.pid(),own.parent().orElse(null)?.pid(),runCatching {GameHostClient.readEndpoint(home)?.pid}.getOrNull())+
            hosted?.hostStatus().orEmpty().filter {it.id!=id}.map {it.pid}
        ProcessHandle.allProcesses().noneMatch {process->
            val info=process.info();val command=info.command().orElse(null)
            process.pid() !in known && (user==null || info.user().orElse(user)==user) && info.startInstant().orElse(java.time.Instant.EPOCH)<=written &&
                command!=null && Path.of(command).fileName.toString().lowercase().removeSuffix(".exe") in setOf("java","javaw")
        }
    }.getOrDefault(false)
    private fun committedHeapMb()=processes.values.filter { it.isAlive }.sumOf { p -> configs.values.firstOrNull { processes[it.id]===p }?.memoryMb?.toLong() ?: 0 }
    /** Java list + memory of this machine, so the manager can offer real choices and limits instead of its own. */
    internal fun reportRuntime(rescan:Boolean=false) {
        lastRuntimeReport=System.currentTimeMillis()
        runCatching {
            val report=RunnerRuntimeReport(javaRuntimes.list(rescan),RunnerMemory.current(committedHeapMb()),features=RunnerRuntimeReport.CURRENT)
            send(RunnerMessage("runtime-capability",state="JAVA_SELECT_V1",detail=mapper.writeValueAsString(report)))
        }
    }
    private fun javaBin()=Path.of(System.getProperty("java.home"),"bin",if(identity.platform=="WINDOWS") "java.exe" else "java").toString()
    private fun signingKey()=KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(Base64.getUrlDecoder().decode(identity.privateKey)))
    // ---- Resident game host -------------------------------------------------------------------------------------
    @Volatile private var hosted:HostedGames?=null
    private var lastHostedRelayReport=System.nanoTime()-java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
    private val hostMode=HostModeStore(home)
    @Volatile var hostModeState=HostModeState()
    private val hostInit=java.util.concurrent.atomic.AtomicBoolean()
    private fun hostedAlive(id:String)=processes[id].let {it is HostedProcess && it.isAlive}
    /** Decides once per control-layer start whether games run through the resident host, then re-attaches survivors. */
    private fun initHost() {
        if(!hostInit.compareAndSet(false,true))return
        // Listed before a game can be attached or stopped, so this process is not writing any of them.
        val unfinished=runCatching {home.resolve("instances").listDirectoryEntries().flatMap {val copies=snapshots(it.name);copies.unfinished().map {folder->copies to folder}}}.getOrDefault(emptyList())
        if(unfinished.isNotEmpty())workers.submit {val cleared=unfinished.count {(copies,folder)->copies.discard(folder)};System.err.println("${Instant.now()} 중단된 종료 복사본 ${unfinished.size}개 중 ${cleared}개를 정리했습니다")}
        val jar=currentJarPath()
        if(jar==null){hostModeState=HostModeState("LEGACY","설치된 JAR가 아닌 개발·테스트 실행");return}
        val windows=identity.platform=="WINDOWS"
        val candidate=HostedGames(home,"runner-${RunnerAgent.version()}",{GameHostMain.spawnDetached(home,javaBin(),jar,windows)},retryMillis=15000)
        // A game from the previous layout that is still alive is neither adopted nor killed; the split waits for its normal stop.
        val owned=if(GameHostClient.readEndpoint(home)!=null)candidate.adoptable().toSet() else emptySet()
        val root=home.resolve("instances")
        val legacy=if(root.exists())root.listDirectoryEntries().filter {it.isDirectory() && it.name !in owned && orphanAlive(it.name)}.map {it.name} else emptyList()
        hostModeState=hostMode.evaluate(legacy)
        if(hostModeState.mode!="SERVICE"){candidate.close();return}
        if(candidate.connection()==null){check(!HostLifecycle.endpointHostMayBeAlive(home)) {"기존 상주 서비스와 통신하지 못해 제어 계층 시작을 중단합니다."};hostModeState=hostMode.fallback("상주 서비스를 시작하지 못해 이전 방식으로 실행합니다: ${candidate.lastError}");return}
        hosted=candidate
        candidate.onRelay {body->runCatching {send(mapper.readValue<RunnerMessage>(body))}}
        owned.forEach {id->
            val config=configs[id] ?: runCatching {mapper.readValue<Instance>(instanceRoot(id).resolve("instance.json").readText())}.getOrNull() ?: return@forEach
            configs[id]=config
            val process=candidate.adopt(id,ConsolePosition.load(instanceRoot(id).resolve("console.seq"))) ?: return@forEach
            if(!dirty(id).exists())markDirty(id,process)
            processes[id]=process
            // The query port was written to server.properties by the start that launched this process.
            runCatching {Properties().also {p->serverDir(id).resolve("server.properties").inputStream().use(p::load)}.getProperty("query.port")?.toInt()}.getOrNull()?.let {queryPorts[id]=it}
            activity[id]=AtomicLong()
            // `ready` is restored by the replayed "Done" line in watch(); an already-running server is reported as RUNNING at once.
            val wasReady=(process as? HostedProcess)?.readyAtAttach==true
            if(wasReady)ready.add(id)
            send(RunnerMessage("state",id,if(wasReady)"RUNNING" else "STARTING",version(),"제어 계층 업데이트 후 상주 서비스에서 다시 연결",pid=process.pid()))
            watch(id,config,process,CrashReports.snapshot(serverDir(id)),fresh=false)
        }
    }
    private fun currentJarPath()=GameHostMain.packagedJar(RunnerAgent::class.java)
    /** Hosted games are not killed by a control-layer shutdown; only the console position is remembered. */
    private fun detachHosted() {
        processes.forEach {(id,p)->(p as? HostedProcess)?.savePosition(instanceRoot(id).resolve("console.seq"))}
        hosted?.close()
    }
    fun hostStatus()=hosted?.hostStatus() ?: emptyList()
    fun initializeController(ready:()->Unit={}) {initHost();ready()}
    fun connectLoop() {
        initHost()
        closed=CountDownLatch(1)
        val timestamp=System.currentTimeMillis()
        val nonce=ByteArray(24).also { SecureRandom().nextBytes(it) }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
        val bytes="sm-runner-v1\n${identity.id}\n$timestamp\n$nonce\n".toByteArray()
        val signature=Signature.getInstance("Ed25519").apply { initSign(signingKey());update(bytes) }.sign()
        val encoded=Base64.getUrlEncoder().withoutPadding().encodeToString(signature)
        val uri=URI(identity.managerUrl.replaceFirst("https://","wss://")+"/api/runners/connect")
        val socket=try {client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(20))
            .header("X-SM-Runner-Id",identity.id).header("X-SM-Timestamp",timestamp.toString())
            .header("X-SM-Nonce",nonce).header("X-SM-Signature",encoded)
            .buildAsync(uri,this).join()}catch(e:Exception){directRelay.controlEvent("manager_connect_failed",mapOf("errorType" to relayError(e)));throw e}
        connection.set(socket)
        if(socket.isOutputClosed) closed.countDown()
        if(connectionWatch.compareAndSet(false,true))Thread({while(true){Thread.sleep(5000);runCatching {dropSilentConnection()}}},"manager-connection-watch").apply {isDaemon=true;start()}
        try { while(closed.count>0 && socket.isOutputClosed.not()) {
            val now=System.currentTimeMillis()
            val updateClient=updater
            if(updateClient!=null && now-lastUpdateCheck>6*60*60*1000L) {
                lastUpdateCheck=now
                workers.submit { checkRunnerUpdate() }
            }
            if(restartForUpdate()) kotlin.system.exitProcess(75)
            if(updateClient!=null && lastRecovery!=updateClient.status().recovery)reportUpdate()
            step("상주 서비스 교체 확인") {tryReplaceHost()}
            if(unansweredSince==null)unansweredSince=System.nanoTime()
            send(RunnerMessage("heartbeat",version=version()));sable.heartbeat();step("인계 보고") {sendHandoffReports()};standingSshConsent.read().let {send(RunnerMessage("standing-ssh-consent",detail=it?.fingerprint,token=it?.consentId))}
            if(now-lastRuntimeReport>=30_000)workers.submit {reportRuntime()}
            val resident=hosted
            step("중계 확인") { if(resident==null)directRelay.tick()
            else if(System.nanoTime()-lastHostedRelayReport>=java.util.concurrent.TimeUnit.SECONDS.toNanos(10)) {
                // Restore callback + request a fresh consent/status after any resident-host reconnect.
                if(resident.relaySession())lastHostedRelayReport=System.nanoTime()
            } }
            home.resolve("instances").takeIf {it.exists()}?.listDirectoryEntries()?.filter {it.resolve("local-edits.pending").exists()}?.forEach {dir->
                val id=dir.name
                if(configs[id]==null)runCatching {configs[id]=mapper.readValue<Instance>(dir.resolve("instance.json").readText())}
                publishEdits(id)
            }
            step("업데이트 상태 보고") {reportUpdate()}
            reportFolders()
            if(sessionToken!=null)recoverHostedExits()
            home.resolve("instances").takeIf {it.exists()}?.listDirectoryEntries()?.forEach {dir->dir.resolve("install-result.json").takeIf {it.exists()}?.let {file->runCatching {send(mapper.readValue<RunnerMessage>(file.readText()))}}}
            processes.forEach { (id,process) -> runCatching {report(id,process)} }
            if(sessionToken!=null) home.resolve("instances").takeIf { it.exists() }?.let { root -> Files.list(root).use { dirs -> dirs.filter(::awaitsHandoff).forEach { dir ->
                val id=dir.fileName.toString()
                configs[id] ?: runCatching { mapper.readValue<Instance>(dir.resolve("instance.json").readText()) }.getOrNull()?.let { configs[id]=it }
                if(configs[id]==null)workers.submit {if(restoreSettings(id) && configs[id]!=null)uploadStopped(id)}
                if(configs[id]!=null) {
                    if(orphanAlive(id))send(RunnerMessage("state",id,"UNKNOWN",version(),"실행기 재시작 전 프로세스가 실행 중이어서 데이터 인계를 보류합니다"))
                    else workers.submit { uploadStopped(id) }
                }
            } } }
            if(sessionToken!=null)home.resolve("instances").takeIf {it.exists()}?.let {root->Files.list(root).use {paths->paths.filter {it.resolve("folder-import.pending").exists()}.forEach {dir->
                runCatching {val config=dir.resolve("instance.json").readText();val request=dir.resolve("folder-import.pending").readText();workers.submit {importFolder(dir.fileName.toString(),config,request)}}
            }}}
            closed.await(10,TimeUnit.SECONDS)
        } } finally {
            // Also after a failed step above: a half-closed session would keep its players connected to nothing.
            sessionToken=null;connection.set(null);runCatching {socket.abort()}
            runCatching {sable.disconnect()};streamInstances.clear();sableRegistrations.values.forEach {it.complete(false)};sableRegistrations.clear()
            runCatching {tcpRelay?.close()};tcpRelay=null
            runCatching {supportSsh.stopStanding()}
            workspaces.values.forEach {runCatching {it.dropUploads()}}
            gameWriters.values.forEach {it.close("MANAGER_DISCONNECTED")};gameWriters.clear()
            gameStreams.values.forEach { runCatching { it.close() } };gameStreams.clear()
        }
    }
    private val stepFailures=ConcurrentHashMap<String,String>()
    /** One server's damaged file or a full disk may cost its own step, but never the connection that all servers of this computer share. */
    private fun step(name:String,action:()->Unit) {
        val failure=try {action();null} catch(e:Exception) {"${e.javaClass.simpleName}: ${e.message.orEmpty().take(200)}"}
        if(failure==null)stepFailures.remove(name)
        else if(stepFailures.put(name,failure)!=failure)System.err.println("${Instant.now()} 실행기 정기 작업 실패 ($name): $failure")
    }
    /** Also true when the stopped copies of a server cannot be read: its upload then reports the problem for that server alone. */
    private fun copiesWaiting(id:String)=runCatching {snapshots(id).list().isNotEmpty()}.getOrDefault(true)
    private fun awaitsHandoff(dir:Path):Boolean {
        val id=dir.fileName.toString()
        return dir.isDirectory() && ((dir.resolve("dirty").exists() || dir.resolve("local-stop.ack-pending.json").exists()) && processes[id]?.isAlive!=true || copiesWaiting(id))
    }
    private val connectionWatch=java.util.concurrent.atomic.AtomicBoolean()
    /** When the first heartbeat went out that nothing has come back for since. */
    @Volatile private var unansweredSince:Long?=null
    /** Managers from before the heartbeat reply stay silent, so silence only means something after the first reply on a connection. */
    @Volatile private var heartbeatAnswered=false
    /**
     * A connection can end without either side being told, for example after sleep or a network change. Every sender then waits on it,
     * including the console reader of each server, until the operating system gives up many minutes later.
     */
    internal fun dropSilentConnection(limitMillis:Long=45_000):Boolean {
        val socket=connection.get() ?: return false;val since=unansweredSince ?: return false
        if(!heartbeatAnswered || System.nanoTime()-since<TimeUnit.MILLISECONDS.toNanos(limitMillis))return false
        System.err.println("${Instant.now()} 관리 서버의 응답이 없어 연결을 다시 맺습니다")
        runCatching {directRelay.controlEvent("manager_connection_silent",emptyMap())}
        socket.abort() // Releases every waiting sender, but does not call the listener.
        if(connection.get()===socket){cancelLlmTasks();closed.countDown()}
        return true
    }
    private var lastRecovery:RunnerRecovery?=null
    private fun reportUpdate(){
        val status=updater?.status() ?: RunnerUpdateStatus("UNSUPPORTED")
        lastRecovery=status.recovery
        send(RunnerMessage("update-status",detail=mapper.writeValueAsString(status)))
    }
    fun requestUpdate(pause:Boolean,version:String?=null,allowPrerelease:Boolean=false,allowRollback:Boolean=false) {
        if(pause)pauseAfterDownload=true
        workers.submit {checkRunnerUpdate(version,allowPrerelease,allowRollback)}
    }
    private fun checkRunnerUpdate(targetVersion:String?=null,allowPrerelease:Boolean=false,allowRollback:Boolean=false,retry:Boolean=false) {
        val service=updater ?: run {reportUpdate();return}
        runCatching {if(targetVersion==null)service.check() else if(retry)service.retryVerified(targetVersion,allowPrerelease,allowRollback) else service.install(targetVersion,allowPrerelease,allowRollback)}.onFailure {
            System.err.println("실행기 업데이트 확인 실패: ${it.javaClass.simpleName}")
            coordinator.update(UpdateComponents.RUNNER_CONTROL,version(),service.status().latest,"FAILED",error=UpdateRedaction.text(it.message ?: "업데이트 검증 실패"));reportUpdateDetail()
        }
        if(service.pending()) {
            // Pausing transfers only makes sense if a supervisor can apply the update; otherwise they would stay blocked.
            if(pauseAfterDownload && supervisorAlive())updatePauseRequested=true
            service.phase(if(updatePauseRequested && processes.values.none {it.isAlive})"PAUSING" else "WAITING")
        } else if(service.status().phase in setOf("CURRENT","FAILED")){pauseAfterDownload=false}
    }
    private fun reserveUpload(id:String)=synchronized(lifecycle){!updatePauseRequested && !hostReplacing && uploading.add(id)}
    private fun updateCheckpoint(){
        if(updatePauseRequested)throw RetryTransfer("서명된 실행기 업데이트를 위해 전송을 잠시 중지했습니다. 재연결 후 이어받습니다")
        if(hostReplacing)throw RetryTransfer("상주 서비스를 교체하는 중입니다. 잠시 후 다시 시도하세요")
    }
    private val activation=ActivationGuard(home)
    /** Called once the new layer has a manager session; the host attach already happened in initHost(). */
    private fun confirmActivation() {
        val failed=home.resolve("failed-update-version.txt").takeIf {it.exists()}?.readText()?.trim()
        val recovery=updater?.status()?.recovery
        val target=coordinator.current(UpdateComponents.RUNNER_CONTROL)?.target
        if(target!=null && target!=version() && recovery?.blockedVersion==target){
            coordinator.update(UpdateComponents.RUNNER_CONTROL,version(),target,"FAILED",error="실행기 적용 보류 · "+(recovery.rejection ?: recovery.block))
        }else coordinator.reconcileStart(UpdateComponents.RUNNER_CONTROL,version(),failed)
        // A manager session after sleep proves connectivity now. A wall-clock
        // deadline alone cannot invalidate this running, attached controller.
        if(activation.confirm(version())) {
            coordinator.update(UpdateComponents.RUNNER_CONTROL,version(),null,"DONE",message="관리 서버와 상주 서비스 연결 확인")
        } else if(System.getenv("RUNNER_RECOVERY_PROTOCOL")!="1") when(val outcome=activation.check(version())) {
            is ActivationGuard.Outcome.Waiting -> {activation.confirm(version());coordinator.update(UpdateComponents.RUNNER_CONTROL,version(),null,"DONE",message="새 제어 계층이 관리 서버와 상주 서비스에 연결됐습니다")}
            is ActivationGuard.Outcome.RolledBack -> coordinator.update(UpdateComponents.RUNNER_CONTROL,outcome.restored,outcome.failed,"FAILED",error=outcome.reason)
            is ActivationGuard.Outcome.NotApplied -> coordinator.update(UpdateComponents.RUNNER_CONTROL,outcome.running,outcome.target,"WAITING",waitReason=if(supervisorAlive())"APPLY_WHEN_SAFE" else "SUPERVISOR_MISSING",
                message="이전 종료 때 실행기 감독 프로세스가 업데이트를 적용하지 않았습니다 · 서명된 ${outcome.target}은 대기 상태로 유지")
            else -> {}
        }
        hosted?.let {h->
            val host=h.hostVersion()
            if(host!=null)coordinator.update(UpdateComponents.GAME_HOST,host,if(host!=version())version() else null,if(host!=version())"WAITING" else "DONE",waitReason=if(host!=version())"HOST_REPLACED_WHEN_IDLE" else null)
        }
        tidyUpdates()
    }
    private val updatesTidied=java.util.concurrent.atomic.AtomicBoolean()
    /** Once per start, and only by a version that has proven itself by reaching the manager. */
    private fun tidyUpdates() {
        val service=updater ?: return
        if(updatesTidied.compareAndSet(false,true))workers.submit {step("예전 업데이트 정리") {
            val removed=service.tidy(setOfNotNull(hosted?.hostVersion(),GameHostClient.readEndpoint(home)?.version))
            if(removed.isNotEmpty())System.err.println("${Instant.now()} 예전 업데이트 파일을 정리했습니다: ${removed.joinToString(", ")}")
        }}
    }
    // ---- Resident host replacement (GAME_HOST) --------------------------------------------------------------------
    // The control layer can be updated while games run, but the host itself is only swapped when it owns nothing:
    // no game, no preparation/transfer/install, and no relay player. New work is refused while the swap is in progress.
    @Volatile private var hostReplacing=false
    private val hostReplaceBusy=java.util.concurrent.atomic.AtomicBoolean()
    private var hostReplaceNotBefore=0L
    private var hostDrainSince=0L
    private var hostReplaceFailures=0
    private var lastHostWait=""
    private fun hostWait(running:String,reason:String,detail:String?) {
        coordinator.update(UpdateComponents.GAME_HOST,running,version(),"WAITING",waitReason=reason,waitDetail=detail)
        val signature="$reason|$detail";if(signature!=lastHostWait){lastHostWait=signature;reportUpdateDetail()}
    }
    /** Must run under [lifecycle]: the same lock every admission of new work takes. */
    private fun hostReplacementBlocker():Pair<String,String>? {
        val alive=processes.values.count {it.isAlive}
        if(alive>0)return "GAME_RUNNING" to "서버 ${alive}개가 실행 중입니다. 모두 종료되면 자동으로 교체합니다"
        val root=home.resolve("instances")
        val dirs=if(root.exists())root.listDirectoryEntries().filter {it.isDirectory()} else emptyList()
        if(dirs.any {orphanAlive(it.name)})return "LEGACY_GAME_RUNNING" to "이전 방식으로 실행 중인 서버가 있습니다. 정상 종료 후 교체합니다"
        if(preparing.isNotEmpty())return "SERVER_PREPARING" to "서버 준비·설치 작업이 끝나면 자동으로 교체합니다"
        if(installationProcesses.values.any {it.isAlive})return "INSTALL_ACTIVE" to "서버 설치가 끝나면 자동으로 교체합니다"
        if(uploading.isNotEmpty() || workspaces.values.any {it.busy()})return "TRANSFER_ACTIVE" to "파일 전송이 끝나면 자동으로 교체합니다"
        if(stopping.isNotEmpty())return "STOP_IN_PROGRESS" to "서버 종료가 끝나면 자동으로 교체합니다"
        if(dirs.any {(it.resolve("dirty").exists() && !hostedAlive(it.name)) || it.resolve("folder-import.pending").exists()})return "DIRTY_HANDOFF_PENDING" to "파일 인계가 끝나면 자동으로 교체합니다"
        return null
    }
    private fun hostRefusalDetail(reason:String,streams:Int)=when(reason) {
        "RELAY_STREAMS_ACTIVE" -> "플레이어 연결 ${streams}개가 끝나면 자동으로 교체합니다 (신규 접속은 잠시 막힙니다)"
        "RELAY_SERVICE_ACTIVE" -> "이 상주 서비스는 중계 배출을 지원하지 않는 이전 버전입니다. 게임·접속이 없을 때 정상 종료 후 다시 시작해야 교체됩니다"
        "GAME_RUNNING" -> "서버가 실행 중입니다. 모두 종료되면 자동으로 교체합니다"
        "HOST_UNREACHABLE" -> "상주 서비스와 통신하지 못했습니다. 다시 시도합니다"
        "HOST_IDENTITY_MISMATCH","NOT_A_HOST_PROCESS","HOST_PROCESS_MISSING","HOST_ENDPOINT_MISSING" -> "상주 서비스의 PID·시작 시각을 확인하지 못해 교체하지 않았습니다"
        else -> "상주 서비스 교체를 보류했습니다 ($reason)"
    }
    /** Called from the connection loop; cheap when there is nothing to do. One attempt at a time, retried every few seconds. */
    fun tryReplaceHost() {
        val h=hosted ?: return
        val running=h.hostVersion() ?: h.connection()?.hostVersion ?: return
        if(running==version() && !h.outdated(version())) {
            if(coordinator.reconcileHost(running,version())){hostReplaceFailures=0;lastHostWait="";reportUpdateDetail()}
            return
        }
        if(hostModeState.mode!="SERVICE" || updatePauseRequested || currentJarPath()==null)return
        val now=System.currentTimeMillis()
        if(now<hostReplaceNotBefore)return
        if(!hostReplaceBusy.compareAndSet(false,true))return
        hostReplaceNotBefore=now+3000
        try {replaceHost(h,running)}
        catch(e:Exception) {
            hostReplacing=false;runCatching {h.connection()?.cancelReplacement()}
            hostWait(running,"HOST_REPLACE_ERROR","상주 서비스 교체 중 오류가 발생해 다시 시도합니다 (${e.javaClass.simpleName})")
        } finally {hostReplaceBusy.set(false)}
    }
    private fun replaceHost(h:HostedGames,running:String) {
        val blocker=synchronized(lifecycle) {hostReplacementBlocker() ?: run {hostReplacing=true;null}}
        if(blocker!=null){hostWait(running,blocker.first,blocker.second);return}
        try {
            val client=h.connection()
            if(client==null){hostWait(running,"HOST_UNREACHABLE","상주 서비스에 연결하지 못했습니다. 다시 시도합니다");return}
            val result=HostLifecycle.replaceIdleHost(home,client)
            if(!result.done) {
                if(result.reason=="RELAY_STREAMS_ACTIVE") {
                    val now=System.currentTimeMillis();if(hostDrainSince==0L)hostDrainSince=now
                    // A drain that never ends must not keep new servers out: give the players up to 90 seconds, then back off.
                    if(now-hostDrainSince>90_000){client.cancelReplacement();hostDrainSince=0;hostReplaceNotBefore=now+60_000;hostWait(running,"RELAY_STREAMS_ACTIVE","플레이어 연결이 90초 안에 끝나지 않아 교체를 취소했습니다. 1분 뒤 다시 시도합니다");return}
                } else hostDrainSince=0
                val reason=result.reason ?: "HOST_NOT_READY"
                hostWait(running,reason,hostRefusalDetail(reason,result.streams))
                if(reason!="RELAY_STREAMS_ACTIVE")hostReplaceNotBefore=System.currentTimeMillis()+(if(reason=="RELAY_SERVICE_ACTIVE")60_000 else 5000)
                return
            }
            hostDrainSince=0
            coordinator.update(UpdateComponents.GAME_HOST,running,version(),"APPLYING",message="상주 서비스를 현재 버전으로 교체합니다")
            val next=h.connection()
            if(next==null || next.hostVersion!=version()) {
                hostReplaceFailures++
                coordinator.update(UpdateComponents.GAME_HOST,running,version(),"FAILED",error="새 상주 서비스를 시작하지 못했습니다: ${h.lastError ?: next?.hostVersion ?: "응답 없음"}")
                reportUpdateDetail()
                // No game can exist here, so retrying is safe. After repeated failures the supervisor restores the previous version, which starts its own host.
                if(hostReplaceFailures>=3){System.err.println("새 상주 서비스 시작 반복 실패 · 이전 버전 복구를 요청합니다");kotlin.system.exitProcess(3)}
                return
            }
            hostReplaceFailures=0
            next.onRelay={body->runCatching {send(mapper.readValue<RunnerMessage>(body))}}
            next.relaySession()
            coordinator.update(UpdateComponents.GAME_HOST,next.hostVersion,null,"DONE",message="상주 서비스가 ${next.hostVersion}으로 교체됐습니다")
            lastHostWait="";reportUpdateDetail()
        } finally {hostReplacing=false}
    }
    // ---- Update status (component, stage, wait reason, durable log) -----------------------------------------------
    private val coordinator=UpdateCoordinator(home)
    private fun pendingProps():java.util.Properties? {
        val version=runCatching {home.resolve("updates/pending.txt").readText().trim()}.getOrNull() ?: return null
        return runCatching {java.util.Properties().also {p->home.resolve("updates/$version/update.properties").inputStream().use(p::load)}}.getOrNull()
    }
    private fun waitingFor(service:RunnerUpdater,reason:String,detail:String?=null):Boolean {
        service.phase("WAITING")
        coordinator.update(UpdateComponents.RUNNER_CONTROL,version(),service.status().latest,"WAITING",waitReason=reason,waitDetail=detail)
        reportUpdateDetail();return true
    }
    private fun hostedGamesBlockUpdate(service:RunnerUpdater):Boolean {
        val alive=processes.values.count {it is HostedProcess && it.isAlive}
        if(alive==0)return false
        val props=pendingProps()
        val decision=UpdatePolicy.decide(UpdateComponents.RUNNER_CONTROL,UpdateFacts(hostedGamesAlive=alive,hostProtocol=hosted?.hostProtocol(),
            targetMinHost=props?.getProperty("controller.minHost")?.toIntOrNull() ?: 1,targetMaxHost=props?.getProperty("controller.maxHost")?.toIntOrNull() ?: 1))
        return if(decision.apply)false else waitingFor(service,decision.waitReason ?: "HOST_UNKNOWN")
    }
    /** Sent when the detail changes and on every new session, so a reconnecting manager can read what happened meanwhile. */
    private fun reportUpdateDetail(){send(RunnerMessage("update-detail",detail=mapper.writeValueAsString(coordinator.snapshot(hostModeState))))}
    /**
     * Manager-requested restart of this control layer (same exit code the supervisor already restarts on). Games owned by the
     * resident host keep running. Refuses instead of waiting, so the requester gets the real reason and can retry.
     */
    internal fun restartRequested(requestId:String?=null):String? {
        val reason=synchronized(lifecycle) {
            val root=home.resolve("instances")
            val dirs=if(root.exists())root.listDirectoryEntries().filter {it.isDirectory()} else emptyList()
            when {
                !supervisedRestart || !supervisorAlive() -> "UNSUPERVISED"
                updatePauseRequested -> "BUSY"
                updater?.pending()==true || updater?.busy()==true -> "UPDATE_PENDING"
                hostReplacing -> "HOST_REPLACING"
                playerStreams()>0 -> "RELAY_STREAMS_ACTIVE"
                processes.values.any {it.isAlive && it !is HostedProcess} || dirs.any {orphanAlive(it.name)} -> "LEGACY_GAME_RUNNING"
                processes.values.any {it is HostedProcess && it.isAlive} && hosted?.hostProtocol()==null -> "HOST_UNREACHABLE"
                preparing.isNotEmpty() || installationProcesses.values.any {it.isAlive} -> "SERVER_PREPARING"
                uploading.isNotEmpty() || workspaces.values.any {it.busy()} -> "TRANSFER_ACTIVE"
                dirs.any {(it.resolve("dirty").exists() && !hostedAlive(it.name)) || it.resolve("folder-import.pending").exists()} -> "DIRTY_HANDOFF_PENDING"
                else -> {updatePauseRequested=true;null}
            }
        }
        send(RunnerMessage("restart-result",state=if(reason==null)"ACCEPTED" else "REFUSED",detail=reason,token=requestId))
        if(reason==null)workers.submit {Thread.sleep(700);restartProcess()}
        return reason
    }
    /** Records that cannot be written, for example on a full disk, postpone the update; they must not end the connection or this process. */
    fun restartForUpdate():Boolean {
        val paused=updatePauseRequested;var ready=false
        step("업데이트 적용") {try {ready=prepareUpdateRestart()} catch(e:Exception) {updatePauseRequested=paused;throw e}}
        return ready
    }
    /** Players whose connection ends with this process: over its own relays and through the manager. Those of the resident host stay. */
    private fun playerStreams()=(tcpRelay?.streamCount() ?: 0)+directRelay.streamTotal()+gameStreams.size
    private fun prepareUpdateRestart():Boolean=synchronized(lifecycle) {
        val service=updater ?: return false
        if(service.busy() || !service.pending())return false
        val target=pendingProps()?.getProperty("version") ?: service.status().latest
        if(!supervisorAlive())return waitingFor(service,"SUPERVISOR_MISSING","실행기 감독 프로세스가 없어 연결을 유지합니다 · 실행기를 다시 시작하면 적용됩니다").let {false}
        val streams=playerStreams()
        if(streams>0) {
            return waitingFor(service,"RELAY_STREAMS_ACTIVE","플레이어 연결 ${streams}개가 끝나면 자동으로 적용됩니다").let {false}
        }
        val root=home.resolve("instances")
        val dirs=if(root.exists())root.listDirectoryEntries().filter {it.isDirectory()} else emptyList()
        // Games owned by the resident host survive a control-layer restart, but only when the new layer can still talk to that host.
        if(processes.values.any {it.isAlive && it !is HostedProcess} || dirs.any {orphanAlive(it.name)})return waitingFor(service,"LEGACY_GAME_RUNNING").let {false}
        if(preparing.isNotEmpty())return waitingFor(service,"SERVER_PREPARING").let {false}
        if(hostedGamesBlockUpdate(service))return false
        if(uploading.isNotEmpty() || workspaces.values.any {it.busy()}){coordinator.update(UpdateComponents.RUNNER_CONTROL,version(),target,"WAITING",waitReason="TRANSFER_ACTIVE");return false}
        if(!updatePauseRequested && dirs.any {(it.resolve("dirty").exists() && !hostedAlive(it.name)) || it.resolve("folder-import.pending").exists()})return waitingFor(service,"DIRTY_HANDOFF_PENDING").let {false}
        updatePauseRequested=true;service.phase("RESTARTING")
        activation.begin(UpdateComponents.RUNNER_CONTROL,version(),target ?: version(),10*60_000L)
        coordinator.update(UpdateComponents.RUNNER_CONTROL,version(),target,"APPLYING",message="제어 계층을 교체합니다 · 게임 ${processes.values.count {it is HostedProcess && it.isAlive}}개는 상주 서비스가 유지")
        coordinator.update(UpdateComponents.RUNNER_CONTROL,version(),target,"RECONNECTING")
        reportUpdateDetail();true
    }
    fun shutdownGracefully() {
        cancelLlmTasks()
        // Hosted games are left running: this layer may only be restarting for an update.
        detachHosted()
        processes.entries.filter {it.value !is HostedProcess}.forEach { stop(it.key) }
        processes.values.filter {it !is HostedProcess}.forEach { runCatching { it.waitFor() } }
        installationProcesses.values.forEach {runCatching {it.waitFor()}}
        if(!updatePauseRequested)home.resolve("instances").takeIf { it.exists() }?.let { root -> Files.list(root).use { paths -> paths.filter { it.resolve("dirty").exists() || it.resolve("local-stop.ack-pending.json").exists() || it.resolve("stopped-snapshots").takeIf {p->p.exists()}?.listDirectoryEntries()?.any {p->StoppedSnapshots.valid(p.name)}==true }.forEach { dir -> uploadStopped(dir.fileName.toString()) } } }
        supportSsh.close();tcpRelay?.close();directRelay.close();sable.close();editPublisher.close();workers.shutdown()
    }
    override fun onOpen(webSocket:WebSocket) { directRelay.controlEvent("manager_socket_opened",emptyMap());heartbeatAnswered=false;unansweredSince=null;connection.set(webSocket)
        // A message that the previous connection cut off would be joined with the first one of this connection, and that one sets up the session.
        synchronized(textBuffer) {textBuffer.setLength(0)};synchronized(binaryBuffer) {binaryBuffer.reset()}
        webSocket.request(1)
    }
    override fun onText(webSocket:WebSocket,data:CharSequence,last:Boolean):CompletionStage<*> {
        if(connection.get()===webSocket)unansweredSince=null
        synchronized(textBuffer) {
            if(connection.get()!==webSocket){webSocket.request(1);return CompletableFuture.completedFuture(null)}
            if(textBuffer.length+data.length>4*PiWire.MAX_REQUEST_BYTES){textBuffer.setLength(0);webSocket.abort();return CompletableFuture.completedFuture(null)}
            textBuffer.append(data)
            if(last) {
                val raw=textBuffer.toString();textBuffer.setLength(0)
                runCatching { mapper.readValue<RunnerMessage>(raw) }.getOrNull()?.let { message ->
                    // An exception leaving this listener ends the connection that all servers of this computer share.
                    try { when(message.type) {
                        "heartbeat-ack" -> heartbeatAnswered=true
                        "handoff-report-ack" -> if(message.instanceId!=null && message.token!=null && runCatching {UUID.fromString(message.instanceId).toString()==message.instanceId}.getOrDefault(false))runCatching {RunnerHandoffReports.acknowledge(instanceRoot(message.instanceId),message.token)}
                        "sable-config" -> {sable.enabled=message.state=="ON"}
                        "runtime-refresh" -> workers.submit {reportRuntime(rescan=true)}
                        "sable-registered" -> message.token?.let {sableRegistrations[it]?.complete(message.state=="OK")}

                        "session" -> { sessionToken=message.token;tcpRelay?.close();tcpRelay=if(tcpRelayAllowed)TcpRelayPeer(::send,::sendBinary) else null
                            lastRuntimeReport=0L;workers.submit {reportRuntime()}
                            send(RunnerMessage("workspace-capability",state="LIVE_FILES_V1",detail="LOG_VIEW_V2,RUNTIME_UPDATE_V1"));send(RunnerMessage("restart-capability",state=if(supervisedRestart)"RESTART_V2" else "OFF",detail=serviceBootId));send(RunnerMessage("update-capability",state=if(updater!=null)"RELEASE_SELECTION_V1" else "OFF",detail=if(updater?.rollbackSupported==true)"ROLLBACK_V1" else null));confirmActivation();hosted?.relaySession() ?: directRelay.onSession();reportUpdateDetail();send(RunnerMessage("relay-capability",state=if(tcpRelayAllowed)"TCP_V1" else "OFF"));send(RunnerMessage("llm-capability",state=if(llmAllowed)"OLLAMA_AGENT_V3" else "OFF",detail="CONTEXT_TOOLS_V1",command="STRATA_V1",version="PI_PROVIDER_V1",token="AGENT_SAFETY_PROFILE_V1"));send(RunnerMessage("llm-context-capability",version="KV_CONTEXT_V1"));reportUpdate();recoverStates() }
                        "relay-config" -> {
                            val port=message.detail?.toIntOrNull()
                            val ok=tcpRelayAllowed && (message.state=="OFF" || port in 1024..65535) && runCatching {tcpRelay?.listen(if(message.state=="ON")port else null);true}.getOrDefault(false)
                            send(RunnerMessage("relay-status",state=if(ok && message.state=="ON")"READY" else if(ok)"OFF" else "FAILED"))
                        }
                        "relay-opened" -> message.streamId?.takeIf {it<0}?.let {tcpRelay?.ready(it)}
                        "relay-closed" -> message.streamId?.takeIf {it<0}?.let {tcpRelay?.end(it)}
                        "drp-relay-config","drp-agent-config","drp-ticket","relay-consent-set" -> {
                            if(message.type=="drp-agent-config")directSable=runCatching {mapper.readTree(message.detail).path("sableUdpEnabled").asBoolean(false)}.getOrDefault(false)
                            hosted?.relayForward(mapper.writeValueAsString(message)) ?: directRelay.onMessage(message)
                        }
                        "retry-verified-update" -> if(message.detail=="WHEN_IDLE" && message.command!=null && message.state in setOf(null,"BETA_OK","STABLE_ROLLBACK")) {
                            workers.submit {checkRunnerUpdate(message.command,message.state=="BETA_OK",message.state=="STABLE_ROLLBACK",true)}
                        }
                        "update-request" -> if(message.detail in setOf("WHEN_IDLE","PAUSE_TRANSFER")) {
                            requestUpdate(message.detail=="PAUSE_TRANSFER",message.command,message.state=="BETA_OK",message.state=="STABLE_ROLLBACK")
                        }
                        "restart-request" -> restartRequested(message.token)
                        "llm-request" -> submitLlm(message)
                        "llm-cancel" -> message.token?.let {llmTasks.remove(it)?.cancel(true)}
                        "run-token" -> if(message.instanceId!=null && message.pid!=null && message.token!=null)adoptRunToken(message.instanceId,message.pid,message.token)
                        "workspace" -> if(message.instanceId!=null && message.token!=null && message.detail!=null) {
                            val received=System.nanoTime()
                            workers.submit {workspace(message.instanceId,message.token,message.detail) {connection.get()===webSocket && System.nanoTime()-received<TimeUnit.SECONDS.toNanos(RunnerWorkspace.ANSWER_SECONDS-5)}}
                        }
                        "support-ssh-start" -> if(message.detail!=null){val expected=sessionToken;workers.submit {if(expected!=null && sessionToken==expected)runCatching {supportSsh.start(mapper.readValue<SupportSshCommand>(message.detail),identity.id){sessionToken}}.onFailure {System.err.println("SSH 진단 연결 실패: "+it.javaClass.simpleName)}}}
                        "support-ssh-stop" -> message.token?.let {supportSsh.stop(it)}
                        "support-ssh-renew" -> message.token?.let {supportSsh.renewStanding(it,message.detail?.toLongOrNull() ?: 0)}
                        "install" -> if(message.instanceId!=null && message.token!=null && message.detail!=null)workers.submit {installServer(message.instanceId,message.token,message.detail)}
                        "start" -> if(message.instanceId!=null && message.detail!=null) workers.submit { beginStart(message.instanceId,message.detail) }
                        "run-check" -> message.instanceId?.takeIf {runCatching {UUID.fromString(it).toString()==it}.getOrDefault(false)}?.let {id->workers.submit {answerRunCheck(id,message.token)}}
                        "import-folder" -> if(message.instanceId!=null && message.detail!=null && message.token!=null)workers.submit {importFolder(message.instanceId,message.detail,message.token)}
                        "stop" -> message.instanceId?.let { stop(it) }
                        "force-stop" -> if(connection.get()===webSocket && message.instanceId!=null && message.pid!=null) {
                            if(!runCatching {forceStop(message.instanceId,message.pid)}.getOrDefault(false))send(RunnerMessage("log",message.instanceId,"system",detail="강제 종료 실패 · 대상 프로세스가 변경되었거나 종료 요청을 처리할 수 없습니다. 상태를 새로고침하세요."))
                        }
                        "idle-stop" -> if(message.instanceId!=null && message.detail!=null)workers.submit {stopIfEmpty(message.instanceId,message.detail)}
                        "restart" -> message.instanceId?.let { stop(it) }
                        "command" -> if(message.instanceId!=null && message.command!=null) command(message.instanceId,message.command)
                        "open" -> if(message.instanceId!=null && message.streamId!=null) openGame(message.instanceId,message.streamId)
                        "close" -> message.streamId?.let { sable.closeStream(it);streamInstances.remove(it);gameStreams.remove(it);gameWriters.remove(it)?.finish("PLAYER_CLOSED") }
                    } } catch(e:Exception) {
                        System.err.println("${Instant.now()} 관리 서버 요청을 처리하지 못했습니다 (${message.type}): ${e.javaClass.simpleName}: ${e.message.orEmpty().take(200)}")
                        // Half a session setup would look connected but offer nothing; a new connection starts over.
                        if(message.type=="session"){webSocket.abort();closed.countDown()}
                    }
                }
            }
        }
        webSocket.request(1);return CompletableFuture.completedFuture(null)
    }
    override fun onBinary(webSocket:WebSocket,data:ByteBuffer,last:Boolean):CompletionStage<*> {
        if(connection.get()===webSocket)unansweredSince=null
        synchronized(binaryBuffer) {
            if(connection.get()!==webSocket){webSocket.request(1);return CompletableFuture.completedFuture(null)}
            val bytes=ByteArray(data.remaining());data.get(bytes)
            if(binaryBuffer.size()+bytes.size>65540) { binaryBuffer.reset();webSocket.request(1);return CompletableFuture.completedFuture(null) }
            binaryBuffer.write(bytes)
            if(last) {
                val frame=ByteBuffer.wrap(binaryBuffer.toByteArray());binaryBuffer.reset()
                if(frame.remaining()>=4) {
                    val id=frame.int
                    if(id<0) {
                        tcpRelay?.receive(id,ByteArray(frame.remaining()).also(frame::get))
                        webSocket.request(1);return CompletableFuture.completedFuture(null)
                    }
                    gameWriters[id]?.offer(ByteArray(frame.remaining()).also(frame::get))
                }
            }
        }
        webSocket.request(1);return CompletableFuture.completedFuture(null)
    }
    override fun onClose(webSocket:WebSocket,statusCode:Int,reason:String):CompletionStage<*> { directRelay.controlEvent("manager_socket_closed",mapOf("statusCode" to statusCode));if(connection.get()===webSocket){cancelLlmTasks();closed.countDown()};return CompletableFuture.completedFuture(null) }
    override fun onError(webSocket:WebSocket,error:Throwable) { directRelay.controlEvent("manager_socket_error",mapOf("errorType" to relayError(error)));if(connection.get()===webSocket){cancelLlmTasks();closed.countDown()} }
    private fun send(message:RunnerMessage):Boolean {
        val socket=connection.get() ?: return false
        return runCatching { synchronized(sendLock) { socket.sendText(mapper.writeValueAsString(message),true).join() };true }.getOrDefault(false)
    }
    private fun sendBinary(streamId:Int,bytes:ByteArray,count:Int):Boolean {
        val socket=connection.get() ?: return false
        return runCatching {
            val frame=ByteBuffer.allocate(4+count).putInt(streamId).put(bytes,0,count).flip()
            synchronized(sendLock) { socket.sendBinary(frame,true).join() };true
        }.getOrDefault(false)
    }
    private fun openGame(instanceId:String,streamId:Int) {
        val port=configs[instanceId]?.port ?: return
        if(processes[instanceId]?.isAlive!=true || instanceId !in ready || instanceId in stopping || gameStreams.size>=100)return
        workers.submit {
            val socket=Socket();var writer:RelaySocketWriter?=null
            try {
                // Like the other relay hops: small packets such as keepalives must not wait for a full segment.
                socket.tcpNoDelay=true
                socket.connect(InetSocketAddress("127.0.0.1",port),3000)
                socket.soTimeout=60000
                writer=RelaySocketWriter(socket,gameWriteBudget,RelayEvents.NONE,emptyMap(),{gameStreams.remove(streamId,socket)})
                gameWriters[streamId]=writer;gameStreams[streamId]=socket;streamInstances[streamId]=instanceId
                if(!send(RunnerMessage("opened",instanceId=instanceId,streamId=streamId)))return@submit
                val input=socket.getInputStream();val buffer=ByteArray(64*1024)
                while(true) { val count=input.read(buffer);if(count<0)break;if(!sendBinary(streamId,buffer,count))break }
            } catch (_:Exception) {}
            finally {
                writer?.let {gameWriters.remove(streamId,it);it.close("GAME_CLOSED")}
                gameStreams.remove(streamId,socket);streamInstances.remove(streamId);sable.closeStream(streamId)
                runCatching { socket.close() }
                send(RunnerMessage("closed",instanceId=instanceId,streamId=streamId))
            }
        }
    }
    private fun sendHandoffReports() {
        if(sessionToken==null)return
        home.resolve("instances").takeIf {it.isDirectory(LinkOption.NOFOLLOW_LINKS)}?.listDirectoryEntries()?.filter {it.isDirectory(LinkOption.NOFOLLOW_LINKS)}?.forEach {dir->
            runCatching {RunnerHandoffReports.queued(dir)?.let {send(RunnerMessage("handoff-report",instanceId=dir.name,detail=mapper.writeValueAsString(it)))}}
        }
    }
    private fun recordHandoffFailure(id:String,phase:String,e:Exception) {
        runCatching {
            val game=runCatching {when {processes[id]?.isAlive==true->"TRACKED_RUNNING";orphanAlive(id)->"ORPHAN_RUNNING";else->"NOT_OBSERVED"}}.getOrDefault("UNKNOWN")
            val code=Regex("HTTP ([1-5][0-9]{2})").find(e.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
            val failure=when {e is RetryTransfer->"RETRY";e is java.io.IOException->"IO_FAILURE";e is IllegalStateException || e is IllegalArgumentException->"STATE_CONFLICT";else->"UNCLASSIFIED"}
            val report=RunnerHandoffReport(UUID.randomUUID().toString(),System.currentTimeMillis(),phase,failure,code,game,
                runCatching {dirty(id).exists()}.getOrNull(),runCatching {snapshots(id).list().size}.getOrNull())
            RunnerHandoffReports.queue(instanceRoot(id),report)
        }
    }
    private class RetryTransfer(message:String):java.io.IOException(message)
    private fun transferResponse(response:HttpResponse<ByteArray>,message:String) {
        if(response.statusCode() in setOf(401,403,408,429) || response.statusCode()>=500)throw RetryTransfer("$message · 연결 복구 후 이어받습니다 (HTTP ${response.statusCode()})")
        check(response.statusCode()==200) {
            val detail=runCatching {mapper.readTree(response.body()).let {it.path("message").asText(it.path("error").asText(""))}}.getOrDefault("").take(300)
            "$message: HTTP ${response.statusCode()}"+(if(detail.isNotBlank())" · $detail" else "")
        }
    }
    private fun http(method:String,path:String,body:HttpRequest.BodyPublisher=HttpRequest.BodyPublishers.noBody(),contentType:String?=null,timeout:Duration=Duration.ofMinutes(10)):HttpResponse<ByteArray> {
        val token=sessionToken ?: throw RetryTransfer("실행기 연결이 끊겼습니다. 연결 복구 후 이어받습니다")
        val builder=HttpRequest.newBuilder(URI(identity.managerUrl+path)).timeout(timeout)
            .header("X-SM-Runner-Id",identity.id).header("X-SM-Session",token)
        if(contentType!=null) builder.header("Content-Type",contentType)
        return try {client.send(builder.method(method,body).build(),HttpResponse.BodyHandlers.ofByteArray())}catch(e:java.io.IOException){throw RetryTransfer("중앙 서버 연결이 끊겼습니다. 연결 복구 후 이어받습니다") }
    }
    private fun awaitTransfer(id:String,message:String,waiting:()->Unit={},allowMissing:Boolean=false,request:()->HttpResponse<ByteArray>):HttpResponse<ByteArray> {
        val response=try {TransferWait().await(::updateCheckpoint,waiting,request)}catch(e:java.io.IOException){throw RetryTransfer(e.message ?: message)}
        if(!allowMissing || response.statusCode()!=404)transferResponse(response,message)
        return response
    }
    private fun protocolPath(path:String)=path+(if('?' in path)"&" else "?")+"protocol=2"
    private fun fastTransfer(id:String):Boolean {
        val response=http("GET","/api/runners/transfer/$id/capabilities")
        if(response.statusCode()==404)return false
        transferResponse(response,"전송 기능 확인 대기")
        return mapper.readTree(response.body()).path("batchProtocol").asInt()==1
    }
    private fun encode(value:String)=URLEncoder.encode(value,Charsets.UTF_8)
    private fun adoptRunToken(id:String,pid:Long,token:String) {
        val process=processes[id] ?: return
        if(!process.isAlive || process.pid()!=pid)return
        rememberRunToken(id,token)
    }
    private fun rememberRunToken(id:String,token:String) {
        require(UUID.fromString(token).toString()==token)
        configs.computeIfPresent(id){_,cfg->
            if(cfg.runToken==token)cfg else cfg.copy(runToken=token).also {atomicText(instanceRoot(id).resolve("instance.json"),mapper.writeValueAsString(it))}
        }
    }
    /** Settings for an import or an installation name no run. The last one stays known: the host may still keep its exit. */
    private fun keepRun(instance:Instance)=if(instance.runToken!=null)instance else instance.copy(runToken=storedConfig(instance.id)?.runToken)
    private fun settledEditRevision(id:String)=if(workspaces[id]?.busy()==true)null else localEdits(id).takeIf {it.exists()}?.readText()
    private fun localEdits(id:String)=instanceRoot(id).resolve("local-edits.pending")
    private fun workspaceService(id:String)=workspaces.compute(id) {_,previous->
        val directory=serverDir(id)
        if(previous?.matches(directory)==true)previous else {
            check(previous?.busy()!=true)
            RunnerWorkspace(directory,if(folders.custom(id))directory.resolveSibling(".servermanager-files-$id") else instanceRoot(id).resolve("file-history"),instanceRoot(id),beforeMutation={token->
                atomicText(localEdits(id),token ?: UUID.randomUUID().toString())
            },javaFor={instance,required->javaRuntimes.select(required,instance.runnerJava).path}) {check(!updatePauseRequested) {"업데이트 적용 중입니다"}}
        }
    }!!
    /** Ollama runs on this computer only; the manager never gets a way to choose the endpoint or a model tag. */
    private fun llmChat(requestId:String,size:String,prompt:String,think:Boolean) {
        val response=try {
            check(llmAllowed) {"이 실행기는 Qwen 실행이 허용되지 않았습니다"}
            // Probing is read-only and stays available while a chat runs; chat and unload are serialized so only one model is ever loaded.
            val exclusive=size!="probe"
            check(!exclusive || llmBusy.compareAndSet(false,true)) {"이 실행기에서 다른 Qwen 요청이 진행 중입니다"}
            try {
                val llm=LocalLlm()
                val result:Any=when(size) {
                    "probe" -> llm.probe()
                    "unload" -> llm.unloadAll()
                    "install-strata" -> StrataRuntime.install()
                    "install-turboquant" -> TurboQuantRuntime.install()
                    else -> if(size.startsWith("agent-profile:")) {
                        require(prompt.toByteArray(Charsets.UTF_8).size<=2*PiWire.MAX_REQUEST_BYTES)
                        val body=mapper.readTree(prompt)
                        val budget=mapper.treeToValue(body.path("budget"),LocalContextBudget::class.java)
                        val messages=body.path("messages").map {ProjectAgentMessage(it.path("role").asText(),it.path("content").asText(),it.path("native").takeIf {n->n.isTextual}?.asText())}
                        llm.conversationWithBudget(size.substringAfter(':'),messages,think,budget) {frame->send(RunnerMessage("llm-progress",token=requestId,detail=mapper.writeValueAsString(frame.bounded())))}
                    } else if(size.startsWith("agent:")) {
                        require(prompt.length<=60000)
                        llm.conversation(size.substringAfter(':'),mapper.readValue<List<ProjectAgentMessage>>(prompt),think) {frame->send(RunnerMessage("llm-progress",token=requestId,detail=mapper.writeValueAsString(frame.bounded())))}
                    } else llm.chat(size,prompt,think)
                }
                RunnerMessage("llm-result",state="OK",token=requestId,detail=mapper.writeValueAsString(result).also {require(it.length<=200*1024)})
            } finally {if(exclusive)llmBusy.set(false)}
        } catch(e:Exception) {RunnerMessage("llm-result",state="ERROR",token=requestId,detail=(if(e is IllegalStateException||e is IllegalArgumentException)e.message else null)?.take(500) ?: "실행기의 Ollama 요청을 완료하지 못했습니다")}
        send(response)
    }
    /** [wanted] is false when the manager stops waiting for the answer. It reports a failure then, so nothing may be changed afterwards. */
    private fun workspace(id:String,requestId:String,raw:String,wanted:()->Boolean) {
        var late=false
        val response=try {
            val request=mapper.readValue<WorkspaceRequest>(raw);val instance=request.config
            require(instance.id==id && instance.runnerId==identity.id && instance.diagnosticSession==null)
            val readOnly=request.op in setOf("LIST","STAT","READ","LOG_LIST","LOG_PAGE","LOG_WINDOW","LOG_SEARCH_START","LOG_SEARCH_VIEW","LOG_SEARCH_CANCEL","RUNTIME_STATUS","LOG_STAT","LOG_READ","MOD_SCAN")
            fun execute():RunnerMessage {
                if(request.op!="WRITE_ABORT" && !wanted()){late=true;error("관리웹이 더 기다리지 않는 요청입니다")}
                updateCheckpoint()
                check(!instanceRoot(id).resolve("folder-import.pending").exists()) {"최초 폴더 가져오기를 완료하세요"}
                // Never replace an active game's config with a stale read request.
                configs.putIfAbsent(id,instance);instanceRoot(id).createDirectories();serverDir(id).createDirectories()
                if(!readOnly && !instanceRoot(id).resolve("instance.json").exists())atomicText(instanceRoot(id).resolve("instance.json"),mapper.writeValueAsString(configs.getValue(id)))
                val result=mapper.writeValueAsString(workspaceService(id).execute(request));require(result.length<=200*1024)
                return RunnerMessage("workspace-result",id,"OK",token=requestId,detail=result)
            }
            if(readOnly)execute() else synchronized(operationLocks.computeIfAbsent(id){Any()}) {
                synchronized(lifecycle){updateCheckpoint();check(preparing.add(id)) {"실행기 작업이 진행 중입니다"}}
                try {
                val result=execute()
                if(request.op in setOf("WRITE_COMMIT","MKDIR","MOVE","DELETE","MOD_TOGGLE") && instance.syncEnabled() && processes[id]?.isAlive!=true && !orphanAlive(id) && !dirty(id).exists()) {
                    publishEdits(id)
                }
                result
                } finally {preparing.remove(id)}
            }
        }catch(e:Exception){RunnerMessage("workspace-result",id,"ERROR",token=requestId,detail=PackDiagnostics.describe(e).take(500).ifBlank {"파일 작업 실패"})}
        if(!late)send(response)
    }
    private fun installServer(id:String,ticket:String,raw:String) {
        var reserved=false
        try {synchronized(operationLocks.computeIfAbsent(id){Any()}) {try {
            synchronized(lifecycle){updateCheckpoint();check(preparing.add(id));reserved=true}
            require(UUID.fromString(ticket).toString()==ticket)
            val instance=keepRun(mapper.readValue<Instance>(raw));require(instance.id==id && instance.runnerId==identity.id && instance.diagnosticSession==null)
            check(processes[id]?.isAlive!=true && !orphanAlive(id) && !dirty(id).exists() && id !in uploading) {"서버와 파일 인계를 종료하세요"}
            check(!folders.custom(id)) {"기존 폴더에는 설치하지 않습니다. 폴더 가져오기 또는 동기화 OFF로 기존 서버를 사용하세요"}
            configs[id]=instance;instanceRoot(id).createDirectories();atomicText(instanceRoot(id).resolve("instance.json"),mapper.writeValueAsString(instance))
            val base=serverDir(id).also {it.createDirectories()};check(!base.resolve("world").exists()) {"월드가 있는 폴더에는 새로 설치하지 않습니다"}
            val props=base.resolve("server.properties");if(!props.exists())props.writeText("server-ip=127.0.0.1\nserver-port=${instance.port}\nenable-query=false\n")
            base.resolve("eula.txt").writeText("eula=true\n")
            val catalog=LauncherCatalog(home.resolve("launcher-catalogs"))
            val installer=LauncherInstaller(catalog)
            val installJava=javaRuntimes.forInstall(catalog,instance).path
            installer.install(instance.copy(javaPath=installJava),base,instanceRoot(id).resolve("installer.jar"),{args->
                val process=ProcessBuilder(args).directory(base.toFile()).redirectErrorStream(true).start();installationProcesses[id]=process
                try {process.inputStream.bufferedReader().useLines {lines->lines.forEach {line->send(RunnerMessage("log",id,"output",version(),line.take(4096)))}};process.waitFor()}
                finally{installationProcesses.remove(id,process)}
            }) {line->send(RunnerMessage("log",id,"output",version(),line.take(4096)))}
            if(instance.syncEnabled()) {
                val pending=instanceRoot(id).resolve("folder-import.pending");atomicText(instanceRoot(id).resolve("install-sync.pending"),ticket);atomicText(pending,ticket)
                uploadFiles(id,ticket);pending.deleteIfExists();instanceRoot(id).resolve("install-sync.pending").deleteIfExists()
            }
            val result=RunnerMessage("install-result",id,"OK",token=ticket,detail="실행기에서 ${instance.loader} ${instance.loaderVersion} 설치 완료")
            atomicText(instanceRoot(id).resolve("install-result.json"),mapper.writeValueAsString(result));send(result)
        }finally{if(reserved)preparing.remove(id)}}}catch(e:Exception){if(e is RetryTransfer && instanceRoot(id).resolve("install-sync.pending").exists()){send(RunnerMessage("import-progress",id,token=ticket,detail=mapper.writeValueAsString(FolderImportProgress("RETRYING",message="설치는 완료됐습니다. 연결 복구 후 변경 파일 인계를 재개합니다"))));return};val result=RunnerMessage("install-result",id,"ERROR",token=ticket,detail=e.message?.take(500) ?: "실행기 설치 실패");atomicText(instanceRoot(id).resolve("install-result.json"),mapper.writeValueAsString(result));send(result)}
    }
    internal var hostReplaceWaitMillis=60_000L
    /**
     * An idle resident host is exchanged in about a second. A start that arrives in that moment waits for it instead of failing.
     * The server counts as prepared from the moment the wait ends, which keeps the next exchange away until it runs.
     */
    private fun admitStart(id:String) {
        val since=System.nanoTime();var told=false
        while(true) {
            synchronized(lifecycle) {if(updatePauseRequested || !hostReplacing){updateCheckpoint();preparing.add(id);return}}
            if(!told){told=true;send(RunnerMessage("log",id,"system",version(),"상주 서비스를 교체하고 있습니다. 끝나는 대로 서버를 시작합니다"))}
            if(System.nanoTime()-since>=TimeUnit.MILLISECONDS.toNanos(hostReplaceWaitMillis))
                error("상주 서비스 교체가 ${hostReplaceWaitMillis/1000}초 안에 끝나지 않아 서버를 시작하지 않았습니다. 서버 파일은 바뀌지 않았습니다. 잠시 후 다시 시작하세요")
            Thread.sleep(50)
        }
    }
    private fun beginStart(id:String,rawConfig:String)=synchronized(operationLocks.computeIfAbsent(id){Any()}) {
        var spawned=false
        try {
            admitStart(id)
            val instance=mapper.readValue<Instance>(rawConfig)
            require(instance.id==id && instance.runnerId==identity.id)
            val active=processes[id]?.takeIf {it.isAlive}
            if(active!=null && configs[id]?.diagnosticSession==instance.diagnosticSession) {
                // The manager may have created a lease before discovering this hosted process.
                if(!dirty(id).exists())markDirty(id,active)
                instance.runToken?.let {rememberRunToken(id,it)}
                send(RunnerMessage("log",id,"warn",version(),"시작 요청을 건너뛰었습니다. Minecraft 서버가 이미 실행 중입니다."))
                report(id,active)
                return@synchronized
            }
            check(workspaces[id]?.busy()!=true){"서버 파일·버전 변경이 진행 중입니다"}
            check(active==null) { "다른 서버 세션이 이미 실행 중입니다" }
            check(!dirty(id).exists()) { "종료 복사본을 준비 중입니다. 잠시 후 다시 시작하세요" }
            // Preserve the prior exit and config before a rejected launch can overwrite evidence.
            hosted?.verifiedHostStatus()?.firstOrNull {it.id==id && !it.alive && !it.exitAcked}?.let {
                error("EXIT_UNACKED: 이전 상주 프로세스의 종료 승인 기록이 남아 있습니다. 현재 파일·실행 식별자를 확인한 뒤 재시도하세요 (PID ${it.pid})")
            }
            val priorConfirmation=instanceRoot(id).resolve("local-stop.ack-pending.json")
            if(priorConfirmation.exists(LinkOption.NOFOLLOW_LINKS)) {
                require(priorConfirmation.isRegularFile(LinkOption.NOFOLLOW_LINKS) && priorConfirmation.fileSize()<=65536)
                val prior=mapper.readValue<RunnerExitReport>(priorConfirmation.readText())
                check(instance.runToken!=null && prior.runToken!=null && instance.runToken!=prior.runToken) {"이전 실행의 종료 확인을 마친 뒤 다시 시작하세요"}
                // A fresh authenticated start with a different generation proves the prior manager commit.
                priorConfirmation.deleteIfExists()
            }
            check(!instanceRoot(id).resolve("folder-import.pending").exists() && (id !in uploading || snapshots(id).list().isNotEmpty())) { "최초 폴더 가져오기를 완료하세요" }
            configs[id]=instance
            val root=instanceRoot(id).also { it.createDirectories() }
            atomicText(root.resolve("instance.json"),mapper.writeValueAsString(instance))
            var lastScan=0L
            fun scanning(count:Int,bytes:Long) {
                val now=System.nanoTime();if(count>0 && now-lastScan<1_000_000_000)return;lastScan=now
                send(RunnerMessage("file-progress",id,detail=mapper.writeValueAsString(FolderImportProgress("SCANNING",count,bytes,message="원래 폴더의 외부 변경과 실행 상태를 확인하고 있습니다. 이전에 검사한 파일은 다시 읽지 않습니다",direction="TO_RUNNER",step="원래 폴더 변경 확인",stepNo=1,stepTotal=1))))
            }
            val localPrimary=localEdits(id).exists() || snapshots(id).list().isNotEmpty()
            if(instance.diagnosticSession==null){if(instance.syncEnabled() && !localPrimary){scanning(0,0);folders.checkStopped(id,::scanning)}else {if(folders.custom(id))folders.checkWorldStopped(id);folders.recover(id);workspaceService(id).recover()};folders.prepareRuntime(id,instance)}
            else {serverDir(id).createDirectories();DeltaTransfer.recover(serverDir(id),diagnosticRoot(id)!!.resolve("transfer-backups"))}
            send(RunnerMessage("state",id,"TRANSFERRING",version(),"서버 파일을 받고 있습니다"))
            // Local consent makes the existing folder authoritative until its first stopped upload.
            // Pulling the newly-created empty central profile here would destroy the original world.
            if(instance.syncEnabled() && !localPrimary && (instance.diagnosticSession!=null || !folders.initial(id)))pull(id)
            startProcess(instance) {spawned=true}
        } catch(e:Exception) {
            val started=spawned || processes[id]?.isAlive==true || dirty(id).exists()
            val state=if(!started)"START_FAILED" else "SYNC_FAILED"
            send(RunnerMessage("file-progress",id,detail=mapper.writeValueAsString(FolderImportProgress("FAILED",message=e.message.orEmpty().take(500),direction="TO_RUNNER"))))
            send(RunnerMessage("state",id,state,version(),e.message?.take(300) ?: "시작 실패"))
        } finally {preparing.remove(id)}
    }
    private fun reportFolders() {
        val root=home.resolve("instances");if(!root.exists())return
        step("서버 폴더 보고") {Files.list(root).use {dirs->dirs.filter {it.resolve("server-folder.properties").isRegularFile()}.forEach {dir->
            val id=dir.fileName.toString()
            runCatching {send(RunnerMessage("folder-source",id,if(folders.initial(id))"PENDING" else "SYNCED",version(),folders.directory(id).toString()))}
                .onFailure {send(RunnerMessage("folder-source",id,"INVALID",version(),"등록한 폴더 경로를 확인하세요"))}
        }}}
    }
    private fun importFolder(id:String,rawConfig:String,request:String) {
        if(!reserveUpload(id))return
        try {synchronized(operationLocks.computeIfAbsent(id){Any()}) {
            require(UUID.fromString(request).toString()==request)
            check(processes[id]?.isAlive!=true && !dirty(id).exists() && !orphanAlive(id)) { "서버를 정상 종료하고 기존 파일 인계를 먼저 완료하세요" }
            val instance=keepRun(mapper.readValue<Instance>(rawConfig));require(instance.id==id && instance.runnerId==identity.id)
            val root=instanceRoot(id).also {it.createDirectories()};val pending=root.resolve("folder-import.pending")
            check(!pending.exists() || pending.readText()==request) { "다른 가져오기 요청이 진행 중입니다" }
            if(pending.exists()) {
                val response=http("GET","/api/runners/transfer/$id/import-state?request=$request")
                transferResponse(response,"가져오기 상태 확인 대기")
                when(mapper.readTree(response.body()).path("state").asText()) {
                    "COMPLETE" -> {
                        val remote=http("GET","/api/runners/transfer/$id/manifest");transferResponse(remote,"반영된 파일 목록 확인 대기")
                        val manifest=mapper.readValue<RunnerFileManifest>(remote.body());val local=FileInventory.collectCached(serverDir(id)).let {(f,d)->RunnerFileManifest(f,d)}
                        check(local==manifest) { "반영 완료 후 원래 폴더가 변경됐습니다. 로컬 폴더를 확인하세요" }
                        folders.published(id,manifest);pending.deleteIfExists();instanceRoot(id).resolve("install-sync.pending").deleteIfExists();reportFolders();return
                    }
                    "EXPIRED" -> {pending.deleteIfExists();error("가져오기 요청이 만료됐습니다. 웹에서 다시 요청하세요")}
                }
            }
            check((folders.custom(id) && folders.initial(id)) || !instance.syncEnabled() || instanceRoot(id).resolve("install-sync.pending").takeIf {it.exists()}?.readText()==request) { "가져올 기존 폴더가 등록되어 있지 않거나 이미 가져왔습니다" }
            atomicText(root.resolve("instance.json"),mapper.writeValueAsString(instance));atomicText(pending,request);configs[id]=instance
            folders.checkWorldStopped(id);folders.prepareRuntime(id,instance)
            uploadFiles(id,request)
            pending.deleteIfExists();instanceRoot(id).resolve("install-sync.pending").deleteIfExists();reportFolders()
        }} catch(e:Exception) {
            if(e is RetryTransfer) {
                send(RunnerMessage("import-progress",id,detail=mapper.writeValueAsString(FolderImportProgress("RETRYING",message="연결 복구 후 이미 받은 파일부터 이어받습니다")),token=request))
                return
            }
            if(sessionToken!=null) {
                send(RunnerMessage("import-failed",id,detail=e.message?.take(500) ?: "가져오기 실패",token=request))
                val marker=instanceRoot(id).resolve("folder-import.pending")
                // Sending a WebSocket frame is not an acknowledgement. Keep the ticket until
                // the manager confirms expiration, or recovery confirms the committed files.
                val state=runCatching {val response=http("GET","/api/runners/transfer/$id/import-state?request=$request");check(response.statusCode()==200);mapper.readTree(response.body()).path("state").asText()}.getOrNull()
                if(state=="EXPIRED" && marker.takeIf {it.exists()}?.readText()==request)marker.deleteIfExists()
                if(state=="COMPLETE")send(RunnerMessage("folder-source",id,"INVALID",version(),"가져온 파일과 원래 폴더를 다시 확인하고 있습니다"))
            }
        } finally {uploading.remove(id)}
    }
    private fun pull(id:String) {
        var lastProgress=0L
        fun progress(value:FolderImportProgress,force:Boolean=false) {
            val now=System.nanoTime();if(!force && now-lastProgress<1_000_000_000)return;lastProgress=now
            send(RunnerMessage("file-progress",id,detail=mapper.writeValueAsString(value.copy(direction="TO_RUNNER"))))
        }
        progress(FolderImportProgress("SCANNING",message="관리 서버에 보낼 파일 목록을 요청했습니다",step="관리 서버 파일 목록 수신",stepNo=1,stepTotal=3),true)
        val response=awaitTransfer(id,"서버 파일 목록 검증 대기",{
            progress(FolderImportProgress("SCANNING",message="관리 서버가 보낼 파일 목록을 만들고 있습니다. 이전에 검사한 파일은 다시 읽지 않고 새 파일·변경된 파일만 읽습니다",step="관리 서버 파일 목록 수신",stepNo=1,stepTotal=3))
        }) {http("GET",protocolPath("/api/runners/transfer/$id/manifest"))}
        val manifest=mapper.readValue<RunnerFileManifest>(response.body())
        DeltaTransfer.validate(manifest,serverDir(id))
        val stage=diagnosticRoot(id)?.resolve("stage-${UUID.randomUUID()}")?.createDirectories() ?: folders.stage(id)
        try {
            manifest.directories.forEach { FileInventory.safePath(stage,it).createDirectories() }
            val scanStats=FileInventory.ScanStats()
            fun listing(count:Int,bytes:Long)=FolderImportProgress("SCANNING",count,bytes,message="실행기 폴더의 파일 목록을 만들고 있습니다. 이전에 검사한 파일은 다시 읽지 않습니다",
                step="실행기 파일 목록 작성",stepNo=2,stepTotal=3,reused=scanStats.reused.get(),hashed=scanStats.hashed.get())
            val before=serverDir(id).takeIf {it.exists()}?.let {base->
                FileInventory.collectCached(base,scanStats) {count,bytes->progress(listing(count,bytes))}.let {(f,d)->RunnerFileManifest(f,d)}
            } ?: RunnerFileManifest(emptyMap(),emptySet())
            progress(FolderImportProgress("SCANNING",before.files.size,before.files.values.sumOf {it.size},message="관리 서버 목록과 비교해 받을 파일을 정하고 있습니다",
                step="달라진 파일 비교",stepNo=3,stepTotal=3,reused=scanStats.reused.get(),hashed=scanStats.hashed.get()),true)
            val existing=before.files
            val changed=manifest.files.filter {(path,file)->existing[path]!=file};val total=changed.values.sumOf {it.size};var downloaded=0L;var completed=0
            progress(FolderImportProgress(if(changed.isEmpty())"VERIFYING" else "UPLOADING",0,0,changed.size,total,"동일한 파일은 재사용하고 변경 파일만 다운로드합니다"),true)
            val progressLock=Any()
            fun advanced(bytes:Long=0,done:Int=0)=synchronized(progressLock){downloaded+=bytes;completed+=done;progress(FolderImportProgress("UPLOADING",completed,downloaded,changed.size,total))}
            val fast=fastTransfer(id)
            val groups=if(fast)TransferBatch.groups(changed.keys){changed.getValue(it).size} else changed.keys.map {listOf(it)}
            TransferBatch.parallel(groups) {group->
                if(fast && group.all {changed.getValue(it).size<=TransferBatch.SMALL_FILE}) {
                    val response=http("POST","/api/runners/transfer/$id/files",HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(group)),"application/json")
                    transferResponse(response,"파일 묶음 다운로드 대기")
                    val parts=TransferBatch.decode(response.body())
                    check(parts.map {it.path}.toSet()==group.toSet() && parts.size==group.size)
                    parts.forEach {part->check(part.offset==0L && part.bytes.size.toLong()==changed.getValue(part.path).size)}
                    parts.forEach {part->val target=FileInventory.safePath(stage,part.path);target.parent.createDirectories();target.writeBytes(part.bytes)}
                    advanced(parts.sumOf {it.bytes.size.toLong()},parts.size)
                } else group.forEach {relative->
                    val file=changed.getValue(relative);val target=FileInventory.safePath(stage,relative);target.parent.createDirectories()
                    target.outputStream().use {output->var offset=0L
                        while(offset<file.size){
                            val part=http("GET","/api/runners/transfer/$id/file?path=${encode(relative)}&offset=$offset")
                            transferResponse(part,"서버 파일 다운로드 대기");check(part.body().isNotEmpty() && part.body().size<=minOf(4L*1024*1024,file.size-offset)) {"서버 파일 크기가 변경됐습니다"}
                            output.write(part.body());offset+=part.body().size;advanced(part.body().size.toLong())
                        }
                    };advanced(done=1)
                }
            }
            progress(FolderImportProgress("VERIFYING",completed,downloaded,changed.size,total,"실행기에서 검증한 파일을 반영하고 있습니다"),true)
            val current=serverDir(id)
            current.createDirectories()
            DeltaTransfer.apply(current,stage,before,manifest,diagnosticRoot(id)?.resolve("transfer-backups") ?: folders.transferHistory(id))
            if(diagnosticRoot(id)==null && folders.custom(id))folders.published(id,manifest)
        } finally { if(stage.exists())stage.deleteTree() }
    }
    private fun startProcess(instance:Instance,onSpawned:()->Unit) { synchronized(lifecycle) {
        updateCheckpoint()
        val id=instance.id
        val limit=RunnerMemory.current(committedHeapMb()).startableHeapMb
        require(instance.memoryMb.toLong() in 512L..limit) { "실행기 메모리가 부족합니다 (최대 $limit MiB)" }
        val required=if(instance.diagnosticSession!=null)Launchers.requiredJava(instance,serverDir(id)) else folders.requiredJava(id,instance)
        val selected=javaRuntimes.select(required,instance.runnerJava)
        val java=selected.path
        val args=if(instance.diagnosticSession!=null)Launchers.arguments(instance,serverDir(id),java,identity.platform=="WINDOWS") else folders.arguments(id,instance,java,identity.platform=="WINDOWS")
        Launchers.verifyJava(java,required)
        send(RunnerMessage("log",id,"output",version(),"[Server Manager] Java ${selected.major} (${selected.version}${selected.vendor?.let {" · $it"} ?: ""}) · ${if(instance.runnerJava==null)"자동 선택" else "설정에서 선택"} · $java"))
        ServerSocket().use {it.bind(InetSocketAddress("127.0.0.1",instance.port))}
        val properties=serverDir(id).resolve("server.properties")
        val values=Properties();properties.inputStream().use { values.load(it) }
        values.setProperty("server-ip","127.0.0.1");values.setProperty("server-port",instance.port.toString())
        val reservedUdp=queryPorts.filterKeys {it!=id}.values.toSet()+configs.values.filter {it.id!=id}.map {it.port}+
            (hosted?.reservedUdpPorts() ?: directRelay.reservedUdpPorts())
        queryPorts[id]=QueryEndpoint.configure(values,instance.port,reservedUdp)
        replaceFile(properties) { values.store(it,"Server Manager Runner") }
        ready.remove(id)
        activity[id]=AtomicLong()
        val crashesBefore=CrashReports.snapshot(serverDir(id))
        if(hosted==null)directRelay.prepareVoicechat(id,serverDir(id))
        val builder=ProcessBuilder(args).directory(serverDir(id).toFile()).redirectErrorStream(true)
        val udpStatus=runCatching {
            val resident=hosted
            if(directSable) {
                val environment=resident?.prepareDirectSable(instance,serverDir(id)) ?: directRelay.prepareSable(instance,serverDir(id));builder.environment().putAll(environment.filterKeys {it.startsWith("SM_SABLE_BRIDGE_")});environment["status"] ?: "TCP_FALLBACK"
            } else sable.prepare(instance,serverDir(id),builder)
        }.getOrElse {"UDP 초기화 실패 · TCP 대체 통신을 사용합니다"}
        send(RunnerMessage("sable-status",id,detail=udpStatus))
        // Written before there is a process: after a power failure, a server without this marker was certainly not started (see answerRunCheck).
        atomicText(dirty(id),"starting")
        val process=try {hosted?.launch(id,args,serverDir(id),builder.environment().toMap(),instance.port) ?: builder.start()} catch(e:Exception) {
            // A launch that failed has left no game. When the host cannot say so, the marker stays and is checked again later.
            if(hosted==null || runCatching {hosted!!.verifiedHostStatus().none {it.id==id && it.alive}}.getOrDefault(false))dirty(id).deleteIfExists()
            throw e
        }
        onSpawned()
        // A rejected launch must never erase the preceding exit report.
        runCatching {instanceRoot(id).resolve("exit.json").deleteIfExists()}
        processes[id]=process
        // The game already runs, so a full disk must not leave it unwatched; watch() writes the marker again when the game ends.
        runCatching {markDirty(id,process)}.onFailure {send(RunnerMessage("log",id,"error",version(),"[Server Manager] 실행 표시를 저장하지 못했습니다. 실행기의 저장 공간과 폴더 권한을 확인하세요"))}
        send(RunnerMessage("state",id,"STARTING",version(),"원격 Minecraft 서버 시작",pid=process.pid()))
        watch(id,instance,process,crashesBefore,fresh=true)
    }
    }
    /** Reads console output, reports state and finishes the stop/handoff path. Shared by fresh starts and re-attached hosted games. */
    private fun watch(id:String,instance:Instance,process:Process,crashesBefore:Map<String,String>,fresh:Boolean) {
        workers.submit {
            val log=diagnosticRoot(id)?.resolve("server/logs/server-manager-console.log") ?: instanceRoot(id).resolve("console.log")
            val hostedProcess=process as? HostedProcess;val position=instanceRoot(id).resolve("console.seq");var lastSaved=0L
            ConsoleFiles(log,"--- ${Instant.now()}"+(if(fresh)"" else " · 상주 서비스에서 다시 연결")+" ---",
                onFailure={send(RunnerMessage("log",id,"error",version(),"[Server Manager] 콘솔 로그를 기록하지 못했습니다. 실행기의 저장 공간과 폴더 권한을 확인하세요"))}) {LiveConsole.open(log.parent,LiveConsole.identity(process),fresh)}.use { files ->
            try { process.inputStream.bufferedReader().useLines { lines -> lines.forEach { line ->
                if(LogNoise.dropped(line))return@forEach
                val kind=if(line.contains("ERROR") || line.contains("Exception")) "error" else if(line.contains("WARN")) "warn" else "output"
                if(line.contains("logged in with entity id")||line.contains("joined the game"))activity[id]?.incrementAndGet()
                if(processes[id]===process)stopMonitors[id]?.log(line)
                files.line(line)
                hostedProcess?.let {it.markWritten();val now=System.currentTimeMillis();if(now-lastSaved>1000){lastSaved=now;it.savePosition(position)}}
                send(RunnerMessage("log",id,kind,version(),line.take(4096)))
                if(line.contains("Done (") && line.contains("For help") && processes[id]===process) {
                    ready.add(id);if(id !in stopping)send(RunnerMessage("state",id,"RUNNING",version(),pid=process.pid()))
                }
            } } } catch(_:java.io.IOException) {} // A killed process may close its output while it is being read.
            }
            val code=process.waitFor();runCatching {sable.stopped(id)};runCatching {directRelay.stopped(id)};queryPorts.remove(id)
            val report=RunnerExitReport(code,runCatching {CrashReports.changed(serverDir(id),crashesBefore)}.getOrNull(),if(id in stopTimeouts)"STOP_TIMEOUT" else if(id in idleStops)"IDLE" else null)
            // The file handoff and the next start depend on these records, so a full disk delays this step instead of skipping it.
            untilStored(id) {
                // Keep the handoff recoverable before releasing the host record.
                if(!dirty(id).exists())markDirty(id,process)
                atomicText(instanceRoot(id).resolve("exit.json"),mapper.writeValueAsString(report))
                ready.remove(id)
                stopMonitors.remove(id)?.close();stopTimeouts.remove(id);idleStops.remove(id);forcedStops.remove(id)
                stopping.remove(id)
                processes.remove(id,process)
                if(process is HostedProcess){
                    val token=configs[id]?.runToken
                    if(token!=null) {
                        val proof=HostedExitProof(id,process.pid(),process.startMillis,code,token)
                        if(proof.valid())persistHostedExitProof(instanceRoot(id).resolve("host-exit-proof.json"),mapper.writeValueAsString(proof))
                    }
                    hosted?.released(id,process.pid())
                }
                send(RunnerMessage("state",id,"SYNCING",version(),"종료 코드 $code · "+if(instance.syncEnabled())"변경 파일 인계 중" else "동기화 OFF · 실행기 파일 보존"))
            }
            uploadStopped(id)
        }
    }
    /** Repeats [step] until its files could be written, under this server's operation lock but without holding it while waiting. */
    private fun untilStored(id:String,step:()->Unit) {
        var reported=false
        while(true) {
            val failure=runCatching {synchronized(operationLocks.computeIfAbsent(id){Any()},step)}.exceptionOrNull() ?: return
            if(!reported){reported=true;send(RunnerMessage("log",id,"error",version(),"[Server Manager] 종료 기록을 저장하지 못해 다시 시도합니다. 실행기의 저장 공간과 폴더 권한을 확인하세요 (${failure.javaClass.simpleName})"))}
            Thread.sleep(5000)
        }
    }
    private fun sendExitReport(id:String,raw:String):HttpResponse<ByteArray> {
        val report=mapper.readValue<RunnerExitReport>(raw).copy(runToken=configs[id]?.runToken)
        val compatible=compatibleExit(id,report)
        return http("POST","/api/runners/transfer/$id/exit",HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(compatible)),"application/json")
    }
    private fun compatibleExit(id:String,report:RunnerExitReport):RunnerExitReport {
        val response=http("GET","/api/runners/transfer/$id/capabilities")
        if(response.statusCode()!=404)transferResponse(response,"종료 보고 지원 확인 대기")
        val caps=if(response.statusCode()==200)mapper.readTree(response.body()) else mapper.createObjectNode()
        return RunnerExitCompatibility.report(report,caps.path("exitReportProtocol").asInt(),caps.path("exitReasonProtocol").asInt())
    }
    private fun announceSnapshot(id:String,ready:SnapshotReady):HttpResponse<ByteArray> {
        val proofPath=instanceRoot(id).resolve("host-exit-proof.json")
        val proof=if(proofPath.isRegularFile(LinkOption.NOFOLLOW_LINKS) && proofPath.fileSize()<=65536)
            runCatching {mapper.readValue<HostedExitProof>(proofPath.readText())}.getOrNull()?.takeIf {it.valid() && it.instanceId==id && it.runToken==ready.runToken && it.exitCode==ready.exit?.code} else null
        val caps=if(proof!=null)http("GET","/api/runners/transfer/$id/capabilities") else null
        val compatible=ready.copy(exit=ready.exit?.let {compatibleExit(id,it)},hostExit=proof?.takeIf {caps?.statusCode()==200 && mapper.readTree(caps.body()).path("hostExitProofProtocol").asInt()==1})
        return http("POST","/api/runners/transfer/$id/snapshot-ready",HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(compatible)),"application/json")
    }
    private fun snapshots(id:String)=StoppedSnapshots(instanceRoot(id).resolve("stopped-snapshots"))
    /** False as well for managers that do not know the question, up to 0.7.0-beta.68. */
    private fun copyReceived(id:String,generation:String):Boolean {
        val response=http("GET","/api/runners/transfer/$id/snapshot-state?generation=$generation")
        return response.statusCode()==200 && mapper.readTree(response.body()).path("received").asBoolean(false)
    }
    /** A half deleted copy blocks its server. Only the manager's record that it has this very copy releases it; without one everything stays. */
    private fun releaseIncomplete(id:String) {
        val copies=snapshots(id);if(copies.incomplete().isEmpty())return
        synchronized(operationLocks.computeIfAbsent(id){Any()}) {
            copies.incomplete().filter {copyReceived(id,it.name)}.forEach {
                copies.removeReceived(it)
                send(RunnerMessage("log",id,"system",version(),"관리 서버가 이미 모두 받은 종료 복사본의 남은 파일을 정리했습니다 (${it.name})"))
            }
        }
    }
    private fun backgroundEnabled(id:String):Boolean {
        if(configs[id]?.runToken==null || configs[id]?.syncEnabled()!=true || diagnosticRoot(id)!=null)return false
        val response=http("GET","/api/runners/transfer/$id/capabilities")
        transferResponse(response,"종료 복사본 기능 확인 대기")
        return mapper.readTree(response.body()).path("stoppedSnapshotProtocol").asInt()>=1
    }
    private fun storedConfig(id:String):Instance? = configs[id] ?:
        runCatching {mapper.readValue<Instance>(instanceRoot(id).resolve("instance.json").readText())}.getOrNull()?.let {
            configs.putIfAbsent(id,it) ?: it
        }
    /**
     * Records of a stop that cannot be read, as after a power failure, would refuse the hand-over every few seconds for ever. Each of them can
     * be made again or done without: an unknown exit code is reported as unknown, and files are compared once more instead of trusting a lost
     * receipt. The damaged file is kept beside it. Called with the operation lock held.
     */
    private fun setAsideDamaged(id:String) {
        val root=instanceRoot(id)
        fun damaged(name:String,read:(String)->Unit):Boolean {
            val file=root.resolve(name)
            if(!file.isRegularFile(LinkOption.NOFOLLOW_LINKS) || file.fileSize()<=65536 && runCatching {read(file.readText())}.isSuccess)return false
            replaceDurably(file,root.resolve("$name.damaged"))
            send(RunnerMessage("log",id,"warn",version(),"읽을 수 없는 종료 기록을 옆으로 옮기고 파일 인계를 다시 확인합니다 ($name). 서버 파일은 변경하지 않았습니다."))
            return true
        }
        damaged("exit.json") {mapper.readValue<RunnerExitReport>(it)}
        damaged("upload.pending") {require(UUID.fromString(it.trim()).toString()==it.trim())}
        // The marker is deleted right after this record was written. With the marker the stop is simply reported again.
        if(damaged("local-stop.ack-pending.json") {mapper.readValue<RunnerExitReport>(it)} && !dirty(id).exists()) {
            val exit=root.resolve("exit.json").takeIf {it.exists()}?.let {mapper.readValue<RunnerExitReport>(it.readText())} ?: RunnerExitReport(null)
            atomicText(root.resolve("local-stop.ack-pending.json"),mapper.writeValueAsString(exit.copy(runToken=storedConfig(id)?.runToken)))
        }
    }
    /**
     * Files wait here for a server whose settings cannot be read. Without them they would wait for ever; the manager has the same settings.
     * True when the files may be handed over: with the settings, or to an older manager that cannot give them, as before.
     */
    private fun restoreSettings(id:String):Boolean {
        return runCatching {synchronized(operationLocks.computeIfAbsent(id){Any()}) {
            if(storedConfig(id)!=null)return true
            if(id in preparing || sessionToken==null)return false
            val answer=http("GET","/api/runners/transfer/$id/settings")
            if(answer.statusCode() in setOf(404,405))return true
            if(answer.statusCode()!=200)return false // Asked again with the next round.
            val instance=mapper.readValue<Instance>(answer.body());require(instance.id==id && instance.runnerId==identity.id && instance.diagnosticSession==null)
            val file=instanceRoot(id).resolve("instance.json")
            if(file.exists(LinkOption.NOFOLLOW_LINKS))replaceDurably(file,instanceRoot(id).resolve("instance.json.damaged"))
            atomicText(file,mapper.writeValueAsString(instance));configs[id]=instance
            send(RunnerMessage("log",id,"warn",version(),"읽을 수 없는 서버 설정 기록을 관리 서버의 설정으로 다시 만들었습니다. 이어서 파일을 인계합니다. 서버 파일은 변경하지 않았습니다."))
            true
        }}.getOrDefault(false)
    }
    private fun uploadSnapshots(id:String) {
        // Direct reconnect/edit-triggered uploads must respect the same explicit OFF policy.
        val config=storedConfig(id) ?: return
        // Without an answer the copies stay as they are, and reading them below says so.
        if(sessionToken!=null)runCatching {releaseIncomplete(id)}
        if(config.fileSyncEnabled==false){finishLocalStop(id);return}
        if(sessionToken==null)return
        var reserved=false
        try {
            synchronized(operationLocks.computeIfAbsent(id){Any()}) {
                if(dirty(id).exists() && processes[id]==null && !orphanAlive(id)) {
                    setAsideDamaged(id)
                    stageHostedExitProof(id)
                    val exit=instanceRoot(id).resolve("exit.json").takeIf {it.exists()}?.let {mapper.readValue<RunnerExitReport>(it.readText())}
                    send(RunnerMessage("file-progress",id,detail=mapper.writeValueAsString(FolderImportProgress("SCANNING",message="종료 복사본 준비 중 · 준비가 끝나면 바로 다시 시작할 수 있습니다"))))
                    // Report a durable exit before a potentially slow/full stopped copy. Old managers remain compatible.
                    instanceRoot(id).resolve("exit.json").takeIf {it.exists()}?.let {file->
                        // A lost ready response may leave dirty after the manager already completed the lease.
                        // The idempotent ready announcement below must still be allowed to reconcile it.
                        runCatching {transferResponse(sendExitReport(id,file.readText()),"종료 보고 접수 대기")}
                            .onFailure {send(RunnerMessage("log",id,"warn",version(),"종료 보고 재확인: "+it.message.orEmpty().take(300)))}
                    }
                    val token=configs[id]?.runToken
                    val previous=snapshots(id).list().lastOrNull {it.ready.runToken==token}
                    val captured=previous ?: snapshots(id).capture(serverDir(id),token,exit,settledEditRevision(id))
                    transferResponse(announceSnapshot(id,captured.ready),"종료 복사본 접수 대기")
                    // Durable copy is ready before releasing the original folder for a new process.
                    dirty(id).deleteIfExists()
                }
            }
            if(!reserveUpload(id))return
            reserved=true
            while(true) {
                val snapshot=snapshots(id).list().firstOrNull() ?: break
                transferResponse(announceSnapshot(id,snapshot.ready),"종료 복사본 접수 대기")
                val receipt=snapshot.path.resolve("upload.pending")
                // A receipt that cannot be read is like none: the manager is asked for the copy, and its files are compared again.
                val transfer=receipt.takeIf {it.exists()}?.readText()?.trim()?.takeIf {runCatching {UUID.fromString(it).toString()==it}.getOrDefault(false)}
                val completed=if(transfer!=null) {
                    val response=awaitTransfer(id,"복사본 반영 확인 대기") {http("GET",protocolPath("/api/runners/transfer/$id/transfer-state?transferId=$transfer"))}
                    if(mapper.readTree(response.body()).path("state").asText()=="COMPLETE") {
                        awaitTransfer(id,"복사본 완료 확인 대기") {http("POST",protocolPath("/api/runners/transfer/$id/commit?transferId=$transfer"))};true
                    } else false
                } else copyReceived(id,snapshot.ready.generation) // Its deletion was cut off after the receipt was gone.
                if(!completed)uploadFiles(id,null,snapshot.path.resolve("server"),snapshot.path,snapshot.ready.generation)
                synchronized(operationLocks.computeIfAbsent(id){Any()}) {
                    val last=snapshots(id).list().size==1
                    if(last && processes[id]?.isAlive!=true && !orphanAlive(id) && !dirty(id).exists()) {
                        // A newer live edit must never be erased by completion of an older copy.
                        val marker=localEdits(id)
                        if(!marker.exists() || marker.readText()==snapshot.ready.localRevision) {
                            val manifest=FileInventory.collectCached(serverDir(id)).let {(f,d)->RunnerFileManifest(f,d)}
                            val copied=FileInventory.collectCached(snapshot.path.resolve("server")).let {(f,d)->RunnerFileManifest(f,d)}
                            if(manifest==copied){folders.published(id,manifest);marker.deleteIfExists()}
                        }
                    }
                    snapshots(id).remove(snapshot)
                    // A recovered exit cannot wait for another heartbeat. Run the same exact
                    // reconciliation after the last receipt, before releasing this instance.
                    if(last && instanceRoot(id).resolve("host-exit-proof.json").isRegularFile(LinkOption.NOFOLLOW_LINKS)) {
                        uploading.remove(id)
                        reserved=false
                        recoverHostedExits(id)
                    }
                }
                if(!reserved)break
            }
            stepFailures.remove("copies:$id")
        } catch(e:Exception) {
            recordHandoffFailure(id,"STOPPED_COPY",e)
            // Runtime state belongs to the current game; background failures must not turn it into SYNC_FAILED.
            if(dirty(id).exists() && processes[id]?.isAlive!=true) {
                send(RunnerMessage("file-progress",id,detail=mapper.writeValueAsString(FolderImportProgress("FAILED",message="종료 복사본 준비 실패: "+e.message.orEmpty().take(300)))))
                send(RunnerMessage("state",id,"SYNC_FAILED",version(),"종료 복사본을 준비하지 못했습니다. 원본은 보존했습니다."))
            }
            val reason=e.message.orEmpty().take(300)
            // Retried every few seconds; repeating the same line would bury the server's own console.
            if(stepFailures.put("copies:$id",reason)!=reason)send(RunnerMessage("log",id,"warn",version(),"종료 복사본 전송 대기: "+reason))
            runCatching {snapshots(id).list().firstOrNull()}.getOrNull()?.let {s->runCatching {http("POST","/api/runners/transfer/$id/snapshot-progress?generation=${s.ready.generation}",HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(FolderImportProgress("RETRYING",message=e.message.orEmpty().take(300)))),"application/json")}}
        }finally{if(reserved)uploading.remove(id)}
    }
    private fun finishLocalStop(id:String) {
        if(sessionToken==null || !reserveUpload(id))return
        synchronized(operationLocks.computeIfAbsent(id){Any()}) {try {
            val config=configs[id] ?: return
            if(config.fileSyncEnabled!=false || processes[id]!=null || orphanAlive(id) ||
                id in preparing || installationProcesses[id]!=null || workspaces[id]?.busy()==true)return
            val root=instanceRoot(id);val queue=root.resolve("stopped-snapshots");val confirmation=root.resolve("local-stop.ack-pending.json")
            setAsideDamaged(id)
            check(!root.resolve("upload.pending").exists(LinkOption.NOFOLLOW_LINKS) &&
                !root.resolve("folder-import.pending").exists(LinkOption.NOFOLLOW_LINKS)) {"이전 인계를 먼저 완료하세요"}
            val hasCopies=if(queue.exists(LinkOption.NOFOLLOW_LINKS)) {
                require(queue.isDirectory(LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(queue))
                queue.listDirectoryEntries().any {!StoppedSnapshots.removing(it)}
            } else false
            val archived=root.listDirectoryEntries("stopped-snapshots-preserved-*").isNotEmpty()
            // Like before a copy: an exit that happened while this runner was away has no report yet.
            if(dirty(id).exists())runCatching {stageHostedExitProof(id)}
            if(!hasCopies && !dirty(id).exists() && !confirmation.exists(LinkOption.NOFOLLOW_LINKS))return
            val capability=http("GET","/api/runners/transfer/$id/capabilities")
            if(capability.statusCode()!=404)transferResponse(capability,"동기화 OFF 상태 확인 대기")
            val caps=if(capability.statusCode()==200)mapper.readTree(capability.body()) else mapper.createObjectNode()
            val verified=caps.path("localStopProtocol").asInt()==1
            if(verified)check(caps.path("fileSyncEnabled").asInt(-1)==0 && caps.path("localStopQueueSafe").asInt(-1)==1) {
                "관리 서버의 동기화 OFF 및 기존 전송 없음 확인이 필요합니다. 원본과 복사본을 보존했습니다"
            }
            val exit=root.resolve("exit.json")
            val useAcknowledgement=verified && config.runToken!=null
            // Old managers have no authoritative OFF/queue preflight or exact stop acknowledgement.
            // Never archive or release dirty in this case; existing snapshot-free legacy flow remains compatible.
            if(hasCopies || archived || confirmation.exists(LinkOption.NOFOLLOW_LINKS))check(verified && (!dirty(id).exists() || useAcknowledgement)) {
                "기존 종료 복사본을 보존하려면 관리 서버를 먼저 업데이트하세요"
            }
            if(dirty(id).exists() && useAcknowledgement) {
                // The computer or the whole runner went down with the game: it is gone, and nobody was left to note how it ended.
                if(!exit.exists(LinkOption.NOFOLLOW_LINKS))persistHostedExitProof(exit,mapper.writeValueAsString(RunnerExitReport(null,runToken=config.runToken)))
                check(exit.isRegularFile(LinkOption.NOFOLLOW_LINKS) && exit.fileSize()<=65536) {"종료 보고 파일을 확인하세요"}
            }
            val report=if(confirmation.exists(LinkOption.NOFOLLOW_LINKS)) {
                require(confirmation.isRegularFile(LinkOption.NOFOLLOW_LINKS) && confirmation.fileSize()<=65536)
                mapper.readValue<RunnerExitReport>(confirmation.readText()).also {
                    check(verified && config.runToken!=null && it.runToken==config.runToken) {"이전 실행의 종료 확인을 먼저 마치세요"}
                }
            } else if(dirty(id).exists() && useAcknowledgement)mapper.readValue<RunnerExitReport>(exit.readText()).copy(runToken=config.runToken) else null
            if(hasCopies) {
                val preserved=snapshots(id).preserveForSyncOff()
                if(preserved!=null)send(RunnerMessage("log",id,"warn",version(),"동기화 OFF · 기존 종료 복사본을 별도 보존 폴더에 유지했습니다 ("+preserved.parent.name+")"))
            }
            if(report!=null) {
                val body=mapper.writeValueAsBytes(report)
                if(dirty(id).exists()) {
                    // Stage 1 reconciles missed state frames and retains the manager lease until stage 2.
                    runCatching {http("POST","/api/runners/transfer/$id/exit",HttpRequest.BodyPublishers.ofByteArray(body),"application/json")}
                    val ack=http("POST","/api/runners/transfer/$id/local-stop-ready",HttpRequest.BodyPublishers.ofByteArray(body),"application/json")
                    transferResponse(ack,"동기화 OFF 종료 접수 대기")
                    check(mapper.readTree(ack.body()).path("ok").asBoolean()) {"종료 접수 응답을 확인하세요"}
                    // Recovery after a crash between local dirty release and final HTTP confirmation.
                    atomicText(confirmation,mapper.writeValueAsString(report))
                    dirty(id).deleteIfExists()
                }
                val done=http("POST","/api/runners/transfer/$id/local-stop-confirmed",HttpRequest.BodyPublishers.ofByteArray(body),"application/json")
                transferResponse(done,"동기화 OFF 종료 확인 대기")
                check(mapper.readTree(done.body()).path("ok").asBoolean()) {"종료 확인 응답을 확인하세요"}
                confirmation.deleteIfExists()
            } else if(dirty(id).exists()) {
                exit.takeIf {it.exists()}?.let {transferResponse(sendExitReport(id,it.readText()),"서버 종료 보고 대기")}
                dirty(id).deleteIfExists()
                send(RunnerMessage("state",id,"STOPPED",version(),"동기화 OFF · 원본 파일은 현재 실행기에 있습니다"))
            }
        } catch(e:Exception) {
            recordHandoffFailure(id,"SYNC_OFF",e)
            val message=e.message.orEmpty().take(300)
            if(dirty(id).exists()){
                send(RunnerMessage("file-progress",id,detail=mapper.writeValueAsString(FolderImportProgress("FAILED",message=message))))
                send(RunnerMessage("state",id,"SYNC_FAILED",version(),message))
            }
            send(RunnerMessage("log",id,"warn",version(),"동기화 OFF 종료 인계 대기: "+message))
        } finally {uploading.remove(id)}}
    }
    private fun uploadStopped(id:String) {
        // Without the settings it is not known whether the files of this server may leave this computer.
        if(storedConfig(id)==null && !restoreSettings(id))return
        if(storedConfig(id)?.fileSyncEnabled==false){finishLocalStop(id);return}
        if(copiesWaiting(id) || runCatching {backgroundEnabled(id)}.getOrDefault(false)){uploadSnapshots(id);return}

        if(!dirty(id).exists() || processes[id]!=null || orphanAlive(id) || sessionToken==null || !reserveUpload(id))return
        synchronized(operationLocks.computeIfAbsent(id){Any()}) { try {
            if(!dirty(id).exists() || processes[id]!=null || orphanAlive(id))return
            check(configs[id]?.fileSyncEnabled!=false) {"동기화 OFF 상태를 다시 확인합니다"}
            setAsideDamaged(id)
            // The marker below is the last record here that names the process. Deleted before the host let go, it left the exit blocked for ever.
            stageHostedExitProof(id)
            val receipt=instanceRoot(id).resolve("upload.pending")
            if(receipt.exists()) {
                val transfer=receipt.readText().trim();require(UUID.fromString(transfer).toString()==transfer)
                val result=awaitTransfer(id,"파일 반영 확인 대기",allowMissing=true) {http("GET",protocolPath("/api/runners/transfer/$id/transfer-state?transferId=$transfer"))}
                // Old managers have no receipt endpoint; they retain the previous behavior.
                if(result.statusCode()!=404) {
                    transferResponse(result,"파일 반영 확인 대기")
                    if(mapper.readTree(result.body()).path("state").asText()=="COMPLETE") {
                        awaitTransfer(id,"반영 완료 확인 대기") {http("POST",protocolPath("/api/runners/transfer/$id/commit?transferId=$transfer"))}
                        val response=awaitTransfer(id,"파일 반영 검증 대기") {http("GET",protocolPath("/api/runners/transfer/$id/manifest"))}
                        val central=mapper.readValue<RunnerFileManifest>(response.body())
                        check(FileInventory.collectCached(serverDir(id)).let {(f,d)->RunnerFileManifest(f,d)}==central) {"반영 완료 후 파일이 변경됐습니다. 로컬 파일을 보존하고 확인하세요"}
                        if(diagnosticRoot(id)==null)folders.published(id,central)
                        dirty(id).deleteIfExists();receipt.deleteIfExists();send(RunnerMessage("state",id,"STOPPED",version(),"이미 완료된 파일 인계를 확인했습니다"));return
                    }
                }
            }
            // A separate authenticated request arrives before commit, independent of WSS ordering.
            instanceRoot(id).resolve("exit.json").takeIf {it.exists()}?.let {exit->
                val response=sendExitReport(id,exit.readText())
                if(response.statusCode()!=404)transferResponse(response,"서버 종료 정보 전송 대기")
            }
            uploadFiles(id,null)
            dirty(id).deleteIfExists()
            send(RunnerMessage("state",id,"STOPPED",version(),"서버 파일 인계 완료"))
        } catch(e:Exception) {
            recordHandoffFailure(id,"LEGACY_UPLOAD",e)
            send(RunnerMessage("file-progress",id,detail=mapper.writeValueAsString(FolderImportProgress(if(e is RetryTransfer)"RETRYING" else "FAILED",message=e.message.orEmpty().take(500)))))
            send(RunnerMessage("state",id,"SYNC_FAILED",version(),e.message?.take(300) ?: "서버 파일 인계 실패"))
        }
        finally { uploading.remove(id) } }
    }
    private fun uploadFiles(id:String,request:String?,source:Path=serverDir(id),receiptRoot:Path=instanceRoot(id),generation:String?=null) {
            var lastProgress=0L
            fun progress(value:FolderImportProgress,force:Boolean=false) {
                val now=System.nanoTime();if(!force && now-lastProgress<1_000_000_000)return;lastProgress=now
                if(generation==null)send(RunnerMessage(if(request==null)"file-progress" else "import-progress",id,detail=mapper.writeValueAsString(value),token=request))
            }
            progress(FolderImportProgress("SCANNING",message="원래 폴더의 파일 목록을 만들고 있습니다. 이전에 검사한 파일은 다시 읽지 않습니다",step="원래 폴더 파일 목록 작성",stepNo=1,stepTotal=3),true)
            val snapshot=FileInventory.snapshot(source)
            val scanStats=FileInventory.ScanStats()
            val (files,dirs)=FileInventory.collectCached(source,scanStats) {count,bytes->updateCheckpoint()
                progress(FolderImportProgress("SCANNING",count,bytes,message="원래 폴더의 파일 목록을 만들고 있습니다. 이전에 검사한 파일은 다시 읽지 않습니다",
                    step="원래 폴더 파일 목록 작성",stepNo=1,stepTotal=3,reused=scanStats.reused.get(),hashed=scanStats.hashed.get()))}
            val manifest=RunnerFileManifest(files,dirs)
            progress(FolderImportProgress("SCANNING",files.size,files.values.sumOf {it.size},message="관리 서버가 이어받기를 지원하는지 확인하고 있습니다",
                step="관리 서버 연결 확인",stepNo=2,stepTotal=3,reused=scanStats.reused.get(),hashed=scanStats.hashed.get()),true)
            val capability=awaitTransfer(id,"이어받기 지원 확인 대기",allowMissing=true) {http("GET",protocolPath("/api/runners/transfer/$id/transfer-state?transferId=00000000-0000-0000-0000-000000000000"))}
            val resumable=if(capability.statusCode()==404)false else {transferResponse(capability,"이어받기 지원 확인 대기");true}
            val body=mutableMapOf<String,Any>("manifest" to manifest)
            if(request!=null)body["importRequest"]=request
            if(generation!=null)body["generation"]=generation
            if(resumable)body["resumeProtocol"]=1
            check(FileInventory.snapshot(source)==snapshot) {"파일 검사 중 원본이 변경됐습니다. 받은 파일은 보존했습니다"}
            val encoded=mapper.writeValueAsBytes(body)
            val response=awaitTransfer(id,"파일 인계 준비 대기",{
                progress(FolderImportProgress("SCANNING",files.size,files.values.sumOf {it.size},message="관리 서버가 중앙 파일과 비교해 전송할 파일을 정하고 있습니다. 원본 목록 결과를 재사용합니다",
                    step="관리 서버 비교·전송 계획",stepNo=3,stepTotal=3,reused=scanStats.reused.get(),hashed=scanStats.hashed.get()))
            }) {http("POST",protocolPath("/api/runners/transfer/$id/begin"),HttpRequest.BodyPublishers.ofByteArray(encoded),"application/json")}
            check(FileInventory.snapshot(source)==snapshot) {"전송 대기 중 원본이 변경됐습니다. 원본 파일을 보존하고 확인하세요"}
            val plan=mapper.readValue<RunnerTransferPlan>(response.body())
            if(request==null)atomicText(receiptRoot.resolve("upload.pending"),plan.transferId)
            val total=if(plan.totalFiles>0)plan.totalBytes else plan.changedFiles.sumOf {files.getValue(it).size};val totalFiles=if(plan.totalFiles>0)plan.totalFiles else plan.changedFiles.size
            var uploaded=plan.completedBytes;var completed=plan.completedFiles
            val progressLock=Any()
            fun advanced(bytes:Long=0,done:Int=0)=synchronized(progressLock){uploaded+=bytes;completed+=done;progress(FolderImportProgress("UPLOADING",completed,uploaded,totalFiles,total))}
            progress(FolderImportProgress("UPLOADING",completed,uploaded,totalFiles,total),true)
            val fast=fastTransfer(id)
            val groups=if(fast)TransferBatch.groups(plan.changedFiles){files.getValue(it).size} else plan.changedFiles.map {listOf(it)}
            TransferBatch.parallel(groups) {group->
                updateCheckpoint()
                if(fast && group.all {files.getValue(it).size<=TransferBatch.SMALL_FILE}) {
                    val parts=group.map {path->
                        val offset=plan.offsets[path] ?: 0L
                        FileInventory.safePath(source,path).inputStream().use {input->input.skipNBytes(offset);TransferPart(path,offset,input.readNBytes(TransferBatch.SMALL_FILE+1))}
                    }
                    updateCheckpoint()
                    transferResponse(http("PUT","/api/runners/transfer/$id/batch?transferId=${plan.transferId}",HttpRequest.BodyPublishers.ofByteArray(TransferBatch.encode(parts)),"application/octet-stream"),"묶음 전송 대기")
                    advanced(parts.sumOf {it.bytes.size.toLong()},parts.size)
                } else group.forEach {path->
                    val file=FileInventory.safePath(source,path)
                    file.inputStream().use {input->
                        var offset=plan.offsets[path] ?: 0L
                        require(offset in 0..files.getValue(path).size);input.skipNBytes(offset)
                        while(true){updateCheckpoint();val bytes=input.readNBytes(4*1024*1024);if(bytes.isEmpty())break
                            val part=http("PUT","/api/runners/transfer/$id/chunk?transferId=${plan.transferId}&path=${encode(path)}&offset=$offset",HttpRequest.BodyPublishers.ofByteArray(bytes),"application/octet-stream")
                            transferResponse(part,"파일 청크 전송 대기");offset+=bytes.size;advanced(bytes.size.toLong())
                        }
                    };advanced(done=1)
                }
            }
            if(request!=null) {
                folders.checkWorldStopped(id)
                check(FileInventory.snapshot(source)==snapshot) { "가져오는 동안 원래 파일이 변경됐습니다. 중앙 파일은 교체하지 않았습니다. 서버가 정지됐는지 확인하고 다시 시도하세요" }
            }
            progress(FolderImportProgress("VERIFYING",completed,uploaded,totalFiles,total,"관리 서버에서 해시 검증·반영 중입니다. 대용량 폴더는 시간이 걸릴 수 있습니다"),true)
            awaitTransfer(id,"서버 파일 반영 확인 대기",{
                progress(FolderImportProgress("VERIFYING",completed,uploaded,totalFiles,total,"중앙 검증·반영 중 · 받은 파일은 재전송하지 않습니다"))
            }) {http("POST",protocolPath("/api/runners/transfer/$id/commit?transferId=${plan.transferId}"))}
            if(generation==null)receiptRoot.resolve("upload.pending").deleteIfExists()
            if(generation==null && diagnosticRoot(id)==null)folders.published(id,manifest)
    }
    private fun stop(id:String):Boolean=synchronized(lifecycle) {
        val process=processes[id] ?: return false
        if(!runCatching {process.outputStream.write("stop\n".toByteArray());process.outputStream.flush()}.isSuccess)return false
        stopping.add(id)
        stopMonitors.computeIfAbsent(id) {
            StopMonitor(process,serverDir(id),{processes[id]===process&&id in stopping},terminate={
                synchronized(lifecycle) {
                    if(processes[id]!==process||!process.isAlive||id !in stopping||id in forcedStops)StopSignal.REFUSED
                    else NormalTermination.request(process).also {
                        send(RunnerMessage("log",id,"output",version(),"[Server Manager] "+StopMonitor.message(it,process.pid())))
                    }
                }
            }) {
                synchronized(lifecycle) {
                    if(processes[id]===process&&process.isAlive&&id in stopping) {
                        stopTimeouts.add(id)
                        send(RunnerMessage("stop-progress",id,pid=process.pid(),detail=mapper.writeValueAsString(StopWatchStatus(0,"3분 동안 종료 저장 진전 없음 · 자동 강제 종료",true))))
                        process.descendants().use {children->children.forEach {runCatching {it.destroyForcibly()}}};process.destroyForcibly()
                    }
                }
            }
        }
        send(RunnerMessage("state",id,"STOPPING",version(),"저장 후 종료 중",pid=process.pid()))
        return true
    }
    private fun forceStop(id:String,expectedPid:Long):Boolean=synchronized(lifecycle) {
        // Only terminate this agent's tracked process, never a PID supplied to the OS.
        val process=processes[id] ?: return false
        if(expectedPid<=0 || !process.isAlive || process.pid()!=expectedPid)return false
        stopping.add(id);forcedStops.add(id);idleStops.remove(id)
        send(RunnerMessage("state",id,"STOPPING",version(),"사용자 요청으로 강제 종료 중 · 저장되지 않은 변경은 손실될 수 있습니다",pid=expectedPid))
        process.descendants().use {children->children.forEach {child->runCatching {child.destroyForcibly()}}}
        process.destroyForcibly()
        // The normal process waiter confirms exit, records metadata, then uploads.
        // Keep processes/dirty/lease intact until that path has finished.
        true
    }
    private fun stopIfEmpty(id:String,requestId:String) {
        val process=processes[id];val counter=activity[id];val before=counter?.get()
        val config=configs[id]
        val count=if(process?.isAlive==true&&id in ready&&id !in stopping&&config!=null)queryPorts[id]?.let(query::currentCount) else null
        val accepted=synchronized(lifecycle) {
            if(process==null||counter==null||processes[id]!==process||!process.isAlive||id !in ready||id in stopping||counter.get()!=before||count!=0)false
            else {idleStops.add(id);stop(id).also {if(!it)idleStops.remove(id)}}
        }
        send(RunnerMessage("idle-result",instanceId=id,state=if(accepted)"ACCEPTED" else "DENIED",detail=requestId))
    }
    private fun command(id:String,value:String) {
        if(value.isBlank() || value.length>4096 || value.contains('\n') || value.contains('\r')) return
        processes[id]?.takeIf { it.isAlive }?.let { runCatching { it.outputStream.write((value+"\n").toByteArray());it.outputStream.flush() } }
    }
    private fun report(id:String,process:Process) {
        if(!process.isAlive)return
        stopMonitors[id]?.let {monitor->send(RunnerMessage("stop-progress",id,pid=process.pid(),detail=mapper.writeValueAsString(monitor.status())))}
        val sample=metrics.sample(process.toHandle())
        val players=queryPorts[id]?.let(query::players)
        send(RunnerMessage("query-status",id,state=if(id in ready && players==null)"UNKNOWN" else "KNOWN"))
        send(RunnerMessage("state",id,if(id in stopping)"STOPPING" else if(id in ready)"RUNNING" else "STARTING",version(),pid=process.pid(),cpuPercent=sample.cpuPercent,rssMb=sample.rssMb,
            uptimeSeconds=sample.uptimeSeconds,playerCount=players?.count,players=players?.names))
    }
    /**
     * Completes the records of an exit nobody here saw and releases it in the host; true once the host has let go of it.
     * Reconstructed only from the exact durable dirty identity and the already configured run.
     */
    private fun stageHostedExitProof(id:String):Boolean {
        val service=hosted ?: return false
        val row=service.verifiedHostStatus().firstOrNull {it.id==id && !it.alive && !it.exitAcked} ?: return false
        val marker=dirty(id)
        if(!marker.isRegularFile(LinkOption.NOFOLLOW_LINKS) || marker.fileSize()>128)return false
        // The host keeps one game per server. When the marker lost its content, that ended game is the one it stood for.
        if(!Regex("[0-9]+\\|[0-9]+").matches(marker.readText().trim()) && !orphanAlive(id))persistHostedExitProof(marker,"${row.pid}|${row.startMillis}")
        if(marker.readText()!="${row.pid}|${row.startMillis}")return false
        val token=storedConfig(id)?.runToken
        val exit=instanceRoot(id).resolve("exit.json")
        if(exit.exists(LinkOption.NOFOLLOW_LINKS)){
            check(exit.isRegularFile(LinkOption.NOFOLLOW_LINKS) && exit.fileSize()<=65536)
        }else persistHostedExitProof(exit,mapper.writeValueAsString(RunnerExitReport(row.exitCode,runToken=token)))
        // The marker names the process. An exit code that differs from the report, which is -1 after the connection to the host was lost,
        // does not make it another one; an older host can also have none. Neither may block the files of this server.
        if(token!=null && row.exitCode!=null)HostedExitProof(id,row.pid,row.startMillis,row.exitCode,token).takeIf {it.valid()}?.let {
            persistHostedExitProof(instanceRoot(id).resolve("host-exit-proof.json"),mapper.writeValueAsString(it))
        }
        // These are the records of an exit that was seen (see watch), and there the host lets go at this point as well. Waiting for the
        // manager's copy instead would refuse every start during the whole transfer, and without file sync for ever.
        val released=service.release(row)
        if(released)hostExitWarnings.remove(id)
        send(RunnerMessage("host-exit-status",id,state=if(released)"CLEAR" else "HOST_EXIT_LOCAL_PENDING"))
        return released
    }
    private val hostExitWarnings=ConcurrentHashMap<String,String>()
    private val hostExitChecks=ConcurrentHashMap.newKeySet<String>()
    private fun recoverHostedExits()=recoverHostedExits(null)
    private fun recoverHostedExits(drained:String?) {
        val service=hosted ?: return
        val rows=runCatching {service.verifiedHostStatus()}.getOrElse {return}
        val blocked=rows.filter {(drained==null || it.id==drained) && !it.alive && !it.exitAcked && runCatching {UUID.fromString(it.id).toString()==it.id}.getOrDefault(false)}
        // Clear only after a successful host inventory, never after an inaccessible host.
        if(drained==null)(configs.keys+hostExitWarnings.keys).filter {id->blocked.none {it.id==id}}.forEach {id->
            hostExitWarnings.remove(id);send(RunnerMessage("host-exit-status",id,state="CLEAR"))
        }
        for(row in blocked) {
            fun verify() {
                try {synchronized(operationLocks.computeIfAbsent(row.id){Any()}) {
                    val id=row.id;val root=instanceRoot(id)
                    val current=service.hostStatus().firstOrNull {it.id==id} ?: return@synchronized
                    if(current.alive || current.exitAcked || current.pid!=row.pid || current.startMillis!=row.startMillis)return@synchronized
                    if(processes[id]!=null || orphanAlive(id) || id in preparing || id in uploading || workspaces[id]?.busy()==true)return@synchronized
                    // A lost control connection before the process waiter saved its proof can
                    // use the exact durable dirty process identity and stored run token.
                    val matchingDirty=dirty(id).takeIf {it.isRegularFile(LinkOption.NOFOLLOW_LINKS) && it.fileSize()<=128}?.readText()=="${row.pid}|${row.startMillis}"
                    if(matchingDirty && stageHostedExitProof(id))return@synchronized
                    val file=root.resolve("host-exit-proof.json")
                    val proof=if(file.isRegularFile(LinkOption.NOFOLLOW_LINKS) && file.fileSize()<=65536)runCatching {mapper.readValue<HostedExitProof>(file.readText())}.getOrNull() else null
                    val candidate=proof?.takeIf {it.matches(current)}
                    if(candidate==null){recoverUnproven(service,current);return@synchronized}
                    if(dirty(id).exists() || snapshots(id).list().isNotEmpty() || listOf("folder-import.pending","local-stop.ack-pending.json","upload.pending","install-sync.pending").any {root.resolve(it).exists(LinkOption.NOFOLLOW_LINKS)} || storedConfig(id)?.syncEnabled()!=false && localEdits(id).exists()){
                        hostExitWarning(id,"HOST_EXIT_LOCAL_PENDING","EXIT_UNACKED · 실행기에 미완료 파일 인계 표시가 남아 있습니다. 원본·전송 기록을 보존하고 정상 인계를 기다립니다.");return@synchronized
                    }
                    val check=http("POST","/api/runners/transfer/$id/host-exit-confirm",HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(candidate)),"application/json",Duration.ofSeconds(8))
                    if(check.statusCode()!=200 || !mapper.readTree(check.body()).path("confirmed").asBoolean()){
                        hostExitWarning(id,"HOST_EXIT_MANAGER_UNCONFIRMED","EXIT_UNACKED · 관리 서버에 동일 실행의 확정된 종료 복사본 증거가 없거나 인계 진행 중입니다. 기존 기록을 보존했습니다.");return@synchronized
                    }
                    if(!service.acknowledgeExactExit(candidate))return@synchronized
                    hostExitWarnings.remove(id)
                    send(RunnerMessage("host-exit-status",id,state="CLEAR"))
                    send(RunnerMessage("log",id,"output",version(),"이전 상주 게임의 정확한 종료 승인 기록을 복구했습니다. 서버 데이터는 변경하지 않았습니다."))
                }}catch(e:Exception){hostExitWarning(row.id,"HOST_EXIT_VERIFICATION_FAILED","EXIT_UNACKED · 상주 서비스 또는 관리 서버 검증을 완료하지 못했습니다. 기록을 보존했습니다.")}
            }
            if(drained!=null)verify()
            else if(hostExitChecks.add(row.id))workers.submit {
                try {verify()} finally {hostExitChecks.remove(row.id)}
            }
        }
    }
    /**
     * Nothing here names this ended process any more. It is released only when the manager has both the receipt of the files of its run and
     * the record of its end; while the manager still waits for that run, the lost marker is written again and the files go the normal way.
     * Called with the operation lock held.
     */
    private fun recoverUnproven(service:HostedGames,row:HostInstanceStatus) {
        val id=row.id;val root=instanceRoot(id)
        fun missing(what:String)=hostExitWarning(id,"HOST_EXIT_MISSING_PROOF","EXIT_UNACKED · 이전 게임(PID ${row.pid})의 파일이 모두 인계됐는지 확인되지 않아 시작을 막아 두었습니다 ($what). 파일과 기록은 그대로입니다. 관리웹의 파일 인계 복구에서 모자란 것을 확인하세요.",what)
        if(dirty(id).exists() || listOf("folder-import.pending","local-stop.ack-pending.json","upload.pending","install-sync.pending").any {root.resolve(it).exists(LinkOption.NOFOLLOW_LINKS)}) {
            hostExitWarning(id,"HOST_EXIT_LOCAL_PENDING","EXIT_UNACKED · 실행기에 미완료 파일 인계 표시가 남아 있습니다. 원본·전송 기록을 보존하고 정상 인계를 기다립니다.");return
        }
        val handle=ProcessHandle.of(row.pid).orElse(null)
        val started=handle?.info()?.startInstant()?.map {it.toEpochMilli()}?.orElse(null)
        if(row.exitCode==null || HostLifecycle.possiblySameProcess(handle?.isAlive==true,row.startMillis,started)){missing("PROCESS_UNCLEAR");return}
        val claim=HostedExitClaim(row.pid,row.startMillis,row.exitCode,storedConfig(id)?.runToken)
        val response=http("POST","/api/runners/transfer/$id/host-exit-unproven",HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(claim)),"application/json",Duration.ofSeconds(8))
        if(response.statusCode() in setOf(404,405)){missing("MANAGER_TOO_OLD");return}
        check(response.statusCode()==200)
        val answer=mapper.readTree(response.body());val verdict=answer.path("answer").asText()
        // File sync can be switched while no game runs, and only the next start tells this runner. Until then its copies and edits would wait for nothing.
        if(!answer.path("syncEnabled").asBoolean(true))configs.computeIfPresent(id) {_,cfg->
            if(cfg.fileSyncEnabled==false)cfg else cfg.copy(fileSyncEnabled=false).also {atomicText(root.resolve("instance.json"),mapper.writeValueAsString(it))}
        }
        if(verdict==HostedExitAnswer.HAND_OVER) {
            persistHostedExitProof(dirty(id),"${row.pid}|${row.startMillis}")
            hostExitWarning(id,"HOST_EXIT_LOCAL_PENDING","EXIT_UNACKED · 관리 서버가 이 실행의 종료를 아직 기다립니다. 없어진 인계 표시를 다시 만들고 파일 인계를 시작합니다.")
            workers.submit {uploadStopped(id)};return
        }
        if(verdict!=HostedExitAnswer.RELEASE){missing(verdict.takeIf {it in HostedExitAnswer.MISSING} ?: "MANAGER_TOO_OLD");return}
        // Without file sync this folder is the original, and the next start does not replace anything in it.
        if(storedConfig(id)?.syncEnabled()!=false && (localEdits(id).exists() || snapshots(id).list().isNotEmpty())) {
            hostExitWarning(id,"HOST_EXIT_LOCAL_PENDING","EXIT_UNACKED · 실행기에 미완료 파일 인계 표시가 남아 있습니다. 원본·전송 기록을 보존하고 정상 인계를 기다립니다.");return
        }
        if(!service.release(row))return
        hostExitWarnings.remove(id)
        send(RunnerMessage("host-exit-status",id,state="CLEAR"))
        send(RunnerMessage("log",id,"output",version(),"이전 게임(PID ${row.pid})의 파일이 모두 인계된 것을 관리 서버의 기록으로 확인해 남아 있던 종료 기록을 정리했습니다. 이제 시작할 수 있습니다. 서버 파일은 변경하지 않았습니다."))
    }
    private fun hostExitWarning(id:String,reason:String,message:String,missing:String?=null){
        send(RunnerMessage("host-exit-status",id,state=reason,detail=missing))
        if(hostExitWarnings.put(id,message)!=message)send(RunnerMessage("log",id,"warn",version(),message))
    }
    /**
     * The manager waits for a run that this runner never mentioned after it came back. When it went down while the start was still being
     * prepared, or before the request arrived, nothing here would ever end that wait. The marker of a run is written before its process
     * exists, so without one, and without any other trace, nothing was started and no file of the run is missing at the manager.
     */
    private fun answerRunCheck(id:String,token:String?) {
        synchronized(operationLocks.computeIfAbsent(id){Any()}) {runCatching {
            val root=instanceRoot(id)
            if(processes[id]!=null || id in preparing || id in uploading || installationProcesses[id]!=null || workspaces[id]?.busy()==true || copiesWaiting(id) ||
                listOf("dirty","local-stop.ack-pending.json","upload.pending","folder-import.pending","install-sync.pending").any {root.resolve(it).exists(LinkOption.NOFOLLOW_LINKS)})return
            if(hosted==null && HostLifecycle.endpointHostMayBeAlive(home))return // It is asked again with the next connection.
            if(hosted?.verifiedHostStatus()?.any {it.id==id && (it.alive || !it.exitAcked)}==true || !folders.worldFree(id))return
            send(RunnerMessage("state",id,"START_FAILED",version(),"시작을 준비하던 중에 실행기가 꺼졌거나 연결이 끊겨 서버를 시작하지 못했습니다. 서버 파일은 그대로입니다. 다시 시작하세요",token=token.orEmpty()))
        }}
    }
    private fun recoverStates() {
        home.resolve("instances").takeIf {it.exists()}?.listDirectoryEntries()?.filter {it.isDirectory() && it.resolve("stopped-snapshots").isDirectory()}?.forEach {dir->
            val id=dir.name
            configs[id] ?: runCatching {mapper.readValue<Instance>(dir.resolve("instance.json").readText())}.getOrNull()?.let {configs[id]=it}
            if(configs[id]!=null && (configs[id]?.fileSyncEnabled==false || copiesWaiting(id)))workers.submit {uploadStopped(id)}
        }

        processes.forEach { (id,process)->runCatching {report(id,process)} }
        home.resolve("instances").takeIf { it.exists() }?.let { root -> Files.list(root).use { dirs -> dirs.filter(::awaitsHandoff).forEach { dir ->
            val id=dir.fileName.toString()
            if(orphanAlive(id))send(RunnerMessage("state",id,"UNKNOWN",version(),"실행기 재시작 전 Minecraft 프로세스가 계속 실행 중입니다"))
            else workers.submit { uploadStopped(id) }
        } } }
    }
    companion object { fun version()=RunnerAgent::class.java.getResourceAsStream("/app-version.txt")?.bufferedReader()?.use { it.readText().trim() } ?: "dev" }
}
