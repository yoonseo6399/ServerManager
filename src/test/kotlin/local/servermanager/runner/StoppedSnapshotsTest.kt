package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*

class StoppedSnapshotsTest {
    @TempDir lateinit var temp:Path
    @DisabledOnOs(OS.WINDOWS)
    @Test fun `an interrupted copy is cleared before the next one without touching files outside of it`() {
        val source=temp.resolve("server").createDirectory();source.resolve("world.dat").writeText("world")
        val outside=temp.resolve("outside").createDirectory();outside.resolve("precious.txt").writeText("keep")
        val root=temp.resolve("copies");val cut=root.resolve(".capturing-1").createDirectories()
        cut.resolve("server").createDirectory().resolve("half.dat").writeText("half");Files.createSymbolicLink(cut.resolve("server/link"),outside)
        val copy=StoppedSnapshots(root).capture(source,"run",null,null)
        assertFalse(cut.exists(),"the unfinished copy keeps as much space as the server");assertEquals(listOf(copy.path),root.listDirectoryEntries())
        assertEquals("world",copy.path.resolve("server/world.dat").readText());assertEquals("keep",outside.resolve("precious.txt").readText())
    }
    @Test fun `a damaged description names its copy and keeps it`() {
        val source=temp.resolve("server").createDirectory();source.resolve("world.dat").writeText("world");val copies=StoppedSnapshots(temp.resolve("copies"))
        val copy=copies.capture(source,"run",null,null);copy.path.resolve("ready.json").writeText("")
        val failure=assertFailsWith<IllegalStateException> {copies.list()}
        assertContains(failure.message!!,copy.path.name);assertEquals("world",copy.path.resolve("server/world.dat").readText())
    }
}
