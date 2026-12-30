package local.servermanager

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import org.springframework.context.ConfigurableApplicationContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlin.io.path.*
import kotlin.test.*

/** A power failure or a full disk can leave single files empty. Only the server they belong to may be affected. */
class DamagedServerFilesTest {
    @TempDir lateinit var temp:Path
    private val managers=mutableListOf<ServerManager>()
    private val folders=mutableListOf<Path>()
    @AfterEach fun cleanup(){managers.forEach {runCatching {it.shutdown()}};folders.forEach {it.toFile().deleteRecursively()}}
    private fun manager()=ServerManager().also {managers.add(it)}
    private fun server(manager:ServerManager,name:String,port:Int)=(manager.create(CreateRequest(name,"21.1.252",port,512))["config"] as Instance).id.also {folders.add(manager.root.resolve(it))}

    @Test fun `a server with a damaged description is left alone while the others keep working`() {
        val first=manager();val good=server(first,"good",31971);val bad=UUID.randomUUID().toString()
        val folder=first.root.resolve(bad).createDirectories().also {folders.add(it)};folder.resolve("instance.json").writeText("")
        folder.resolve("server").createDirectory().resolve("world.dat").writeText("world")
        val restarted=manager()
        assertTrue(restarted.list().any {(it["config"] as Instance).id==good});assertEquals(setOf(bad),restarted.unreadableServers().keys)
        assertContains(restarted.unreadableServers().getValue(bad),"instance.json")
        assertFails {restarted.instance(bad)};assertEquals("",folder.resolve("instance.json").readText());assertEquals("world",folder.resolve("server/world.dat").readText())
        // Its address still exists; losing it would be the same as deleting the server.
        val network=GameNetwork(restarted);assertTrue(bad in network.ids())
    }

    @Test fun `damaged records of one server do not hide the list of servers`() {
        val manager=manager();val damaged=server(manager,"damaged",31972);val good=server(manager,"good",31973);val folder=manager.root.resolve(damaged)
        listOf("power-saving.json","power-saving-last-stop.json","auto-restart.json","auto-restart-attempts.json","snapshot-sync.json").forEach {folder.resolve(it).writeText("")}
        manager.serverDir(damaged).resolve("eula.txt").writeText("eula=\\u00")
        val desktop=DesktopLifecycle(manager,mock(ConfigurableApplicationContext::class.java));val power=PowerSaving(manager);val restart=AutoRestart(manager,desktop,mock(WebDavSync::class.java))
        try {
            repeat(3){assertEquals(setOf(damaged,good),manager.list().map {(it["config"] as Instance).id}.filter {it==damaged || it==good}.toSet())}
            power.tick()
            val view=manager.view(damaged)
            assertEquals("OFF",(view["powerSaving"] as PowerStatus).status);assertEquals("OFF",(view["autoRestart"] as AutoRestartStatus).status)
            assertContains((view["autoRestart"] as AutoRestartStatus).message!!,"손상");assertEquals(false,view["eulaAccepted"])
            assertEquals(true,view["backgroundSync"],"an unknown handoff must not look finished")
            val events=manager.runtime(damaged).events.filter {it.kind=="error"}.map {it.text}
            assertEquals(1,events.count {"무인 절전 설정 파일이 손상" in it},events.toString());assertEquals(1,events.count {"종료 복사본 전송 기록" in it},events.toString())
            assertTrue(manager.runtime(good).events.none {it.kind=="error"})
            // Saving the settings again repairs the file.
            restart.save(damaged,AutoRestartPolicy(true));assertNull(restart.status(damaged).message);assertTrue(restart.status(damaged).config.enabled)
        } finally {power.close();restart.close()}
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test fun `replacing a settings file keeps the old content when writing fails and keeps links and permissions`() {
        val file=temp.resolve("server.properties").also {it.writeText("level-name=my-world")};Files.setPosixFilePermissions(file,PosixFilePermissions.fromString("rw-r-----"))
        val link=temp.resolve("link").createDirectory().resolve("server.properties");Files.createSymbolicLink(link,file)
        assertFails {replaceFile(link) {it.write("level".toByteArray());throw java.io.IOException("No space left on device")}}
        assertEquals("level-name=my-world",file.readText());assertEquals(listOf("link","server.properties"),temp.listDirectoryEntries().map {it.name}.sorted())
        replaceFile(link) {it.write("level-name=other".toByteArray())}
        assertTrue(Files.isSymbolicLink(link));assertEquals("level-name=other",file.readText())
        assertEquals("rw-r-----",PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }
}
