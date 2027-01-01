package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.EnabledOnOs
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
    private fun sh(vararg command:String) {val p=ProcessBuilder(*command).redirectErrorStream(true).start();val said=p.inputStream.bufferedReader().readText();assertEquals(0,p.waitFor(),said)}
    private fun flags(path:Path)=ProcessBuilder("/usr/bin/stat","-f","%Sf",path.toString()).start().inputStream.bufferedReader().readText().trim()
    private fun world():Path {val source=temp.resolve("server").createDirectory();source.resolve("mods").createDirectory().resolve("a.jar").writeText("mod");source.resolve("world.dat").writeText("world");return source}

    @EnabledOnOs(OS.MAC)
    @Test fun `a file locked in the Finder neither blocks the server nor loses its lock`() {
        val source=world();val locked=listOf(source.resolve("world.dat"),source.resolve("mods/a.jar"));locked.forEach {sh("/usr/bin/chflags","uchg",it.toString())}
        try {
            for(cloned in listOf(true,false)) {
                val root=temp.resolve("copies-$cloned");val copies=StoppedSnapshots(root,cloneEnabled=cloned)
                copies.remove(copies.capture(source,"run",null,null))
                assertTrue(copies.list().isEmpty());assertTrue(root.listDirectoryEntries().isEmpty(),"nothing of the copy may stay behind")
                copies.remove(copies.capture(source,"next",null,null));assertTrue(root.listDirectoryEntries().isEmpty())
            }
            locked.forEach {assertEquals("uchg",flags(it),"the lock of the original belongs to its owner")};assertEquals("world",source.resolve("world.dat").readText())
        } finally {sh("/usr/bin/chflags","-R","nouchg",temp.toString())}
    }
    @DisabledOnOs(OS.WINDOWS)
    @Test fun `folders without write permission are removed with their copy`() {
        val source=world();val mods=source.resolve("mods");mods.setPosixFilePermissions(java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            val root=temp.resolve("copies");val copies=StoppedSnapshots(root);val copy=copies.capture(source,"run",null,null)
            copy.path.resolve("server/mods").setPosixFilePermissions(java.nio.file.attribute.PosixFilePermissions.fromString("---------"))
            copies.remove(copy);assertTrue(copies.list().isEmpty());assertTrue(root.listDirectoryEntries().isEmpty())
            assertEquals("r-xr-xr-x",java.nio.file.attribute.PosixFilePermissions.toString(mods.getPosixFilePermissions()))
        } finally {mods.setPosixFilePermissions(java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))}
    }
    @EnabledOnOs(OS.MAC)
    @Test fun `a deletion that stops half way is no copy to send and is finished later`() {
        val source=world();val root=temp.resolve("copies");val copies=StoppedSnapshots(root);val copy=copies.capture(source,"run",null,null)
        copy.path.resolve("upload.pending").writeText("receipt");sh("/bin/chmod","+a","everyone deny delete_child,delete",copy.path.resolve("server/mods").toString())
        copies.remove(copy)
        assertTrue(copies.list().isEmpty(),"only a whole copy may be sent or block its server");assertTrue(copies.incomplete().isEmpty())
        val rest=root.listDirectoryEntries().single();assertTrue(StoppedSnapshots.removing(rest));assertEquals(listOf(rest),copies.unfinished())
        sh("/bin/chmod","-R","-N",rest.toString())
        val next=copies.capture(source,"run-2",null,null);assertEquals(listOf(next.path),root.listDirectoryEntries())
    }
    @DisabledOnOs(OS.WINDOWS)
    @Test fun `a copy that cannot be taken away stays whole`() {
        val source=world();val root=temp.resolve("copies");val copies=StoppedSnapshots(root);val copy=copies.capture(source,"run",null,null)
        root.setPosixFilePermissions(java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"))
        try {assertFailsWith<java.io.IOException> {copies.remove(copy)}} finally {root.setPosixFilePermissions(java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))}
        assertEquals(listOf(copy.ready),copies.list().map {it.ready});assertEquals("mod",copy.path.resolve("server/mods/a.jar").readText())
        copies.remove(copy);assertTrue(root.listDirectoryEntries().isEmpty())
    }
    @Test fun `the rest of a deletion does not hold back turning the sync off`() {
        val source=world();val root=temp.resolve("copies");val copies=StoppedSnapshots(root)
        val rest=root.resolve(".removing-0000000000000000001-11111111-1111-4111-8111-111111111111").createDirectories();rest.resolve("upload.pending").writeText("receipt")
        assertNull(copies.preserveForSyncOff());assertFalse(rest.exists())
        val copy=copies.capture(source,"run",null,null);rest.createDirectories().resolve("upload.pending").writeText("receipt")
        val kept=copies.preserveForSyncOff()!!;assertEquals(listOf(copy.path.name),kept.listDirectoryEntries().map {it.name})
    }
    @Test fun `only copies without a description count as half deleted`() {
        val root=temp.resolve("copies");val copies=StoppedSnapshots(root);val whole=copies.capture(world(),"run",null,null)
        assertTrue(copies.incomplete().isEmpty());assertFails {copies.removeReceived(whole.path)};assertTrue(whole.path.resolve("ready.json").exists())
        whole.path.resolve("ready.json").deleteExisting();assertEquals(listOf(whole.path),copies.incomplete())
        assertFailsWith<IllegalStateException> {copies.list()};assertEquals("world",whole.path.resolve("server/world.dat").readText())
        copies.removeReceived(whole.path);assertTrue(copies.list().isEmpty())
    }
}
