package local.servermanager

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import kotlin.io.path.*

/** Preserve cumulative history; only genuine Minecraft launches start a new live file. */
object LiveConsole {
    private val identities=java.util.WeakHashMap<Process,String>()
    /** A fast-exiting process may stop exposing info between launch and the console consumer. */
    @Synchronized fun identity(process:Process):String=identities.getOrPut(process){
        "${process.pid()}:${runCatching {process.info().startInstant().orElse(null)?.toString()}.getOrNull() ?: java.util.UUID.randomUUID().toString()}"
    }
    /** Windows refuses to replace a file while somebody reads it, but lets it be written. Readers then see it end and start again. */
    internal fun replace(temporary:java.nio.file.Path,live:java.nio.file.Path,move:(java.nio.file.Path,java.nio.file.Path)->Unit={from,to->Files.move(from,to,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)}) {
        try {move(temporary,live)}
        catch(e:java.nio.file.AccessDeniedException) {
            if(!live.isRegularFile(LinkOption.NOFOLLOW_LINKS))throw e
            Files.newOutputStream(live,java.nio.file.StandardOpenOption.WRITE,java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,LinkOption.NOFOLLOW_LINKS).use {out->Files.copy(temporary,out)}
        }
    }
    @Synchronized fun open(directory:java.nio.file.Path,identity:String,fresh:Boolean=false):java.nio.file.Path {
        directory.createDirectories()
        val live=directory.resolve("live.log");val marker=directory.resolve(".live-console-session")
        require(!Files.isSymbolicLink(live) && !Files.isSymbolicLink(marker))
        if(marker.exists() && marker.readText()==identity && live.isRegularFile())return live
        val temporary=Files.createTempFile(directory,".live-",".tmp")
        try {
            if(!fresh) {
                val history=directory.resolve("console.log")
                if(history.isRegularFile(LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(history)) {
                    var start=0L;var position=0L;var length=0
                    val head=ByteArray(512);val buffer=ByteArray(65536)
                    Files.newInputStream(history,LinkOption.NOFOLLOW_LINKS).buffered(65536).use {input->
                        while(true){val count=input.read(buffer);if(count<0)break
                            for(n in 0 until count){val byte=buffer[n];position++
                                if(byte==10.toByte()){
                                    if(length in 4..512 && head[0]==45.toByte() && head[1]==45.toByte() && head[2]==45.toByte() && String(head,0,length,Charsets.UTF_8).trimEnd('\r').matches(Regex("--- \\d{4}-\\d{2}-\\d{2}T[0-9:.]+Z ---")))start=position
                                    length=0
                                }else{if(length<512)head[length]=byte;length=minOf(513,length+1)}
                            }
                        }
                    }
                    if(start>0)Files.newInputStream(history,LinkOption.NOFOLLOW_LINKS).buffered(65536).use {input->input.skipNBytes(start);Files.newOutputStream(temporary).use {out->input.copyTo(out,65536)}}
                }
            }
            replace(temporary,live)
            val stamp=Files.createTempFile(directory,".live-session-",".tmp")
            try {stamp.writeText(identity);Files.move(stamp,marker,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)}finally{stamp.deleteIfExists()}
        } finally {temporary.deleteIfExists()}
        return live
    }
}
