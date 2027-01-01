package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.*
import java.util.Base64
import kotlin.io.path.*
import kotlin.test.*

class RunnerWorkspaceTest {
    @TempDir lateinit var temp:Path
    private val config=Instance("instance","test",loaderVersion="21.1.249",port=25565,memoryMb=512,javaPath="java",runnerId="runner",fileSyncEnabled=false)
    @Test fun `log searches are read-only while running and runtime start refuses a running game`() {
        val base=temp.resolve("server").createDirectory();temp.resolve("console.log").writeText("needle\n")
        var writes=0;val service=RunnerWorkspace(base,temp.resolve("history"),temp,beforeMutation={writes++}){error("game is running")}
        val mapper=jacksonObjectMapper();val start=service.execute(WorkspaceRequest("LOG_SEARCH_START",config,data=mapper.writeValueAsString(LogSearch.Request("console.log","needle")))) as LogSearch.View
        val deadline=System.nanoTime()+5_000_000_000L
        while(true){val view=service.execute(WorkspaceRequest("LOG_SEARCH_VIEW",config,uploadId=start.id)) as LogSearch.View;if(view.state=="COMPLETE"){assertEquals(1L,view.matches);break};check(System.nanoTime()<deadline);Thread.sleep(5)}
        service.execute(WorkspaceRequest("LOG_SEARCH_CANCEL",config,uploadId=start.id));assertEquals(0,writes)
        assertFailsWith<IllegalStateException>{service.execute(WorkspaceRequest("RUNTIME_START",config,data="{}"))};assertEquals(0,writes)
    }
    @Test fun `file access never follows a link out of the server`() {
        val base=temp.resolve("server").createDirectory();val outside=temp.resolve("private.txt").also {it.writeText("secret")};Files.createSymbolicLink(base.resolve("link"),outside)
        val service=RunnerWorkspace(base,temp.resolve("history")){}
        fun call(op:String,path:String="")=service.execute(WorkspaceRequest(op,config,path))
        val list=jacksonObjectMapper().valueToTree<com.fasterxml.jackson.databind.JsonNode>(call("LIST"));assertEquals(0,list.path("entries").size())
        for(path in listOf("link","link/other"))assertFails {call("STAT",path)}
        assertFails {call("DELETE","")};assertTrue(base.isDirectory());assertEquals("secret",outside.readText())
    }
    @Test fun `file access is rooted blocks traversal and refuses mutation while running`() {
        val base=temp.resolve("server").createDirectory();val outside=temp.resolve("private.txt").also {it.writeText("secret")}
        var running=false;val service=RunnerWorkspace(base,temp.resolve("history")){check(!running)}
        fun call(op:String,path:String="")=service.execute(WorkspaceRequest(op,config,path))
        val list=jacksonObjectMapper().valueToTree<com.fasterxml.jackson.databind.JsonNode>(call("LIST"));assertEquals(0,list.path("entries").size())
        for(path in listOf("../private.txt","/private.txt","a/../../private.txt"))assertFails {call("STAT",path)}
        call("MKDIR","config");assertTrue(base.resolve("config").isDirectory());running=true
        assertFailsWith<IllegalStateException>{call("DELETE","config")};assertFailsWith<IllegalStateException>{call("WRITE_BEGIN","other.txt")};running=false
        assertFails {call("DELETE","")};assertTrue(base.isDirectory());assertEquals("secret",outside.readText())
    }
    @Test fun `streaming edits use exact offsets revisions and preserve originals in local history`() {
        val base=temp.resolve("server").createDirectory();val file=base.resolve("server.properties").also {it.writeText("original")};val history=temp.resolve("history")
        val service=RunnerWorkspace(base,history){}
        fun call(op:String,path:String="server.properties",offset:Long=0,data:String?=null,revision:String?=null,uploadId:String?=null)=jacksonObjectMapper().valueToTree<com.fasterxml.jackson.databind.JsonNode>(service.execute(WorkspaceRequest(op,config,path,offset=offset,data=data,revision=revision,uploadId=uploadId)))
        val hash=FileInventory.digest(file);val upload=call("WRITE_BEGIN",revision=hash).path("uploadId").asText();assertTrue(service.busy())
        assertFails {call("WRITE_CHUNK",offset=1,data=Base64.getEncoder().encodeToString("new".toByteArray()),uploadId=upload)}
        call("WRITE_CHUNK",data=Base64.getEncoder().encodeToString("new".toByteArray()),uploadId=upload);file.writeText("external change")
        assertFailsWith<IllegalStateException>{call("WRITE_COMMIT",uploadId=upload)};assertEquals("external change",file.readText());call("WRITE_ABORT",uploadId=upload);assertFalse(service.busy())
        val replacement=call("WRITE_BEGIN").path("uploadId").asText();call("WRITE_CHUNK",data=Base64.getEncoder().encodeToString("replacement".toByteArray()),uploadId=replacement);call("WRITE_COMMIT",uploadId=replacement)
        assertEquals("replacement",file.readText());assertEquals("external change",history.listDirectoryEntries().single().readText())
        call("DELETE");assertFalse(file.exists());assertEquals(2,history.listDirectoryEntries().size)
    }
    @Test fun `interrupted replacement restores saved original and completed replacement is retained`() {
        for(completed in listOf(false,true)) {
            val root=temp.resolve(if(completed)"completed" else "interrupted").createDirectory();val base=root.resolve("server").createDirectory();val history=root.resolve("history").createDirectory();val original=history.resolve("saved-old.txt").also {it.writeText("old")};val target=base.resolve("test.txt");val temporary=history.resolve(".remote-upload-test.tmp")
            if(completed)target.writeText("new") else temporary.writeText("new")
            val sha=java.security.MessageDigest.getInstance("SHA-256").digest("new".toByteArray()).joinToString(""){"%02x".format(it)}
            history.resolve(".write-test.json").writeText(jacksonObjectMapper().writeValueAsString(mapOf("path" to "test.txt","temporary" to temporary.name,"backup" to original.name,"size" to 3,"sha256" to sha)))
            RunnerWorkspace(base,history){}.recover();assertEquals(if(completed)"new" else "old",target.readText());assertFalse(temporary.exists());assertTrue(history.listDirectoryEntries(".write-*.json").isEmpty())
        }
    }
    @Test fun `an upload that keeps moving does not expire however long it takes`() {
        val base=temp.resolve("server").createDirectory();val service=RunnerWorkspace(base,temp.resolve("history")){};val mapper=jacksonObjectMapper()
        fun call(op:String,offset:Long=0,data:String?=null,uploadId:String?=null)=mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(service.execute(WorkspaceRequest(op,config,"world.zip",offset=offset,data=data?.let {Base64.getEncoder().encodeToString(it.toByteArray())},uploadId=uploadId)))
        val id=call("WRITE_BEGIN").path("uploadId").asText()
        val upload=RunnerWorkspace::class.java.getDeclaredField("uploads").also {it.isAccessible=true}.let {(it.get(service) as Map<*,*>)[id]!!}
        val time=upload.javaClass.getDeclaredField("at").also {it.isAccessible=true}
        fun age(minutes:Long)=time.set(upload,time.get(upload) as Long-minutes*60_000)
        // Three pieces, each ten minutes after the one before: half an hour in total.
        listOf("one","two","six").forEachIndexed {i,piece->age(10);call("WRITE_CHUNK",i*3L,piece,id)}
        assertTrue(service.busy());call("WRITE_COMMIT",uploadId=id);assertEquals("onetwosix",base.resolve("world.zip").readText())
        val stalled=call("WRITE_BEGIN").path("uploadId").asText()
        RunnerWorkspace::class.java.getDeclaredField("uploads").also {it.isAccessible=true}.let {(it.get(service) as Map<*,*>)[stalled]!!}.let {time.set(it,System.currentTimeMillis()-16*60_000)}
        assertFalse(service.busy());assertFailsWith<IllegalStateException> {call("WRITE_CHUNK",0,"late",stalled)}
        assertTrue(temp.resolve("history").listDirectoryEntries(".remote-upload-*").isEmpty(),"an abandoned upload keeps no space")
    }
    @Test fun `data of uploads from before a restart is removed and running ones are kept`() {
        val base=temp.resolve("server").createDirectory();val history=temp.resolve("history").createDirectory()
        val left=history.resolve(".remote-upload-1.tmp").also {it.writeText("half of a file")};val saved=history.resolve("saved-1-mod.jar").also {it.writeText("earlier version")}
        val service=RunnerWorkspace(base,history){};fun call(op:String,path:String="a.txt",data:String?=null,uploadId:String?=null)=service.execute(WorkspaceRequest(op,config,path,data=data,uploadId=uploadId))
        val id=(call("WRITE_BEGIN") as Map<*,*>)["uploadId"] as String
        assertFalse(left.exists());assertEquals("earlier version",saved.readText())
        call("MKDIR","config");call("WRITE_CHUNK",data=Base64.getEncoder().encodeToString("new".toByteArray()),uploadId=id);call("WRITE_COMMIT",uploadId=id)
        assertEquals("new",base.resolve("a.txt").readText())
    }
    @Test fun `looking at the files is enough to remove them unless an interrupted write still needs its data`() {
        val base=temp.resolve("server").createDirectory();val history=temp.resolve("history").createDirectory()
        val left=history.resolve(".remote-upload-1.tmp").also {it.writeText("half of a file")};val journal=history.resolve(".write-1.json").also {it.writeText("{}")}
        fun list()=RunnerWorkspace(base,history){error("The game is running")}.execute(WorkspaceRequest("LIST",config,""))
        list();assertTrue(left.exists())
        journal.deleteExisting();list();assertFalse(left.exists())
    }
}
