package local.servermanager

import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Waits until the content of [file] is on the disk, not only in the memory of the system. */
internal fun flushFile(file:Path)=FileChannel.open(file,StandardOpenOption.WRITE).use {it.force(true)}
private val windows=System.getProperty("os.name").startsWith("Windows")
/** The same for many files. Side by side, because outside macOS every one of them waits for the disk. */
internal fun flushFiles(files:Collection<Path>) {
    if(files.isEmpty())return
    val workers=java.util.concurrent.Executors.newFixedThreadPool(minOf(8,files.size))
    try {files.map {file->workers.submit {
        // A copy of a locked or write protected file is protected as well. Opened for reading it can still be flushed, except on Windows.
        if(windows)try {flushFile(file)} catch(_:AccessDeniedException) {} else FileChannel.open(file,StandardOpenOption.READ).use {it.force(true)}
    }}.forEach {try {it.get()} catch(e:java.util.concurrent.ExecutionException) {throw e.cause ?: e}}} finally {workers.shutdown()}
}
/** Makes new, renamed and deleted names in [folder] last. Windows cannot open a folder for this and keeps its names in a journal of its own. */
internal fun flushFolder(folder:Path) {runCatching {FileChannel.open(folder,StandardOpenOption.READ).use {it.force(true)}}}
/**
 * Puts the finished [temporary] file in the place of [path]. The content is on the disk before the name changes: when the power fails,
 * the old file or the new one is there, never an empty or a half written one. A rename alone promises that for a crashed program only.
 */
internal fun replaceDurably(temporary:Path,path:Path) {
    flushFile(temporary)
    Files.move(temporary,path,ATOMIC_MOVE,REPLACE_EXISTING)
    path.toAbsolutePath().parent?.let(::flushFolder)
}
