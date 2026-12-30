package local.servermanager

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.*

/**
 * Every update leaves its package behind, about 90 MB each time. Keeps the versions that may still be started or that are running now, plus
 * the newest few, and removes the others. A removed version is downloaded again when somebody selects it.
 */
internal object UpdateFolders {
    private val pointers=listOf("active.txt","previous.txt","pending.txt","rollback-approved.txt","rollback-active.txt","known-good.txt","trial.txt","blocked.txt","retry-approved.txt")
    private val unfinished=Regex("(\\.?download-|\\.metadata-).*\\.part")
    /** Call only while nothing is being downloaded into [home]. Returns the removed versions; a pointer that cannot be read removes nothing. */
    fun tidy(home:Path,inUse:Set<String>,newest:Int=3,commands:()->List<String> =::runningCommands):List<String> {
        val updates=home.resolve("updates")
        if(!updates.isDirectory())return emptyList()
        val folders=updates.listDirectoryEntries().filter {it.isDirectory(LinkOption.NOFOLLOW_LINKS) && runCatching {SignedUpdates.compare(it.name,"0.0.0")}.isSuccess}
        val keep=inUse+pointers.map {updates.resolve(it)}.plusElement(home.resolve("failed-update-version.txt"))
            .mapNotNull {it.takeUnless {p->Files.notExists(p,LinkOption.NOFOLLOW_LINKS)}?.readText()?.trim()}+
            ActivationGuard(home).read()?.let {listOf(it.from,it.to)}.orEmpty()+
            folders.map {it.name}.sortedWith(SignedUpdates::compare).takeLast(newest)
        folders.forEach {folder->folder.listDirectoryEntries().filter {unfinished.matches(it.name)}.forEach {runCatching {it.deleteIfExists()}}}
        val obsolete=folders.filter {it.name !in keep && Files.notExists(updates.resolve("hold-"+it.name+".txt"),LinkOption.NOFOLLOW_LINKS) && holdsOnlyThePackage(it)}
        if(obsolete.isEmpty())return emptyList()
        // The resident host keeps running from the package that started it, however many updates ago that was.
        val running=commands()
        return obsolete.filter {folder->running.none {listOf("updates",folder.name,"").joinToString(File.separator,File.separator) in it} && remove(folder)}.map {it.name}
    }
    private fun packageName(folder:Path)="server-manager-${folder.name}.jar"
    private fun holdsOnlyThePackage(folder:Path)=folder.listDirectoryEntries().all {
        it.isRegularFile(LinkOption.NOFOLLOW_LINKS) && it.name in setOf(packageName(folder),"update.properties","update.sig")
    }
    /** Windows refuses to delete a package in use; starting with it leaves such a folder complete. */
    private fun remove(folder:Path)=runCatching {folder.resolve(packageName(folder)).deleteIfExists();folder.deleteTree()}.getOrDefault(false)
    private fun runningCommands():List<String> = ProcessHandle.allProcesses().use {all->all.map {it.info().commandLine().orElse("")}.toList()}
}
