package local.servermanager

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

data class DiscordFile(val name:String,val type:String,val size:Int,val sha256:String)

/** Input only. The HTTP server never interprets a path. Neither bytes nor base64 occur in previews. */
class DiscordUpload(val file:DiscordFile,val bytes:ByteArray) {
    fun checked():DiscordFile {
        require(file==inspect(file.name,bytes))
        return file
    }

    companion object {
        const val MAX=4*1024*1024
        const val MAX_BODY=6*1024*1024
        fun fromCaller(path:Path):DiscordUpload {
            require(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) && Files.size(path) in 1..MAX.toLong())
            val bytes=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS).use {it.readNBytes(MAX+1)}
            return DiscordUpload(inspect(path.fileName.toString(),bytes),bytes)
        }
        fun validName(name:String)=name.toByteArray().size<=128 &&
                name.matches(Regex("""[\p{L}\p{N}_-][\p{L}\p{N} _.()-]{0,90}\.(zip|png|jpeg|jpg)""",RegexOption.IGNORE_CASE)) &&
                ".." !in name && !name.startsWith("sma1.",true)
        fun inspect(name:String,bytes:ByteArray):DiscordFile {
            require(bytes.size in 1..MAX && validName(name))
            val type=when(name.substringAfterLast('.').lowercase()) {
                "zip"->{zip(bytes);"application/zip"}
                "png"->{image(bytes,"png");"image/png"}
                else->{image(bytes,"jpeg");"image/jpeg"}
            }
            return DiscordFile(name,type,bytes.size,MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
        }
        private fun image(bytes:ByteArray,format:String) {
            // Decode in memory, never ImageIO's default on-disk cache. Reject giant dimensions first.
            MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use {stream->
                val reader=ImageIO.getImageReaders(stream).asSequence().firstOrNull() ?: error("invalid image")
                try {
                    require(reader.formatName.equals(format,true))
                    reader.input=stream
                    val width=reader.getWidth(0);val height=reader.getHeight(0)
                    require(width in 1..8192 && height in 1..8192 && width.toLong()*height<=8_000_000)
                    if(format=="jpeg") require(bytes.takeLast(2)==listOf(0xff.toByte(),0xd9.toByte()))
                    else require(bytes.size>=12 && bytes.copyOfRange(bytes.size-8,bytes.size-4).decodeToString()=="IEND")
                    reader.read(0).flush()
                } finally {reader.dispose()}
            }
        }

        private fun zip(bytes:ByteArray) {
            // Inspect both directory and local names. No extraction, ZIP64, encryption or links.
            val b=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            fun u16(offset:Int)=b.getShort(offset).toInt() and 65535
            val end=(bytes.size-22 downTo maxOf(0,bytes.size-65557)).firstOrNull {
                b.getInt(it)==0x06054b50 && it+22+u16(it+20)==bytes.size
            } ?: error("invalid ZIP")
            val count=u16(end+10)
            require(count in 1..256 && b.getInt(end+4)==0 && u16(end+8)==count)
            var pos=b.getInt(end+16)
            require(pos>=0 && b.getInt(end+12)==end-pos)
            fun extras(start:Int,length:Int) {
                var cursor=start
                while(cursor<start+length) {
                    // Prevent alternate Unicode paths, link metadata and ZIP64 size overrides.
                    require(u16(cursor) !in setOf(0x7075,0x000d,0x756e,0x0001))
                    cursor+=4+u16(cursor+2)
                }
                require(cursor==start+length)
            }
            data class Entry(val crc:Long,val compressed:Int,val size:Int)
            val entries=mutableMapOf<String,Entry>()
            repeat(count) {
                require(b.getInt(pos)==0x02014b50 && u16(pos+8) and 1==0 && u16(pos+34)==0)
                require((u16(pos+40) and 0xf000) in setOf(0,0x4000,0x8000))
                val n=u16(pos+28)
                require(n in 1..512)
                val name=bytes.decodeToString(pos+46,pos+46+n,throwOnInvalidSequence=true)
                require(name.none {it.isISOControl() || it=='\\' || it==':'} &&
                    name.removeSuffix("/").split('/').none {it.isEmpty() || it=="." || it==".."})
                val local=b.getInt(pos+42)
                require(local in 0 until pos && b.getInt(local)==0x04034b50 && u16(local+26)==n)
                require(u16(local+6)==u16(pos+8) && u16(local+8)==u16(pos+10))
                require(bytes.decodeToString(local+30,local+30+n,throwOnInvalidSequence=true)==name)
                extras(local+30+n,u16(local+28))
                extras(pos+46+n,u16(pos+30))
                val entry=Entry(b.getInt(pos+16).toLong() and 0xffffffffL,b.getInt(pos+20),b.getInt(pos+24))
                require(entries.put(name,entry)==null)
                pos+=46+n+u16(pos+30)+u16(pos+32)
            }
            require(pos==end)
            ZipInputStream(bytes.inputStream()).use {input->
                val buf=ByteArray(8192)
                var total=0
                while(true) {
                    val entry=input.nextEntry ?: break
                    val declared=entries.remove(entry.name) ?: error("invalid entry")
                    while(true) {
                        val n=input.read(buf)
                        if(n<0) break
                        total+=n
                        require(total<=32*1024*1024)
                    }
                    require(entry.crc==declared.crc && entry.size==declared.size.toLong() &&
                        entry.compressedSize==declared.compressed.toLong())
                }
                require(entries.isEmpty())
            }
        }
    }
}

/** Receive-only. Keep outbound preview/confirm on DiscordUpload's original allowlist. */
internal object InboundAttachment {
    const val TEXT_MAX=256*1024
    private val document=Regex("""[\p{L}\p{N}_-][\p{L}\p{N} _.()-]{0,90}\.(md|markdown|txt)""",RegexOption.IGNORE_CASE)
    private val disguised=Regex("""(?i)\.(exe|dll|com|scr|msi|bat|cmd|ps1|vbs|js|mjs|py|sh|jar|hta|html?|svg|php|zip|png|jpe?g)\s*\.""")
    private val markup=Regex("""(?i)<(?:[!?]|/?[a-z][a-z0-9:_-]*(?:\s|/|>))|!\[\[|\{\{[<%]|\b(?:javascript|vbscript)\s*:|\]\([ \t]*data:""")
    private val script=Regex("""(?im)^[ \t]*(?:#!|@?echo[ \t]+|(?:rm|chmod|iex|sudo|python3?|node|powershell|pwsh|cmd\.exe|wscript|cscript|bash|sh|curl|wget|eval|exec|invoke-expression|start-process|import|def|function|const|var|let|alert|document|window|console|require|print|os\.system|subprocess)\b[ \t.(])""")

    fun type(name:String,size:Int,contentType:String?):String? {
        if(size !in 1..DiscordUpload.MAX) return null
        val extension=name.substringAfterLast('.').lowercase()
        val text=when(extension) {
            "md","markdown"->"text/markdown"
            "txt"->"text/plain"
            else->null
        }
        if(text!=null) {
            if(size>TEXT_MAX || name.toByteArray().size>128 || !document.matches(name) ||
                ".." in name || name.startsWith("sma1.",true) || disguised.containsMatchIn(name)) return null
            // An absent Discord MIME is a candidate only. An explicit different MIME never is.
            if(contentType!=null && !contentType.matches(Regex("""$text(?:;[ \t]*charset=(?:utf-8|"utf-8"))?""",RegexOption.IGNORE_CASE))) return null
            return text
        }
        if(!DiscordUpload.validName(name)) return null
        val mime=when(extension) {
            "zip"->"application/zip"
            "png"->"image/png"
            "jpg","jpeg"->"image/jpeg"
            else->return null
        }
        return mime.takeIf {contentType?.substringBefore(';')?.lowercase()==it}
    }

    fun inspect(meta:EventFile,bytes:ByteArray):DiscordFile {
        require(meta.eligible && bytes.size==meta.size && meta.type!=null && type(meta.name,meta.size,meta.type)==meta.type)
        if(!meta.type.startsWith("text/"))return DiscordUpload.inspect(meta.name,bytes).also {require(it.type==meta.type)}
        val text=bytes.decodeToString(throwOnInvalidSequence=true).removePrefix("\uFEFF")
        require(text.isNotBlank() && text.codePoints().noneMatch {
            (Character.isISOControl(it) && it !in listOf(9,10,13)) || Character.getType(it)==Character.FORMAT.toInt()
        })
        require(!text.startsWith("MZ") && !text.startsWith("PK\u0003\u0004") &&
            !text.startsWith("%PDF-") && !markup.containsMatchIn(text) && !script.containsMatchIn(text))
        return DiscordFile(meta.name,meta.type,meta.size,MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
    }
}
