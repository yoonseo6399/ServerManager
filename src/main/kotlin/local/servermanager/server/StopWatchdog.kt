package local.servermanager

import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.util.Properties
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.io.path.*

data class StopWatchStatus(val remainingSeconds:Long,val lastProgress:String,val forced:Boolean=false)

/** Uses monotonic time. Only distinct lifecycle milestones or actual world writes extend the deadline. */
internal class StopProgressClock(now:Long) {
    private var last=now
    private val milestones=linkedSetOf<String>()
    private var detail="정상 종료 신호 전송"
    private val progress=Regex("(?i)(Saving (?:players|worlds|chunks for level .+)|ThreadedAnvilChunkStorage.+(?:saved|closed)|All (?:chunks|dimensions) are saved|Unloading (?:world|dimension).+)")
    @Synchronized fun log(line:String,now:Long) {
        if(line.contains("ERROR")||line.contains("Exception"))return
        val milestone=progress.find(line)?.value ?: return
        if(milestones.size<1024 && milestones.add(milestone)){last=now;detail=milestone.take(200)}
    }
    @Synchronized fun worldWrite(now:Long){last=now;detail="월드 저장 파일 쓰기 감지"}
    @Synchronized fun status(now:Long)=StopWatchStatus(((180_000-(now-last)).coerceAtLeast(0)+999)/1000,detail)
}

/** The configured world and every other top-level folder that holds a world. */
internal object WorldFolders {
    fun configured(root:Path):Path? {
        val properties=Properties();runCatching {root.resolve("server.properties").inputStream().use(properties::load)}
        return root.resolve(properties.getProperty("level-name","world")).normalize().takeIf {it.startsWith(root.normalize())}
    }
    fun of(root:Path):Set<Path> {
        val roots=linkedSetOf<Path>()
        configured(root)?.let(roots::add)
        runCatching {Files.list(root).use {paths->paths.limit(128).filter {Files.isDirectory(it,LinkOption.NOFOLLOW_LINKS)&&it.resolve("level.dat").isRegularFile()}.forEach {roots.add(it)}}}
        return roots
    }
    /**
     * Minecraft holds a file lock on session.lock while a world is open and releases it as the last step of its shutdown.
     * True only when the configured world has such a file and nobody holds any of them. Nothing is written.
     */
    fun released(root:Path):Boolean {
        val configured=configured(root) ?: return false
        // Writes into a linked world folder are not watched, so its silence means nothing.
        if(!Files.isDirectory(configured,LinkOption.NOFOLLOW_LINKS)||!Files.isRegularFile(configured.resolve("session.lock"),LinkOption.NOFOLLOW_LINKS))return false
        return of(root).map {it.resolve("session.lock")}.filter {Files.exists(it,LinkOption.NOFOLLOW_LINKS)}.all {file->
            runCatching {java.nio.channels.FileChannel.open(file,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS).use {channel->channel.tryLock()?.use {true} ?: false}}.getOrDefault(false)
        }
    }
}

/** Watches only world directories; never hashes/copies/traverses region file contents. */
private class WorldSaveWrites(root:Path):AutoCloseable {
    private val watch=root.fileSystem.newWatchService()
    private val saving=mutableSetOf<WatchKey>()
    /** Any event since the last call, also outside the worlds: a mod may still be writing a backup next to them. */
    var activity=false;private set
    init {
        val roots=WorldFolders.of(root)
        var count=0
        roots.filter {Files.isDirectory(it,LinkOption.NOFOLLOW_LINKS)&&!Files.isSymbolicLink(it)}.forEach {world->
            Files.walkFileTree(world,emptySet(),7,object:SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir:Path,attrs:BasicFileAttributes):FileVisitResult {
                    if(++count>512||Files.isSymbolicLink(dir))return FileVisitResult.SKIP_SUBTREE
                    if(dir==world || dir.fileName.toString() in setOf("region","entities","poi")) {
                        saving.add(dir.register(watch,StandardWatchEventKinds.ENTRY_MODIFY,StandardWatchEventKinds.ENTRY_CREATE))
                        if(dir!=world)return FileVisitResult.SKIP_SUBTREE
                    }
                    return FileVisitResult.CONTINUE
                }
                override fun visitFileFailed(file:Path,exc:java.io.IOException)=FileVisitResult.SKIP_SUBTREE
            })
        }
        // The server folder and its direct subfolders only, never their contents.
        val others=runCatching {Files.list(root).use {paths->paths.filter {Files.isDirectory(it,LinkOption.NOFOLLOW_LINKS)&&it !in roots}.limit(128).toList()}}.getOrDefault(emptyList())
        (others+root).forEach {dir->runCatching {dir.register(watch,StandardWatchEventKinds.ENTRY_MODIFY,StandardWatchEventKinds.ENTRY_CREATE)}}
    }
    fun changed():Boolean {
        var written=false;activity=false
        while(true){val key=watch.poll() ?: break
            activity=true
            val world=key in saving
            key.pollEvents().forEach {e->val name=e.context()?.toString().orEmpty();if(world&&e.kind()!=StandardWatchEventKinds.OVERFLOW&&(name.endsWith(".mca")||name in setOf("level.dat","level.dat_new","level.dat_old")))written=true}
            key.reset()
        }
        return written
    }
    override fun close(){watch.close()}
}

/**
 * Reads the console of one process after `stop` and decides whether Minecraft reported its final save as complete.
 * Minecraft logs "All dimensions are saved" for `save-all flush` too, so the line counts only after "Stopping server" and
 * "Saving worlds" from the same shutdown. An error, a crash or an unexpected order makes the result doubtful for good.
 * The log is Minecraft's own statement; it does not prove that every chunk on disk is intact.
 */
internal class StopSaveEvidence {
    private enum class Phase {RUNNING,STOPPING,SAVING,SAVED,DOUBTFUL}
    private var phase=Phase.RUNNING
    private var quiet=0L
    val saved:Boolean @Synchronized get()=phase==Phase.SAVED
    /** Start of the current silence after a completed save, or null when there is no completed save to rely on. */
    @Synchronized fun quietSince():Long?=quiet.takeIf {phase==Phase.SAVED}
    @Synchronized fun active(now:Long){quiet=now}
    @Synchronized fun log(raw:String,now:Long) {
        quiet=now
        if(phase==Phase.DOUBTFUL)return
        val line=raw.replace(ansi,"").trimEnd()
        val parts=prefix.matchEntire(line)
        val message=parts?.groupValues?.get(4) ?: line
        if(trouble.containsMatchIn(message)){phase=Phase.DOUBTFUL;return}
        if(parts==null){if(phase!=Phase.RUNNING && trace.containsMatchIn(line))phase=Phase.DOUBTFUL;return}
        val (thread,level,logger)=parts.destructured
        if(level=="FATAL" || level=="ERROR" && (phase!=Phase.RUNNING || saver.matches(thread))){phase=Phase.DOUBTFUL;return}
        if(thread!="Server thread" || level!="INFO" || !minecraft.matches(logger))return
        phase=when {
            message=="Stopping server"->if(phase==Phase.RUNNING)Phase.STOPPING else Phase.DOUBTFUL
            message=="Saving worlds"->if(phase==Phase.STOPPING)Phase.SAVING else if(phase==Phase.RUNNING)phase else Phase.DOUBTFUL
            message==SAVED->if(phase==Phase.SAVING)Phase.SAVED else phase
            phase==Phase.SAVED && message.startsWith("Saving ")->Phase.DOUBTFUL
            else->phase
        }
    }
    private companion object {
        const val SAVED="ThreadedAnvilChunkStorage: All dimensions are saved"
        val ansi=Regex("\u001B\\[[0-?]*[ -/]*[@-~]")
        val prefix=Regex("\\[(?:\\d{2}[A-Za-z]{3}\\d{4} )?\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{3})?] \\[(.+?)/(TRACE|DEBUG|INFO|WARN|ERROR|FATAL)](?: \\[([^\\]]*)])?: (.*)")
        val minecraft=Regex("|(?:.*[./])?MinecraftServer/?")
        val saver=Regex("Server thread|IO-Worker-.*")
        val trouble=Regex("(?i)unexpected exception|crash report|considering it to be crashed|a fatal error has been detected|OutOfMemoryError|no space left|(?:fail(?:ed|ure)?|could(?: not|n't)|unable to|cannot|can't|error|exception)\\b.{0,60}\\b(?:sav(?:e|ing)|stor(?:e|ing)|writ(?:e|ing)|flush(?:ing)?|clos(?:e|ing)|unlock|region|chunks?|level)\\b")
        val trace=Regex("^\\s+at |^\\s*Caused by:|(?:Exception|Error)\\b")
    }
}

/** Outcome of asking the operating system to end a process normally. A lost answer is [UNCONFIRMED] and is never repeated. */
enum class StopSignal {SENT,UNCONFIRMED,REFUSED,UNSUPPORTED}

/** Asks exactly the tracked process to end, never a PID given to the operating system and never its children. */
internal object NormalTermination {
    fun request(process:Process):StopSignal=when {
        process is HostedProcess->process.terminate()
        // Windows has no equivalent: Process.destroy() there kills at once, exactly like destroyForcibly().
        !process.supportsNormalTermination()->StopSignal.UNSUPPORTED
        !process.isAlive->StopSignal.REFUSED
        else->runCatching {process.destroy()}.fold({StopSignal.SENT},{StopSignal.REFUSED})
    }
}

/** CPU time and children of the tracked process. Unknown values never lead to a signal. */
internal class ProcessActivity(val cpuMillis:Long,val children:Boolean) {
    companion object {
        fun of(process:Process):ProcessActivity?=runCatching {
            val handle=process.toHandle()
            val cpu=handle.info().totalCpuDuration().map {it.toMillis()}.orElseGet {psCpuMillis(process.pid())} ?: return null
            ProcessActivity(cpu,handle.children().use {it.findAny().isPresent})
        }.getOrNull()
        /** Java reports no CPU time for other processes on macOS. */
        private fun psCpuMillis(pid:Long):Long? {
            if(System.getProperty("os.name").startsWith("Windows"))return null
            val builder=ProcessBuilder("/bin/ps","-o","time=","-p",pid.toString());builder.environment()["LC_ALL"]="C"
            val ps=builder.start()
            if(!ps.waitFor(2,TimeUnit.SECONDS)){ps.destroyForcibly();return null}
            return if(ps.exitValue()==0)parseCpuMillis(ps.inputStream.bufferedReader().readText()) else null
        }
        /** `[[days-]hours:]minutes:seconds[.fraction]`, as printed by ps. */
        fun parseCpuMillis(text:String):Long? {
            val m=Regex("(?:(?:(\\d+)-)?(\\d+):)?(\\d+):(\\d{2}(?:\\.\\d+)?)").matchEntire(text.trim()) ?: return null
            val (days,hours,minutes,seconds)=m.destructured
            return (((days.toLongOrNull() ?: 0)*24+(hours.toLongOrNull() ?: 0))*60+minutes.toLong())*60_000+(seconds.toDouble()*1000).toLong()
        }
    }
}

/**
 * Follows one stop of one process. After a completed save and [SAVED_GRACE_MILLIS] without output, file writes, CPU work or
 * children, [terminate] is called once. The 180 second rule below stays the last resort and is not extended by the signal.
 */
internal class StopMonitor(private val process:Process,private val root:Path,private val current:()->Boolean,private val time:()->Long={now()},
    private val terminate:()->StopSignal={StopSignal.UNSUPPORTED},private val activity:(Process)->ProcessActivity?=ProcessActivity::of,private val timeout:()->Unit):AutoCloseable {
    private val clock=StopProgressClock(time())
    private val evidence=StopSaveEvidence()
    private val writes=runCatching {WorldSaveWrites(root)}.getOrNull()
    private val crashes=CrashReports.snapshot(root)
    private class Window(val since:Long,val measuredAt:Long,val activity:ProcessActivity?)
    private var window:Window?=null
    @Volatile private var done=false
    @Volatile private var timedOut=false
    /** Null until the one attempt was made. */
    @Volatile var signal:StopSignal?=null;private set
    private val task=executor.scheduleWithFixedDelay({runCatching {tick()}},1,1,TimeUnit.SECONDS)
    fun tracks(other:Process)=process===other
    fun log(line:String){if(!done){val now=time();clock.log(line,now);evidence.log(line,now)}}
    fun status():StopWatchStatus {
        val status=clock.status(time()).copy(forced=timedOut)
        return when(signal) {
            StopSignal.SENT->status.copy(lastProgress="저장 완료 확인 후 정상 종료 신호(SIGTERM) 전송 · 프로세스 종료 대기")
            StopSignal.UNCONFIRMED->status.copy(lastProgress="저장 완료 확인 후 정상 종료 신호 요청 · 전달 여부 미확인")
            StopSignal.REFUSED->status.copy(lastProgress="저장 완료 로그 확인 · 정상 종료 신호를 보내지 못함")
            StopSignal.UNSUPPORTED->status.copy(lastProgress="저장 완료 로그 확인 · 자동 정상 종료 신호 미지원")
            null->if(evidence.saved)status.copy(lastProgress="저장 완료 로그 확인 · 프로세스 종료 대기") else status
        }
    }
    @Synchronized internal fun tick() {
        if(done)return
        if(!process.isAlive||!current()){close();return}
        val now=time()
        if(writes?.changed()==true)clock.worldWrite(now)
        if(writes?.activity==true)evidence.active(now)
        if(clock.status(now).remainingSeconds==0L){close();if(process.isAlive&&current()){timedOut=true;timeout()};return}
        if(signal==null && writes!=null && idleAfterSave(now))signal=terminate()
    }
    /** An idle Forge server still uses 10 to 20 % of a core for its configuration file watcher; compressing a backup uses a whole one. */
    private fun idleAfterSave(now:Long):Boolean {
        val since=evidence.quietSince() ?: run {window=null;return false}
        val start=window?.takeIf {it.since==since} ?: Window(since,now,activity(process)).also {window=it}
        val elapsed=now-start.measuredAt
        if(elapsed<SAVED_GRACE_MILLIS)return false
        val before=start.activity;val after=activity(process)
        val idle=before!=null && after!=null && !before.children && !after.children && (after.cpuMillis-before.cpuMillis) in 0..elapsed/3
        if(idle && WorldFolders.released(root) && CrashReports.changed(root,crashes)==null && evidence.quietSince()==since)return true
        evidence.active(now);return false
    }
    override fun close(){done=true;task.cancel(false);runCatching {writes?.close()}}
    companion object {
        const val SAVED_GRACE_MILLIS=30_000L
        fun message(signal:StopSignal,pid:Long)=when(signal) {
            StopSignal.SENT->"Minecraft의 저장 완료 로그를 확인한 뒤 ${SAVED_GRACE_MILLIS/1000}초 넘게 프로세스가 끝나지 않아 정상 종료 신호(SIGTERM)를 보냈습니다 · PID $pid. 이 로그가 월드 파일 전체의 무결성을 보장하지는 않습니다."
            StopSignal.UNCONFIRMED->"저장 완료 로그를 확인해 정상 종료 신호를 요청했지만 전달 여부를 확인하지 못했습니다 · PID $pid. 다시 보내지 않고 3분 무진전 정책을 유지합니다."
            StopSignal.REFUSED->"저장 완료 로그를 확인했지만 정상 종료 신호를 보내지 못했습니다 · PID $pid. 3분 무진전 정책을 유지합니다."
            StopSignal.UNSUPPORTED->"저장 완료 로그를 확인했지만 이 운영체제나 실행 중인 상주 서비스는 자동 정상 종료 신호를 지원하지 않습니다 · PID $pid. 3분 무진전 정책을 유지합니다."
        }
        private val executor=ScheduledThreadPoolExecutor(1){r->Thread(r,"minecraft-stop-watchdog").apply {isDaemon=true}}.apply {removeOnCancelPolicy=true}
        private fun now()=System.nanoTime()/1_000_000
    }
}
