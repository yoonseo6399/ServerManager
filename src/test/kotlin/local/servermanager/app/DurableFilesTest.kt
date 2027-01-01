package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlin.io.path.*
import kotlin.test.*

class DurableFilesTest {
    @TempDir lateinit var temp:Path
    @Test fun `the old file stays when the new one cannot be finished`() {
        val file=temp.resolve("state.json").also {it.writeText("old")}
        assertFailsWith<NoSuchFileException> {replaceDurably(temp.resolve("never written"),file)};assertEquals("old",file.readText())
        val next=temp.resolve("next").also {it.writeText("new")};replaceDurably(next,file)
        assertEquals("new",file.readText());assertFalse(next.exists());atomicText(file,"third");assertEquals("third",file.readText())
        assertEquals(listOf("state.json"),temp.listDirectoryEntries().map {it.name})
    }
    @Test @DisabledOnOs(OS.WINDOWS) fun `write protected copies are flushed and a missing one is an error`() {
        val files=(1..40).map {temp.resolve("f$it").also {f->f.writeText("$it")}}
        Files.setPosixFilePermissions(files[3],PosixFilePermissions.fromString("r--r--r--"))
        flushFiles(files);flushFiles(emptyList())
        assertFailsWith<NoSuchFileException> {flushFiles(files+temp.resolve("missing"))}
        // Saving a server file that may only be read works as before.
        replaceFile(files[3]) {it.write("new".toByteArray())};assertEquals("new",files[3].readText());assertFalse(Files.getPosixFilePermissions(files[3]).any {it.name.endsWith("WRITE")})
    }
    @Test fun `a thread that was told to stop still writes its records whole`() {
        // Closing the program interrupts its workers. What they note about the work that was cut off must not get lost.
        val file=temp.resolve("job.json").also {it.writeText("old")};val copies=(1..40).map {temp.resolve("c$it").also {c->c.writeText("$it")}}
        try {
            Thread.currentThread().interrupt();atomicText(file,"interrupted");assertTrue(Thread.currentThread().isInterrupted)
            flushFiles(copies);assertTrue(Thread.currentThread().isInterrupted)
        } finally {Thread.interrupted()}
        assertEquals("interrupted",file.readText())
    }
    @Test fun `a damaged record of a registered folder never leads to another folder`() {
        val id=UUID.randomUUID().toString();val folders=RunnerFolders(temp);val own=temp.resolve("instances/$id").createDirectories()
        assertEquals(own.resolve("server"),folders.directory(id));assertTrue(folders.worldFree(id))
        for(text in listOf("","\u0000\u0000","initial=true\n","path=\n")) {
            own.resolve("server-folder.properties").writeText(text)
            assertContains(assertFailsWith<IllegalArgumentException> {folders.directory(id)}.message!!,"손상")
        }
    }
    @Test fun `a world is free only while nobody holds it`() {
        val id=UUID.randomUUID().toString();val folders=RunnerFolders(temp);val world=temp.resolve("instances/$id/server/other").createDirectories()
        world.resolveSibling("server.properties").writeText("level-name=other\n");assertTrue(folders.worldFree(id))
        val lock=world.resolve("session.lock").also {it.writeText("x")};assertTrue(folders.worldFree(id))
        java.nio.channels.FileChannel.open(lock,java.nio.file.StandardOpenOption.WRITE).use {channel->channel.lock().use {assertFalse(folders.worldFree(id))}}
        assertTrue(folders.worldFree(id))
    }
}
