package local.servermanager

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile

/** One Java installation found on the machine that runs the game. [path] is canonical; the manager can only echo it back. */
data class JavaRuntime(val path:String,val major:Int,val version:String,val vendor:String?=null,val bundled:Boolean=false)

/** Memory of the machine that runs the game. Same rule the runner enforces at start: keep max(1 GiB, 10%) for the OS. */
data class RunnerMemory(val totalMb:Long,val freeMb:Long,val reservedMb:Long,val maxHeapMb:Long,val committedHeapMb:Long,val startableHeapMb:Long) {
    companion object {
        fun of(totalMb:Long,freeMb:Long,committedHeapMb:Long):RunnerMemory {
            val reserve=maxOf(1024L,(totalMb+9)/10);val max=maxOf(0L,totalMb-reserve)
            return RunnerMemory(totalMb,freeMb,reserve,max,committedHeapMb,maxOf(0L,max-committedHeapMb))
        }
        fun current(committedHeapMb:Long):RunnerMemory {
            val os=java.lang.management.ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
            return of(os.totalMemorySize/(1024*1024),os.freeMemorySize/(1024*1024),committedHeapMb)
        }
    }
}

/** Sent by runners that understand [Instance.runnerJava] (capability `JAVA_SELECT_V1`). */
data class RunnerRuntimeReport(val javas:List<JavaRuntime>,val memory:RunnerMemory,val reportedAt:Long=System.currentTimeMillis(),val features:List<String> = emptyList()) {
    companion object {const val JAVA_SELECT="JAVA_SELECT_V1";const val JVM_ARGS="JVM_ARGS_V1";val CURRENT=listOf(JAVA_SELECT,JVM_ARGS)}
}

/**
 * Finds Java installations in the standard install locations of this OS and picks one for a server.
 * Only paths this class discovered itself can be selected; a path received from the manager is never executed as-is.
 */
class JavaRuntimes(
    private val bundled:Path,
    private val windows:Boolean=System.getProperty("os.name").startsWith("Windows"),
    private val candidates:()->List<Path> = {defaultCandidates(windows)},
    private val probe:(Path)->JavaRuntime? = ::probeJava,
    private val rescanMillis:Long=5*60_000,
) {
    @Volatile private var cached:List<JavaRuntime> = emptyList()
    @Volatile private var scannedAt=0L

    @Synchronized fun list(refresh:Boolean=false):List<JavaRuntime> {
        val now=System.currentTimeMillis()
        if(!refresh && scannedAt!=0L && now-scannedAt<rescanMillis)return cached
        val bundledReal=canonical(bundled)
        val found=LinkedHashMap<String,JavaRuntime>()
        (listOfNotNull(bundledReal)+candidates().mapNotNull(::canonical)).distinct().forEach {path->
            val key=path.toString()
            if(key in found)return@forEach
            probe(path)?.let {found[key]=it.copy(path=key,bundled=path==bundledReal)}
        }
        cached=found.values.sortedWith(compareByDescending<JavaRuntime> {it.bundled}.thenBy {it.major}.thenBy {it.path})
        scannedAt=now
        return cached
    }

    /**
     * [requested] null: bundled Java when new enough (the behaviour of every earlier runner), otherwise the oldest installed
     * Java that satisfies [required] — closest to what the server was built for.
     */
    fun select(required:Int,requested:String?):JavaRuntime {
        var all=list()
        if(requested==null && all.none {it.major>=required})all=list(refresh=true) // Java installed after the last scan (up to 5 min cached) must not need a runner restart
        if(requested!=null) {
            val wanted=canonical(Path.of(requested))?.toString() ?: requested
            val chosen=all.firstOrNull {it.path==wanted} ?: list(refresh=true).firstOrNull {it.path==wanted}
                ?: error("선택한 Java를 이 실행기에서 찾을 수 없습니다: $requested. 서버 설정에서 Java를 다시 선택하세요")
            require(chosen.major>=required) {"선택한 Java ${chosen.major}는 이 서버에 필요한 Java $required 보다 낮습니다"}
            return chosen
        }
        all.firstOrNull {it.bundled && it.major>=required}?.let {return it}
        return all.filter {it.major>=required}.minByOrNull {it.major}
            ?: error("이 서버는 Java $required 이상이 필요하지만 실행기 컴퓨터에서 찾지 못했습니다 (발견: ${all.joinToString {"Java ${it.major}"}.ifEmpty {"없음"}}). Java $required 를 설치한 뒤 다시 시작하세요")
    }

    /** Java for installing a new server: the official target's required Java, chosen exactly like game start. */
    fun forInstall(catalog:LauncherCatalog,instance:Instance):JavaRuntime=select(catalog.requiredJava(instance.minecraft),instance.runnerJava)

    companion object {
        /** The Java that runs this program. Windows calls the file java.exe and does not find it as `java`. */
        fun own():String=Path.of(System.getProperty("java.home"),"bin",if(System.getProperty("os.name").startsWith("Windows"))"java.exe" else "java").toString()

        private fun canonical(path:Path):Path? = runCatching {path.toRealPath()}.getOrNull()?.takeIf {it.isRegularFile() && it.isExecutable()}

        private fun children(dir:Path):List<Path> = runCatching {Files.list(dir).use {s->s.toList()}}.getOrDefault(emptyList())

        fun defaultCandidates(windows:Boolean,env:Map<String,String> = System.getenv(),home:String=System.getProperty("user.home")):List<Path> {
            val exe=if(windows)"java.exe" else "java"
            val out=mutableListOf<Path>()
            env["JAVA_HOME"]?.takeIf {it.isNotBlank()}?.let {out.add(Path.of(it,"bin",exe))}
            if(windows) {
                val roots=listOfNotNull(env["ProgramFiles"],env["ProgramW6432"],env["ProgramFiles(x86)"]).distinct()
                val vendors=listOf("Java","Eclipse Adoptium","Eclipse Foundation","AdoptOpenJDK","Microsoft","Zulu","BellSoft","Amazon Corretto","Semeru","OpenJDK")
                roots.forEach {root->vendors.forEach {v->children(Path.of(root,v)).forEach {out.add(it.resolve("bin").resolve(exe))}}}
            } else {
                listOf(Path.of("/Library/Java/JavaVirtualMachines"),Path.of(home,"Library/Java/JavaVirtualMachines")).forEach {dir->
                    children(dir).forEach {out.add(it.resolve("Contents/Home/bin/java"))}
                }
                listOf("/opt/homebrew/opt","/usr/local/opt").forEach {dir->
                    children(Path.of(dir)).filter {it.fileName.toString().startsWith("openjdk")}.forEach {out.add(it.resolve("bin/java"))}
                }
                children(Path.of("/usr/lib/jvm")).forEach {out.add(it.resolve("bin/java"))}
                children(Path.of(home,".sdkman/candidates/java")).forEach {out.add(it.resolve("bin/java"))}
            }
            return out
        }

        /** Runs `java -XshowSettings:properties -version`; anything that does not answer in 10 s is not offered. */
        fun probeJava(path:Path):JavaRuntime? = runCatching {
            val p=ProcessBuilder(path.toString(),"-XshowSettings:properties","-version").redirectErrorStream(true).start()
            val text=java.util.concurrent.CompletableFuture.supplyAsync {p.inputStream.bufferedReader().readText()}
            if(!p.waitFor(10,TimeUnit.SECONDS)){p.destroyForcibly();return null}
            val output=text.get(5,TimeUnit.SECONDS)
            if(p.exitValue()!=0)return null
            fun property(name:String)=Regex("^\\s*"+Regex.escape(name)+" = (.*)$",RegexOption.MULTILINE).find(output)?.groupValues?.get(1)?.trim()
            val version=property("java.version") ?: return null
            JavaRuntime(path.toString(),Launchers.javaMajor("version \"$version\""),version,property("java.vendor"))
        }.getOrNull()
    }
}
