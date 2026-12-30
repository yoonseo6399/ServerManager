package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.*
import kotlin.test.*

/** Settings of one feature must never decide whether the manager itself starts. */
class DamagedSettingsTest {
    @TempDir lateinit var temp:Path
    private fun manager(root:Path)=mock(ServerManager::class.java).also {`when`(it.root).thenReturn(root)}
    /** Everything the manager opens while it starts, or before somebody can repair the feature on its page. */
    private val stores:Map<String,(Path)->Any?> = mapOf(
        "security/assistant-policy.json" to {root->AssistantEngine(root,{true},{_,_->""},{_,_->""}).use {assertTrue(it.policy("owner").roots.isEmpty())}},
        "security/webdav/settings.json" to {root->WebDavSettings(manager(root)).also {assertNull(it.credentials())}},
        "security/discord/settings.json" to {root->DiscordSettingsStore(root.resolve("security/discord")).also {assertFalse(it.view().config.enabled);assertNull(it.token())}},
        "security/discord/panel-messages.json" to {root->DiscordPanelStore(root.resolve("security/discord"))},
        "security/discord/music-channels.json" to {root->DiscordMusicChannelStore(root.resolve("security/discord")).also {assertTrue(it.all().isEmpty())}},
        "security/discord/music-library.json" to {root->DiscordMusicLibraryStore(root.resolve("security/discord"))},
        "security/game-network/settings.json" to {root->GameNetworkStore(root.resolve("security/game-network")).also {assertFalse(it.config().enabled)}},
        "security/direct-relay/settings.json" to {root->DirectRelayStore(root.resolve("security/direct-relay")).also {assertFalse(it.config().enabled)}},
        "security/agent/pi-human-intent.json" to {root->PiHumanIntent(root.resolve("security/agent"))},
        "security/agent/project-agent-history-sources.json" to {root->ProjectAgentHistoryGrants(root.resolve("security/agent"))},
        "security/agent/project-agent-audience.json" to {root->ProjectAgentRouting(root.resolve("security/agent"))},
        "security/agent/project-agent-schedules.json" to {root->ProjectAgentSchedules(root.resolve("security/agent"))},
        "security/agent/project-agent.json" to {root->ProjectAgentStore(root.resolve("security/agent"))},
        "security/agent/project-agent-context.json" to {root->ProjectAgentStore(root.resolve("security/agent"))},
        "security/agent/project-agent-output.json" to {root->ProjectAgentStore(root.resolve("security/agent"))},
        "security/agent/project-agent-profiles.json" to {root->ProjectAgentStore(root.resolve("security/agent"))},
        "security/agent/project-agent-plans.json" to {root->ProjectAgentStore(root.resolve("security/agent"))},
        "security/agent/key-pool.json" to {root->assertTrue(GeminiKeyPoolStore(root.resolve("security/agent")) {null}.configs().isEmpty())},
        "security/agent/main-agent.json" to {root->assertEquals(MainAgentConfig(),MainAgentSettings(root.resolve("security/agent")).config())},
        "security/agent-cli/dm-read.json" to {root->DiscordInbox(root.resolve("security/agent-cli/dm-read.json"),mock(CollaborationGateway::class.java))},
    )
    /** Empty after a power failure, cut off, and written by a newer version. */
    private val damages=listOf("","{\"config\":{\"enab","{\"fieldOfANewerVersion\":true,\"config\":7}")

    @Test fun `every optional settings file may be damaged without stopping the start`() {
        val broken=mutableListOf<String>()
        for((name,open) in stores)for((number,damage) in damages.withIndex()) {
            val root=temp.resolve("$number-${name.replace('/','_')}");val file=root.resolve(name)
            file.parent.createDirectories();file.writeText(damage)
            runCatching {
                open(root)
                assertEquals(damage,file.readText(),"the file itself waits for the next save")
                assertEquals(damage,file.resolveSibling("${file.name}.damaged").readText())
                assertEquals(setOf(name),DamagedSettings.list(root).keys)
            }.onFailure {broken+="$name #$number: $it"}
        }
        assertEquals(emptyList(),broken)
    }
    @Test fun `saving again ends the warning and keeps the damaged content`() {
        val file=temp.resolve("security/discord/settings.json");file.parent.createDirectories();file.writeText("{\"config\"")
        val store=DiscordSettingsStore(file.parent)
        assertEquals(mapOf("security/discord/settings.json" to "Discord 연동"),DamagedSettings.list(temp))
        store.save(DiscordSave(DiscordConfig(true),0,"fake_discord_token_for_local_tests_only_1234567890")) {true}
        assertTrue(DamagedSettings.list(temp).isEmpty())
        assertTrue(DiscordSettingsStore(file.parent).view().config.enabled)
        assertEquals("{\"config\"",file.resolveSibling("settings.json.damaged").readText())
        assertTrue(DamagedSettings.list(temp.resolve("elsewhere")).isEmpty())
    }
    @Test fun `a file that cannot be read right now is not taken for a damaged one`() {
        val file=temp.resolve("discord/settings.json")
        DiscordSettingsStore(file.parent).save(DiscordSave(DiscordConfig(true),0,"fake_discord_token_for_local_tests_only_1234567890")) {true}
        Files.setPosixFilePermissions(file,PosixFilePermissions.fromString("---------"))
        try {assertFailsWith<java.io.IOException> {DiscordSettingsStore(file.parent)}} finally {Files.setPosixFilePermissions(file,PosixFilePermissions.fromString("rw-------"))}
        assertTrue(DiscordSettingsStore(file.parent).view().config.enabled)
        assertFalse(file.resolveSibling("settings.json.damaged").exists());assertTrue(DamagedSettings.list(temp).isEmpty())
    }
    @Test fun `damaged agent tokens are all refused and stay on disk`() {
        val directory=temp.resolve("security/agent-cli");val file=directory.resolve("credentials.json")
        val owner=Account("owner","주인","owner",owner=true)
        val token=AgentCredentialStore(directory).issue(owner,AgentCredentialRequest("봇",scopes=setOf(AgentScopes.IMPORT_PLAN)),{true},{true}).second
        val config=AgentApiConfig()
        assertNotNull(config.agentCredentialStore(manager(temp)).authenticate(token) {owner}.principal)
        val damaged=file.readText().dropLast(20);file.writeText(damaged)
        val store=config.agentCredentialStore(manager(temp))
        assertNull(store.authenticate(token) {owner}.principal);assertTrue(store.list().isEmpty())
        assertEquals(damaged,directory.resolve("credentials.json.damaged").readText())
        assertEquals(mapOf("security/agent-cli/credentials.json" to "에이전트 접속 토큰"),DamagedSettings.list(temp))
        val next=store.issue(owner,AgentCredentialRequest("새 봇",scopes=setOf(AgentScopes.IMPORT_PLAN)),{true},{true}).second
        assertTrue(DamagedSettings.list(temp).isEmpty())
        assertNotNull(config.agentCredentialStore(manager(temp)).authenticate(next) {owner}.principal)
        // A link is refused as before and is not moved away.
        file.moveTo(temp.resolve("elsewhere.json"));Files.createSymbolicLink(file,temp.resolve("elsewhere.json"))
        assertFailsWith<IllegalArgumentException> {config.agentCredentialStore(manager(temp))}
        assertTrue(Files.isSymbolicLink(file))
    }
    @Test fun `read markers that make no sense or are links do not stop the start`() {
        val file=temp.resolve("security/agent-cli/dm-read.json").also {it.parent.createDirectories()}
        val mark="1700000000000000001";val gateway=mock(CollaborationGateway::class.java)
        file.writeText("{\"a\":{\"through\":\"$mark\",\"expires\":\"soon\"},\"b\":{\"through\":\"x\",\"expires\":\"2099-01-01T00:00:00Z\"},\"c\":{\"through\":\"$mark\",\"expires\":\"2000-01-01T00:00:00Z\"}}")
        DiscordInbox(file,gateway).prune()
        assertEquals("{}",file.readText().filterNot {it.isWhitespace()},"only the one that ended was a real marker, and it is gone now")
        file.writeText("x".repeat(70_000));DiscordInbox(file,gateway).prune()
        val other=temp.resolve("other.json").also {it.writeText("{\"private\":1}")}
        file.deleteExisting();Files.createSymbolicLink(file,other)
        DiscordInbox(file,gateway).prune()
        assertEquals("{\"private\":1}",other.readText());assertFalse(file.resolveSibling("dm-read.json.damaged").exists())
    }
    @Test fun `a grant that breaks the rules of this version gives no access but the manager starts`() {
        val directory=temp.resolve("security/agent-cli");val file=directory.resolve("credentials.json")
        val owner=Account("owner","주인","owner",owner=true);val person="222222222222222222"
        val threads=(1..9).map {(1700000000000000000L+it).toString()}.toSet()
        val token=AgentCredentialStore(directory).issueDiscord(owner,DiscordIssue("포럼",60,
            listOf(CollaborationGrant(PROJECT_GUILD,PROJECT_FORUM,setOf("forum-events"),threads,DiscordPeer(person,"user"))))).second
        val written=file.readText().replace("\"v5:user:$person:forum-events\"","\"v4:user:$person:forum-events\",\"read\"")
        assertTrue("v4:user:" in written);file.writeText(written)
        val store=AgentApiConfig().agentCredentialStore(manager(temp))
        val principal=assertNotNull(store.authenticate(token) {owner}.principal)
        assertFalse(principal.credential.discord.single().projectForum())
        for(access in listOf("read","forum-events","events"))assertFailsWith<AgentApiException> {principal.discordGrant(PROJECT_FORUM,null,access)}
        assertTrue(DamagedSettings.list(temp).isEmpty(),"the other records stay in use, so nothing is set aside")
        store.issue(owner,AgentCredentialRequest("봇",scopes=setOf(AgentScopes.IMPORT_PLAN)),{true},{true})
        assertTrue("v4:user:$person:forum-events" in file.readText(),"it is kept for a version that understands it")
    }
    @Test fun `side files of the direct relay in a wrong shape switch off only what they describe`() {
        val directory=temp.resolve("relay")
        DirectRelayStore(directory).save(DirectRelaySave(DirectRelayConfig(publicHost="play.example.com",runnerModes=mapOf("r" to RelayMode.DIRECT)),0))
        directory.resolve("voicechat.json").writeText("{\"revision\":1,\"routes\":7}")
        directory.resolve("runner-modes.json").writeText("{\"revision\":1,\"modes\":[1]}")
        val config=DirectRelayStore(directory).config()
        assertEquals("play.example.com",config.publicHost);assertTrue(config.voicechat.isEmpty());assertTrue(config.runnerModes.isEmpty())
    }
}
