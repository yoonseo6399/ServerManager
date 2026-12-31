package local.servermanager

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.*

/** Exit metadata only; never a persisted parsed log or stack trace. */
data class RunnerExitReport(val code:Int?=null,val crashReport:String?=null,@get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) val reason:String?=null,@get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) val runToken:String?=null)
data class ServerExit(val code:Int?,val requested:Boolean,val reason:String,val crashReport:String?=null,val at:String=Instant.now().toString()) {
    fun summary():String=when(reason) {
        "IDLE"->"플레이어가 없는 상태가 이어져 절전 종료했습니다."
        "RESTART"->"재시작 요청으로 정상 종료했습니다."
        "SHUTDOWN"->"관리 앱 종료를 위해 서버를 종료했습니다."
        "MANUAL"->"사용자 요청으로 서버를 종료했습니다."
        "STOP_TIMEOUT"->"종료 신호 후 3분 동안 저장 진전이 없어 자동 강제 종료했습니다. 저장되지 않은 변경은 손실될 수 있습니다."
        "FORCED"->"사용자 요청으로 서버를 강제 종료했습니다. 저장되지 않은 변경은 손실될 수 있습니다."
        else->if(crashReport?.let(CrashReports::nativeName)==true)"JVM 네이티브 크래시로 종료했습니다. JVM 오류 로그를 확인하세요." else if(crashReport!=null)"크래시 리포트를 생성하고 예기치 않게 종료했습니다." else "예기치 않게 서버가 종료되었습니다."
    }+(code?.let {" (종료 코드 $it${if(requested&&it==TERMINATED)" · 종료 신호로 끝남" else ""})"} ?: " (종료 코드 확인 불가)")
    companion object {
        /** 128 + SIGTERM: a JVM on macOS or Linux that ended because of the normal termination signal. */
        const val TERMINATED=143
    }
}

object CrashReports {
    const val MAX_BYTES=8*1024*1024
    private fun folder(base:Path):Path? {
        val dir=base.resolve("crash-reports")
        return dir.takeIf {!Files.isSymbolicLink(base)&&!Files.isSymbolicLink(dir)&&Files.isDirectory(dir,NOFOLLOW_LINKS)}
    }
    fun nativeName(name:String)=name.length<=240 && Regex("hs_err_pid[0-9]+\\.log").matches(name)
    fun relativePath(name:String):String {require(validName(name));return if(nativeName(name))name else "crash-reports/$name"}
    fun validName(name:String)=nativeName(name) || name.length<=240 && Regex("[A-Za-z0-9][A-Za-z0-9._ -]*\\.txt").matches(name)
    fun snapshot(base:Path):Map<String,String> = runCatching {
        if(Files.isSymbolicLink(base))return emptyMap()
        val entries=listOfNotNull(folder(base),base.takeIf {Files.isDirectory(it,NOFOLLOW_LINKS)})
        entries.flatMap {dir->Files.list(dir).use {paths->paths.filter {validName(it.name) && (if(dir==base)nativeName(it.name) else !nativeName(it.name))&&Files.isRegularFile(it,NOFOLLOW_LINKS)}.limit(10000).iterator().asSequence().map {p->
            p.name to "${p.fileSize()}:${p.getLastModifiedTime()}:${Files.readAttributes(p,java.nio.file.attribute.BasicFileAttributes::class.java,NOFOLLOW_LINKS).fileKey()}"
        }.toList()}}.toMap()
    }.getOrDefault(emptyMap())
    fun changed(base:Path,before:Map<String,String>):String? {
        val after=snapshot(base)
        return after.filter {(name,stamp)->before[name]!=stamp}.keys.maxByOrNull {base.resolve(relativePath(it)).getLastModifiedTime().toMillis()}
    }
    fun attachment(base:Path,name:String):ByteArray? = runCatching {
        require(validName(name))
        if(Files.isSymbolicLink(base))return null
        val file=if(nativeName(name))base.resolve(name) else (folder(base) ?: return null).resolve(name)
        require(Files.isRegularFile(file,NOFOLLOW_LINKS)&&file.fileSize() in 1..MAX_BYTES.toLong())
        Files.newInputStream(file,READ,NOFOLLOW_LINKS).use {input->input.readNBytes(MAX_BYTES+1).takeIf {it.size in 1..MAX_BYTES}}
    }.getOrNull()
}
