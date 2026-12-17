package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.*
import kotlin.test.*

class PlaygroundOfficialReproTest {
 @TempDir lateinit var root:Path

 @Test fun runUpgrade() {
  assumeTrue(System.getenv("RUN_PLAYGROUND_OFFICIAL_TEST")=="true")
  val server=root.resolve("Playground test").createDirectories()
  val previous=server.resolve("server.jar").also{it.writeText("old-runtime-sentinel")}
  val oldDigest=FileInventory.digest(previous)
  val protected=mapOf("world/level.dat" to "world-sentinel", "mods/inventory-fixture.txt" to "mod-sentinel", "config/fixture.txt" to "config-sentinel")
  protected.forEach { (name,value)-> server.resolve(name).also {it.parent.createDirectories();it.writeText(value)} }
  val before=Instance("playground-fixture","Playground isolated",loader="Fabric",minecraft="1.21.11",loaderVersion="0.19.3",port=25565,memoryMb=1024,
      javaPath="/manager/remote-path-not-valid",runnerId="fixture",fileSyncEnabled=false)
  val expected=System.getenv("PLAY_EXPECT") ?: error("Missing PLAY_EXPECT")
  val bundled=Path.of(System.getProperty("java.home"),"bin","java")
  check(System.getProperty("java.specification.version")=="21")
  val java25=Path.of(System.getenv("PLAY_REAL_JAVA25") ?: error("Missing JRE25"))
  val runtimes=JavaRuntimes(bundled,false,{listOf(java25)})
  val workspace=RunnerWorkspace(server,root.resolve("history"),root,javaFor={instance,required->runtimes.select(required,instance.runnerJava).path}){}
  val mapper=jacksonObjectMapper()
  val target=RuntimeUpdate.Target("26.3","0.20.1")
  val first=workspace.execute(WorkspaceRequest("RUNTIME_START",before,data=mapper.writeValueAsString(target))) as RuntimeUpdate.Status
  var state=first
  val deadline=System.nanoTime()+190_000_000_000L
  while(state.state !in setOf("FAILED","COMPLETE")) {
   check(System.nanoTime()<deadline){"timed out at "+state}
   Thread.sleep(150);state=workspace.execute(WorkspaceRequest("RUNTIME_STATUS",before)) as RuntimeUpdate.Status
  }
  println("REPRO_FINAL expected=$expected observed=${state.state} backup=${state.backup!=null}")
  state.logs.forEach{println("REPRO_STEP "+it)}
  println("REPRO_DETAIL "+state.error)
  assertEquals(expected,state.state,state.error)
  protected.forEach{(name,value)-> assertEquals(value,server.resolve(name).readText(),name)}
  if(expected=="FAILED"){
   assertEquals(oldDigest,FileInventory.digest(previous))
   assertNull(state.backup);assertTrue(state.error.orEmpty().contains("Java 25"),state.error)
   assertTrue(state.logs.none{it.contains("검증한 실행 파일을 반영")})
   println("REPRO_ASSERT old-runtime and protected data unchanged; fail-before-replacement")
  } else {
   val backup=Path.of(requireNotNull(state.backup))
   assertEquals(oldDigest,FileInventory.digest(backup.resolve("before/server.jar")))
   assertEquals("COMPLETE",mapper.readTree(backup.resolve("transaction.json").readText()).path("state").asText())
   val digest=MessageDigest.getInstance("SHA-1")
   previous.inputStream().use{input->val buf=ByteArray(65536);while(true){val n=input.read(buf);if(n<0)break;digest.update(buf,0,n)}}
   assertEquals("33680f5f2ac32864d6d7cf5e56a705fdb3e05f4c",digest.digest().joinToString(""){"%02x".format(it)})
   assertTrue(server.resolve("fabric-server-launch.jar").isRegularFile())
   assertEquals(25,Launchers.requiredJava(before.copy(minecraft="26.3",loaderVersion="0.20.1"),server))
   println("REPRO_ASSERT real Minecraft server hash verified; old runtime backed up; protected data unchanged")
  }
 }
}
