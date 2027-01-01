package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlin.io.path.*
import kotlin.test.*

@DisabledOnOs(OS.WINDOWS)
class FolderDeletionTest {
    @TempDir lateinit var temp:Path
    private fun outside()=temp.resolve("outside").createDirectory().also {it.resolve("precious.txt").writeText("keep")}

    @Test fun `links inside and the folder itself being a link leave their targets alone`() {
        val outside=outside();val folder=temp.resolve("folder").createDirectory();folder.resolve("a/b").createDirectories().resolve("c.txt").writeText("x")
        Files.createSymbolicLink(folder.resolve("a/link"),outside);Files.createSymbolicLink(folder.resolve("broken"),temp.resolve("nowhere"))
        assertTrue(folder.deleteTree());assertFalse(folder.exists())
        val link=Files.createSymbolicLink(temp.resolve("link"),outside);assertTrue(link.deleteTree());assertFalse(Files.isSymbolicLink(link))
        assertEquals("keep",outside.resolve("precious.txt").readText());assertTrue(temp.resolve("nowhere").deleteTree(),"nothing to delete is no failure")
    }
    @Test fun `one folder that cannot be opened does not keep the rest`() {
        val folder=temp.resolve("folder").createDirectory();val closed=folder.resolve("m-closed").createDirectory();closed.resolve("inside.txt").writeText("x")
        folder.resolve("a.txt").writeText("a");folder.resolve("z").createDirectory().resolve("z.txt").writeText("z")
        closed.setPosixFilePermissions(PosixFilePermissions.fromString("---------"))
        try {assertFalse(folder.deleteTree(),"something is left");assertEquals(listOf(closed),folder.listDirectoryEntries())}
        finally {closed.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))}
        assertTrue(folder.deleteTree());assertFalse(folder.exists())
    }
    @Test fun `discarding a stored pack does not delete what a link in it points to`() {
        val manager=ServerManager();val outside=outside();val token=UUID.randomUUID().toString()
        val packs=MrpackImporter(manager,ModrinthCatalog());val stored=manager.root.resolve("imports/$token").createDirectories()
        try {
            stored.resolve("pack.mrpack").writeText("pack");Files.createSymbolicLink(stored.resolve("linked"),outside)
            assertTrue(packs.discard(token));assertFalse(stored.exists());assertEquals("keep",outside.resolve("precious.txt").readText())
        } finally {packs.shutdown();manager.shutdown();stored.deleteTree()}
    }
}
