package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ResponseEntity
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.*
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.*

/**
 * Direct relay settings. [relayRunnerId] is the live relay; [candidateRunnerId] is being prepared; [retiring] keeps an old
 * relay serving existing and DNS-lagging players until the given epoch-millis, then drains it.
 */
data class DirectRelayConfig(val enabled:Boolean=false,val relayRunnerId:String?=null,val candidateRunnerId:String?=null,val securePort:Int=6400,
    val agentHost:String="",val publicHost:String="",val retiring:Map<String,Long> =emptyMap(),val graceSeconds:Long=600,val relayHosts:Map<String,RelayHostSpec> =emptyMap(),
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT) val sableUdpEnabled:Boolean=false,
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY) val voicechat:List<VoiceChatRelayConfig> =emptyList(),
    /** runnerId → [RelayMode]. Missing = default (HUB when a central relay is set, otherwise MANAGER). */
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY) val runnerModes:Map<String,String> =emptyMap())
/** How players reach one runner's servers. Sable UDP and voice chat always follow the game path. */
object RelayMode {
    /** Players → manager shared port → WSS → runner. */
    const val MANAGER="MANAGER"
    /** Players → central relay hub → encrypted tunnel → runner. */
    const val HUB="HUB"
    /** Players → this runner's own public port (it hosts a hub for its own servers only). */
    const val DIRECT="DIRECT"
    val all=setOf(MANAGER,HUB,DIRECT)
}
data class RunnerModeView(val runnerId:String,val name:String,val mode:String,val configured:String?,val connected:Boolean,val consentAllowed:Boolean,val publicHost:String,val dnsTarget:String?,val servers:Int,val problems:List<String>,val isHub:Boolean=false,val notes:List<String> =emptyList(),val consentSource:String?=null,val consentLocalOnly:Boolean=false)
data class RelayHostSpec(val agentHost:String="",val publicHost:String="")
private data class DirectRelayDisk(val config:DirectRelayConfig=DirectRelayConfig(),val revision:Long=0,val epochs:Map<String,Long> =emptyMap())
data class DirectRelaySave(val config:DirectRelayConfig,val revision:Long)

class DirectRelayStore(private val directory:Path) {
    private val mapper=jacksonObjectMapper()
    private val file=directory.resolve("settings.json")
    private val udpFile=directory.resolve("sable-udp.json")
    private val voiceFile=directory.resolve("voicechat.json")
    private val modesFile=directory.resolve("runner-modes.json")
    private var disk:DirectRelayDisk
    init {
        require(!Files.isSymbolicLink(directory) && !Files.isSymbolicLink(file) && !Files.isSymbolicLink(udpFile) && !Files.isSymbolicLink(voiceFile) && !Files.isSymbolicLink(modesFile))
        directory.createDirectories()
        runCatching {Files.setPosixFilePermissions(directory,PosixFilePermissions.fromString("rwx------"))}
        disk=mapper.loadOptional(file,"직접 중계") {DirectRelayDisk()}
        val udp=runCatching {if(udpFile.isRegularFile() && udpFile.fileSize()<1024)mapper.readTree(udpFile.readText()) else null}.getOrNull()
        val voice=runCatching {if(voiceFile.isRegularFile() && voiceFile.fileSize()<65536)mapper.readTree(voiceFile.readText()) else null}.getOrNull()
        if(voice?.path("revision")?.asLong(-1)==disk.revision)disk=disk.copy(config=disk.config.copy(voicechat=runCatching {mapper.convertValue(voice.path("routes"),object:com.fasterxml.jackson.core.type.TypeReference<List<VoiceChatRelayConfig>>(){})}.getOrDefault(emptyList())))
        if(udp?.path("revision")?.asLong(-1)==disk.revision)disk=disk.copy(config=disk.config.copy(sableUdpEnabled=udp.path("enabled").asBoolean(false)))
        // Like voice/UDP: revision-bound, so settings saved by an older manager fall back to the old all-HUB behaviour.
        val modes=runCatching {if(modesFile.isRegularFile() && modesFile.fileSize()<65536)mapper.readTree(modesFile.readText()) else null}.getOrNull()
        if(modes?.path("revision")?.asLong(-1)==disk.revision)disk=disk.copy(config=disk.config.copy(runnerModes=runCatching {mapper.convertValue(modes.path("modes"),object:com.fasterxml.jackson.core.type.TypeReference<Map<String,String>>(){})}.getOrDefault(emptyMap()).filterValues {it in RelayMode.all}))
    }
    @Synchronized fun config()=disk.config
    @Synchronized fun revision()=disk.revision
    @Synchronized fun epoch(relay:String,agent:String)=disk.epochs["$relay:$agent"] ?: 1L
    /** Epochs only move on revocation/reassignment, so a manager restart never cuts healthy tunnels. */
    @Synchronized fun bumpEpochs(match:(String,String)->Boolean) {
        val now=System.currentTimeMillis()
        val next=disk.epochs.toMutableMap()
        disk.epochs.keys.forEach {key->val (r,a)=key.split(':');if(match(r,a))next[key]=maxOf(now,(next[key] ?: 0)+1)}
        persist(disk.copy(epochs=next))
    }
    @Synchronized fun ensureEpoch(relay:String,agent:String) {if("$relay:$agent" !in disk.epochs)persist(disk.copy(epochs=disk.epochs+("$relay:$agent" to 1L)))}
    @Synchronized fun save(request:DirectRelaySave):Long {
        check(request.revision==disk.revision) {"직접 중계 설정이 다른 화면에서 변경되었습니다"}
        persist(disk.copy(config=request.config,revision=disk.revision+1));return disk.revision
    }
    private fun persist(next:DirectRelayDisk) {
        val tmp=Files.createTempFile(directory,".direct-relay-",".tmp")
        // Keep the old settings schema readable by Beta13 rollback. The optional feature marker is revision-bound;
        // a torn write or settings changed by an older version disables UDP rather than inventing permission.
        try {atomicText(voiceFile,mapper.writeValueAsString(mapOf("revision" to next.revision,"routes" to next.config.voicechat)));atomicText(udpFile,mapper.writeValueAsString(mapOf("revision" to next.revision,"enabled" to next.config.sableUdpEnabled)));atomicText(modesFile,mapper.writeValueAsString(mapOf("revision" to next.revision,"modes" to next.config.runnerModes)));tmp.writeBytes(mapper.writeValueAsBytes(next.copy(config=next.config.copy(sableUdpEnabled=false,voicechat=emptyList(),runnerModes=emptyMap()))));Files.move(tmp,file,ATOMIC_MOVE,REPLACE_EXISTING)} finally {tmp.deleteIfExists()}
        disk=next
    }
}

/** What the manager must know about the rest of the app; kept narrow so the relay logic is testable in isolation. */
interface RelayWorld {
    /** Registered active devices remain visible even before the first capability report. */
    fun registeredRunnerIds():Set<String> = emptySet()
    fun runner(id:String):RunnerDevice?
    fun connected(id:String):Boolean
    fun runnerName(id:String):String
    /** Instances assigned to remote runners: (instanceId, runnerId, hostnames that must reach it). */
    fun routes():List<Triple<String,String,List<String>>>
    fun send(runnerId:String,message:RunnerMessage):Boolean
    fun resolveHost(host:String):List<String>
    fun gamePort():Int
    fun instanceName(id:String):String=id
    fun instancePort(id:String):Int?=null
}

data class RelayCheck(val status:String,val detail:String)
data class RelayRouterRow(val label:String,val externalPort:Int,val internalAddress:String?,val internalPort:Int,val protocol:String="TCP")
data class RelayRunnerView(val runnerId:String,val name:String,val role:String,val connected:Boolean,val capable:Boolean,
    val consentAllowed:Boolean,val consentSource:String,val consentMigrated:Boolean,val consentLockedByEnvironment:Boolean,
    val active:Boolean,val ready:Boolean,val streams:Int,val internalAddresses:List<String>,val publicHost:String,val gamePort:Int,val securePort:Int,
    val router:List<RelayRouterRow>,val diagnostics:Map<String,RelayCheck>,val impactIfCut:String,val sableUdpCapable:Boolean=false,val sableUdp:SableRelayStatus?=null,val voicechatCapable:Boolean=false,val voicechat:Map<String,VoiceChatStatus> =emptyMap())
data class AgentRunnerView(val runnerId:String,val name:String,val relays:List<AgentRelayStatus>)
data class VoiceChatServerView(val instanceId:String,val name:String,val capable:Boolean,val localStatus:VoiceChatStatus?=null,val runnerId:String?=null)
data class DirectRelayView(val revision:Long,val config:DirectRelayConfig,val phase:String,val relays:List<RelayRunnerView>,val agents:List<AgentRunnerView>,val message:String,val gamePort:Int,val sableUdpBlockers:List<String> =emptyList(),val modes:List<RunnerModeView> =emptyList(),val voicechatServers:List<VoiceChatServerView> =emptyList())

data class RelayHubDiagnostics(val gameListening:Boolean,val secureListening:Boolean,val connectedAgents:Int,val streams:Int,val lastBindError:String?,val rejects:Map<String,Long>)
data class RelayLinkDiagnostics(val relayId:String,val state:String,val reason:String?,val streams:Int,val connectedAt:Long?)
data class RunnerRelayDiagnostics(val mode:String,val consent:Boolean,val reportedAt:Long?,val bindOk:Boolean,val hostActive:Boolean,val hub:RelayHubDiagnostics?,val links:List<RelayLinkDiagnostics>)

class DirectRelayManager(val store:DirectRelayStore,private val world:RelayWorld,private val clock:()->Long={System.currentTimeMillis()}) {
    private val mapper=jacksonObjectMapper()
    private val secrets=ConcurrentHashMap<String,ByteArray>()
    private val reports=ConcurrentHashMap<String,RunnerRelayReport>()
    private val consents=ConcurrentHashMap<String,RelayConsentState>()
    private val udpCapable=ConcurrentHashMap.newKeySet<String>()
    private val voiceCapable=ConcurrentHashMap.newKeySet<String>()
    private val seenAt=ConcurrentHashMap<String,Long>()
    private val generation=java.util.concurrent.atomic.AtomicLong(clock())
    private val cuts=ConcurrentHashMap<String,Long>()
    private val externalChecks=ConcurrentHashMap<String,Pair<Long,RelayCheck>>()
    private val sentHost=ConcurrentHashMap<String,String>()
    private val sentAgent=ConcurrentHashMap<String,String>()
    /** Last relay host:port sent to each agent, per relay. Runners before beta.42 keep an agent's first target forever. */
    private val sentTargets=ConcurrentHashMap<String,Map<String,String>>()
    private val refreshedAt=ConcurrentHashMap<String,Long>()
    private val consentRequests=ConcurrentHashMap<String,Pair<String,java.util.concurrent.CompletableFuture<String?>>>()

    fun consent(id:String)=consents[id]
    fun onConsent(id:String,state:RelayConsentState){consents[id]=state}
    fun onReport(id:String,report:RunnerRelayReport){reports[id]=report;consents[id]=report.consent;seenAt[id]=clock()}
    /** Entry point for the authenticated WSS session of [id]; returns true when the message belonged to the direct relay protocol. */
    fun onRunnerMessage(id:String,message:RunnerMessage):Boolean {
        when(message.type) {
            "relay-consent" -> runCatching {onConsent(id,mapper.readValue<RelayConsentState>(message.detail ?: return true));if(message.version in setOf("DRP1_UDP1","DRP1_VOICE1"))udpCapable.add(id) else udpCapable.remove(id);if(message.version=="DRP1_VOICE1")voiceCapable.add(id) else voiceCapable.remove(id)}
            "drp-status" -> runCatching {onReport(id,mapper.readValue<RunnerRelayReport>(message.detail ?: return true));if(message.version in setOf("DRP1_UDP1","DRP1_VOICE1"))udpCapable.add(id) else udpCapable.remove(id);if(message.version=="DRP1_VOICE1")voiceCapable.add(id) else voiceCapable.remove(id)}
            "drp-ticket-request" -> if(message.token!=null && message.detail!=null)ticket(id,message.detail,message.token)
            "relay-consent-result" -> message.token?.let {consentRequests.remove(it)}?.takeIf {it.first==id}?.second?.complete(if(message.state=="OK")null else (message.detail ?: "REFUSED"))
            else -> return false
        }
        return true
    }
    // sentTargets survives a disconnect: the runner's agents (often in a resident host) keep their targets across manager reconnects.
    /** Read-only snapshot of [id]'s last relay report for diagnostics; no secrets, routes or addresses. Null when the runner has not reported. */
    fun diagnostics(id:String):RunnerRelayDiagnostics? {
        val report=reports[id] ?: return null
        return RunnerRelayDiagnostics(modeOf(id),report.consent.allowed,seenAt[id],report.bindOk,report.hostActive,
            report.hub?.let {RelayHubDiagnostics(it.gameListening,it.secureListening,it.agents.size,it.agents.sumOf {a->a.streams},it.lastBindError,it.rejects)},
            report.agents.map {RelayLinkDiagnostics(it.relayId,it.state,it.reason,it.streams,it.connectedAt)})
    }
    fun onDisconnect(id:String){voiceCapable.remove(id);udpCapable.remove(id);reports.remove(id);consents.remove(id);seenAt.remove(id);sentHost.remove(id);sentAgent.remove(id)}

    private fun config()=store.config()
    private fun agentHostFor(id:String):String {val c=config();return c.relayHosts[id]?.agentHost?.ifBlank {null} ?: c.agentHost.ifBlank {c.publicHost}}
    private fun publicHostFor(id:String):String {val c=config();return c.relayHosts[id]?.publicHost?.ifBlank {null} ?: c.publicHost.ifBlank {c.agentHost}}
    private fun relays():Map<String,String> {
        val c=config();val out=linkedMapOf<String,String>()
        if(!c.enabled)return out
        c.relayRunnerId?.let {out[it]="ACTIVE"};c.candidateRunnerId?.let {out.putIfAbsent(it,"CANDIDATE")}
        c.retiring.forEach {(id,until)->if(until>clock())out.putIfAbsent(id,"RETIRING")}
        world.routes().map {it.second}.distinct().filter {modeOf(it)==RelayMode.DIRECT}.forEach {out.putIfAbsent(it,"SELF")}
        return out
    }
    private fun centralRelays():Set<String> {
        val c=config();if(!c.enabled)return emptySet()
        return (listOfNotNull(c.relayRunnerId,c.candidateRunnerId)+c.retiring.filterValues {it>clock()}.keys).toSet()
    }
    /** Effective path for [runner]. The central relay serves its own servers as HUB (DIRECT would be the same machine). */
    fun modeOf(runner:String):String {
        val c=config();if(!c.enabled)return RelayMode.MANAGER
        val set=c.runnerModes[runner]
        val hub=c.relayRunnerId ?: c.candidateRunnerId
        return when {
            set==RelayMode.MANAGER -> RelayMode.MANAGER
            runner==hub -> RelayMode.HUB
            set==RelayMode.DIRECT -> RelayMode.DIRECT
            hub!=null -> RelayMode.HUB
            else -> RelayMode.MANAGER
        }
    }
    /** Host players must reach for [runner]'s servers; null means the manager's shared address (GameNetwork.targetHost). */
    fun dnsTargetFor(runner:String):String? = when(modeOf(runner)) {
        RelayMode.DIRECT -> publicHostFor(runner).ifBlank {null}
        RelayMode.HUB -> config().relayRunnerId?.let {publicHostFor(it)}?.ifBlank {null}
        else -> null
    }
    @Volatile var onModesChanged:()->Unit={}
    private fun relayUsable(id:String)=world.runner(id)!=null && world.connected(id) && consents[id]?.allowed==true
    /** Central relays carry HUB runners; a DIRECT runner's own hub carries only its own servers; MANAGER runners use neither. */
    private fun routesFor(relay:String):List<Triple<String,String,List<String>>> {
        if(cuts.containsKey(relay))return emptyList()
        val central=relay in centralRelays()
        return world.routes().filter {(instance,runner,_)->world.runner(runner)?.allowedInstanceIds?.contains(instance)==true &&
            when(modeOf(runner)) {RelayMode.HUB->central;RelayMode.DIRECT->runner==relay;else->false}}
    }
    private fun secret(relay:String)=secrets.computeIfAbsent(relay){DirectRelayCrypto.newSecret()}

    /** Pushes desired relay/agent state to the runners. Safe to call repeatedly; unchanged payloads are not resent. */
    @Synchronized fun reconcile() {
        val c=config();val active=relays()
        val routes=world.routes().filter {(instance,runner,_)->world.runner(runner)?.allowedInstanceIds?.contains(instance)==true && modeOf(runner)!=RelayMode.MANAGER}
        val agentIds=routes.map {it.second}.toSet()
        // Relay hosts
        (active.keys+reports.keys.filter {reports[it]?.hostActive==true}).forEach {relay->
            val role=active[relay]
            if(!world.connected(relay)){sentHost.remove(relay);return@forEach}
            if(role==null || !relayUsable(relay)) {
                if(reports[relay]?.hostActive==true && sentHost[relay]!="OFF"){
                    val off=RelayHostConfig(false,relay,Base64.getUrlEncoder().withoutPadding().encodeToString(secret(relay)),world.gamePort(),c.securePort,RelayPolicy(0,emptyMap(),emptyList()),drain=role==null && cuts[relay]==null,drainSeconds=c.graceSeconds)
                    if(world.send(relay,RunnerMessage("drp-relay-config",detail=mapper.writeValueAsString(off))))sentHost[relay]="OFF"
                }
                return@forEach
            }
            val usableRoutes=routesFor(relay)
            usableRoutes.forEach {(_,runner,_)->store.ensureEpoch(relay,runner)}
            val policy=RelayPolicy(generation.updateAndGet {maxOf(it+1,clock())},
                usableRoutes.map {it.second}.toSet().associateWith {store.epoch(relay,it)},
                usableRoutes.flatMap {(instance,runner,hosts)->hosts.map {RelayRoute(it,runner,instance)}})
            val voice=c.voicechat.filter {v->relay in voiceCapable && usableRoutes.any {it.first==v.instanceId && it.second in voiceCapable && world.connected(it.second)}}
            val signature=mapper.writeValueAsString(policy.copy(generation=0))+c.securePort+world.gamePort()+c.sableUdpEnabled+(relay in udpCapable)+mapper.writeValueAsString(voice)
            val current=reports[relay]?.hub
            if(sentHost[relay]==signature && current?.gameListening==true && current.secureListening &&
                (!c.sableUdpEnabled || relay !in udpCapable || current.sableUdp?.state !in setOf(null,"ERROR")) && voice.all {current.voicechat[it.instanceId]?.state in setOf("LISTENING","CONNECTED")})return@forEach
            val host=RelayHostConfig(true,relay,Base64.getUrlEncoder().withoutPadding().encodeToString(secret(relay)),world.gamePort(),c.securePort,policy,sableUdpEnabled=c.sableUdpEnabled && relay in udpCapable,voicechat=voice)
            if(world.send(relay,RunnerMessage("drp-relay-config",detail=mapper.writeValueAsString(host))))sentHost[relay]=signature
        }
        // Game runners dial every live relay target (active + candidate + retiring)
        // Runners that left HUB/DIRECT still get one empty config so they stop dialing a relay they no longer use.
        (agentIds+sentAgent.keys.filter {world.connected(it)}).forEach {agent->
            val mode=modeOf(agent)
            val direct=mode==RelayMode.DIRECT
            val targets=when {
                agent !in agentIds -> emptyList()
                direct -> listOf(agent).filter {relayUsable(it)}.map {AgentRelayTarget(it,c.relayHosts[it]?.agentHost?.ifBlank {null} ?: "127.0.0.1",c.securePort)} // its own hub
                // A runner that is also the hub dials its own hub locally, so the advertised agent address can be the public one for remote runners.
                else -> active.keys.filter {it in centralRelays() && relayUsable(it)}.map {AgentRelayTarget(it,if(it==agent)"127.0.0.1" else agentHostFor(it),c.securePort)}
            }
            val instances=if(agent in agentIds)routes.filter {it.second==agent}.map {it.first}.toSet() else emptySet()
            val voiceHost=if(direct)publicHostFor(agent) else publicHostFor(c.relayRunnerId ?: "")
            val voice=if(agent in voiceCapable && c.enabled)c.voicechat.filter {it.instanceId in instances}.map {v->VoiceChatTarget(v.instanceId,v.localPort,voiceHost+":"+v.publicPort)} else emptyList()
            val cfg=AgentRelayConfig(targets,instances,c.graceSeconds,c.enabled && c.sableUdpEnabled && agent in udpCapable,voicechat=voice)
            val body=mapper.writeValueAsString(cfg)
            // A relay is withdrawn and re-added so the runner replaces its agent when the address changed, or when the agent
            // reports it cannot connect (runners before beta.42, often inside a resident host that survives runner restarts,
            // keep an agent's first address forever). Nothing is connected in either case, so no live game stream is cut.
            val previous=sentTargets[agent].orEmpty()
            val moved=targets.filter {t->previous[t.relayId]?.let {it!="${t.host}:${t.port}"}==true}.map {it.relayId}
            val stuck=if(clock()-(refreshedAt[agent] ?: 0L)<120_000)emptyList() else
                targets.filter {t->reports[agent]?.agents?.any {it.relayId==t.relayId && it.state in setOf("UNREACHABLE","CONNECTING")}==true}.map {it.relayId}
            val refresh=(moved+stuck).toSet()
            if(refresh.isEmpty() && sentAgent[agent]==body)return@forEach
            if(refresh.isNotEmpty()) {
                val withdraw=mapper.writeValueAsString(cfg.copy(relays=targets.filter {it.relayId !in refresh}))
                if(!world.send(agent,RunnerMessage("drp-agent-config",detail=withdraw)))return@forEach
                refreshedAt[agent]=clock()
            }
            // The first config of a session (fresh manager, or a runner that just reconnected) starts the refresh cooldown, like a
            // refresh does. Otherwise the new agent's normal CONNECTING report is read as "stuck" and it is withdrawn while dialing;
            // the draining agent can still finish its handshake and replace the fresh agent's tunnel at the hub, briefly leaving
            // no tunnel for new players. Agents reported before this first config (a resident host's stale ones) are still refreshed.
            val firstConfig=!sentAgent.containsKey(agent)
            if(targets.isNotEmpty() || sentAgent.containsKey(agent))if(world.send(agent,RunnerMessage("drp-agent-config",detail=body))){sentAgent[agent]=body;sentTargets[agent]=targets.associate {it.relayId to "${it.host}:${it.port}"};if(firstConfig)refreshedAt[agent]=clock()}
        }
    }

    /** Ticket gate: the game runner must be the approved agent for at least one route on that live, consenting relay. */
    fun ticket(agent:String,relay:String,token:String) {
        fun deny(reason:String){world.send(agent,RunnerMessage("drp-ticket",token=token,state="DENIED",detail=reason))}
        if(world.runner(agent)==null || !world.connected(agent))return deny("AGENT_NOT_AUTHORIZED")
        if(relay !in relays())return deny("RELAY_NOT_ASSIGNED")
        if(cuts.containsKey(relay))return deny("RELAY_CUT")
        if(consents[relay]?.allowed!=true)return deny("RELAY_CONSENT_DENIED")
        if(!world.connected(relay))return deny("RELAY_OFFLINE")
        if(routesFor(relay).none {it.second==agent})return deny("NO_APPROVED_ROUTE")
        val ticket=DirectRelayCrypto.issue(secret(relay),relay,agent,store.epoch(relay,agent),120_000,clock())
        val json=mapper.writeValueAsString(mapOf("body" to ticket.body,"key" to Base64.getUrlEncoder().withoutPadding().encodeToString(ticket.key)))
        world.send(agent,RunnerMessage("drp-ticket",token=token,state="OK",detail=json))
    }

    @Synchronized fun save(request:DirectRelaySave):DirectRelayView {
        val c=request.config
        val previous=config()
        check(!c.enabled || !previous.enabled || previous.relayRunnerId==null || c.relayRunnerId==previous.relayRunnerId) {"중계 대상 변경은 새 중계 준비·전환을 사용하세요"}
        require(c.securePort in 1024..65535 && c.securePort!=world.gamePort()) {"실행기 연결 포트는 1024~65535이며 게임 포트와 달라야 합니다"}
        listOf(c.agentHost,c.publicHost).forEach {require(it.isEmpty() || (it.length<=253 && it.matches(Regex("[A-Za-z0-9.-]+")))) {"호스트 이름 또는 IPv4 주소만 입력하세요"}}
        require(c.graceSeconds in 0..86400)
        require(c.voicechat.size<=64 && c.voicechat.map {it.instanceId}.distinct().size==c.voicechat.size) {"음성 서버는 중복 없이 최대 64개까지 설정하세요"}
        require(c.voicechat.map {it.publicPort}.distinct().size==c.voicechat.size) {"서버마다 다른 음성 공개 UDP 포트가 필요합니다"}
        c.voicechat.forEach {v->
            require(v.instanceId.matches(Regex("[A-Za-z0-9-]{1,64}")) && v.publicPort in 1024..65535 && v.localPort in 1024..65535) {"음성 포트는 1024~65535로 입력하세요"}
            val runner=world.routes().firstOrNull {it.first==v.instanceId}?.second
            val gamePorts=world.routes().filter {it.second==runner}.mapNotNull {world.instancePort(it.first)}
            require((!c.sableUdpEnabled || v.publicPort!=world.gamePort()) && v.localPort !in gamePorts) {"음성 UDP 포트가 Sable 또는 게임·쿼리 포트와 충돌합니다"}
        }
        (listOfNotNull(c.relayRunnerId,c.candidateRunnerId)+c.retiring.keys).forEach {validateVoiceCoLocation(c,it)}
        val byRunner=c.voicechat.mapNotNull {v->world.routes().firstOrNull {it.first==v.instanceId}?.let {it.second to v.localPort}}
        require(byRunner.distinct().size==byRunner.size) {"같은 게임 실행기에서는 서버마다 다른 내부 음성 포트를 사용하세요"}
        if(c.enabled){
            require(c.relayRunnerId!=null || c.candidateRunnerId!=null) {"중계 실행기를 선택하세요"}
            c.relayRunnerId?.let {require(world.runner(it)!=null) {"등록된 실행기를 선택하세요"}}
            // Turning a relay on for the first time needs local consent; later changes go through prepare/commit.
            if(!previous.enabled || previous.relayRunnerId!=c.relayRunnerId)c.relayRunnerId?.let {require(consents[it]?.allowed==true && world.connected(it)) {"중계 실행기가 온라인이고 중계 허용이 켜져 있어야 합니다. 실행기별 접속 경로 표에서 중계 허용을 켜세요"}}
            if(c.voicechat.isNotEmpty()) {
                val required=world.routes().filter {r->c.voicechat.any {it.instanceId==r.first}}
                require(required.map {it.first}.toSet().size==c.voicechat.size && required.all {world.runner(it.second)?.allowedInstanceIds?.contains(it.first)==true}) {"직접 중계에 연결된 게임 실행기의 서버를 선택하세요"}
                require((required.map {it.second}+listOfNotNull(c.relayRunnerId,c.candidateRunnerId)).all {it in voiceCapable && world.connected(it)}) {"음성 중계에는 중계·게임 실행기 및 상주 게임호스트 업데이트가 필요합니다"}
                require(c.publicHost.isNotBlank() || c.relayRunnerId?.let {publicHostFor(it).isNotBlank()}==true) {"음성 클라이언트에 안내할 공개 중계 주소를 입력하세요"}
            }
            c.runnerModes.forEach {(id,m)->require(m in RelayMode.all && world.runner(id)!=null) {"실행기 중계 방식이 올바르지 않습니다"}}
            val managerRunners=world.routes().filter {r->modeIn(c,r.second)==RelayMode.MANAGER}.map {it.first}.toSet()
            require(c.voicechat.none {it.instanceId in managerRunners}) {"관리웹 경유 실행기의 서버는 음성 중계를 쓸 수 없습니다. 실행기를 허브 또는 직접 노출로 바꾸거나 음성 중계를 해제하세요"}
            if(c.sableUdpEnabled) {
                val required=world.routes().map {it.second}.filter {modeIn(c,it)!=RelayMode.MANAGER}.toSet()+listOfNotNull(c.relayRunnerId,c.candidateRunnerId)
                require(required.all {it in udpCapable && world.connected(it)}) {"Sable UDP 직접 중계에는 중계·게임 실행기와 상주 게임호스트를 모두 업데이트하고 연결해야 합니다"}
            }
            require(c.agentHost.isNotBlank() || c.publicHost.isNotBlank()) {"게임 실행기가 연결할 중계 주소를 입력하세요"}
        }
        store.save(request);cuts.clear();reconcile();onModesChanged();return view()
    }
    /** [modeOf] evaluated against a config that is not saved yet. */
    private fun modeIn(c:DirectRelayConfig,runner:String):String {
        if(!c.enabled)return RelayMode.MANAGER
        val set=c.runnerModes[runner];val hub=c.relayRunnerId ?: c.candidateRunnerId
        return when {set==RelayMode.MANAGER->RelayMode.MANAGER;runner==hub->RelayMode.HUB;set==RelayMode.DIRECT->RelayMode.DIRECT;hub!=null->RelayMode.HUB;else->RelayMode.MANAGER}
    }
    /**
     * Chooses how players reach [runner]'s servers. Takes effect immediately: the old path stops taking new players
     * (its live tunnel is cut, manager-path connections finish), DNS records move on the next sync.
     */
    @Synchronized fun setRunnerMode(runner:String,mode:String,publicHost:String?=null):DirectRelayView {
        val c=config()
        require(mode in RelayMode.all) {"중계 방식은 MANAGER, HUB, DIRECT 중 하나입니다"}
        require(world.runner(runner)!=null) {"등록된 실행기를 선택하세요"}
        check(c.enabled) {"먼저 직접 중계를 켜고 중앙 허브를 지정하세요. 꺼져 있으면 모든 실행기가 관리웹을 경유합니다"}
        publicHost?.let {require(it.isEmpty() || (it.length<=253 && it.matches(Regex("[A-Za-z0-9.-]+")))) {"호스트 이름 또는 IPv4 주소만 입력하세요"}}
        val hosts=if(publicHost!=null)c.relayHosts+(runner to (c.relayHosts[runner] ?: RelayHostSpec()).copy(publicHost=publicHost)) else c.relayHosts
        val next=c.copy(runnerModes=c.runnerModes+(runner to mode),relayHosts=hosts)
        val instances=world.routes().filter {it.second==runner}.map {it.first}.toSet()
        when(modeIn(next,runner)) {
            RelayMode.MANAGER -> require(c.voicechat.none {it.instanceId in instances}) {"이 실행기 서버의 음성 중계를 먼저 해제하세요. 관리웹 경유는 음성 중계를 지원하지 않습니다"}
            RelayMode.DIRECT -> {
                require(consents[runner]?.allowed==true && world.connected(runner)) {"직접 노출하려면 실행기가 온라인이고 이 실행기의 중계(공개 포트) 허용이 켜져 있어야 합니다. 실행기별 접속 경로 표에서 '중계 허용'을 먼저 켜세요"}
                require((next.relayHosts[runner]?.publicHost ?: "").isNotBlank()) {"플레이어가 접속할 이 실행기의 공개 주소(도메인 또는 공인 IP)를 입력하세요"}
                if(c.sableUdpEnabled)require(runner in udpCapable) {"Sable UDP를 쓰려면 이 실행기의 상주 게임호스트를 업데이트하세요"}
                if(c.voicechat.any {it.instanceId in instances})require(runner in voiceCapable) {"음성 중계를 쓰려면 이 실행기를 업데이트하세요"}
                validateVoiceCoLocation(next,runner)
            }
        }
        store.save(DirectRelaySave(next,store.revision()));cuts.remove(runner);reconcile();onModesChanged();return view()
    }
    /**
     * Turns a runner's relay permission (opening public game/relay ports on that machine) on or off from the manager.
     * The runner applies it to its own consent file and reports back; its owner can keep this local-only.
     */
    fun setConsent(runner:String,allowed:Boolean,actor:String):RelayConsentState? {
        require(world.runner(runner)!=null) {"등록된 실행기를 선택하세요"}
        check(world.connected(runner)) {"실행기가 연결돼 있어야 중계 허용을 바꿀 수 있습니다"}
        check(consents[runner]?.localOnly!=true) {"이 실행기는 소유자가 로컬에서만 중계 허용을 바꾸도록 잠가 두었습니다 (RUNNER_RELAY_CONSENT_LOCAL_ONLY)"}
        val key=java.util.UUID.randomUUID().toString();val future=java.util.concurrent.CompletableFuture<String?>()
        consentRequests[key]=runner to future
        try {
            check(world.send(runner,RunnerMessage("relay-consent-set",token=key,state=if(allowed)"ON" else "OFF",detail=actor))) {"실행기에 명령을 보내지 못했습니다"}
            val refused=runCatching {future.get(8,java.util.concurrent.TimeUnit.SECONDS)}.getOrElse {error("실행기가 응답하지 않습니다. 실행기를 0.7.0-beta.43 이상으로 업데이트하세요")}
            when(refused) {
                null -> {}
                "LOCAL_ONLY" -> error("이 실행기는 소유자가 로컬에서만 중계 허용을 바꾸도록 잠가 두었습니다")
                "ENVIRONMENT_LOCKED" -> error("이 실행기는 환경 변수 RUNNER_TCP_RELAY_ENABLED로 중계가 항상 켜져 있어 관리웹에서 끌 수 없습니다")
                else -> error("실행기가 거부했습니다: $refused")
            }
        } finally {consentRequests.remove(key)}
        // The runner also sends relay-consent; wait briefly so the caller's next view shows the new state.
        val end=clock()+3000
        while(consents[runner]?.allowed!=allowed && clock()<end)Thread.sleep(50)
        if(!allowed)cuts.remove(runner)
        reconcile();onModesChanged()
        return consents[runner]
    }
    fun modesView():List<RunnerModeView> {
        val c=config();val routes=world.routes()
        return (world.registeredRunnerIds()+routes.map {it.second}).distinct().filter {world.runner(it)!=null}.sortedBy {world.runnerName(it)}.map {id->
            val mode=modeOf(id);val servers=routes.count {it.second==id}
            val problems=buildList {
                when(mode) {
                    RelayMode.DIRECT -> {
                        if(consents[id]?.allowed!=true)add("이 실행기의 중계(공개 포트) 허용이 꺼져 있습니다. 아래 '중계 허용'을 켜세요")
                        if(!world.connected(id))add("실행기가 연결돼 있지 않습니다")
                        if(publicHostFor(id).isBlank())add("공개 주소가 없습니다")
                        reports[id]?.hub?.lastBindError?.let {add(it)}
                        if(servers>0 && reports[id]?.hub?.gameListening!=true)add("게임 포트를 아직 열지 않았습니다. 공유기에서 게임 포트 ${world.gamePort()}을 이 컴퓨터로 포트포워딩해야 합니다")
                    }
                    RelayMode.HUB -> if(c.relayRunnerId==null)add("중앙 허브가 지정되지 않았습니다")
                }
            }
            val hub=id==(c.relayRunnerId ?: c.candidateRunnerId)
            // For the hub machine HUB and DIRECT are the same path (players reach this machine's own port); show what was chosen.
            val shown=if(hub && mode==RelayMode.HUB)RelayMode.DIRECT else mode
            val notes=buildList {
                if(hub && mode!=RelayMode.MANAGER)add("이 실행기가 중앙 허브이므로 자기 서버는 이 컴퓨터의 공개 포트로 직접 받습니다")
                if(mode!=RelayMode.MANAGER && !hub) reports[id]?.agents?.forEach {a->
                    if(a.state!="CONNECTED")add("허브 연결 상태: ${a.state}${a.reason?.let {" · $it"} ?: ""}")
                }
                if(mode==RelayMode.HUB && !hub) {
                    val target=c.relayRunnerId?.let {agentHostFor(it)}.orEmpty()
                    if(Regex("^(10\\.|192\\.168\\.|172\\.(1[6-9]|2[0-9]|3[01])\\.|127\\.)").containsMatchIn(target))
                        add("이 실행기는 중앙 허브의 내부 주소 $target:${c.securePort} 로 연결합니다. 허브와 다른 네트워크에 있으면 연결할 수 없으니, 게임 실행기 연결 주소를 허브의 공인 주소로 바꾸고 공유기에서 TCP ${c.securePort}를 허브로 포트포워딩하세요")
                }
            }
            RunnerModeView(id,world.runnerName(id),shown,c.runnerModes[id],world.connected(id),consents[id]?.allowed==true,publicHostFor(id),dnsTargetFor(id),servers,problems,hub,notes,consents[id]?.source,consents[id]?.localOnly==true)
        }
    }
    private fun validateVoiceCoLocation(c:DirectRelayConfig,relay:String) {
        val instances=world.routes().filter {it.second==relay}.map {it.first}.toSet()
        val publicPorts=c.voicechat.map {it.publicPort}.toSet()+(if(c.sableUdpEnabled)setOf(world.gamePort()) else emptySet())
        require(c.voicechat.none {it.instanceId in instances && it.localPort in publicPorts}) {"중계와 게임이 같은 컴퓨터이면 내부 음성 UDP 포트를 공개 음성·Sable UDP 포트와 다르게 지정하세요"}
    }
    @Synchronized fun prepare(runner:String,spec:RelayHostSpec?=null):DirectRelayView {
        val c=config();check(c.enabled && c.relayRunnerId!=null) {"먼저 직접 중계를 켜세요"}
        validateVoiceCoLocation(c,runner)
        if(c.voicechat.isNotEmpty())require(runner in voiceCapable) {"새 중계 실행기의 음성 중계 업데이트가 필요합니다"}
        if(c.sableUdpEnabled)require(runner in udpCapable) {"새 중계 실행기의 Sable UDP 직접 중계 업데이트가 필요합니다"}
        require(runner!=c.relayRunnerId) {"이미 사용 중인 중계입니다"}
        require(world.runner(runner)!=null && consents[runner]?.allowed==true && world.connected(runner)) {"대상 실행기가 온라인이고 중계 허용이 켜져 있어야 합니다"}
        spec?.let {require(listOf(it.agentHost,it.publicHost).all {h->h.isEmpty() || h.matches(Regex("[A-Za-z0-9.-]{1,253}"))}) {"호스트 이름 또는 IPv4 주소만 입력하세요"}}
        store.save(DirectRelaySave(c.copy(candidateRunnerId=runner,relayHosts=if(spec!=null)c.relayHosts+(runner to spec) else c.relayHosts),store.revision()));reconcile();return view()
    }
    /** Switches only when the candidate is ready; the old relay keeps serving existing and DNS-lagging players for the grace period. */
    @Synchronized fun commit():DirectRelayView {
        val c=config();val candidate=c.candidateRunnerId ?: error("준비 중인 대상이 없습니다")
        check(isReady(candidate)) {"새 중계 대상이 아직 준비되지 않았습니다. 진단을 확인하세요"}
        val retiring=c.retiring+(c.relayRunnerId?.let {it to clock()+c.graceSeconds*1000} ?: ("" to 0L))-""
        store.save(DirectRelaySave(c.copy(relayRunnerId=candidate,candidateRunnerId=null,retiring=retiring),store.revision()));reconcile();return view()
    }
    @Synchronized fun cancelCandidate():DirectRelayView {
        val c=config();store.save(DirectRelaySave(c.copy(candidateRunnerId=null),store.revision()));reconcile();return view()
    }
    /** Immediate cut for consent withdrawal or emergencies. Returns how many live game streams were affected. */
    @Synchronized fun cut(runner:String):Int {
        val impacted=reports[runner]?.hub?.agents?.sumOf {it.streams} ?: 0
        cuts[runner]=clock();store.bumpEpochs {r,_->r==runner};reconcile();return impacted
    }
    /**
     * Called while building the server list, so it must not call [RelayWorld.routes] (which builds that list again).
     * The caller passes the instance's runner.
     */
    fun sableStatus(instance:String,runner:String?):SableRelayStatus {
        val c=config();if(!c.enabled || !c.sableUdpEnabled)return SableRelayStatus("OFF")
        if(runner!=null && modeOf(runner)==RelayMode.MANAGER)return SableRelayStatus("OFF",message="관리웹 경유 실행기입니다")
        val id=(if(runner!=null && modeOf(runner)==RelayMode.DIRECT)runner else c.relayRunnerId) ?: return SableRelayStatus("WAITING",message="중계 실행기를 선택하세요")
        return reports[id]?.hub?.sableInstances?.get(instance) ?: reports[id]?.hub?.sableUdp?.takeIf {it.state=="ERROR"} ?:  SableRelayStatus("WAITING",message="직접 UDP 중계 보고를 기다리고 있습니다. TCP 대체 통신을 사용합니다")
    }
    fun isReady(relay:String):Boolean {
        val r=reports[relay] ?: return false;val hub=r.hub ?: return false
        if(config().sableUdpEnabled && hub.sableUdp?.state in setOf(null,"ERROR"))return false
        if(config().voicechat.any {hub.voicechat[it.instanceId]?.state !in setOf("LISTENING","CONNECTED")})return false
        if(!relayUsable(relay) || !hub.gameListening || !hub.secureListening || hub.lastBindError!=null)return false
        val needed=routesFor(relay).map {it.second}.toSet()
        return needed.isNotEmpty() && needed.all {agent->hub.agents.any {it.agentId==agent && it.epoch==store.epoch(relay,agent)}}
    }
    private fun diag(status:String,detail:String)=RelayCheck(status,detail)

    fun view():DirectRelayView {
        val c=config();val roles=relays();val all=(world.registeredRunnerIds()+roles.keys+reports.keys+consents.keys).sortedBy {world.runnerName(it)}
        val gamePort=world.gamePort()
        val relayViews=all.filter {world.runner(it)!=null}.map {id->
            val role=roles[id] ?: "NONE";val rep=reports[id];val consent=consents[id];val hub=rep?.hub
            val hosts=publicHostFor(id)
            val internal=rep?.addresses.orEmpty()
            val resolved=if(hosts.isBlank())emptyList() else runCatching {world.resolveHost(hosts)}.getOrDefault(emptyList())
            val external=externalChecks[id]?.second ?: diag("UNVERIFIED","인터넷 바깥에서의 접속은 검증하지 않았습니다. 로컬 포트가 열려 있어도 외부 접속 성공을 뜻하지 않습니다")
            val agentsConnected=hub?.agents?.size ?: 0
            val needed=routesFor(id).map {it.second}.toSet()
            RelayRunnerView(id,world.runnerName(id),role,world.connected(id),rep?.hub!=null || consent!=null,consent?.allowed==true,consent?.source ?: "unknown",consent?.migratedFrom!=null,consent?.environmentLocked==true,
                rep?.hostActive==true,isReady(id),hub?.agents?.sumOf {it.streams} ?: 0,internal,hosts,gamePort,c.securePort,
                listOf(RelayRouterRow("게임 접속 (플레이어 → 중계)",gamePort,internal.firstOrNull(),gamePort))+
                    (if(c.sableUdpEnabled)listOf(RelayRouterRow("Sable 게임 접속 (플레이어 → 중계)",gamePort,internal.firstOrNull(),gamePort,"UDP")) else emptyList())+
                    c.voicechat.map {v->RelayRouterRow("음성 · ${world.instanceName(v.instanceId)}",v.publicPort,internal.firstOrNull(),v.publicPort,"UDP")}+
                    RelayRouterRow("실행기 연결 (게임 실행기 → 중계)",c.securePort,internal.firstOrNull(),c.securePort),
                mapOf(
                    "consent" to when {consent==null->diag("UNKNOWN","중계 상태 보고를 기다리고 있습니다. 실행기 버전과 연결을 확인하세요");consent.allowed->diag("OK","중계 허용: ${consent.source}");consent.localOnly->diag("DENIED","실행기 소유자가 로컬 전용으로 잠가 두었고 허용하지 않았습니다");else->diag("DENIED","중계 허용이 꺼져 있습니다. 실행기별 접속 경로 표에서 켤 수 있습니다")},
                    "portConflict" to when {hub==null -> diag("UNKNOWN","중계가 시작되지 않았습니다"); hub.lastBindError!=null -> diag("CONFLICT",hub.lastBindError); hub.gameListening && hub.secureListening -> diag("OK","게임 포트와 연결 포트를 열었습니다"); else -> diag("CLOSED","포트가 닫혀 있습니다")},
                    "agentConnection" to when {role=="NONE" -> diag("UNKNOWN","중계 대상이 아닙니다"); needed.isEmpty() -> diag("NO_ROUTE","승인된 서버 경로가 없습니다"); agentsConnected>=needed.size && isReady(id) -> diag("OK","게임 실행기 ${agentsConnected}대 연결"); else -> diag("WAITING","게임 실행기 연결 대기 ${agentsConnected}/${needed.size}")},
                    "dnsTarget" to when {hosts.isBlank() -> diag("UNSET","중계 공개 주소가 설정되지 않았습니다"); resolved.isEmpty() -> diag("UNRESOLVED","$hosts 를 조회하지 못했습니다"); else -> diag("RESOLVED","$hosts → ${resolved.joinToString()} (이 실행기 소유 주소인지는 검증하지 않습니다)")},
                    "externalReachability" to external),
                (hub?.agents?.sumOf {it.streams} ?: 0).let {if(it>0)"즉시 차단하면 진행 중인 접속 ${it}개가 끊깁니다" else "진행 중인 접속 없음"},id in udpCapable,rep?.hub?.sableUdp,id in voiceCapable,rep?.hub?.voicechat.orEmpty())
        }
        val agentViews=reports.filter {it.value.agents.isNotEmpty()}.map {(id,rep)->AgentRunnerView(id,world.runnerName(id),rep.agents)}
        val phase=when {!c.enabled -> "OFF"; c.candidateRunnerId!=null -> if(isReady(c.candidateRunnerId)) "CANDIDATE_READY" else "PREPARING"; c.relayRunnerId!=null && isReady(c.relayRunnerId) -> "ACTIVE"; c.relayRunnerId!=null -> "WAITING"; else -> "OFF"}
        val message=when(phase){"OFF"->"직접 중계 꺼짐";"ACTIVE"->"직접 중계 준비 완료";"CANDIDATE_READY"->"새 중계 대상 준비 완료 · 전환 가능";"PREPARING"->"새 중계 대상 준비 중";else->"중계 준비 대기 · 진단을 확인하세요"}
        val voiceServers=(world.routes().map {it.first}+c.voicechat.map {it.instanceId}).distinct().map {id->
            val runner=world.routes().firstOrNull {it.first==id}?.second
            VoiceChatServerView(id,world.instanceName(id),runner in voiceCapable && runner?.let {world.connected(it)}==true,runner?.let {reports[it]?.voicechat?.get(id)},runner)
        }
        return DirectRelayView(store.revision(),c,phase,relayViews,agentViews,message,gamePort,world.routes().map {it.second}.distinct().filter {c.runnerModes[it]!=RelayMode.MANAGER && (it !in udpCapable || !world.connected(it))}.map {world.runnerName(it)},modesView(),voiceServers)
    }

    /**
     * Connect test against ONLY the configured relay host and ports, from the manager's own network.
     * It never accepts a caller-supplied target and its result says where it was measured from.
     */
    fun externalCheck(relay:String):RelayCheck {
        val c=config();require(relay in relays()) {"설정된 중계 실행기만 검사할 수 있습니다"}
        val last=externalChecks[relay]?.first ?: 0
        require(clock()-last>=10_000) {"검사는 10초에 한 번만 실행할 수 있습니다"}
        val host=publicHostFor(relay).ifBlank {null} ?: error("중계 공개 주소를 먼저 설정하세요")
        val results=listOf(world.gamePort(),c.securePort).map {port->
            runCatching {Socket().use {it.connect(InetSocketAddress(host,port),3000)}}.isSuccess
        }
        val check=RelayCheck(if(results.all {it})"REACHABLE_FROM_MANAGER" else "NOT_REACHABLE_FROM_MANAGER",
            "관리 서버 위치에서 $host 의 게임 포트=${if(results[0])"열림" else "닫힘"}, 연결 포트=${if(results[1])"열림" else "닫힘"}. 플레이어가 있는 외부 인터넷에서의 성공을 보장하지 않습니다")
        externalChecks[relay]=clock() to check;return check
    }
}

@Service
class DirectRelayService(private val registry:RunnerRegistry,private val manager:ServerManager,private val network:GameNetwork,private val auth:AuthStore) {
    @Volatile var sender:(String,RunnerMessage)->Boolean={_,_->false}
    @Volatile var connectedCheck:(String)->Boolean={false}
    val core=DirectRelayManager(DirectRelayStore(manager.root.resolve("security/direct-relay")),object:RelayWorld {
        override fun registeredRunnerIds()=registry.activeIds()
        override fun runner(id:String)=registry.active(id)
        override fun connected(id:String)=connectedCheck(id)
        override fun runnerName(id:String)=registry.device(id)?.name ?: id
        override fun routes():List<Triple<String,String,List<String>>> {
            val config=network.config()
            if(!config.enabled)return emptyList()
            return manager.list().mapNotNull {row->
                val instance=row["config"] as Instance
                val runner=instance.runnerId ?: return@mapNotNull null
                val hosts=mutableListOf(GameDomains.hostname(config,instance.id))
                if(config.defaultInstanceId==instance.id)listOf(config.defaultHostname,config.targetHost).filter {it.isNotBlank()}.forEach {hosts.add(GameDomains.host(it))}
                Triple(instance.id,runner,hosts.distinct())
            }
        }
        override fun send(runnerId:String,message:RunnerMessage)=sender(runnerId,message)
        override fun resolveHost(host:String)=InetAddress.getAllByName(host).map {it.hostAddress}
        override fun gamePort()=network.config().port
        override fun instanceName(id:String)=runCatching {manager.instance(id).name}.getOrDefault(id)
        override fun instancePort(id:String)=runCatching {manager.instance(id).port}.getOrNull()
    })
    @Scheduled(fixedDelay=3000) fun tick(){runCatching {core.reconcile()}}
}

@RestController
@RequestMapping("/api/admin/direct-relay")
class DirectRelayApi(private val service:DirectRelayService) {
    data class Runner(val runnerId:String)
    private fun noStore(body:Any)=ResponseEntity.ok().header("Cache-Control","no-store").body(body)
    @GetMapping fun get()=noStore(service.core.view())
    @PutMapping fun save(@RequestBody request:DirectRelaySave,req:HttpServletRequest):DirectRelayView {freshDesktop(req);return service.core.save(request)}
    data class Prepare(val runnerId:String,val agentHost:String="",val publicHost:String="")
    @PostMapping("/prepare") fun prepare(@RequestBody request:Prepare,req:HttpServletRequest):DirectRelayView {freshDesktop(req);return service.core.prepare(request.runnerId,RelayHostSpec(request.agentHost,request.publicHost))}
    @PostMapping("/commit") fun commit(req:HttpServletRequest):DirectRelayView {freshDesktop(req);return service.core.commit()}
    @PostMapping("/cancel") fun cancel(req:HttpServletRequest):DirectRelayView {freshDesktop(req);return service.core.cancelCandidate()}
    @PostMapping("/cut") fun cut(@RequestBody request:Runner,req:HttpServletRequest):Map<String,Any> {freshDesktop(req);return mapOf("impactedStreams" to service.core.cut(request.runnerId))}
    data class Consent(val runnerId:String,val allowed:Boolean)
    @PostMapping("/consent") fun consent(@RequestBody request:Consent,req:HttpServletRequest,authentication:org.springframework.security.core.Authentication):DirectRelayView {
        freshDesktop(req);service.core.setConsent(request.runnerId,request.allowed,authentication.name);return service.core.view()
    }
    data class Mode(val runnerId:String,val mode:String,val publicHost:String?=null)
    @PostMapping("/runner-mode") fun mode(@RequestBody request:Mode,req:HttpServletRequest):DirectRelayView {freshDesktop(req);return service.core.setRunnerMode(request.runnerId,request.mode,request.publicHost)}
    @PostMapping("/external-check") fun check(@RequestBody request:Runner,req:HttpServletRequest):RelayCheck {freshDesktop(req);return service.core.externalCheck(request.runnerId)}
}
