package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.*

/** Downloads the same signed application JAR used by the desktop updater. The runner supervisor applies it after idle. */
class RunnerUpdater(private val home:Path,private val current:String,
    private val client:HttpClient=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(15)).build(),
    private val key:ByteArray=RunnerUpdater::class.java.getResourceAsStream("/update-public-key.der")!!.use {it.readAllBytes()},
    val rollbackSupported:Boolean=System.getenv("RUNNER_BOOTSTRAP_PROTOCOL")=="2",
    private val recoverySupported:Boolean=System.getenv("RUNNER_RECOVERY_PROTOCOL")=="1",
    private val changed:(RunnerUpdateStatus)->Unit={}) {
    private val mapper=jacksonObjectMapper()
    private val repository=RunnerUpdater::class.java.getResourceAsStream("/update-repository.txt")!!.bufferedReader().use { it.readText().trim() }
    private val beta="-beta." in current
    private val checking=AtomicBoolean(false)
    private val updates=home.resolve("updates")
    private val files=Any()
    @Volatile private var state=RunnerUpdateStatus()
    private fun reported(value:RunnerUpdateStatus)=value.copy(recovery=RunnerRecovery.read(home,current,recoverySupported))
    fun status()=reported(state)
    fun busy()=checking.get()
    fun phase(value:String){publish(state.copy(phase=value,latest=pendingVersion() ?: state.latest))}
    private fun publish(next:RunnerUpdateStatus){state=next.validated();changed(reported(state))}
    private fun pendingVersion():String?=UpdateRollback.pending(home,current,rollbackSupported)?.takeIf {target->
        val hold=RunnerRecovery.hold(home,target)
        hold==null || (recoverySupported && hold!="REJECTED" && updates.resolve("retry-approved.txt").let {it.isRegularFile() && it.readText().trim()==target})
    }
    fun pending()=pendingVersion()!=null
    fun check() = prepare(null,false)
    fun install(version:String,allowPrerelease:Boolean,allowRollback:Boolean=false) = prepare(version,allowPrerelease,allowRollback)
    fun retryVerified(version:String,allowPrerelease:Boolean,allowRollback:Boolean)=prepare(version,allowPrerelease,allowRollback,true)
    /** Removes packages of earlier updates; waits for a running download instead of skipping, and never makes a requested one be skipped. */
    fun tidy(inUse:Set<String>):List<String> = synchronized(files) {UpdateFolders.tidy(home,inUse+current)}
    private fun prepare(selected:String?,allowPrerelease:Boolean,allowRollback:Boolean=false,retry:Boolean=false) {
        if(!checking.compareAndSet(false,true)){
            check(!retry) {"다른 업데이트가 진행 중입니다. 완료 후 다시 시도하세요"}
            return
        }
        try {synchronized(files) {download(selected,allowPrerelease,allowRollback,retry)}} finally {checking.set(false)}
    }
    private fun download(selected:String?,allowPrerelease:Boolean,allowRollback:Boolean,retry:Boolean) {
        try {
            if(selected==null && pendingVersion()!=null){publish(RunnerUpdateStatus("READY",pendingVersion()));return}
            selected?.let {SignedUpdates.compare(it,"0.0.0")}
            if(retry) {
                require(selected!=null && RunnerRecovery.read(home,current,recoverySupported).retryable(selected)) {"재시도 대상이나 감독기 버전을 확인하세요"}
                require(!updates.resolve("pending.txt").exists() || updates.resolve("pending.txt").readText().trim()==selected) {"다른 업데이트가 대기 중입니다"}
            }
            publish(RunnerUpdateStatus("CHECKING",selected))
            updates.createDirectories()
            val bytes=get(URI("https://api.github.com/repos/$repository/releases?per_page=100"),4*1024*1024)
            val releases=mapper.readTree(bytes).toList()
            val version=if(selected!=null)UpdateReleases.select(UpdateReleases.catalog(bytes,current,null,rollbackSupported),selected,allowPrerelease,allowRollback).version else {
                val release=releases.filter { !it.path("draft").asBoolean() && SignedUpdates.eligible(it.path("tag_name").asText().removePrefix("v"),it.path("prerelease").asBoolean(),beta) }
                    .maxWithOrNull { a,b->SignedUpdates.compare(a.path("tag_name").asText().removePrefix("v"),b.path("tag_name").asText().removePrefix("v")) } ?: run {publish(RunnerUpdateStatus("CURRENT",current));return}
                release.path("tag_name").asText().removePrefix("v")
            }
            if(SignedUpdates.compare(version,current)<=0 && !(allowRollback && rollbackSupported && selected==version && "-beta." !in version && SignedUpdates.compare(version,current)<0)){publish(RunnerUpdateStatus("CURRENT",current));return}
            val hold=RunnerRecovery.hold(home,version)
            if(retry)require(hold!=null && hold!="REJECTED")
            if(!retry && hold!=null){publish(RunnerUpdateStatus("FAILED",version));return}
            val base="https://github.com/$repository/releases/download/v$version/"
            val manifest=get(URI(base+"update.properties"),65536)
            val signature=get(URI(base+"update.sig"),1024)
            val properties=SignedUpdates.manifest(manifest,signature,key)
            require(properties.getProperty("version")==version)
            val folder=updates.resolve(version).also { it.createDirectories() }
            val jar=folder.resolve(properties.getProperty("file"))
            if(retry) {
                // Never repair/replace suspect evidence with a fresh download under a retry consent.
                publish(RunnerUpdateStatus("VERIFYING",version))
                fun matches(name:String,expected:ByteArray):Boolean {
                    val file=folder.resolve(name)
                    return file.isRegularFile(java.nio.file.LinkOption.NOFOLLOW_LINKS) && file.fileSize()==expected.size.toLong() && file.readBytes().contentEquals(expected)
                }
                val rejection=when {
                    folder.isSymbolicLink() || !jar.isRegularFile(java.nio.file.LinkOption.NOFOLLOW_LINKS)->"PACKAGE_MISSING"
                    !matches("update.properties",manifest)->"MANIFEST_INVALID"
                    !matches("update.sig",signature)->"SIGNATURE_INVALID"
                    jar.fileSize()!=properties.getProperty("size").toLong()->"SIZE_MISMATCH"
                    !SignedUpdates.validFile(jar,properties)->"HASH_MISMATCH"
                    else->null
                }
                if(rejection!=null) {
                    atomicText(updates.resolve("rejected-$version.txt"),rejection)
                    atomicText(updates.resolve("hold-$version.txt"),"REJECTED")
                    atomicText(updates.resolve("blocked.txt"),version)
                    error("기존 서명 패키지가 일치하지 않아 재시도를 거부했습니다")
                }
            } else if(!SignedUpdates.validFile(jar,properties)) {
                val temp=Files.createTempFile(folder,".download-",".part")
                try {
                    val limit=properties.getProperty("size").toLong()
                    publish(RunnerUpdateStatus("DOWNLOADING",version,0,limit));var lastReport=0L
                    readBody(URI(base+properties.getProperty("file"))) { input->temp.outputStream().use { output ->
                        val buffer=ByteArray(65536);var total=0L
                        while(true) { val n=input.read(buffer);if(n<0)break;total+=n;require(total<=limit);output.write(buffer,0,n);val now=System.nanoTime();if(now-lastReport>500_000_000){publish(RunnerUpdateStatus("DOWNLOADING",version,total,limit));lastReport=now} }
                        require(total==limit)
                    } }
                    publish(RunnerUpdateStatus("VERIFYING",version,limit,limit))
                    require(SignedUpdates.validFile(temp,properties)) { "실행기 업데이트 해시 불일치" }
                    Files.move(temp,jar,ATOMIC_MOVE,REPLACE_EXISTING)
                } finally { temp.deleteIfExists() }
            }
            check(UpdatePackageVerifier.verify(manifest,signature,jar,key,version,current,allowRollback && rollbackSupported) is UpdatePackageVerifier.Result.Ok) {"실행기 업데이트 호환성 검증 실패"}
            if(!retry){
                atomicBytes(folder.resolve("update.properties"),manifest)
                atomicBytes(folder.resolve("update.sig"),signature)
            }
            UpdateRollback.stageConsent(home,version,current,allowRollback,rollbackSupported)
            val approval=updates.resolve("retry-approved.txt")
            if(retry)atomicText(approval,version) else approval.deleteIfExists()
            try {atomicText(updates.resolve("pending.txt"),version)}
            catch(e:Exception){if(retry)approval.deleteIfExists();throw e}
            publish(RunnerUpdateStatus("READY",version))
        } catch(e:Exception){publish(state.copy(phase="FAILED"));throw e}
    }
    private fun atomicBytes(path:Path,bytes:ByteArray) {
        val temp=Files.createTempFile(path.parent,".metadata-",".part")
        try {temp.writeBytes(bytes);Files.move(temp,path,ATOMIC_MOVE,REPLACE_EXISTING)}finally{temp.deleteIfExists()}
    }
    private fun response(uri:URI):HttpResponse<java.io.InputStream> {
        var next=uri
        repeat(5) {
            require(next.scheme=="https" && next.userInfo==null && next.host in setOf("api.github.com","github.com","release-assets.githubusercontent.com","objects.githubusercontent.com"))
            val result=client.send(HttpRequest.newBuilder(next).timeout(Duration.ofMinutes(2)).header("User-Agent","ServerManager-Runner/$current").GET().build(),HttpResponse.BodyHandlers.ofInputStream())
            if(result.statusCode() in setOf(301,302,303,307,308)) { result.body().close();next=next.resolve(result.headers().firstValue("Location").orElseThrow());return@repeat }
            if(result.statusCode()!=200){result.body().close();error("업데이트 서버 HTTP ${result.statusCode()}")}
            return result
        }
        error("업데이트 리디렉션 한도 초과")
    }
    private fun <T> readBody(uri:URI,read:(java.io.InputStream)->T):T {
        val body=response(uri).body()
        val timeout=deadlines.schedule({runCatching {body.close()}},120,java.util.concurrent.TimeUnit.SECONDS)
        try {return body.use(read)}finally{timeout.cancel(false)}
    }
    private fun get(uri:URI,limit:Int)=readBody(uri) { input->input.readNBytes(limit+1).also { require(it.size<=limit) } }
    companion object {
        private val deadlines=java.util.concurrent.Executors.newSingleThreadScheduledExecutor {task->Thread(task,"runner-update-deadline").apply {isDaemon=true}}
    }
}
