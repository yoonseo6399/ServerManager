package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.*
import kotlin.test.*

/** Each runner's servers are reachable only through the path chosen for that runner. */
class RunnerRelayModeTest {
    private val mapper=jacksonObjectMapper()
    private val hub=UUID.randomUUID().toString()       // central relay (also runs its own servers)
    private val mini=UUID.randomUUID().toString()      // e.g. Mac mini → DIRECT
    private val edward=UUID.randomUUID().toString()    // e.g. Edward → MANAGER
    private val third=UUID.randomUUID().toString()     // default → HUB

    private open inner class World(val dir:java.nio.file.Path=Files.createTempDirectory("modes")):RelayWorld {
        val sent=CopyOnWriteArrayList<Pair<String,RunnerMessage>>()
        val online=mutableSetOf(hub,mini,edward,third)
        val routes=listOf(Triple("s-hub",hub,listOf("hub.example.com")),Triple("s-mini",mini,listOf("mini.example.com")),
            Triple("s-edward",edward,listOf("edward.example.com")),Triple("s-third",third,listOf("third.example.com")))
        val store=DirectRelayStore(dir)
        val manager=DirectRelayManager(store,this)
        override fun registeredRunnerIds()=setOf(hub,mini,edward,third)
        override fun runner(id:String)=RunnerDevice(id,id.take(4),"MAC","o","k","n",allowedInstanceIds=routes.filter {it.second==id}.map {it.first}.toSet())
        override fun connected(id:String)=id in online
        override fun runnerName(id:String)=when(id){hub->"hub";mini->"mini";edward->"edward";else->"third"}
        override fun routes()=routes
        override fun send(runnerId:String,message:RunnerMessage):Boolean {sent.add(runnerId to message);return true}
        override fun resolveHost(host:String)=listOf("203.0.113.9")
        override fun gamePort()=6700
        fun allow(vararg ids:String)=ids.forEach {manager.onConsent(it,RelayConsentState(allowed=true,source="test"))}
        fun hostPolicy(relay:String)=sent.lastOrNull {it.first==relay && it.second.type=="drp-relay-config"}?.let {mapper.readValue<RelayHostConfig>(it.second.detail!!)}
        fun agentConfig(agent:String)=sent.lastOrNull {it.first==agent && it.second.type=="drp-agent-config"}?.let {mapper.readValue<AgentRelayConfig>(it.second.detail!!)}
        fun enable(extra:DirectRelayConfig.()->DirectRelayConfig={this}) {
            allow(hub);manager.save(DirectRelaySave(DirectRelayConfig(true,hub,agentHost="hub.example.net",publicHost="hub.example.net").extra(),store.revision()))
        }
    }

    @Test fun `sable status is safe to call while the server list is being built`() {
        // In the app, routes() builds the server list, and each list row asks for its Sable status.
        // A status lookup that calls routes() again recursed until StackOverflowError (beta.39).
        val dir=Files.createTempDirectory("modes-reentry")
        val depth=java.util.concurrent.atomic.AtomicInteger()
        lateinit var w:World
        w=object:World(dir) {
            override fun routes():List<Triple<String,String,List<String>>> {
                check(depth.incrementAndGet()<=1) {"routes() re-entered while building the server list"}
                try {return super.routes().onEach {(instance,runner,_)->manager.sableStatus(instance,runner)}} finally {depth.decrementAndGet()}
            }
        }
        w.enable {copy(sableUdpEnabled=false)}
        val c=w.store.config();w.store.save(DirectRelaySave(c.copy(sableUdpEnabled=true),w.store.revision()))
        w.allow(mini);w.manager.setRunnerMode(edward,RelayMode.MANAGER)
        assertEquals(4,w.routes().size)
        assertEquals("OFF",w.manager.sableStatus("s-edward",edward).state)
        assertEquals("WAITING",w.manager.sableStatus("s-third",third).state)
        w.manager.reconcile();w.manager.view()
    }

    @Test fun `without per-runner choices every runner keeps the old all-HUB behaviour`() {
        val w=World();w.enable();w.manager.reconcile()
        assertEquals(setOf("s-hub","s-mini","s-edward","s-third"),w.hostPolicy(hub)!!.policy.routes.map {it.instanceId}.toSet())
        listOf(hub,mini,edward,third).forEach {assertEquals(RelayMode.HUB,w.manager.modeOf(it))}
        assertEquals(listOf(hub),w.agentConfig(edward)!!.relays.map {it.relayId})
    }

    @Test fun `MANAGER and DIRECT runners are removed from the central hub and get their own path`() {
        val w=World();w.enable();w.allow(mini)
        w.manager.setRunnerMode(edward,RelayMode.MANAGER)
        w.manager.setRunnerMode(mini,RelayMode.DIRECT,publicHost="mini.example.net")
        w.manager.reconcile()
        // Central hub: only HUB runners.
        val central=w.hostPolicy(hub)!!.policy
        assertEquals(setOf("s-hub","s-third"),central.routes.map {it.instanceId}.toSet())
        assertEquals(setOf(hub,third),central.agents.keys)
        // DIRECT runner hosts a hub that carries only its own server and dials itself.
        val own=w.hostPolicy(mini)!!
        assertTrue(own.on);assertEquals(listOf("s-mini"),own.policy.routes.map {it.instanceId});assertEquals(setOf(mini),own.policy.agents.keys)
        assertEquals(listOf(mini to "127.0.0.1"),w.agentConfig(mini)!!.relays.map {it.relayId to it.host})
        // MANAGER runner: not an agent of any relay; told once to stop dialing.
        assertTrue(w.agentConfig(edward)!!.relays.isEmpty())
        assertNull(w.hostPolicy(edward))
        // HUB runner keeps dialing only the central hub, never another runner's own hub.
        assertEquals(listOf(hub),w.agentConfig(third)!!.relays.map {it.relayId})
        // DNS targets follow the chosen path.
        assertEquals("mini.example.net",w.manager.dnsTargetFor(mini));assertEquals("hub.example.net",w.manager.dnsTargetFor(third));assertNull(w.manager.dnsTargetFor(edward))
        // Tickets cannot be used to reach a relay the runner is not assigned to.
        w.sent.clear();w.manager.ticket(edward,hub,"t1");w.manager.ticket(third,mini,"t2");w.manager.ticket(mini,mini,"t3")
        val replies=w.sent.filter {it.second.type=="drp-ticket"}.associate {it.second.token!! to it.second.state!!}
        assertEquals(mapOf("t1" to "DENIED","t2" to "DENIED","t3" to "OK"),replies)
    }

    @Test fun `the hub dials itself locally and remote runners are warned about a private hub address`() {
        val w=World();w.enable {copy(agentHost="192.168.45.110")}
        w.manager.reconcile()
        assertEquals(listOf(hub to "127.0.0.1"),w.agentConfig(hub)!!.relays.map {it.relayId to it.host},"hub agent must not depend on the advertised address")
        assertEquals(listOf(hub to "192.168.45.110"),w.agentConfig(third)!!.relays.map {it.relayId to it.host})
        val rows=w.manager.modesView().associateBy {it.runnerId}
        assertTrue(rows.getValue(third).notes.any {"192.168.45.110" in it && "포트포워딩" in it},rows.getValue(third).notes.toString())
        // Choosing DIRECT for the hub machine is shown as chosen, not silently reverted.
        w.manager.setRunnerMode(hub,RelayMode.DIRECT,publicHost="hub.example.net")
        val hubRow=w.manager.modesView().first {it.runnerId==hub}
        assertEquals(RelayMode.DIRECT,hubRow.mode);assertTrue(hubRow.isHub);assertTrue(hubRow.notes.isNotEmpty())
        w.manager.save(DirectRelaySave(w.store.config().copy(agentHost="1.236.169.2"),w.store.revision()))
        assertTrue(w.manager.modesView().first {it.runnerId==third}.notes.isEmpty())
    }

    @Test fun `older agents that kept a stale hub address are replaced, without touching connected ones`() {
        var now=1_000_000L
        val w=object:World() {}
        val manager=DirectRelayManager(w.store,w) {now}
        w.allow(hub);manager.onConsent(hub,RelayConsentState(allowed=true,source="test"))
        manager.save(DirectRelaySave(DirectRelayConfig(true,hub,agentHost="192.168.45.110",publicHost="1.236.169.2"),w.store.revision()))
        manager.reconcile()
        fun configs(agent:String)=w.sent.filter {it.first==agent && it.second.type=="drp-agent-config"}.map {mapper.readValue<AgentRelayConfig>(it.second.detail!!).relays.map {r->r.host}}
        assertEquals(listOf(listOf("192.168.45.110")),configs(third))
        // Address changes: withdraw first, then the new address, so a runner that captured the old target recreates its agent.
        w.sent.clear()
        manager.save(DirectRelaySave(w.store.config().copy(agentHost="1.236.169.2"),w.store.revision()))
        assertEquals(listOf(emptyList(),listOf("1.236.169.2")),configs(third))
        // After a manager restart the old address is unknown; an agent reporting UNREACHABLE is refreshed, at most every 2 minutes.
        fun report(agent:String,state:String)=manager.onReport(agent,RunnerRelayReport(RelayConsentState(),null,listOf(AgentRelayStatus(hub,state,"SocketTimeoutException",0,null)),false,true))
        now+=121_000;w.sent.clear();report(third,"UNREACHABLE");report(edward,"CONNECTED");manager.reconcile()
        assertEquals(listOf(emptyList(),listOf("1.236.169.2")),configs(third))
        assertTrue(configs(edward).isEmpty(),"a connected agent is never withdrawn")
        w.sent.clear();now+=60_000;manager.reconcile();assertTrue(configs(third).isEmpty())
        now+=61_000;manager.reconcile();assertEquals(listOf(emptyList(),listOf("1.236.169.2")),configs(third))
        // The path table shows why a runner is not connected.
        assertTrue(manager.modesView().first {it.runnerId==third}.notes.any {"UNREACHABLE" in it && "SocketTimeoutException" in it})
    }

    @Test fun `a freshly configured agent that is still dialing is not withdrawn, while a resident host's stale agent still is`() {
        var now=1_000_000L
        val w=object:World() {}
        val manager=DirectRelayManager(w.store,w) {now}
        w.allow(hub);manager.onConsent(hub,RelayConsentState(allowed=true,source="test"))
        manager.save(DirectRelaySave(DirectRelayConfig(true,hub,agentHost="hub.example.net",publicHost="hub.example.net"),w.store.revision()))
        manager.reconcile()
        fun configs(agent:String)=w.sent.filter {it.first==agent && it.second.type=="drp-agent-config"}.map {mapper.readValue<AgentRelayConfig>(it.second.detail!!).relays.map {r->r.host}}
        fun report(m:DirectRelayManager,agent:String,state:String)=m.onReport(agent,RunnerRelayReport(RelayConsentState(),null,listOf(AgentRelayStatus(hub,state,"ConnectException",0,null)),false,true))
        assertEquals(listOf(listOf("hub.example.net")),configs(third))
        // The agent this manager just configured reports its normal states while dialing (a fresh manager or a reconnected runner).
        w.sent.clear()
        now+=1_000;report(manager,third,"CONNECTING");manager.reconcile()
        now+=1_000;report(manager,third,"UNREACHABLE");manager.reconcile()
        assertTrue(configs(third).isEmpty(),"a first dial in progress must not be withdrawn and re-added")
        // An agent that keeps failing is still refreshed once the cooldown since its first config has passed.
        now+=120_000;report(manager,third,"UNREACHABLE");manager.reconcile()
        assertEquals(listOf(emptyList(),listOf("hub.example.net")),configs(third))
        // After a manager restart, a resident host may already report a stale agent before this manager configured it: refreshed at once.
        val restarted=DirectRelayManager(w.store,w) {now}
        restarted.onConsent(hub,RelayConsentState(allowed=true,source="test"))
        w.sent.clear();report(restarted,mini,"UNREACHABLE");restarted.reconcile()
        assertEquals(listOf(emptyList(),listOf("hub.example.net")),configs(mini))
    }

    @Test fun `the central hub serves its own servers through itself`() {
        val w=World();w.enable()
        w.manager.setRunnerMode(hub,RelayMode.DIRECT,publicHost="x.example.net")
        assertEquals(RelayMode.HUB,w.manager.modeOf(hub))
        w.manager.setRunnerMode(hub,RelayMode.MANAGER)
        w.manager.reconcile()
        assertEquals(RelayMode.MANAGER,w.manager.modeOf(hub))
        assertFalse("s-hub" in w.hostPolicy(hub)!!.policy.routes.map {it.instanceId})
    }

    @Test fun `DIRECT needs local consent, a public address and capability for the services in use`() {
        val w=World();w.enable()
        assertFailsWith<IllegalArgumentException>(message="consent") {w.manager.setRunnerMode(mini,RelayMode.DIRECT,publicHost="mini.example.net")}
        w.allow(mini)
        assertFailsWith<IllegalArgumentException>(message="public host") {w.manager.setRunnerMode(mini,RelayMode.DIRECT)}
        assertFailsWith<IllegalArgumentException> {w.manager.setRunnerMode(mini,RelayMode.DIRECT,publicHost="bad host/")}
        assertFailsWith<IllegalArgumentException> {w.manager.setRunnerMode(mini,"SOMETHING")}
        w.manager.setRunnerMode(mini,RelayMode.DIRECT,publicHost="mini.example.net")
        assertEquals(RelayMode.DIRECT,w.manager.modeOf(mini))
        assertTrue(w.manager.modesView().first {it.runnerId==mini}.problems.isNotEmpty(),"no hub report yet → port forwarding/listening hint")
    }

    @Test fun `voice chat follows the game path so MANAGER runners cannot keep a voice route`() {
        val w=World();w.enable {copy(voicechat=emptyList())}
        val c=w.store.config()
        // Save a voice route for edward's server while HUB (voice capability is not reported in this fake, so bypass via store).
        w.store.save(DirectRelaySave(c.copy(voicechat=listOf(VoiceChatRelayConfig("s-edward",24454,24454))),w.store.revision()))
        assertFailsWith<IllegalArgumentException> {w.manager.setRunnerMode(edward,RelayMode.MANAGER)}
        assertFailsWith<IllegalArgumentException> {w.manager.save(DirectRelaySave(w.store.config().copy(runnerModes=mapOf(edward to RelayMode.MANAGER)),w.store.revision()))}
    }

    @Test fun `modes survive restart but an older manager's save falls back to all-HUB`() {
        val dir=Files.createTempDirectory("modes-disk")
        val w=World(dir);w.enable();w.allow(mini);w.manager.setRunnerMode(edward,RelayMode.MANAGER)
        assertEquals(mapOf(edward to RelayMode.MANAGER),DirectRelayStore(dir).config().runnerModes)
        // settings.json keeps the old schema (no runnerModes) so a rollback can still read it.
        assertFalse("runnerModes" in dir.resolve("settings.json").readText())
        // Simulate an older manager saving settings.json: revision moves on without rewriting runner-modes.json.
        val disk=mapper.readTree(dir.resolve("settings.json").readText()) as com.fasterxml.jackson.databind.node.ObjectNode
        disk.put("revision",disk.path("revision").asLong()+1);dir.resolve("settings.json").writeText(mapper.writeValueAsString(disk))
        assertEquals(emptyMap(),DirectRelayStore(dir).config().runnerModes)
    }

    @Test fun `turning direct relay off sends every runner back to the manager path`() {
        val w=World();w.enable();w.allow(mini);w.manager.setRunnerMode(mini,RelayMode.DIRECT,publicHost="mini.example.net")
        w.manager.save(DirectRelaySave(w.store.config().copy(enabled=false),w.store.revision()))
        listOf(hub,mini,edward,third).forEach {assertEquals(RelayMode.MANAGER,w.manager.modeOf(it))}
        assertFailsWith<IllegalStateException> {w.manager.setRunnerMode(mini,RelayMode.HUB)}
    }
}
