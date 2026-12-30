package local.servermanager

import org.springframework.web.bind.annotation.*
import org.springframework.stereotype.Service
import java.util.concurrent.*
import java.nio.file.Path

@Service
class RuntimeUpdates(private val manager:ServerManager,private val remote:RemoteFiles) {
    data class View(val state:String,val target:RuntimeUpdate.Target,val logs:List<String>,val backup:String?=null,val error:String?=null)
    private val states=ConcurrentHashMap<String,View>()
    private val local=ConcurrentHashMap<String,RuntimeUpdate>()
    private val workers=Executors.newFixedThreadPool(2){r->Thread(r,"runtime-update-coordinator").apply {isDaemon=true}}
    internal var patienceMillis=10*60_000L
    /**
     * The runner carries on while its connection is away. Giving up on the first failed question would keep the old version in this
     * manager's settings although the runner has already replaced the files, and the next start would use arguments that no longer fit.
     */
    private fun remoteStatus(id:String,last:RuntimeUpdate.Status):RuntimeUpdate.Status {
        val end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(patienceMillis)
        while(true) {
            try {return remote.runtimeStatus(id)} catch(e:Exception) {
                check(e.message!=RuntimeUpdate.NO_JOB) {"실행기가 작업 중에 다시 시작됐습니다. 실행 파일의 버전을 확인한 뒤 버전 변경을 다시 진행하세요"}
                check(System.nanoTime()<end) {"실행기와 오래 연결되지 않아 버전 변경 결과를 확인하지 못했습니다. 실행기가 연결되면 버전 변경을 다시 진행하세요 (${e.message?.take(200)})"}
                states[id]=View(last.state,last.target,(last.logs+"실행기의 응답을 기다리고 있습니다. 작업은 실행기에서 계속됩니다").takeLast(60),last.backup)
                Thread.sleep(minOf(2000,patienceMillis))
            }
        }
    }
    fun status(id:String):View? {manager.instance(id);return states[id]}
    fun start(id:String,target:RuntimeUpdate.Target):View {
        val before=manager.reserveRuntimeUpdate(id,target)
        val initial=View("PREPARING",target,listOf("서버가 종료됐음을 확인했습니다"));states[id]=initial
        workers.submit {
            try {
                val updater=if(before.runnerId==null)local.computeIfAbsent(id){RuntimeUpdate(manager.serverDir(id),manager.profileDir(id).resolve("runtime-updates")){instance,stage,log->
                    LauncherInstaller(LauncherCatalog(manager.root.resolve("launcher-catalogs"))).install(instance,stage,stage.resolve("installer.jar"),{args->val p=ProcessBuilder(args).directory(stage.toFile()).redirectErrorStream(true).start();p.inputStream.bufferedReader().useLines {lines->lines.forEach(log)};p.waitFor()},log)
                }} else null
                var result=updater?.start(before,target) ?: remote.runtimeStart(id,target)
                while(true){if(result.state=="COMPLETE")manager.finishRuntimeUpdate(id,before,target);states[id]=View(result.state,target,result.logs,result.backup,result.error);if(result.state in setOf("COMPLETE","FAILED"))break;Thread.sleep(500);result=updater?.status() ?: remoteStatus(id,result)}
            }catch(e:Exception){states[id]=View("FAILED",target,states[id]?.logs.orEmpty(),states[id]?.backup,e.message?.take(500))}
            finally {manager.releaseMods(id)}
        }
        return initial
    }
}
@RestController
@RequestMapping("/api/instances/{id}/runtime-update")
class RuntimeUpdatesApi(private val updates:RuntimeUpdates) {
    @PostMapping fun start(@PathVariable id:String,@RequestBody target:RuntimeUpdate.Target)=updates.start(id,target)
    @GetMapping fun status(@PathVariable id:String)=updates.status(id)
}
