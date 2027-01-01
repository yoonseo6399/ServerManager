package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import java.nio.file.*
import java.nio.file.attribute.*
import kotlin.io.path.*

data class SnapshotReady(val generation:String,val runToken:String?,val exit:RunnerExitReport?,val localRevision:String?,val editOnly:Boolean=false,@get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) val hostExit:HostedExitProof?=null)
data class StoppedSnapshot(val ready:SnapshotReady,val path:Path)
/** Private, immutable stopped copies; never hard-link files that a restarted game may modify. */
class StoppedSnapshots(private val root:Path,private val availableSpace:(Path)->Long={Files.getFileStore(it).usableSpace},private val cloneEnabled:Boolean=System.getProperty("os.name").contains("Mac")) {
    private val mapper=jacksonObjectMapper()
    companion object {
        private const val CAPTURING=".capturing-"
        private const val REMOVING=".removing-"
        fun valid(generation:String)=Regex("[0-9]{19}-[0-9a-f-]{36}").matches(generation) && runCatching {java.util.UUID.fromString(generation.substring(20))}.isSuccess
        /** A copy nobody needs any more; only its deletion has not finished. */
        fun removing(path:Path)=path.name.startsWith(REMOVING)
    }
    @Synchronized fun list():List<StoppedSnapshot> {
        if(!root.exists())return emptyList()
        require(!Files.isSymbolicLink(root))
        return root.listDirectoryEntries().filter {valid(it.name)}.sortedBy {it.name}.map {dir->
            try {
                require(dir.isDirectory(LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(dir))
                val descriptor=dir.resolve("ready.json");require(descriptor.isRegularFile(LinkOption.NOFOLLOW_LINKS) && descriptor.fileSize()<65536)
                StoppedSnapshot(mapper.readValue<SnapshotReady>(descriptor.readText()).also {require(it.generation==dir.name)},dir)
            } catch(e:Exception) {throw IllegalStateException("종료 복사본의 정보 파일이 손상됐습니다. 복사본은 그대로 보존했습니다 (${dir.name}/ready.json)",e)}
        }
    }
    private fun folders():List<Path> = if(root.isDirectory(LinkOption.NOFOLLOW_LINKS))root.listDirectoryEntries().filter {it.isDirectory(LinkOption.NOFOLLOW_LINKS)} else emptyList()
    /** A copy that was cut off is worthless and as large as the server itself; the folder it was taken from is still in place. So is one whose deletion was cut off. */
    fun unfinished():List<Path> = folders().filter {it.name.startsWith(CAPTURING) || removing(it)}
    /**
     * Copies without their description. Up to 0.7.0-beta.68 a deletion that was cut off, or that met a locked file, left them behind.
     * Nothing here tells whether the manager has all of their files, so the caller must ask it before [removeReceived].
     */
    fun incomplete():List<Path> = folders().filter {valid(it.name) && !it.resolve("ready.json").exists(LinkOption.NOFOLLOW_LINKS)}.sortedBy {it.name}
    @Synchronized fun capture(source:Path,runToken:String?,exit:RunnerExitReport?,revision:String?,editOnly:Boolean=false):StoppedSnapshot {
        val before=FileInventory.snapshot(source,200000)
        root.createDirectories();require(!Files.isSymbolicLink(root))
        unfinished().forEach {discard(it)}
        check(list().size<32) {"미완료 종료 복사본이 32개입니다. 전송을 완료하세요"}
        val bytes=Files.walk(source).use {paths->paths.filter {it.isRegularFile(LinkOption.NOFOLLOW_LINKS)}.mapToLong {it.fileSize()}.sum()}
        check(availableSpace(root)>minOf(bytes,512L*1024*1024)+128L*1024*1024) {"종료 복사본 공간이 부족합니다"}
        val serial=maxOf(System.currentTimeMillis(),(list().lastOrNull()?.ready?.generation?.take(19)?.toLongOrNull() ?: 0)+1)
        val generation="%019d-%s".format(serial,java.util.UUID.randomUUID())
        val stage=Files.createTempDirectory(root,CAPTURING);val target=stage.resolve("server").createDirectory()
        try {
            // Darwin cp -c requests APFS copy-on-write. Other filesystems use a regular stopped copy.
            val cloned=if(cloneEnabled)runCatching {
                val process=ProcessBuilder("/bin/cp","-cR",source.toAbsolutePath().toString()+"/.",target.toString()).redirectErrorStream(true).start()
                process.inputStream.use {it.copyTo(java.io.OutputStream.nullOutputStream())};process.waitFor()==0
            }.getOrDefault(false) else false
            if(!cloned) {
                erase(target)
                check(availableSpace(root)>bytes+128L*1024*1024) {"일반 종료 복사본 공간이 부족합니다. 최소 ${bytes+128L*1024*1024}바이트의 여유 공간이 필요합니다. 원본은 보존했습니다"}
                target.createDirectory()
                Files.walk(source).use {paths->paths.forEach {p->
                    require(!Files.isSymbolicLink(p));val to=target.resolve(source.relativize(p))
                    if(p.isDirectory(LinkOption.NOFOLLOW_LINKS))to.createDirectories() else {require(p.isRegularFile(LinkOption.NOFOLLOW_LINKS));Files.copy(p,to,StandardCopyOption.COPY_ATTRIBUTES)}
                }}
            }
            check(FileInventory.snapshot(source,200000)==before) {"종료 복사 중 원본이 변경됐습니다. 원본을 보존했습니다"}
            // Also reject copied links/special files before publishing this copy for restart.
            FileInventory.snapshot(target,200000)
            // The server may change its own files again as soon as this copy is called complete.
            flushFiles(Files.walk(target).use {paths->paths.filter {it.isRegularFile(LinkOption.NOFOLLOW_LINKS)}.toList()})
            val ready=SnapshotReady(generation,runToken,exit,revision,editOnly)
            atomicText(stage.resolve("ready.json"),mapper.writeValueAsString(ready))
            val destination=root.resolve(generation);Files.move(stage,destination,StandardCopyOption.ATOMIC_MOVE)
            return StoppedSnapshot(ready,destination)
        } finally {erase(stage)}
    }
    /**
     * Explicit OFF recovery only. Keep all ready and partial copies together on the same volume;
     * never delete a copy, overwrite another archive or conceal an outstanding upload receipt.
     * Caller holds the instance operation lock and has verified manager-side OFF/no pending transfer.
     */
    @Synchronized fun preserveForSyncOff():Path? {
        if(!root.exists(LinkOption.NOFOLLOW_LINKS))return null
        require(root.isDirectory(LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(root))
        folders().filter(::removing).forEach {discard(it)}
        if(root.listDirectoryEntries().isEmpty())return null
        list() // fail closed for malformed ready descriptors
        for(entry in root.listDirectoryEntries().filterNot(::removing)) {
            require(entry.isDirectory(LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(entry))
            check(!entry.resolve("upload.pending").exists(LinkOption.NOFOLLOW_LINKS)) {"기존 종료 복사본 전송 영수증을 먼저 확인하세요"}
        }
        // Reserve a fresh, empty directory; moving into its child cannot replace an earlier archive.
        val archive=Files.createTempDirectory(root.parent,"stopped-snapshots-preserved-")
        val destination=archive.resolve("stopped-snapshots")
        check(!destination.exists(LinkOption.NOFOLLOW_LINKS))
        // No fallback to copy/delete: interruption or insufficient space leaves the originals intact.
        Files.move(root,destination,StandardCopyOption.ATOMIC_MOVE)
        return destination
    }
    /** Only for a copy the manager has completely, or never wanted. */
    @Synchronized fun remove(snapshot:StoppedSnapshot) {retire(snapshot.path)}
    /** Only after the manager confirmed that it has all files of this generation. */
    @Synchronized fun removeReceived(folder:Path) {require(folder in incomplete());retire(folder)}
    /**
     * Renamed first, in one step: a deletion that stops half way must never look like a copy that still has to be sent. When the folder
     * cannot be renamed, because another program holds a file in it, the whole copy stays as it was and is removed later.
     */
    private fun retire(folder:Path) {
        require(folder.parent==root && valid(folder.name))
        if(!folder.exists(LinkOption.NOFOLLOW_LINKS))return
        val gone=root.resolve(REMOVING+folder.name)
        try {Files.move(folder,gone,StandardCopyOption.ATOMIC_MOVE)}
        catch(e:java.io.IOException) {throw java.io.IOException("전송을 마친 종료 복사본을 정리하지 못했습니다. 복사본은 그대로 있으며 잠시 후 다시 시도합니다 (${e.javaClass.simpleName})",e)}
        if(!discard(gone))System.err.println("${java.time.Instant.now()} 전송을 마친 종료 복사본의 일부 파일을 지우지 못했습니다. 다음 종료나 실행기 시작 때 다시 지웁니다 (${gone.name})")
    }
    /** Deletes what [unfinished] named. False while something of it is left. */
    fun discard(folder:Path):Boolean {
        require(folder.parent==root && (folder.name.startsWith(CAPTURING) || removing(folder)))
        return erase(folder)
    }
    private fun erase(folder:Path):Boolean {
        if(folder.deleteTree())return true
        unlock(folder);return folder.deleteTree()
    }
    /**
     * A copy inherits what protects the files of the server: "Locked" of the Finder, read-only on Windows, folders without write permission.
     * Lifted in the private copy alone; its files share nothing with the originals. Links are not followed.
     */
    private fun unlock(folder:Path) {
        require(folder.startsWith(root) && folder!=root)
        if(System.getProperty("os.name").contains("Mac"))runCatching {
            val process=ProcessBuilder("/usr/bin/chflags","-R","-P","nouchg,nouappnd",folder.toAbsolutePath().toString()).redirectErrorStream(true).start()
            process.inputStream.use {it.copyTo(java.io.OutputStream.nullOutputStream())};process.waitFor()
        }
        runCatching {Files.walkFileTree(folder,object:SimpleFileVisitor<Path>() {
            private fun writable(path:Path) {runCatching {Files.getFileAttributeView(path,DosFileAttributeView::class.java,LinkOption.NOFOLLOW_LINKS)?.setReadOnly(false)}}
            override fun preVisitDirectory(dir:Path,attrs:BasicFileAttributes):FileVisitResult {open(dir);return FileVisitResult.CONTINUE}
            override fun visitFile(file:Path,attrs:BasicFileAttributes):FileVisitResult {writable(file);return FileVisitResult.CONTINUE}
            // A folder that cannot be listed: once it is open it is walked on its own.
            override fun visitFileFailed(file:Path,e:java.io.IOException):FileVisitResult {
                if(file.isDirectory(LinkOption.NOFOLLOW_LINKS) && open(file))runCatching {Files.walkFileTree(file,this)}
                return FileVisitResult.CONTINUE
            }
            private fun open(dir:Path):Boolean {
                writable(dir)
                // A real folder here. The variant that does not follow links would have to open it first, which is what it does not permit.
                return runCatching {
                    val now=Files.getPosixFilePermissions(dir,LinkOption.NOFOLLOW_LINKS)
                    if(now.containsAll(OWNER))false else {Files.setPosixFilePermissions(dir,now+OWNER);true}
                }.getOrDefault(false)
            }
        })}
    }
}
private val OWNER=setOf(PosixFilePermission.OWNER_READ,PosixFilePermission.OWNER_WRITE,PosixFilePermission.OWNER_EXECUTE)
