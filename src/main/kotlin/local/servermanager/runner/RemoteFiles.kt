package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.springframework.stereotype.Service
import java.io.InputStream
import java.io.OutputStream

@Service
class RemoteFiles(private val manager:ServerManager) {
    private val mapper=jacksonObjectMapper()
    fun remote(id:String)=manager.instance(id).runnerId!=null
    fun filesRemote(id:String)=manager.instance(id).runnerId!=null
    fun available(id:String)=manager.liveFilesAvailable(id)
    fun ready(id:String)=manager.remoteFilesReady(id)
    private fun call(id:String,op:String,path:String="",offset:Long=0,data:String?=null,revision:String?=null,uploadId:String?=null,to:String="")=
        manager.remoteWorkspace(id,WorkspaceRequest(op,manager.instance(id).copy(),path,to,offset,data,revision,uploadId))
    fun mods(id:String):ModInventorySnapshot {
        val mods=mutableListOf<InstalledMod>();var offset=0L;var revision:String?=null
        do {
            val page=call(id,"MOD_SCAN",offset=offset,revision=revision);val current=page.path("revision").asText()
            check(revision==null || revision==current);revision=current
            mods+=page.path("mods").map {mapper.treeToValue(it,InstalledMod::class.java)};check(mods.size<=2000)
            val next=page.path("next");if(next.isNull || next.isMissingNode)break
            check(next.asLong()>offset);offset=next.asLong()
        }while(true)
        return ModInventorySnapshot(revision ?: error("모드 목록이 없습니다"),mods,emptyList())
    }
    fun toggleMods(id:String,request:ModSelection)=manager.withRemoteFiles(id) {call(id,"MOD_TOGGLE",data=mapper.writeValueAsString(request));Unit}
    fun runtimeStart(id:String,target:RuntimeUpdate.Target):RuntimeUpdate.Status=mapper.treeToValue(call(id,"RUNTIME_START",data=mapper.writeValueAsString(target)),RuntimeUpdate.Status::class.java)
    fun runtimeStatus(id:String):RuntimeUpdate.Status=mapper.treeToValue(call(id,"RUNTIME_STATUS"),RuntimeUpdate.Status::class.java)
    fun searchStart(id:String,request:LogSearch.Request):LogSearch.View=mapper.treeToValue(call(id,"LOG_SEARCH_START",data=mapper.writeValueAsString(request)),LogSearch.View::class.java)
    fun searchView(id:String,job:String,offset:Int):LogSearch.View=mapper.treeToValue(call(id,"LOG_SEARCH_VIEW",offset=offset.toLong(),uploadId=job),LogSearch.View::class.java)
    fun searchCancel(id:String,job:String){call(id,"LOG_SEARCH_CANCEL",uploadId=job)}
    fun logFiles(id:String):List<LogFiles.Entry> = call(id,"LOG_LIST").map {mapper.treeToValue(it,LogFiles.Entry::class.java)}
    fun logPage(id:String,path:String,offset:Long,revision:String?):LogFiles.Page=mapper.treeToValue(call(id,"LOG_PAGE",path,offset,revision=revision),LogFiles.Page::class.java)
    fun logWindow(id:String,path:String,from:Long,limit:Int,query:String?):LogFiles.Window {
        require(from>=1 && limit in 1..500);val rows=mutableListOf<LogFiles.Row>();var offset=from;var last:LogFiles.Window
        do {
            last=mapper.treeToValue(call(id,"LOG_WINDOW",path,offset,data=minOf(100,limit-rows.size).toString(),to=query.orEmpty()),LogFiles.Window::class.java)
            rows+=last.lines
            val next=last.next ?: break
            check(next>offset);offset=next
        }while(rows.size<limit && (query.isNullOrBlank() || rows.isNotEmpty()))
        return LogFiles.Window(rows,last.total,rows.firstOrNull()?.no ?: 0,rows.lastOrNull()?.no ?: 0,last.next)
    }
    fun files(id:String,path:String):List<FileEntry> {
        val result=mutableListOf<FileEntry>();var offset=0L
        do {val page=call(id,"LIST",path,offset);result+=page.path("entries").map {mapper.treeToValue(it,FileEntry::class.java)};check(result.size<=100000);val next=page.path("next");if(next.isNull || next.isMissingNode)break;check(next.asLong()>offset);offset=next.asLong()}while(true)
        return result.sortedWith(compareBy<FileEntry>{!it.directory}.thenBy {it.name})
    }
    fun size(id:String,path:String):Long=call(id,"STAT",path).path("size").asLong().also {require(it>=0)}
    fun download(id:String,path:String,out:OutputStream,limit:Long=Long.MAX_VALUE,log:Boolean=false) {
        val stat=call(id,if(log)"LOG_STAT" else "STAT",path);val size=stat.path("size").asLong(-1);require(size in 0..limit) {"파일 크기 제한을 초과했습니다"};val revision=stat.path("revision").asText();var offset=0L
        while(offset<size){val part=call(id,if(log)"LOG_READ" else "READ",path,offset,revision=revision);val bytes=java.util.Base64.getDecoder().decode(part.path("data").asText());check(bytes.isNotEmpty() && bytes.size<=RunnerWorkspace.CHUNK && bytes.size<=size-offset);out.write(bytes);offset+=bytes.size}
    }
    fun text(id:String,path:String):Map<String,String> {
        val out=java.io.ByteArrayOutputStream();download(id,path,out,2L*1024*1024);val bytes=out.toByteArray();require(!bytes.contains(0)) {"바이너리 파일은 다운로드하세요"}
        return mapOf("content" to EditableText.decode(bytes),"revision" to java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)})
    }
    fun write(id:String,path:String,input:InputStream,revision:String?=null,limit:Long=RunnerWorkspace.MAX,onProgress:(Long)->Unit={},beforeCommit:()->Unit={})=manager.withRemoteFiles(id) {
        writeUnreserved(id,path,input,revision,limit,onProgress,beforeCommit)
    }
    internal fun revision(id:String,path:String):String=call(id,"STAT",path).path("revision").asText()
    /** Size and revision of one runner file; reads with that revision fail if the file changes meanwhile. */
    internal fun stat(id:String,path:String):Pair<Long,String> = call(id,"STAT",path).let {it.path("size").asLong(-1).also {size->require(size>=0)} to it.path("revision").asText()}
    /** Up to one runner chunk starting at [offset]; uses existing READ so older runners support it. */
    internal fun readRange(id:String,path:String,offset:Long,revision:String):ByteArray =
        java.util.Base64.getDecoder().decode(call(id,"READ",path,offset,revision=revision).path("data").asText()).also {check(it.size<=RunnerWorkspace.CHUNK)}
    internal fun writeUnreserved(id:String,path:String,input:InputStream,revision:String?=null,limit:Long=RunnerWorkspace.MAX,onProgress:(Long)->Unit={},beforeCommit:()->Unit={}) {
        onProgress(0)
        val upload=call(id,"WRITE_BEGIN",path,revision=revision).path("uploadId").asText();var offset=0L
        try {while(true){val bytes=input.readNBytes(RunnerWorkspace.CHUNK);if(bytes.isEmpty())break;onProgress(offset);require(offset+bytes.size<=limit) {"파일 크기 제한을 초과했습니다"};call(id,"WRITE_CHUNK",path,offset,java.util.Base64.getEncoder().encodeToString(bytes),uploadId=upload);offset+=bytes.size;onProgress(offset)};beforeCommit();call(id,"WRITE_COMMIT",path,uploadId=upload);Unit}
        catch(e:Exception){runCatching {call(id,"WRITE_ABORT",path,uploadId=upload)};throw e}
    }
    internal fun changeUnreserved(id:String,op:String,path:String,to:String="") {call(id,op,path,to=to)}
    fun change(id:String,op:String,path:String,to:String="")=manager.withRemoteFiles(id) {changeUnreserved(id,op,path,to);Unit}
}
