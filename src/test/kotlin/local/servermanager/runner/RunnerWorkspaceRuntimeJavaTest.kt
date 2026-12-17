package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*

/** Version change through RunnerWorkspace RUNTIME_START with fake Java binaries and a fake offline Mojang catalog; no network, no game process. */
class RunnerWorkspaceRuntimeJavaTest {
    @TempDir lateinit var temp:Path
    private val mapper=jacksonObjectMapper()
    private fun fakeJava(name:String,major:Int):Path=temp.resolve("jdk/$name/bin/java").also {it.parent.createDirectories();it.writeText("#!/bin/sh\necho 'openjdk version \"$major.0.1\"' >&2\n");it.toFile().setExecutable(true)}
    private fun catalog(url:String):String=when {
        url==LauncherCatalog.MINECRAFT -> """{"versions":[{"id":"26.3","type":"release","url":"https://piston-meta.mojang.com/v1/26.3.json"},{"id":"1.21.2","type":"release","url":"https://piston-meta.mojang.com/v1/1.21.2.json"}]}"""
        url.endsWith("/26.3.json") -> """{"id":"26.3","javaVersion":{"majorVersion":25},"downloads":{"server":{"url":"https://piston-data.mojang.com/s.jar","sha1":"${"a".repeat(40)}","size":3}}}"""
        url.endsWith("/1.21.2.json") -> """{"id":"1.21.2","javaVersion":{"majorVersion":21},"downloads":{"server":{"url":"https://piston-data.mojang.com/s.jar","sha1":"${"a".repeat(40)}","size":3}}}"""
        else -> error("unexpected $url")
    }
    private val downloads=object:LauncherDownloads() {override fun file(url:String,target:Path,algorithm:String,expected:String,size:Long?){target.writeText("new jar")}}

    private class Fixture(val workspace:RunnerWorkspace,val server:Path,val chosen:MutableList<String>)
    private fun fixture(bundled:Path,installed:List<Path>):Fixture {
        val server=temp.resolve("server").createDirectories();server.resolve("server.jar").writeText("old jar");server.resolve("world").createDirectories().resolve("level.dat").writeText("world")
        val runtimes=JavaRuntimes(bundled,false,{installed},{p->val major=Regex("version \"(\\d+)").find(p.readText())!!.groupValues[1].toInt();JavaRuntime(p.toString(),major,"$major.0.1","Test")})
        val chosen=mutableListOf<String>()
        val workspace=RunnerWorkspace(server,temp.resolve("history"),temp,javaFor={instance,required->runtimes.select(required,instance.runnerJava).path.also {chosen+=it}},launcherDownloads=downloads,catalogFetch=::catalog){}
        return Fixture(workspace,server,chosen)
    }
    private fun change(f:Fixture,instance:Instance,target:RuntimeUpdate.Target):RuntimeUpdate.Status {
        var status=f.workspace.execute(WorkspaceRequest("RUNTIME_START",instance,data=mapper.writeValueAsString(target))) as RuntimeUpdate.Status
        val deadline=System.nanoTime()+20_000_000_000L
        while(status.state !in setOf("COMPLETE","FAILED")){check(System.nanoTime()<deadline){"timed out"};Thread.sleep(20);status=f.workspace.execute(WorkspaceRequest("RUNTIME_STATUS",instance)) as RuntimeUpdate.Status}
        return status
    }
    private fun instance(minecraft:String,runnerJava:String?=null)=Instance("fixture","Fixture",loader="Vanilla",minecraft=minecraft,loaderVersion=minecraft,port=25565,memoryMb=1024,javaPath="C:/manager/java.exe",runnerId="r",fileSyncEnabled=false,runnerJava=runnerJava)

    @Test fun `auto selection moves a Java 21 runner to an installed Java 25 for official 26_3`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val j21=fakeJava("j21",21);val j25=fakeJava("j25",25);val f=fixture(j21,listOf(j25))
        val status=change(f,instance("1.21.1"),RuntimeUpdate.Target("26.3","26.3"))
        assertEquals("COMPLETE",status.state,status.error);assertEquals(listOf(j25.toRealPath().toString()),f.chosen)
        assertEquals(25,mapper.readTree(f.server.resolve("server-manager-runtime.json").readText()).path("requiredJava").asInt())
        assertEquals("new jar",f.server.resolve("server.jar").readText());assertEquals("world",f.server.resolve("world/level.dat").readText())
    }
    @Test fun `explicit Java 21 override fails clearly for 26_3 and leaves the server untouched`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val j21=fakeJava("j21",21);val j25=fakeJava("j25",25);val f=fixture(j21,listOf(j25))
        val status=change(f,instance("1.21.1",runnerJava=j21.toRealPath().toString()),RuntimeUpdate.Target("26.3","26.3"))
        assertEquals("FAILED",status.state);assertTrue(status.error!!.contains("Java 21") && status.error!!.contains("Java 25"),status.error)
        assertEquals("old jar",f.server.resolve("server.jar").readText());assertFalse(f.server.resolve("server-manager-runtime.json").exists())
    }
    @Test fun `explicit compatible Java 25 is honoured`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val j21=fakeJava("j21",21);val j25=fakeJava("j25",25);val f=fixture(j21,listOf(j25))
        val status=change(f,instance("1.21.1",runnerJava=j25.toRealPath().toString()),RuntimeUpdate.Target("26.3","26.3"))
        assertEquals("COMPLETE",status.state,status.error);assertEquals(listOf(j25.toRealPath().toString()),f.chosen)
    }
    @Test fun `existing Java 21 server keeps using the bundled Java for a Java 21 target`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val j21=fakeJava("j21",21);val j25=fakeJava("j25",25);val f=fixture(j21,listOf(j25))
        val status=change(f,instance("1.21.1"),RuntimeUpdate.Target("1.21.2","1.21.2"))
        assertEquals("COMPLETE",status.state,status.error);assertEquals(listOf(j21.toRealPath().toString()),f.chosen)
    }
    @Test fun `auto selection with no Java 25 installed fails with an install hint`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val j21=fakeJava("j21",21);val f=fixture(j21,emptyList())
        val status=change(f,instance("1.21.1"),RuntimeUpdate.Target("26.3","26.3"))
        assertEquals("FAILED",status.state);assertTrue(status.error!!.contains("Java 25"),status.error);assertEquals("old jar",f.server.resolve("server.jar").readText())
    }
}
