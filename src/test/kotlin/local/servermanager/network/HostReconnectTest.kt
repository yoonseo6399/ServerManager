package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.*
import kotlin.test.*

/** The connection between the control layer and the resident host can drop at any time. No server may notice, and nothing may be lost. */
class HostReconnectTest {
    private val closeables=mutableListOf<AutoCloseable>()
    private val pids=mutableListOf<Long>()
    @AfterEach fun cleanup() {
        closeables.reversed().forEach {runCatching {it.close()}}
        pids.forEach {pid->ProcessHandle.of(pid).ifPresent {it.destroyForcibly()}}
    }
    private fun <T:AutoCloseable> T.track():T{closeables.add(this);return this}
    private fun command(dir:Path,mode:String)=listOf(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-cp",System.getProperty("java.class.path"),"local.servermanager.FakeGameMain",dir.toString(),mode)
    private fun await(message:String,timeout:Long=15000,condition:()->Boolean){val end=System.currentTimeMillis()+timeout;while(!condition()){assertTrue(System.currentTimeMillis()<end,message);Thread.sleep(20)}}
    private fun host(lease:Long=15000,ping:Long=5000):Pair<GameHostService,Path> {
        val home=Files.createTempDirectory("reconnect-home")
        val service=GameHostService(home,"test",pingMillis=ping,leaseMillis=lease).track();assertTrue(service.start());return service to home
    }
    private fun launch(games:HostedGames,mode:String,game:Path=Files.createTempDirectory("reconnect-game")):Process =
        games.launch("srv",command(game,mode),game,System.getenv())!!.also {pids.add(it.pid())}
    /** Reads like the real consumers do: one reader for the whole life of the process. */
    private fun read(process:Process):List<String> {
        val lines=CopyOnWriteArrayList<String>()
        Thread.ofVirtual().start {runCatching {process.inputStream.bufferedReader().forEachLine {lines.add(it)}}}
        return lines
    }
    private fun ticks(lines:List<String>)=lines.filter {it.startsWith("tick ")}.map {it.removePrefix("tick ").toInt()}

    @Test fun `a dropped connection keeps console commands and exit of a running game`() {
        val (_,home)=host();val game=Files.createTempDirectory("reconnect-game")
        val games=HostedGames(home,"c",{false},retryMillis=2000).track()
        val process=launch(games,"chatter",game);val lines=read(process)
        await("started"){lines.any {it.startsWith("Done (")}}
        repeat(2) {round->
            games.connection()!!.close();val before=lines.size
            await("console continues after drop $round"){lines.size>before+5}
            process.outputStream.write("hello $round\n".toByteArray());process.outputStream.flush()
            await("commands work after drop $round"){"echo:hello $round" in lines}
        }
        assertEquals(ticks(lines).indices.toList(),ticks(lines),"no line lost or repeated")
        process.outputStream.write("stop\n".toByteArray());process.outputStream.flush()
        assertTrue(process.waitFor(10,TimeUnit.SECONDS),"exit reaches the same process object");assertEquals(0,process.exitValue())
        assertEquals(1,(game/"launches.txt").readLines().count {it.isNotBlank()})
    }

    @Test fun `a game that ends while the connection is down is reported with its real exit code and last output`() {
        val (_,home)=host();val games=HostedGames(home,"c",{false},retryMillis=2000).track()
        val process=launch(games,"brief");val lines=read(process)
        games.connection()!!.close()
        assertTrue(process.waitFor(15,TimeUnit.SECONDS),"the exit must not stay hidden");assertEquals(7,process.exitValue())
        await("last output"){"last words" in lines}
    }

    @Test fun `an acknowledgement lost with its connection does not block the next start`() {
        val (service,home)=host();val games=HostedGames(home,"c",{false},retryMillis=2000).track()
        val first=launch(games,"brief");assertTrue(first.waitFor(15,TimeUnit.SECONDS))
        games.connection()!!.close();games.released("srv",first.pid())
        assertTrue(service.statuses().any {it.id=="srv" && !it.exitAcked},"the acknowledgement was lost")
        val second=launch(games,"chatter")
        assertNotEquals(first.pid(),second.pid());assertTrue(second.isAlive)
    }

    @Test fun `lines printed while earlier ones are replayed do not discard the rest of the replay`() {
        val (service,home)=host();val game=Files.createTempDirectory("reconnect-game")
        val seed=GameHostClient.connect(home,"seed",retryMillis=2000)
        pids.add(seed.start("srv",command(game,"burst"),game,System.getenv()).process.pid());seed.close()
        await("a backlog to replay"){service.statuses().single().lastSeq>800}
        repeat(3) {round->
            val client=GameHostClient.connect(home,"reader-$round",retryMillis=2000).track()
            val process=client.adopt("srv",0)!!;val lines=read(process)
            await("live output"){lines.size>1000};client.close()
            val seen=ticks(lines);assertEquals(seen.indices.toList(),seen,"round $round")
        }
    }

    @Test fun `the output of a process that ends at once is complete`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val (_,home)=host();val games=HostedGames(home,"c",{false},retryMillis=2000).track();val dir=Files.createTempDirectory("reconnect-game")
        repeat(20) {round->
            val process=games.launch("srv",listOf("/bin/sh","-c","echo one; echo two; echo three; exit 3"),dir,System.getenv())!!
            assertEquals(listOf("one","two","three"),process.inputStream.bufferedReader().readLines(),"round $round")
            assertEquals(3,process.waitFor());games.released("srv",process.pid())
        }
    }

    @Test fun `a controller that stops reading cannot block the output of a game`() {
        val (_,home)=host(lease=1500,ping=300);val game=Files.createTempDirectory("reconnect-game");val mapper=jacksonObjectMapper()
        val endpoint=GameHostClient.readEndpoint(home)!!
        Socket("127.0.0.1",endpoint.port).use {stalled->
            val reader=stalled.getInputStream().bufferedReader();val writer=stalled.getOutputStream().bufferedWriter()
            fun send(message:Map<String,Any?>){writer.write(mapper.writeValueAsString(message)+"\n");writer.flush()}
            val nonce=Base64.getDecoder().decode(mapper.readTree(reader.readLine()).path("nonce").asText())
            send(mapOf("t" to "hello","protocol" to 1,"minHost" to 1,"controller" to "stalled","proof" to Base64.getEncoder().encodeToString(GameHostProtocol.hmac(Base64.getUrlDecoder().decode(endpoint.secret),"gh-hello".toByteArray(),nonce))))
            assertEquals("welcome",mapper.readTree(reader.readLine()).path("t").asText())
            send(mapOf("t" to "start","req" to "1","id" to "srv","command" to command(game,"flood"),"dir" to game.toString()))
            await("the game got rid of 20 MB of output",timeout=30000){(game/"flood-done").exists()}
        }
        val next=HostedGames(home,"next",{false},retryMillis=5000).track()
        val process=next.adopt("srv",0)!!.also {pids.add(it.pid())};val lines=read(process)
        process.outputStream.write("still here\n".toByteArray());process.outputStream.flush()
        await("the next controller takes over"){"echo:still here" in lines}
    }

    /** Hosts up to 0.7.0-beta.67 can send this order: the connection counts as the controller a moment before it is greeted. */
    @Test fun `output ahead of the greeting is not taken for the greeting`() {
        val home=Files.createTempDirectory("reconnect-home");val mapper=jacksonObjectMapper();val server=localServer().track()
        home.resolve("host").createDirectories().resolve("endpoint.json").writeText(mapper.writeValueAsString(HostEndpoint(server.localPort,"c2VjcmV0",1,"old",1,1)))
        Thread({runCatching {server.accept().use {socket->
            val reader=socket.getInputStream().bufferedReader();val writer=socket.getOutputStream().bufferedWriter()
            fun send(message:Map<String,Any?>){writer.write(mapper.writeValueAsString(message)+"\n");writer.flush()}
            send(mapOf("t" to "challenge","nonce" to Base64.getEncoder().encodeToString(ByteArray(24))));reader.readLine()
            send(mapOf("t" to "console","id" to "srv","seq" to 7,"line" to "tick 7"));send(mapOf("t" to "ping"))
            send(mapOf("t" to "welcome","protocol" to 1,"version" to "old","pid" to 1,"caps" to listOf("exact-exit-ack"),"instances" to emptyList<Any>()))
            reader.readLine() // until the controller leaves
        }}},"old-host").apply {isDaemon=true;start()}
        GameHostClient.connect(home,"c").use {client->
            assertEquals("old",client.hostVersion);assertEquals(1,client.hostProtocol);assertEquals(setOf("exact-exit-ack"),client.hostCaps)
        }
    }

    @Test fun `a new controller is greeted before it hears a busy game`() {
        val (service,home)=host();val game=Files.createTempDirectory("reconnect-game");val mapper=jacksonObjectMapper();val endpoint=GameHostClient.readEndpoint(home)!!
        GameHostClient.connect(home,"seed").use {pids.add(it.start("srv",command(game,"burst"),game,System.getenv()).process.pid())}
        repeat(40) {round->
            await("the host noticed that the last controller left"){!service.controllerAttached()}
            Socket("127.0.0.1",endpoint.port).use {socket->
                val reader=socket.getInputStream().bufferedReader();val writer=socket.getOutputStream().bufferedWriter()
                val nonce=Base64.getDecoder().decode(mapper.readTree(reader.readLine()).path("nonce").asText())
                val proof=GameHostProtocol.hmac(Base64.getUrlDecoder().decode(endpoint.secret),"gh-hello".toByteArray(),nonce)
                writer.write(mapper.writeValueAsString(mapOf("t" to "hello","protocol" to 1,"minHost" to 1,"controller" to "c$round","proof" to Base64.getEncoder().encodeToString(proof)))+"\n");writer.flush()
                assertEquals("welcome",mapper.readTree(reader.readLine()).path("t").asText(),"round $round")
                assertEquals("console",mapper.readTree(reader.readLine()).path("t").asText(),"the game is busy")
            }
        }
    }

    @Test fun `relay output waiting for the manager does not cost the host connection`() {
        val (service,home)=host(lease=1200,ping=200);val games=HostedGames(home,"c",{false},retryMillis=2000).track()
        val manager=CountDownLatch(1);val arrived=CountDownLatch(1)
        games.onRelay {arrived.countDown();manager.await()}
        val connection=games.connection()!!;assertTrue(games.relaySession())
        try {
            assertTrue(arrived.await(5,TimeUnit.SECONDS));Thread.sleep(2500)
            assertTrue(service.controllerAttached(),"pings must be answered meanwhile");assertFalse(connection.disconnected)
        } finally {manager.countDown()}
    }

    /** One reader more than there are processors: were the wait to keep its carrier thread, the last one would never get to run. */
    @Test fun `readers waiting for output leave room for every other virtual thread`() {
        val consoles=List(Runtime.getRuntime().availableProcessors()+1) {QueueInputStream()};val lines=CopyOnWriteArrayList<String>()
        val begun=CountDownLatch(consoles.size);val ended=CountDownLatch(consoles.size)
        try {
            consoles.forEach {console->Thread.ofVirtual().start {begun.countDown();console.bufferedReader().forEachLine {lines.add(it)};ended.countDown()}}
            assertTrue(begun.await(5,TimeUnit.SECONDS),"every reader starts while the others wait")
            consoles.forEachIndexed {i,console->console.put("line $i\n".toByteArray())}
            await("every reader gets its line",5000){lines.size==consoles.size}
        } finally {consoles.forEach {it.finish()}}
        assertTrue(ended.await(5,TimeUnit.SECONDS),"every reader ends with its console")
        assertEquals(consoles.indices.map {"line $it"}.toSet(),lines.toSet())
    }

    @Test fun `accept loops survive a failed accept and end when the listener closes`() {
        var failures=3
        val listener=object:ServerSocket(0,50,java.net.InetAddress.getByName("127.0.0.1")) {override fun accept():Socket {if(failures-->0)throw java.net.SocketException("Too many open files");return super.accept()}}
        val accepted=CountDownLatch(1);val ended=CountDownLatch(1)
        Thread.ofVirtual().start {while(true){val socket=listener.nextConnection(pauseMillis=10) ?: break;socket.close();accepted.countDown()};ended.countDown()}
        Socket("127.0.0.1",listener.localPort).use {assertTrue(accepted.await(5,TimeUnit.SECONDS),"the port must still be served")}
        listener.close();assertTrue(ended.await(5,TimeUnit.SECONDS))
    }
}
