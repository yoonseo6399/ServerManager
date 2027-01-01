package local.servermanager

import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** An interrupt closes a channel, but a record of the work that was cut off must still be written. The thread stays interrupted afterwards. */
private fun <T> finishing(work:()->T):T {
    var interrupted=false
    try {while(true)try {return work()} catch(_:ClosedByInterruptException) {interrupted=true;Thread.interrupted()} catch(_:InterruptedException) {interrupted=true}}
    finally {if(interrupted)Thread.currentThread().interrupt()}
}
private fun flush(path:Path,option:OpenOption)=finishing {FileChannel.open(path,option).use {it.force(true)}}
/** Waits until the content of [file] is on the disk, not only in the memory of the system. */
internal fun flushFile(file:Path)=flush(file,StandardOpenOption.WRITE)
private val windows=System.getProperty("os.name").startsWith("Windows")
/** The same for many files. Side by side, because outside macOS every one of them waits for the disk. */
internal fun flushFiles(files:Collection<Path>) {
    if(files.isEmpty())return
    val workers=java.util.concurrent.Executors.newFixedThreadPool(minOf(8,files.size))
    try {files.map {file->workers.submit {
        // A copy of a locked or write protected file is protected as well. Opened for reading it can still be flushed, except on Windows.
        if(windows)try {flushFile(file)} catch(_:AccessDeniedException) {} else flush(file,StandardOpenOption.READ)
    }}.forEach {try {finishing {it.get()}} catch(e:java.util.concurrent.ExecutionException) {throw e.cause ?: e}}} finally {workers.shutdown()}
}
/** Makes new, renamed and deleted names in [folder] last. Windows cannot open a folder for this and keeps its names in a journal of its own. */
internal fun flushFolder(folder:Path) {runCatching {flush(folder,StandardOpenOption.READ)}}
/**
 * Puts the finished [temporary] file in the place of [path]. The content is on the disk before the name changes: when the power fails,
 * the old file or the new one is there, never an empty or a half written one. A rename alone promises that for a crashed program only.
 */
internal fun replaceDurably(temporary:Path,path:Path) {
    flushFile(temporary)
    Files.move(temporary,path,ATOMIC_MOVE,REPLACE_EXISTING)
    path.toAbsolutePath().parent?.let(::flushFolder)
}
