package local.servermanager

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import java.io.IOException
import java.io.OutputStream
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.UUID
import java.util.concurrent.ConcurrentSkipListMap
import kotlin.io.path.*

/**
 * Deletes a folder without following symbolic links or Windows junctions. File.deleteRecursively() enters linked folders and deletes the
 * files outside. Goes on after a file or folder that cannot be deleted; false when something is left.
 */
fun Path.deleteTree():Boolean {
    if(!exists(LinkOption.NOFOLLOW_LINKS))return true
    var complete=true
    fun remove(path:Path) {if(runCatching {Files.deleteIfExists(path)}.isFailure)complete=false}
    runCatching {Files.walkFileTree(this,object:SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir:Path,attrs:BasicFileAttributes):FileVisitResult {
            // A junction claims to be a folder, but its content lies elsewhere.
            if(!attrs.isOther)return FileVisitResult.CONTINUE
            remove(dir);return FileVisitResult.SKIP_SUBTREE
        }
        override fun visitFile(file:Path,attrs:BasicFileAttributes):FileVisitResult {remove(file);return FileVisitResult.CONTINUE}
        override fun visitFileFailed(file:Path,e:IOException):FileVisitResult {remove(file);return FileVisitResult.CONTINUE}
        override fun postVisitDirectory(dir:Path,e:IOException?):FileVisitResult {remove(dir);return FileVisitResult.CONTINUE}
    })}.onFailure {complete=false}
    return complete
}
/**
 * Replaces a file in one step, so that a crash, a power failure or a full disk leaves the old content instead of an empty file.
 * Unlike [atomicText] it keeps the permissions of the file, and a linked file stays linked: only its target is replaced.
 */
internal fun replaceFile(path:Path,write:(OutputStream)->Unit) {
    val target=if(Files.isSymbolicLink(path))path.toRealPath() else path.toAbsolutePath()
    val temporary=target.resolveSibling(".${target.name}-${UUID.randomUUID()}.tmp")
    try {
        temporary.outputStream(StandardOpenOption.CREATE_NEW).use(write)
        flushFile(temporary) // before the permissions, which may not allow to write
        if(target.exists())runCatching {Files.setPosixFilePermissions(temporary,Files.getPosixFilePermissions(target))}
        Files.move(temporary,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        target.parent?.let(::flushFolder)
    } finally {temporary.deleteIfExists()}
}
/**
 * Reads settings that were saved earlier; null when there are none. A damaged file, such as an empty one after a power failure, counts as
 * none once [damaged] was told, so that it costs only what it describes. A file that cannot be read right now still throws: it may be fine.
 */
internal inline fun <reified T:Any> ObjectMapper.readSaved(path:Path,damaged:()->Unit):T? {
    if(!path.exists())return null
    val text=path.readText()
    return try {readValue<T>(text)} catch(_:Exception) {damaged();null}
}
/**
 * Reads the settings of an optional [feature]. When they are damaged only this feature starts as if it had never been set up; the manager
 * itself must come up, or nobody can repair anything. The file stays in place until the feature is saved again: it may only be unreadable for
 * this version, as settings of a newer one are after a rollback.
 */
internal inline fun <reified T:Any> ObjectMapper.loadOptional(path:Path,feature:String,empty:()->T):T =
    readSaved<T>(path) {DamagedSettings.report(path,feature)} ?: empty()

/** What [loadOptional] could not read. The page names it until it was saved again. */
internal object DamagedSettings {
    private class Found(val feature:String,val changed:FileTime?)
    private val logger=org.slf4j.LoggerFactory.getLogger(DamagedSettings::class.java)
    private val found=ConcurrentSkipListMap<Path,Found>()
    private fun changed(path:Path)=runCatching {Files.getLastModifiedTime(path,LinkOption.NOFOLLOW_LINKS)}.getOrNull()
    private fun copyOf(path:Path)=path.resolveSibling("${path.name}.damaged")
    /** Leaves a copy, because saving the feature again replaces the file. */
    fun report(path:Path,feature:String) {
        val changed=changed(path);val before=found.put(path,Found(feature,changed))
        if(before!=null && before.changed==changed)return
        val kept=runCatching {Files.copy(path,copyOf(path),StandardCopyOption.COPY_ATTRIBUTES,StandardCopyOption.REPLACE_EXISTING)}.isSuccess
        logger.error("설정 파일이 손상되어 이 기능을 초기 상태로 시작합니다. {}: {}{}",feature,path,if(kept)" (사본 ${copyOf(path).name})" else "")
    }
    /** For a reader that cannot do without a whole file: it finds none, and the damaged one keeps its content under another name. */
    fun setAside(path:Path,feature:String) {
        Files.move(path,copyOf(path),StandardCopyOption.REPLACE_EXISTING);found[path]=Found(feature,null)
        logger.error("설정 파일이 손상되어 이 기능을 초기 상태로 시작합니다. {}: {} (원본은 {}로 옮겼습니다)",feature,path,copyOf(path).name)
    }
    /** Path below [root] and feature of everything that has not been saved since. */
    fun list(root:Path):Map<String,String> = found.filter {(path,it)->path.startsWith(root) && changed(path)==it.changed}.entries.associate {(path,it)->root.relativize(path).toString() to it.feature}
}
