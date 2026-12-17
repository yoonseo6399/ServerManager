package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.*
import kotlin.test.*

/** Offline fixtures: fake `java` shell scripts stand in for JDKs and for the Fabric installer; nothing is downloaded and no Minecraft process runs. */
class RunnerJavaFabricTest {
    @TempDir lateinit var temp:Path
    private val mapper=jacksonObjectMapper()
    private val serverJarContent="fabric vanilla server jar"
    private fun sha1(text:String)=MessageDigest.getInstance("SHA-1").digest(text.toByteArray()).joinToString("") {"%02x".format(it)}

    /** Answers `-version`; any other call is logged next to the script and acts as the Fabric installer. */
    private fun fakeJava(path:Path,major:Int):Path {
        path.parent.createDirectories();val log=path.resolveSibling("invocations.log")
        path.writeText("#!/bin/sh\nif [ \"\$1\" = \"-version\" ]; then echo 'openjdk version \"$major.0.1\"' >&2; exit 0; fi\necho \"\$@\" >> '$log'\nprintf '$serverJarContent' > server.jar\nprintf 'fabric launch' > fabric-server-launch.jar\n")
        path.toFile().setExecutable(true);return path
    }
    private fun invocations(java:Path)=java.resolveSibling("invocations.log").let {if(it.exists())it.readLines() else emptyList()}
    private fun probe(p:Path):JavaRuntime? {val major=Regex("version \"(\\d+)").find(p.readText())!!.groupValues[1].toInt();return JavaRuntime(p.toString(),major,"$major.0.1","Test")}

    private fun metadata(major:Int)="""{"javaVersion":{"majorVersion":$major},"downloads":{"server":{"url":"https://piston-data.mojang.com/s.jar","sha1":"${sha1(serverJarContent)}","size":${serverJarContent.length}}}}"""
    private fun fetch(url:String):String=when {
        url==LauncherCatalog.MINECRAFT -> """{"versions":[{"id":"26.3","type":"release","url":"https://piston-meta.mojang.com/v1/26.3.json"},{"id":"1.21.1","type":"release","url":"https://piston-meta.mojang.com/v1/1.21.1.json"},{"id":"1.18.2","type":"release","url":"https://piston-meta.mojang.com/v1/1.18.2.json"}]}"""
        url.endsWith("/26.3.json") -> """{"id":"26.3",${metadata(25).substring(1)}"""
        url.endsWith("/1.21.1.json") -> """{"id":"1.21.1",${metadata(21).substring(1)}"""
        url.endsWith("/1.18.2.json") -> """{"id":"1.18.2",${metadata(17).substring(1)}"""
        url=="https://meta.fabricmc.net/v2/versions/loader/26.3" -> """[{"loader":{"stable":true,"version":"0.17.0"}}]"""
        url=="https://meta.fabricmc.net/v2/versions/installer" -> """[{"stable":true,"url":"https://maven.fabricmc.net/net/fabricmc/fabric-installer/1.0.1/fabric-installer-1.0.1.jar"}]"""
        else -> error("unexpected $url")
    }
    private val downloaded=mutableListOf<String>()
    private val downloads=object:LauncherDownloads() {
        override fun text(url:String):String {check(url.endsWith(".jar.sha256"));return "b".repeat(64)+"  installer"}
        override fun file(url:String,target:Path,algorithm:String,expected:String,size:Long?){downloaded+="$algorithm $expected ${url.substringAfterLast('/')}";target.writeText("installer")}
    }
    private fun instance(loader:String,minecraft:String,version:String,runnerJava:String?=null)=Instance("fixture","Fixture",loader=loader,minecraft=minecraft,loaderVersion=version,port=25565,memoryMb=1024,javaPath="C:\\manager\\java.exe",runnerId="r",fileSyncEnabled=false,runnerJava=runnerJava)

    private fun fabricUpdate(bundled:Path,candidates:()->List<Path>,runnerJava:String?=null):Triple<RuntimeUpdate.Status,Path,Path> {
        val server=temp.resolve("server").createDirectories();server.resolve("server.jar").writeText("old server jar");server.resolve("fabric-server-launch.jar").writeText("old launch")
        server.resolve("world").createDirectories().resolve("level.dat").writeText("world sentinel")
        val runtimes=JavaRuntimes(bundled,false,candidates,::probe)
        val workspace=RunnerWorkspace(server,temp.resolve("history"),temp,javaFor={i,required->runtimes.select(required,i.runnerJava).path},launcherDownloads=downloads,catalogFetch=::fetch){}
        val before=instance("Fabric","1.21.1","0.16.10",runnerJava)
        var status=workspace.execute(WorkspaceRequest("RUNTIME_START",before,data=mapper.writeValueAsString(RuntimeUpdate.Target("26.3","0.17.0")))) as RuntimeUpdate.Status
        val deadline=System.nanoTime()+20_000_000_000L
        while(status.state !in setOf("COMPLETE","FAILED")){check(System.nanoTime()<deadline){"timed out"};Thread.sleep(20);status=workspace.execute(WorkspaceRequest("RUNTIME_STATUS",before)) as RuntimeUpdate.Status}
        return Triple(status,server,temp)
    }

    private fun assertFabricApplied(status:RuntimeUpdate.Status,server:Path) {
        assertEquals("COMPLETE",status.state,status.error)
        val marker=mapper.readTree(server.resolve("server-manager-runtime.json").readText())
        assertEquals(listOf("Fabric","26.3","0.17.0",25),listOf(marker.path("loader").asText(),marker.path("minecraft").asText(),marker.path("loaderVersion").asText(),marker.path("requiredJava").asInt()))
        assertEquals(serverJarContent,server.resolve("server.jar").readText());assertEquals(sha1(serverJarContent),sha1(server.resolve("server.jar").readText()))
        assertEquals("fabric launch",server.resolve("fabric-server-launch.jar").readText())
        val backup=Path.of(status.backup!!)
        assertEquals(FileInventory.digest(backup.resolve("before/server.jar")),MessageDigest.getInstance("SHA-256").digest("old server jar".toByteArray()).joinToString("") {"%02x".format(it)})
        assertEquals("old server jar",backup.resolve("before/server.jar").readText());assertEquals("old launch",backup.resolve("before/fabric-server-launch.jar").readText())
        assertEquals("COMPLETE",mapper.readTree(backup.resolve("transaction.json").readText()).path("state").asText())
        assertEquals("world sentinel",server.resolve("world/level.dat").readText());assertFalse(backup.resolve("before").toFile().walk().any {it.name=="level.dat"})
        assertEquals(listOf("SHA-256 ${"b".repeat(64)} fabric-installer-1.0.1.jar"),downloaded)
    }
    private fun assertInstallerArgs(java:Path) {
        val calls=invocations(java);assertEquals(1,calls.size,calls.toString())
        assertTrue(Regex("-jar .*/installer\\.jar server -mcversion 26\\.3 -loader 0\\.17\\.0 -downloadMinecraft").matches(calls.single()),calls.single())
    }

    @Test fun `Fabric 26_3 runtime start runs the installer with Java 25 on a POSIX runner whose bundled Java is 21`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val j21=fakeJava(temp.resolve("jdk/j21/bin/java"),21);val j25=fakeJava(temp.resolve("jdk/j25/bin/java"),25)
        val (status,server,_)=fabricUpdate(j21,{listOf(j25)})
        assertFabricApplied(status,server);assertInstallerArgs(j25.toRealPath());assertEquals(emptyList(),invocations(j21))
    }
    @Test fun `Fabric 26_3 runtime start finds Java 25 under a Windows-style Program Files path with spaces`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val programFiles=temp.resolve("Program Files")
        val runnerJava=fakeJava(programFiles.resolve("Server Manager Runner/runtime/bin/java.exe"),21)
        fakeJava(programFiles.resolve("Microsoft/jdk-17.0.9.8-hotspot/bin/java.exe"),17);fakeJava(programFiles.resolve("Java/jdk-21.0.2/bin/java.exe"),21)
        val j25=fakeJava(programFiles.resolve("Eclipse Adoptium/jdk-25.0.1.8-hotspot/bin/java.exe"),25)
        val discover={JavaRuntimes.defaultCandidates(true,mapOf("ProgramFiles" to programFiles.toString()),temp.toString())}
        assertEquals(1,discover().count {it.toString().contains("Eclipse Adoptium")})
        val (status,server,_)=fabricUpdate(runnerJava,discover)
        assertFabricApplied(status,server);assertInstallerArgs(j25.toRealPath());assertTrue(invocations(runnerJava).isEmpty())
    }
    @Test fun `Fabric 26_3 with an explicit Java 21 override fails before any file changes`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val j21=fakeJava(temp.resolve("jdk/j21/bin/java"),21);val j25=fakeJava(temp.resolve("jdk/j25/bin/java"),25)
        val (status,server,_)=fabricUpdate(j21,{listOf(j25)},runnerJava=j21.toRealPath().toString())
        assertEquals("FAILED",status.state);assertTrue(status.error!!.contains("Java 21") && status.error!!.contains("Java 25"),status.error)
        assertEquals("old server jar",server.resolve("server.jar").readText());assertFalse(server.resolve("server-manager-runtime.json").exists());assertEquals("world sentinel",server.resolve("world/level.dat").readText())
        assertTrue(invocations(j21).isEmpty() && invocations(j25).isEmpty())
    }

    @Test fun `new server installation picks Java 17 21 or 25 from the official target like game start`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val j21=fakeJava(temp.resolve("jdk/j21/bin/java"),21);val j17=fakeJava(temp.resolve("jdk/j17/bin/java"),17);val j25=fakeJava(temp.resolve("jdk/j25/bin/java"),25)
        val runtimes=JavaRuntimes(j21,false,{listOf(j17,j25)},::probe);val catalog=LauncherCatalog(temp.resolve("catalog"),::fetch)
        fun pick(minecraft:String,runnerJava:String?=null)=runtimes.forInstall(catalog,instance("Vanilla",minecraft,minecraft,runnerJava)).path
        assertEquals(j21.toRealPath().toString(),pick("1.18.2"),"Java 17 target keeps the bundled Java, as before")
        assertEquals(j21.toRealPath().toString(),pick("1.21.1"))
        assertEquals(j25.toRealPath().toString(),pick("26.3"))
        assertEquals(j25.toRealPath().toString(),pick("1.21.1",j25.toRealPath().toString()))
        assertEquals(j17.toRealPath().toString(),pick("1.18.2",j17.toRealPath().toString()))
        val failure=assertFailsWith<IllegalArgumentException>{pick("26.3",j21.toRealPath().toString())};assertTrue(failure.message!!.contains("Java 21") && failure.message!!.contains("Java 25"),failure.message)
        val only17=JavaRuntimes(j17,false,{emptyList()},::probe)
        assertEquals(17,only17.forInstall(catalog,instance("Vanilla","1.18.2","1.18.2")).major);assertFailsWith<IllegalStateException>{only17.forInstall(catalog,instance("Vanilla","1.21.1","1.21.1"))}
    }
    @Test fun `Java installed after the last scan is found without waiting for the rescan interval`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val j21=fakeJava(temp.resolve("jdk/j21/bin/java"),21);val j25=temp.resolve("jdk/j25/bin/java");val found=mutableListOf<Path>()
        val runtimes=JavaRuntimes(j21,false,{found.toList()},::probe)
        assertFailsWith<IllegalStateException>{runtimes.select(25,null)}
        found.add(fakeJava(j25,25));assertEquals(25,runtimes.select(25,null).major)
    }
}
