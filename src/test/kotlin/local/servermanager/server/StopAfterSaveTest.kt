package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.util.concurrent.TimeUnit
import kotlin.io.path.*
import kotlin.test.*

class StopAfterSaveTest {
    @TempDir lateinit var temp:Path
    private fun evidence(lines:List<String>)=StopSaveEvidence().also {e->lines.forEachIndexed {n,line->e.log(line,n.toLong())}}
    private fun lines(texts:List<String> =StopFixtureMain.shutdown())=texts.map {StopFixture.line(it)}
    private fun process(alive:()->Boolean={true})=mock(Process::class.java).also {p->`when`(p.isAlive).thenAnswer {alive()}}
    private fun world(root:Path=temp,name:String="world")=root.resolve(name).also {it.resolve("region").createDirectories();it.resolve("level.dat").writeText("x");it.resolve("session.lock").writeText("x")}
    private val idle={_:Process->ProcessActivity(1000,false)}

    @Test fun `only the final save of this shutdown counts`() {
        assertTrue(evidence(lines()).saved)
        assertTrue(evidence(lines().map {"\u001B[32m$it\u001B[m"}).saved)
        assertTrue(evidence(lines().map {it.replace(" [minecraft/MinecraftServer]","")}).saved,"plain Minecraft prefix")
        assertTrue(evidence(lines().map {it.replace("[12:00:00]","[31Dec2026 12:00:00.123]").replace("minecraft/","net.minecraft.server.").replace("MinecraftServer]","MinecraftServer/]")}).saved)
        for(prefix in listOf(listOf(),listOf("Stopping the server"),listOf("Stopping server"),listOf("Saving worlds"),listOf("Saving worlds","Stopping server")))
            assertFalse(evidence(lines(prefix+StopFixture.SAVED)).saved,"$prefix")
        assertFalse(evidence(lines(StopFixtureMain.shutdown().dropLast(1))).saved,"per-level lines are not the final line")
        // Text in chat, from another thread, another logger, another level or without Minecraft's prefix.
        val before=lines(StopFixtureMain.shutdown().dropLast(1))
        for(last in listOf(StopFixture.line("<Player> ${StopFixture.SAVED}"),StopFixture.line("[Server] ${StopFixture.SAVED}"),StopFixture.line(StopFixture.SAVED+" (maybe)"),
            StopFixture.line(StopFixture.SAVED,thread="Worker-1"),StopFixture.line(StopFixture.SAVED,logger="mod/Backup"),StopFixture.line(StopFixture.SAVED,level="WARN"),StopFixture.SAVED,"echo: "+StopFixture.line(StopFixture.SAVED)))
            assertFalse(evidence(before+last).saved,last)
    }
    @Test fun `errors crashes and an unexpected order make the save doubtful for good`() {
        val good=lines()
        val bad=listOf(StopFixture.line("Failed to store chunk [3, 4]",thread="IO-Worker-3",level="ERROR",logger="minecraft/IOWorker"),StopFixture.line("anything",thread="Render",level="FATAL"),
            StopFixture.line("Exception closing the level",level="ERROR"),StopFixture.line("Couldn't save chunk",level="WARN"),StopFixture.line("Preparing crash report with UUID 1"),
            StopFixture.line("mod trouble",thread="Worker-Main-2",level="ERROR",logger="mod/A"),"java.io.IOException: No space left on device","\tat java.base/java.lang.Thread.run(Thread.java:1)","java.lang.NullPointerException: x")
        for(line in bad)for(at in 2..good.size)assertFalse(evidence(good.take(at)+line+good.drop(at)).saved,"$line at $at")
        // Before the shutdown began, only errors of the saving threads count; the recorded runs contain unrelated worker errors here.
        assertTrue(evidence(good.take(1)+StopFixture.line("Error setting loot at 340,72,-163",thread="DH-World Gen Thread[3]",level="ERROR",logger="mc.lo.se.ModSetup/")+good.drop(1)).saved)
        assertFalse(evidence(good.take(1)+StopFixture.line("mod trouble",level="ERROR")+good.drop(1)).saved)
        assertFalse(evidence(good+StopFixture.line("Stopping server")).saved)
        assertFalse(evidence(good+StopFixture.line("Saving worlds")).saved)
        assertFalse(evidence(good+StopFixture.line("Saving chunks for level 'x'")+StopFixture.line(StopFixture.SAVED)).saved)
        val e=evidence(good);assertEquals(good.lastIndex.toLong(),e.quietSince())
        e.log(StopFixture.line("Added naphtha as Motorboat Fuel.",logger="immersivepetroleum/FuelHandler/"),500);assertEquals(500,e.quietSince(),"later output restarts the wait")
    }
    @Test fun `one signal follows a full quiet period and the three minute limit is unchanged`() {
        world();var now=0L;var signals=0;var forced=0
        val monitor=StopMonitor(process(),temp,{true},{now},{signals++;StopSignal.SENT},idle){forced++}
        monitor.close();val m=StopMonitor(process(),temp,{true},{now},{signals++;StopSignal.SENT},idle){forced++}
        lines().forEach(m::log);assertContains(m.status().lastProgress,"저장 완료 로그 확인")
        now=1000;m.tick();now=30_000;m.tick();assertEquals(0,signals)
        now=31_000;m.tick();assertEquals(1,signals);assertEquals(StopSignal.SENT,m.signal);assertContains(m.status().lastProgress,"SIGTERM")
        assertEquals(149,m.status().remainingSeconds,"the signal does not extend the last resort")
        now=179_000;m.tick();assertEquals(1,signals);assertEquals(0,forced);assertFalse(m.status().forced)
        now=180_000;m.tick();m.tick();assertEquals(1,forced);assertEquals(1,signals);assertTrue(m.status().forced)
    }
    @Test fun `output world writes open worlds CPU work children and crash reports hold the signal back`() {
        fun run(name:String,activity:(Process)->ProcessActivity?=idle,lines:List<String> =lines(),prepare:(Path)->Unit={},each:(StopMonitor,Long)->Unit={_,_->}):Pair<Int,Int> {
            val root=temp.resolve(name).createDirectories();world(root);prepare(root)
            var now=0L;var signals=0;var forced=0
            val m=StopMonitor(process(),root,{true},{now},{signals++;StopSignal.SENT},activity){forced++}
            lines.forEach(m::log)
            while(now<=181_000){now+=1000;each(m,now);m.tick()}
            return signals to forced
        }
        assertEquals(1 to 1,run("control"))
        assertEquals(0 to 1,run("output",each={m,now->if(now%20_000==0L)m.log(StopFixture.line("Compressing backup",logger="mod/Backup"))}))
        fun load(perWindow:Long)=object:(Process)->ProcessActivity? {var cpu=0L;override fun invoke(p:Process)=ProcessActivity(cpu,false).also {cpu+=perWindow}}
        assertEquals(0 to 1,run("cpu",activity=load(20_000)));assertEquals(1 to 1,run("forge-watcher",activity=load(6000)))
        assertEquals(0 to 1,run("child",activity={ProcessActivity(0,true)}))
        assertEquals(0 to 1,run("unknown",activity={null}))
        assertEquals(0 to 1,run("no-lock-file",prepare={it.resolve("world/session.lock").deleteExisting()}))
        assertEquals(0 to 1,run("other-world-name",prepare={it.resolve("server.properties").writeText("level-name=missing")}))
        assertEquals(0 to 1,run("outside",prepare={it.resolve("server.properties").writeText("level-name=../control/world")}))
        assertEquals(1 to 1,run("named",prepare={world(it,"named");it.resolve("server.properties").writeText("level-name=named")}))
        assertEquals(0 to 1,run("crash",each={_,now->if(now==5000L)temp.resolve("crash/crash-reports").createDirectories().resolve("crash-2026-12-31_12.00.00-server.txt").writeText("x")}))
        assertEquals(0 to 1,run("unsaved",lines=lines(StopFixtureMain.shutdown().dropLast(1))))
        // A lock held through this JVM's own channel is refused as well; the real cross-process case is below.
        val held=temp.resolve("held").createDirectories();val file=world(held).resolve("session.lock")
        FileChannel.open(file,WRITE).use {c->c.lock().use {assertFalse(WorldFolders.released(held))}};assertTrue(WorldFolders.released(held))
        val second=world(held,"world_nether").resolve("session.lock")
        FileChannel.open(second,WRITE).use {c->c.lock().use {assertFalse(WorldFolders.released(held),"every world must be closed")}}
    }
    @Test fun `files written next to the world restart the wait but do not extend the three minute limit`() {
        world();val backups=temp.resolve("backups").createDirectories();var now=0L;var signals=0
        val m=StopMonitor(process(),temp,{true},{now},{signals++;StopSignal.SENT},idle){}
        try {
            lines().forEach(m::log);now=1000;m.tick();now=30_900;backups.resolve("level.dat").writeText("x");backups.resolve("world.zip").writeText("part")
            // Real time only for the file system notification; the wait would have ended at 31 seconds.
            val watched=StopMonitor::class.java.getDeclaredField("evidence").also {it.isAccessible=true}.get(m) as StopSaveEvidence
            val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(20)
            while(watched.quietSince()==0L&&System.nanoTime()<end){m.tick();Thread.sleep(100)}
            assertEquals(30_900,watched.quietSince());assertEquals(150,m.status().remainingSeconds)
            now=45_000;m.tick();assertEquals(0,signals)
        }finally{m.close()}
    }
    @Test fun `world writes after the save restart the wait`() {
        val region=world().resolve("region/r.0.0.mca");var now=0L;var signals=0
        val m=StopMonitor(process(),temp,{true},{now},{signals++;StopSignal.SENT},idle){}
        try {
            lines().forEach(m::log);now=1000;m.tick();now=20_000;region.writeText("late write")
            val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(20)
            while(m.status().remainingSeconds<180&&System.nanoTime()<end){m.tick();Thread.sleep(100)}
            assertEquals(180,m.status().remainingSeconds)
            now=45_000;m.tick();assertEquals(0,signals);now=52_000;m.tick();assertEquals(1,signals)
        }finally{m.close()}
    }
    @Test fun `replaced exited or no longer stopping processes and refused or lost requests get no second signal`() {
        world();var now=0L
        for(end in listOf("replaced","exited")) {
            var alive=true;var current=true;var signals=0;now=0
            val m=StopMonitor(process {alive},temp,{current},{now},{signals++;StopSignal.SENT},idle){fail("no timeout")}
            lines().forEach(m::log);now=1000;m.tick()
            if(end=="replaced")current=false else alive=false
            now=60_000;m.tick();current=true;alive=true;now=500_000;m.tick();assertEquals(0,signals,end)
        }
        for(result in StopSignal.entries) {
            var signals=0;var forced=0;now=0
            val m=StopMonitor(process(),temp,{true},{now},{signals++;result},idle){forced++}
            lines().forEach(m::log);while(now<200_000){now+=1000;m.tick()}
            assertEquals(1 to 1,signals to forced,"$result")
        }
        assertFalse(StopMonitor(process(),temp,{true}){}.let {it.close();it.tracks(process())})
    }
    @Test fun `a platform without normal termination is never signalled`() {
        val p=process();`when`(p.supportsNormalTermination()).thenReturn(false)
        assertEquals(StopSignal.UNSUPPORTED,NormalTermination.request(p));verify(p,never()).destroy();verify(p,never()).destroyForcibly()
        `when`(p.supportsNormalTermination()).thenReturn(true);assertEquals(StopSignal.SENT,NormalTermination.request(p));verify(p).destroy();verify(p,never()).destroyForcibly()
        assertEquals(StopSignal.REFUSED,NormalTermination.request(process {false}.also {`when`(it.supportsNormalTermination()).thenReturn(true)}))
        assertContains(ServerExit(143,true,"MANUAL").summary(),"종료 코드 143 · 종료 신호로 끝남")
        assertFalse(ServerExit(143,false,"UNEXPECTED").summary().contains("신호로 끝남"))
    }
    @Test fun `CPU time is read from ps where Java does not report it`() {
        assertEquals(2230,ProcessActivity.parseCpuMillis("   0:02.23\n"));assertEquals(3078850,ProcessActivity.parseCpuMillis("51:18.85"))
        assertEquals(3_723_000,ProcessActivity.parseCpuMillis("01:02:03"));assertEquals(93_784_000,ProcessActivity.parseCpuMillis("1-02:03:04"))
        for(bad in listOf("","-","TIME","1:2","a:00"))assertNull(ProcessActivity.parseCpuMillis(bad),bad)
    }
    /** Real child JVMs, real locks, CPU time and signals; only the monitor's clock, and CPU time with it, runs twenty times faster. */
    @DisabledOnOs(OS.WINDOWS)
    @Test fun `real processes end by one signal only when their save is complete`() {
        val expected=mapOf("clean" to (0 to 0),"hang" to (1 to 0),"ignore" to (1 to 1),"locked" to (0 to 1),"unsaved" to (0 to 1),"flush" to (0 to 1),"error" to (0 to 1),"busy" to (0 to 1),"child" to (0 to 1))
        val results=expected.keys.map {mode->mode to java.util.concurrent.CompletableFuture.supplyAsync({
            val dir=temp.resolve(mode).createDirectories();val p=ProcessBuilder(StopFixture.command(dir,mode)).redirectErrorStream(true).start()
            var signals=0;var forced=0;var monitor:StopMonitor?=null
            val zero=System.nanoTime();val clock={(System.nanoTime()-zero)/50_000}
            try {
                val ready=java.util.concurrent.CountDownLatch(1)
                val reader=Thread.ofVirtual().start {p.inputStream.bufferedReader().forEachLine {monitor?.log(it);if("Done (" in it)ready.countDown()}}
                assertTrue(ready.await(30,TimeUnit.SECONDS),mode)
                monitor=StopMonitor(p,dir,{true},clock,{signals++;NormalTermination.request(p)},{ProcessActivity.of(it)?.let {a->ProcessActivity(a.cpuMillis*20,a.children)}}){forced++;p.descendants().use {c->c.forEach {it.destroyForcibly()}};p.destroyForcibly()}
                p.outputStream.write("stop\n".toByteArray());p.outputStream.flush()
                val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(40)
                while(p.isAlive&&System.nanoTime()<end){monitor.tick();Thread.sleep(20)}
                assertFalse(p.isAlive,mode);reader.join(5000)
                Triple(signals to forced,p.exitValue(),monitor.signal)
            }finally{monitor?.close();p.descendants().use {c->c.forEach {it.destroyForcibly()}};p.destroyForcibly()}
        },java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor())}.associate {(mode,f)->mode to f.get(90,TimeUnit.SECONDS)}
        assertEquals(expected,results.mapValues {it.value.first})
        assertEquals(mapOf("clean" to 0,"hang" to 143,"ignore" to 137),results.filterKeys {it in setOf("clean","hang","ignore")}.mapValues {it.value.second})
        println("STOP-AFTER-SAVE-PROOF $results")
    }
}
