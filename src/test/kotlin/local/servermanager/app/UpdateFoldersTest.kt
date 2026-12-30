package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*

/** Old packages go, but never one that the supervisor, a rollback or a running program may still need. */
class UpdateFoldersTest {
    @TempDir lateinit var home:Path
    private val updates by lazy {home.resolve("updates").createDirectories()}
    private fun install(vararg versions:String)=versions.forEach {version->
        val folder=updates.resolve(version).createDirectories()
        folder.resolve("server-manager-$version.jar").writeText("package");folder.resolve("update.properties").writeText("version=$version");folder.resolve("update.sig").writeText("signature")
    }
    private fun left()=updates.listDirectoryEntries().filter {it.isDirectory(java.nio.file.LinkOption.NOFOLLOW_LINKS)}.map {it.name}.sorted()

    @Test fun `only versions nobody can start any more are removed`() {
        install("0.5.0","0.6.0","0.7.0-beta.9","0.7.0-beta.10","0.7.0-beta.55","0.7.0-beta.56","0.7.0-beta.58","0.7.0-beta.59","0.7.0-beta.60","0.7.0-beta.61")
        updates.resolve("active.txt").writeText("0.7.0-beta.56\n");updates.resolve("previous.txt").writeText("0.7.0-beta.9")
        updates.resolve("pending.txt").writeText("0.6.0");updates.resolve("rollback-approved.txt").writeText("0.6.0")
        val removed=UpdateFolders.tidy(home,setOf("0.7.0-beta.55"),newest=2){emptyList()}
        // beta.10 is older than beta.55: versions are compared as numbers, not as text.
        assertEquals(setOf("0.5.0","0.7.0-beta.10","0.7.0-beta.58","0.7.0-beta.59"),removed.toSet())
        assertEquals(listOf("0.6.0","0.7.0-beta.55","0.7.0-beta.56","0.7.0-beta.60","0.7.0-beta.61","0.7.0-beta.9"),left())
        assertEquals("0.7.0-beta.56\n",updates.resolve("active.txt").readText());assertEquals("package",updates.resolve("0.7.0-beta.56/server-manager-0.7.0-beta.56.jar").readText())
    }
    @Test fun `both versions of an unconfirmed change stay`() {
        install("0.6.0","0.6.1","0.6.2","0.7.0","0.7.1")
        updates.resolve("activation.json").writeText(jacksonObjectMapper().writeValueAsString(ActivationGuard.Pending(UpdateComponents.RUNNER_CONTROL,"0.6.1","0.6.2",1,1,1)))
        UpdateFolders.tidy(home,emptySet(),newest=1){emptyList()}
        assertEquals(listOf("0.6.1","0.6.2","0.7.1"),left())
    }
    @Test fun `a program that still runs from an old package keeps it`() {
        install("0.6.0","0.6.1","0.6.10","0.7.0")
        val host="java -jar "+listOf(home.toString(),"updates","0.6.1","server-manager-0.6.1.jar").joinToString(File.separator)+" --game-host"
        assertEquals(setOf("0.6.0","0.6.10"),UpdateFolders.tidy(home,emptySet(),newest=1){listOf("",host)}.toSet())
        assertEquals(listOf("0.6.1","0.7.0"),left())
    }
    @Test fun `nothing is removed while the versions in use cannot be read`() {
        install("0.6.0","0.6.1","0.7.0");updates.resolve("previous.txt").createDirectory()
        assertFails {UpdateFolders.tidy(home,emptySet(),newest=1){emptyList()}}
        assertEquals(listOf("0.6.0","0.6.1","0.7.0"),left()-"previous.txt")
    }
    @Test @DisabledOnOs(OS.WINDOWS) fun `folders that hold anything else and linked folders are left alone`() {
        install("0.6.0","0.6.1","0.7.0");updates.resolve("0.6.0/notes.txt").writeText("kept by a person")
        val outside=home.resolve("outside").createDirectory();outside.resolve("precious.jar").writeText("keep");Files.createSymbolicLink(updates.resolve("0.5.0"),outside)
        updates.resolve("backup-0.5.1").createDirectory();updates.resolve("progress.log").writeText("log")
        assertEquals(listOf("0.6.1"),UpdateFolders.tidy(home,emptySet(),newest=1){emptyList()})
        assertEquals("kept by a person",updates.resolve("0.6.0/notes.txt").readText());assertEquals("keep",outside.resolve("precious.jar").readText())
        assertTrue(updates.resolve("backup-0.5.1").exists());assertTrue(updates.resolve("progress.log").exists())
    }
    @Test fun `downloads that were cut off are cleared even from a version that stays`() {
        install("0.6.0","0.7.0");updates.resolve("active.txt").writeText("0.7.0")
        updates.resolve("0.7.0/.download-123.part").writeText("half");updates.resolve("0.7.0/download-9.part").writeText("half");updates.resolve("0.6.0/.metadata-5.part").writeText("half")
        assertEquals(listOf("0.6.0"),UpdateFolders.tidy(home,emptySet(),newest=1){emptyList()})
        assertEquals(listOf("server-manager-0.7.0.jar","update.properties","update.sig"),updates.resolve("0.7.0").listDirectoryEntries().map {it.name}.sorted())
    }
    @Test fun `a home without updates is fine`() {
        assertEquals(emptyList(),UpdateFolders.tidy(home,setOf("0.7.0")))
        assertFalse(home.resolve("updates").exists())
    }
    @Test fun `the command lines of running programs can be read on this computer`() {
        install("0.6.0","0.7.0")
        // The default list must neither fail nor match packages of another home.
        assertEquals(listOf("0.6.0"),UpdateFolders.tidy(home,emptySet(),newest=1))
    }
    @Test fun keepRecoveryAndLegacyPackagesOutsideNewestWindow() {
        install("0.5.1","0.5.2","0.5.3","0.5.4","0.5.5","0.5.6","0.5.7")
        updates.resolve("known-good.txt").writeText("0.5.1")
        updates.resolve("trial.txt").writeText("0.5.2")
        updates.resolve("blocked.txt").writeText("0.5.3")
        home.resolve("failed-update-version.txt").writeText("0.5.4")
        updates.resolve("hold-0.5.5.txt").writeText("REJECTED")
        assertEquals(listOf("0.5.6"),UpdateFolders.tidy(home,emptySet(),1){emptyList()})
    }
}
