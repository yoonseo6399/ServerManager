package local.servermanager

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import kotlin.io.path.*

/**
 * `imports` inside the private admin directory. The manager reads import files only from here and only by plain name;
 * copying a file in is done by the client with the caller's own file access, so no path ever reaches the manager.
 */
internal object LocalStaging {
    private val names=Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,99}\\.(zip|mrpack)")
    fun directory(dir:Path):Path=dir.resolve("imports")
    private fun limit(name:String)=if(name.endsWith(".zip"))ServerArchiveFormat.MAX_ARCHIVE else PackFormat.MAX_FILE
    private fun named(name:String):String {
        if(!names.matches(name))throw LocalAdminError("invalid_file","파일 이름은 영문·숫자로 시작하고 영문·숫자·._-만 쓰며 .zip 또는 .mrpack으로 끝나야 합니다")
        return name
    }

    /** A regular 0600 file of this account with one link, directly inside the 0700 staging directory. */
    fun input(dir:Path,name:String,extension:String):Path {
        if(!named(name).endsWith(".$extension"))throw LocalAdminError("invalid_file",".$extension 파일이 필요합니다")
        val file=directory(dir).resolve(name)
        if(!file.exists(NOFOLLOW_LINKS))throw LocalAdminError("not_found","대기 폴더에 $name 이(가) 없습니다. `sm-agent local stage --from 경로`로 먼저 넣으세요",AgentCli.NOT_FOUND)
        try {LocalFiles.directory(dir);LocalFiles.directory(directory(dir));LocalFiles.file(file)}
        catch(_:Exception) {throw LocalAdminError("unsafe_file","대기 폴더는 0700, 파일은 링크가 아닌 0600이고 관리 앱 계정이 소유해야 합니다")}
        if(file.fileSize() !in 1..limit(name))throw LocalAdminError("invalid_file","파일이 비어 있거나 크기 한도를 넘었습니다")
        return file
    }

    fun command(dir:Path,o:LocalOptions):Any {
        val from=o.optional("from");val target=o.optional("as");val remove=o.optional("remove");val list=o.flag("list")
        o.done()
        if(listOf(from!=null,remove!=null,list).count {it}!=1 || target!=null && from==null)
            throw LocalAdminError("usage","--from, --remove, --list 중 하나를 지정하세요. --as는 --from과 함께 씁니다",AgentCli.USAGE)
        val folder=directory(dir)
        try {Files.createDirectory(folder,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))}
        catch(_:java.nio.file.FileAlreadyExistsException) {} // also when another `stage` was a moment faster
        try {LocalFiles.directory(folder)} catch(_:Exception) {throw LocalAdminError("unsafe_file","대기 폴더 ${folder.fileName}의 소유자와 권한(0700)을 확인하세요")}
        return try {when {
            from!=null->add(folder,from,target)
            remove!=null->{
                val file=folder.resolve(named(remove))
                if(!Files.deleteIfExists(file))throw LocalAdminError("not_found","대기 폴더에 $remove 이(가) 없습니다",AgentCli.NOT_FOUND)
                mapOf("removed" to remove)
            }
            else->mapOf("files" to folder.listDirectoryEntries().filter {names.matches(it.name) && it.isRegularFile(NOFOLLOW_LINKS)}.sorted().map {mapOf("file" to it.name,"bytes" to it.fileSize())})
        }} catch(e:java.io.IOException) {throw LocalAdminError("io_error","파일을 읽거나 쓰지 못했습니다: ${e.javaClass.simpleName}",AgentCli.FAILURE)}
    }
    private fun add(folder:Path,from:String,target:String?):Any {
        val source=Path.of(from)
        val name=named(target ?: source.fileName?.toString().orEmpty())
        if(!source.isRegularFile(NOFOLLOW_LINKS))throw LocalAdminError("invalid_file","--from 은 링크가 아닌 일반 파일이어야 합니다")
        val size=source.fileSize()
        if(size !in 1..limit(name))throw LocalAdminError("invalid_file","파일이 비어 있거나 크기 한도를 넘었습니다")
        if(Files.getFileStore(folder).usableSpace<size+RESERVE)throw LocalAdminError("no_space","디스크 여유 공간이 부족합니다")
        val file=folder.resolve(name)
        val exists=LocalAdminError("already_exists","대기 폴더에 $name 이(가) 이미 있습니다. --as로 다른 이름을 쓰거나 --remove로 지우세요")
        if(file.exists(NOFOLLOW_LINKS))throw exists
        val part=folder.resolve(".part-${UUID.randomUUID()}")
        try {
            val digest=MessageDigest.getInstance("SHA-256");var bytes=0L
            Files.newByteChannel(part,setOf(CREATE_NEW,WRITE,NOFOLLOW_LINKS),PosixFilePermissions.asFileAttribute(LocalFiles.privateMode)).use {channel->
                val out=java.nio.channels.Channels.newOutputStream(channel)
                Files.newInputStream(source,NOFOLLOW_LINKS).use {input->
                    val buffer=ByteArray(1024*1024)
                    while(true) {
                        val n=input.read(buffer);if(n<0)break
                        bytes+=n;if(bytes>size)break
                        digest.update(buffer,0,n);out.write(buffer,0,n)
                    }
                }
            }
            if(bytes!=size)throw LocalAdminError("changed","복사하는 동안 원본이 바뀌었습니다")
            try {Files.move(part,file)} catch(_:java.nio.file.FileAlreadyExistsException) {throw exists}
            return linkedMapOf("file" to name,"bytes" to bytes,"sha256" to digest.digest().toHexString())
        } finally {part.deleteIfExists()}
    }
    private const val RESERVE=128L*1024*1024
}
