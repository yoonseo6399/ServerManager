package local.servermanager

import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.MessageEmbed
import net.dv8tion.jda.api.entities.MessageHistory
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel
import net.dv8tion.jda.api.exceptions.ErrorResponseException
import net.dv8tion.jda.api.exceptions.InvalidTokenException
import net.dv8tion.jda.api.exceptions.PermissionException
import net.dv8tion.jda.api.requests.ErrorResponse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import org.mockito.stubbing.Answer
import org.springframework.context.ConfigurableApplicationContext
import java.net.*
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Consumer
import kotlin.io.path.*
import kotlin.test.*

/** A Discord that exists only here. Like the real library, a channel without permission throws at once and an outage is reported later. */
class FakeDiscord(val guildId:String,vararg channelIds:String) {
    inner class Channel(val id:String) {
        @Volatile var mayWrite=true
        @Volatile var mayReadHistory=true
        @Volatile var mayPin=true
        /** What looking up or changing an existing message ends with, or null when it works. */
        @Volatile var lookup:Throwable?=null
        val sent=java.util.concurrent.CopyOnWriteArrayList<MessageEmbed>()
        val edited=java.util.concurrent.CopyOnWriteArrayList<MessageEmbed>()
        val deleted=java.util.concurrent.CopyOnWriteArrayList<String>()
        val history=mutableListOf<Message>()
        fun message(id:String):Message=mock(Message::class.java,Answer { call -> when(call.method.name) {
            "getId"->id
            "delete"->action(call.method.returnType) {deleted+=id;null}
            "pin"->{if(!mayPin)throw PermissionException("Missing permission: PIN_MESSAGES");action(call.method.returnType) {null}}
            "editMessageEmbeds"->{val embed=embed(call.arguments);action(call.method.returnType) {edited+=embed;message(id)}}
            else->RETURNS_DEFAULTS.answer(call)
        } })
        val mock:TextChannel=mock(TextChannel::class.java,Answer { call -> when(call.method.name) {
            "getId"->id
            "getGuild"->guild
            "sendMessageEmbeds"->{if(!mayWrite)throw PermissionException("Missing permission: MESSAGE_SEND")
                val embed=embed(call.arguments);action(call.method.returnType) {sent+=embed;message("${id.dropLast(3)}${100+sent.size}")}}
            "editMessageEmbedsById"->{if(!mayWrite)throw PermissionException("Missing permission: MESSAGE_SEND")
                val embed=embed(call.arguments);action(call.method.returnType) {lookup?.let {throw it};edited+=embed;message(call.getArgument(0))}}
            "retrieveMessageById"->{if(!mayReadHistory)throw PermissionException("Missing permission: MESSAGE_HISTORY")
                action(call.method.returnType) {lookup?.let {throw it};message(call.getArgument(0))}}
            "deleteMessageById"->action(call.method.returnType) {deleted+=call.getArgument<String>(0);null}
            "getHistory"->{if(!mayReadHistory)throw PermissionException("Missing permission: MESSAGE_HISTORY")
                mock(MessageHistory::class.java,Answer {past->if(past.method.name=="retrievePast")action(past.method.returnType) {history.toList()} else RETURNS_DEFAULTS.answer(past)})}
            else->RETURNS_DEFAULTS.answer(call)
        } })
    }
    private fun embed(arguments:Array<Any?>)=arguments.filterIsInstance<MessageEmbed>().first()
    /** Every setter returns the action itself; queue answers at once. */
    private fun action(type:Class<*>,result:()->Any?):Any {
        lateinit var self:Any
        self=mock(type,Answer { call ->
            if(call.method.name=="queue") {
                @Suppress("UNCHECKED_CAST") val success=call.rawArguments.getOrNull(0) as? Consumer<Any?>
                @Suppress("UNCHECKED_CAST") val failure=call.rawArguments.getOrNull(1) as? Consumer<Throwable>
                val answer=runCatching(result)
                // Like the real library, which logs what a callback throws and goes on.
                runCatching {answer.fold({success?.accept(it)},{failure?.accept(it)})}
                null
            } else if(call.method.returnType.isInstance(self))self else RETURNS_DEFAULTS.answer(call)
        })
        return self
    }
    val channels=channelIds.map {Channel(it)}
    val guild:Guild by lazy {mock(Guild::class.java,Answer { call -> when(call.method.name) {
        "getId"->guildId
        "getTextChannelById"->channels.find {it.id==call.getArgument<Any>(0).toString()}?.mock
        "getSelfMember"->mock(net.dv8tion.jda.api.entities.SelfMember::class.java)
        else->RETURNS_DEFAULTS.answer(call)
    } })}
    val jda:JDA=mock(JDA::class.java,Answer { call -> when(call.method.name) {
        "getStatus"->JDA.Status.CONNECTED
        "getGuildById"->guild.takeIf {call.getArgument<Any>(0).toString()==guildId}
        else->RETURNS_DEFAULTS.answer(call)
    } })
    companion object {
        fun gone():Throwable=mock(ErrorResponseException::class.java).also {`when`(it.errorResponse).thenReturn(ErrorResponse.UNKNOWN_MESSAGE)}
    }
}

class DiscordOutageTest {
    @TempDir lateinit var temp:Path
    private val guildId="123456789012345678"
    private val instance=Instance("a","친구 서버",loaderVersion="21.1.252",port=25565,memoryMb=512,javaPath="java")
    private val fake=FakeDiscord(guildId,"523456789012345678","623456789012345678")
    private val first=fake.channels[0]
    private val second=fake.channels[1]
    private val messages=mutableListOf<String>()
    private lateinit var signal:(ServerSignal)->Unit
    private var state="RUNNING"
    private fun module():DiscordMinecraftModule {
        val control=object:ServerControlPort {
            override val dataRoot=temp
            override fun list()=listOf(mapOf("config" to instance))
            override fun instance(id:String)=instance
            override fun view(id:String)=mapOf("config" to instance,"state" to state)
            override fun serverDir(id:String):Path=throw java.io.IOException("the disk is gone")
            override fun startAs(id:String,actor:StartActor) {}
            override fun stop(id:String,force:Boolean) {}
            override fun restartAs(id:String,actor:StartActor) {}
            override fun onSignal(listener:(ServerSignal)->Unit):AutoCloseable {signal=listener;return AutoCloseable {}}
        }
        val manager=mock(ServerManager::class.java);`when`(manager.instance("a")).thenReturn(instance)
        val routes=fake.channels.map {DiscordAlertRoute(guildId,it.id,"a",panel=true)}
        val settings=DiscordSettingsView(DiscordConfig(true,alerts=routes),1,true)
        return DiscordMinecraftModule(control,AuditLog(temp.resolve("audit.jsonl")),DesktopLifecycle(manager,mock(ConfigurableApplicationContext::class.java)),
            RemoteFiles(manager),{settings},{fake.jda},{messages+=it},{_,_,_->null})
    }
    /** Spring logs what a scheduled step throws and runs it again later. */
    private fun scheduled(step:()->Unit) {runCatching(step)}

    @Test fun `a panel that was refused appears once the permission is granted and holds up no other channel`() {
        val module=module()
        first.mayWrite=false
        scheduled {module.refreshPanels()}
        assertEquals(1,second.sent.size,"the other channel must not wait")
        assertContains(messages.last(),"권한")
        first.mayWrite=true
        scheduled {module.refreshPanels()}
        assertEquals(1,first.sent.size,"the panel must come back without a restart")
        state="STOPPED"
        scheduled {module.refreshPanels()}
        assertContains(first.edited.single().title!!,"친구 서버");assertEquals(1,first.sent.size)
        module.close()
    }
    @Test fun `a panel without access to its history comes back as well`() {
        val module=module()
        scheduled {module.refreshPanels()}
        state="STOPPED";first.mayReadHistory=false
        scheduled {module.refreshPanels()}
        assertTrue(first.edited.isEmpty());assertEquals(1,second.edited.size)
        first.mayReadHistory=true
        scheduled {module.refreshPanels()}
        assertEquals(1,first.edited.size);assertEquals(1,first.sent.size)
        module.close()
    }
    @Test fun `an outage never leaves a second panel while a deleted panel is replaced`() {
        val module=module()
        scheduled {module.refreshPanels()}
        state="STOPPED";first.lookup=SocketTimeoutException("Discord does not answer")
        repeat(3) {scheduled {module.refreshPanels()}}
        assertEquals(1,first.sent.size,"every refresh during the outage would add a panel")
        first.lookup=null
        scheduled {module.refreshPanels()}
        assertEquals(1,first.edited.size)
        state="RUNNING";first.lookup=FakeDiscord.gone()
        scheduled {module.refreshPanels()}
        assertEquals(2,first.sent.size,"a panel somebody deleted is made again")
        module.close()
    }
    @Test fun `an alert that one channel refuses still reaches the others`() {
        val module=module()
        first.mayWrite=false
        signal(ServerSignal("a","stop","예기치 않게 종료되었습니다.",ServerExit(1,false,"UNEXPECTED")))
        scheduled {module.sendAlerts()}
        assertContains(second.sent.single().title!!,"비정상 종료")
        assertContains(messages.last(),"알림 전송 실패")
        module.close()
    }
    @Test fun `a crash report that cannot be read costs the attachment and not the alert`() {
        val module=module()
        signal(ServerSignal("a","stop","예기치 않게 종료되었습니다.",ServerExit(1,false,"UNEXPECTED","crash-2026-12-29_01.02.03-server.txt")))
        scheduled {module.sendAlerts()}
        for(channel in fake.channels)assertContains(channel.sent.single().title!!,"비정상 종료")
        module.close()
    }
    @Test fun `a channel that cannot be read does not stop the cleaning of the others`() {
        val module=module()
        scheduled {module.refreshPanels()}
        first.mayReadHistory=false
        second.history+=second.message("723456789012345678")
        scheduled {module.cleanPanelChannels()}
        assertEquals(listOf("723456789012345678"),second.deleted.toList())
        assertContains(messages.last(),"메시지 기록 보기")
        module.close()
    }
    @Test fun `the music panel is refreshed again after it was refused`() {
        val store=DiscordMusicChannelStore(temp.resolve("music"))
        val playback=mock(DiscordMusicPlayback::class.java)
        `when`(playback.snapshot(guildId)).thenReturn(MusicSnapshot(null,emptyList(),false,null,null))
        val panel=DiscordMusicPanel(store,playback) {fake.jda}
        try {
            first.mayWrite=false
            panel.register(fake.guild,first.mock)
            Thread.sleep(1500)
            assertTrue(first.sent.isEmpty())
            first.mayWrite=true;first.mayPin=false
            panel.refresh(guildId)
            waitFor {first.sent.size==1 && store.get(guildId)?.panelId!=null}
            // Not being allowed to pin must not hold the panel up either.
            panel.refresh(guildId)
            waitFor {first.edited.size==1}
            assertEquals(1,first.sent.size)
        } finally {panel.close()}
    }
    private fun waitFor(done:()->Boolean) {
        val end=System.nanoTime()+5_000_000_000
        while(!done()) {check(System.nanoTime()<end) {"did not happen in time"};Thread.sleep(20)}
    }

    /** Stands in for a computer without internet access. Nothing in this test leaves it. */
    private class NoInternet:AutoCloseable {
        val attempts=AtomicInteger()
        private val before=ProxySelector.getDefault()
        private val socket=ServerSocket(0,50,InetAddress.getLoopbackAddress())
        init {
            ProxySelector.setDefault(object:ProxySelector() {
                override fun select(uri:URI)=listOf(Proxy(Proxy.Type.HTTP,InetSocketAddress(socket.inetAddress,socket.localPort)))
                override fun connectFailed(uri:URI,address:SocketAddress,error:java.io.IOException) {}
            })
            Thread {runCatching {while(true) {socket.accept().close();attempts.incrementAndGet()}}}.apply {isDaemon=true;start()}
        }
        override fun close() {ProxySelector.setDefault(before);socket.close()}
    }
    @Test fun `the first login is repeated until the network is there and ends when the bot is switched off`() {
        val config=DiscordConfig(true,listOf(DiscordGrant(guildId,"223456789012345678","a",true)))
        DiscordSettingsStore(temp.resolve("security/discord")).save(DiscordSave(config,0,"fake_discord_token_for_local_tests_only_1234567890")) {true}
        val manager=mock(ServerManager::class.java)
        `when`(manager.root).thenReturn(temp);`when`(manager.instance("a")).thenReturn(instance)
        `when`(manager.onSignal(any<(ServerSignal)->Unit>() ?: {})).thenReturn(AutoCloseable {})
        NoInternet().use { network ->
            val bot=DiscordBot(manager,AuditLog(temp.resolve("audit.jsonl")),DesktopLifecycle(manager,mock(ConfigurableApplicationContext::class.java)))
            try {
                bot.firstRetryMillis=100
                bot.ready()
                waitFor(60) {bot.status().message.contains("자동으로 다시 시도")}
                assertEquals("ERROR",bot.status().state)
                val once=network.attempts.get();assertTrue(once>0)
                waitFor(60) {network.attempts.get()>=once*3}
                bot.save(DiscordSave(config.copy(enabled=false),1))
                // An attempt that is under way may still end; after that there must be silence.
                var last=-1
                waitFor(60) {val now=network.attempts.get();(now==last).also {last=now;if(!it)Thread.sleep(2000)}}
                Thread.sleep(3000)
                assertEquals(last,network.attempts.get(),"nobody asked for another attempt")
                assertEquals("OFF",bot.status().state)
            } finally {bot.close()}
        }
    }
    private fun waitFor(seconds:Long,done:()->Boolean) {
        val end=System.nanoTime()+seconds*1_000_000_000
        while(!done()) {check(System.nanoTime()<end) {"did not happen in time"};Thread.sleep(20)}
    }
    @Test fun `waiting grows up to five minutes and a rejected token is never tried again`() {
        val manager=mock(ServerManager::class.java)
        `when`(manager.root).thenReturn(temp)
        `when`(manager.onSignal(any<(ServerSignal)->Unit>() ?: {})).thenReturn(AutoCloseable {})
        val bot=DiscordBot(manager,AuditLog(temp.resolve("audit.jsonl")),DesktopLifecycle(manager,mock(ConfigurableApplicationContext::class.java)))
        try {
            val offline=java.io.UncheckedIOException(java.io.IOException("no network"))
            assertEquals(listOf(10_000L,20_000L,40_000L,80_000L,160_000L,300_000L,300_000L),(0..5).map {bot.retryMillis(offline,it)}+bot.retryMillis(offline,500))
            assertNull(bot.retryMillis(InvalidTokenException(),0))
        } finally {bot.close()}
    }
}
