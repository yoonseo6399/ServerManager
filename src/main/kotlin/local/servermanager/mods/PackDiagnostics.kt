package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant

/**
 * One failure of an mrpack update, safe to show in the management web.
 * [step] is where it failed, [code] a stable reason id, [detail] a sanitized and bounded description.
 * [rollback]: NOT_STARTED (nothing was changed), RESTORED (every changed file was restored), FAILED (see [unrestored]).
 */
data class PackUpdateError(val code:String,val step:String,val title:String,val detail:String,val file:String?=null,val hint:String?=null,
    val rollback:String="NOT_STARTED",val unrestored:List<String> = emptyList(),val correlationId:String,val at:String=Instant.now().toString())

/** A failure that already knows its reason. Extends IllegalStateException so existing handlers keep working. */
class PackStepException(val code:String,val step:String,message:String,val file:String?=null,val hint:String?=null,val status:Int=409,cause:Throwable?=null):IllegalStateException(message,cause)

/** A transaction failure. [rollback] is RESTORED or FAILED, [path] the file whose change failed. */
internal open class PackApplyFailed(val path:String?,val rollback:String,val unrestored:List<String>,message:String,cause:Throwable):IllegalStateException(message,cause)

object PackDiagnostics {
    const val MAX_DETAIL=600
    private val titles=mapOf(
        "PACK_INVALID" to "mrpack 파일을 읽을 수 없습니다","VERSION_MISMATCH" to "Minecraft·로더 종류가 서버와 다릅니다","DOWNLOAD_HTTP" to "모드 다운로드 실패 (HTTP 응답)",
        "DOWNLOAD_NETWORK" to "모드 다운로드 실패 (네트워크)","DOWNLOAD_BLOCKED_URL" to "허용되지 않은 다운로드 주소","CHECKSUM_MISMATCH" to "다운로드 파일 해시 불일치",
        "SIZE_MISMATCH" to "다운로드 파일 크기 불일치","SERVER_RUNNING" to "서버가 실행 중입니다","SYNC_FAILED" to "종료 후 파일 인계 실패 상태입니다",
        "TRANSFER_ACTIVE" to "파일 인계·전송이 진행 중입니다","RUNNER_STATE_UNKNOWN" to "실행기 상태 확인 중입니다","SERVER_BUSY" to "다른 작업이 진행 중입니다",
        "IMPORT_FAILED" to "이전 가져오기·업데이트가 완료되지 않았습니다","INTERRUPTED_UPDATE" to "이전 mrpack 업데이트 복구가 끝나지 않았습니다","STATE_NOT_READY" to "지금 상태에서는 적용할 수 없습니다",
        "FILE_CHANGED" to "미리보기 이후 서버 파일이 바뀌었습니다","PERMISSION_DENIED" to "파일 권한이 없습니다","FILE_MISSING" to "파일을 찾을 수 없습니다",
        "DISK_FULL" to "저장 공간이 부족합니다","RUNNER_TIMEOUT" to "실행기 응답 지연","RUNNER_UNAVAILABLE" to "실행기 연결 없음","RUNNER_CHANGED" to "실행기가 변경되었습니다",
        "ROLLBACK_FAILED" to "복구 실패 · 서버 시작 차단","APPLY_FAILED_RESTORED" to "적용 실패 · 원본으로 복구됨","NOTHING_TO_CHANGE" to "변경할 파일이 없습니다",
        "NAME_COLLISION" to "이름의 대소문자만 다른 파일이 있습니다",
        "MOD_ID_CONFLICT" to "모드 ID가 일부만 겹치는 파일이 있습니다",
        "PREVIEW_EXPIRED" to "미리보기를 다시 확인하세요","UNKNOWN" to "업데이트를 완료하지 못했습니다",
    )
    fun title(code:String)=titles[code] ?: titles.getValue("UNKNOWN")
    private val url=Regex("""(?i)\b(https?|ftp)://([^\s/'"<>?#]+)([^\s'"<>?#]*)(\?[^\s'"<>]*)?(#[^\s'"<>]*)?""")
    private val secret=Regex("""(?i)\b(token|access[_-]?token|api[_-]?key|key|secret|password|passwd|pwd|signature|sig|auth|authorization|session|cookie|credential)s?\s*[=:]\s*("[^"]*"|'[^']*'|[^\s&,;]+)""")
    private val bearer=Regex("""(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/=-]{8,}""")
    private val longToken=Regex("""\b[A-Za-z0-9_+/=-]{48,}\b""")
    /** Windows drive paths, UNC paths and any POSIX absolute path with at least two segments. */
    private val absolute=Regex("""(?:(?<![\w.])[A-Za-z]:[\\/][^\s:'"<>|]*|(?<![\w])\\\\[^\s:'"<>|]+|(?<![\w.:/…-])/(?:[^\s/:'"<>()]+/)+[^\s:'"<>()]*)""")
    /** Hides URL queries, credentials, long tokens and absolute host paths, removes control characters and bounds length. */
    fun sanitize(text:String?,limit:Int=MAX_DETAIL):String {
        if(text.isNullOrBlank())return ""
        var value=text.replace(Regex("[\\p{Cntrl}&&[^\n\t]]")," ")
        value=url.replace(value) {m->
            val host=m.groupValues[2].substringAfterLast('@').lowercase()
            val last=m.groupValues[3].trimEnd('/').substringAfterLast('/').takeIf {it.isNotEmpty() && it.length<=120}
            "${m.groupValues[1].lowercase()}://$host/${if(last!=null)"…/$last" else ""}${if(m.groupValues[4].isNotEmpty())" (쿼리 숨김)" else ""}"
        }
        value=bearer.replace(value) {"${it.groupValues[1]} [숨김]"}
        value=secret.replace(value) {"${it.groupValues[1]}=[숨김]"}
        value=absolute.replace(value) {m->
            val parts=m.value.replace('\\','/').trimEnd('/').split('/').filter {it.isNotEmpty()}
            "…/"+parts.takeLast(2).joinToString("/")
        }
        value=longToken.replace(value) {m->if(m.value.matches(Regex("[0-9a-fA-F]+")))m.value.take(12)+"…" else "[숨김]"}
        value=value.replace(Regex("[ \t]{2,}")," ").trim()
        return if(value.length<=limit)value else value.take(limit-1)+"…"
    }
    private fun chain(e:Throwable):List<Throwable> = generateSequence(e) {it.cause?.takeIf {c->c!==it}}.take(6).toList()
    /** Reason code for an exception without a known code. Order matters: the most specific signal wins. */
    fun code(e:Throwable):String {
        chain(e).firstNotNullOfOrNull {(it as? PackStepException)?.code}?.let {return it}
        val all=chain(e)
        val text=all.joinToString(" ") {it.message.orEmpty()}
        return when {
            all.any {it is java.nio.file.AccessDeniedException} || Regex("(?i)permission denied|access is denied|operation not permitted|used by another process|다른 프로세스가|권한이 없|권한 거부").containsMatchIn(text) -> "PERMISSION_DENIED"
            Regex("(?i)no space left|disk full|not enough space|공간이 부족").containsMatchIn(text) -> "DISK_FULL"
            "해시 불일치" in text -> "CHECKSUM_MISMATCH"
            "파일 크기 불일치" in text -> "SIZE_MISMATCH"
            "허용되지 않은 모드 다운로드 주소" in text -> "DOWNLOAD_BLOCKED_URL"
            "다운로드 HTTP" in text -> "DOWNLOAD_HTTP"
            all.any {it is java.net.ConnectException || it is java.net.UnknownHostException || it is java.net.http.HttpTimeoutException || it is java.net.SocketException || it is javax.net.ssl.SSLException} || "다운로드 연결" in text -> "DOWNLOAD_NETWORK"
            "실행기 응답이 지연" in text -> "RUNNER_TIMEOUT"
            "실행기 연결" in text || "실행기를 선택하세요" in text || "실행기를 새 버전" in text -> "RUNNER_UNAVAILABLE"
            Regex("변경되었습니다|변경됐습니다|새 파일이 생겼습니다").containsMatchIn(text) -> "FILE_CHANGED"
            all.any {it is java.nio.file.NoSuchFileException} || "찾을 수 없습니다" in text -> "FILE_MISSING"
            all.any {it is java.util.zip.ZipException} -> "PACK_INVALID"
            else -> "UNKNOWN"
        }
    }
    private fun hint(code:String):String? = when(code) {
        "PERMISSION_DENIED" -> "실행기 컴퓨터에서 해당 파일·폴더가 다른 프로그램(게임, 백신, 동기화 앱)에 열려 있지 않은지, 실행기 계정에 쓰기 권한이 있는지 확인한 뒤 다시 적용하세요."
        "DISK_FULL" -> "실행기 또는 관리 서버의 저장 공간을 확보한 뒤 다시 시도하세요."
        "CHECKSUM_MISMATCH","SIZE_MISMATCH" -> "팩이 가리키는 파일이 바뀌었거나 손상되었습니다. 팩 제작처에서 최신 mrpack을 다시 받아 업로드하세요."
        "DOWNLOAD_HTTP" -> "다운로드 주소가 응답하지 않습니다(삭제·이동된 파일일 수 있음). 잠시 후 다시 시도하거나 최신 mrpack을 받으세요."
        "DOWNLOAD_NETWORK" -> "관리 서버의 인터넷 연결과 Modrinth 접속을 확인한 뒤 다시 업로드하세요."
        "DOWNLOAD_BLOCKED_URL" -> "Modrinth·GitHub 이외 주소의 파일은 보안상 받지 않습니다. 해당 모드를 직접 업로드하세요."
        "RUNNER_TIMEOUT","RUNNER_UNAVAILABLE" -> "실행기 컴퓨터가 켜져 있고 연결됨 상태인지 확인한 뒤 다시 업로드하세요."
        "FILE_CHANGED" -> "미리보기 이후 서버의 mods/config가 바뀌었습니다. mrpack을 다시 업로드해 변경 내역을 새로 확인하세요."
        "FILE_MISSING" -> "파일이 이동·삭제되었습니다. mrpack을 다시 업로드해 변경 내역을 새로 확인하세요."
        "PACK_INVALID" -> "Modrinth 형식(.mrpack, modrinth.index.json 포함) 파일인지 확인하세요."
        else -> null
    }
    fun error(e:Throwable,step:String,correlationId:String,rollback:String="NOT_STARTED",unrestored:List<String> = emptyList(),file:String?=null):PackUpdateError {
        val code=code(e);val known=chain(e).firstNotNullOfOrNull {it as? PackStepException}
        // Wrapper messages repeat their cause; the rollback outcome is reported separately.
        val parts=chain(e).filter {it !is PackApplyFailed}.map(::describe).filter {it.isNotBlank()}
        val message=sanitize(parts.fold(listOf<String>()) {acc,part->if(acc.any {part in it})acc else acc+part}.joinToString(" · ").ifBlank {e.javaClass.simpleName})
        return PackUpdateError(code,known?.step ?: step,title(code),message,(known?.file ?: file)?.let {sanitize(it,200)},known?.hint ?: hint(code),rollback,unrestored.take(50).map {sanitize(it,200)},correlationId)
    }
    /** File system exceptions often carry only a path as message; say what happened. Used on the runner before the message crosses the connection. */
    fun describe(e:Throwable):String = when(e) {
        is java.nio.file.AccessDeniedException -> "권한 거부(쓰기·삭제 불가): ${e.file}${e.reason?.let {" ($it)"} ?: ""}"
        is java.nio.file.NoSuchFileException -> "파일 없음: ${e.file}"
        is java.nio.file.FileAlreadyExistsException -> "이미 있는 파일: ${e.file}"
        is java.nio.file.DirectoryNotEmptyException -> "비어 있지 않은 폴더: ${e.file}"
        is java.nio.file.FileSystemException -> "${e.reason ?: "파일 시스템 오류"}: ${e.file}"
        else -> e.message ?: e.javaClass.simpleName
    }
    fun correlation(token:String)="pu-"+token.filter {it.isLetterOrDigit()}.take(8)
}

/**
 * Reads mod IDs from JAR metadata only (fabric.mod.json, quilt.mod.json, META-INF/neoforge.mods.toml, META-INF/mods.toml).
 * Reads ranges of the ZIP (end record, central directory, metadata entries) so a runner JAR is not downloaded whole.
 *
 * Fail closed: the result is used to remove an older file, so any ambiguity (ZIP64, multi-disk, comment/offset mismatch,
 * count/size mismatch, duplicate or encrypted metadata entry, local header disagreement, CRC/size mismatch, unfinished
 * inflate, malformed or partially invalid metadata) returns [Identity.NONE]. Callers must keep unidentified files.
 */
object ModIdentity {
    fun interface Ranges {fun read(offset:Long,length:Int):ByteArray}
    /** [ids] are the mod's own IDs; [provides] are declared aliases. Both empty = unidentified. */
    data class Identity(val ids:Set<String> = emptySet(),val provides:Set<String> = emptySet()) {
        val known get()=ids.isNotEmpty()
        companion object {val NONE=Identity()}
    }
    private const val MAX_META=1024*1024
    private const val MAX_DIRECTORY=16*1024*1024
    private val names=setOf("fabric.mod.json","quilt.mod.json","META-INF/neoforge.mods.toml","META-INF/mods.toml")
    private val valid=Regex("[a-z0-9][a-z0-9_.-]{0,63}")
    private val strict=jacksonObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    /** Little-endian view whose index 0 is [offset]. */
    private fun le(bytes:ByteArray,offset:Int=0):ByteBuffer=ByteBuffer.wrap(bytes,offset,bytes.size-offset).slice().order(ByteOrder.LITTLE_ENDIAN)
    private fun u16(b:ByteBuffer,at:Int)=b.getShort(at).toInt() and 0xffff
    private fun u32(b:ByteBuffer,at:Int)=b.getInt(at).toLong() and 0xffffffffL
    private fun fully(ranges:Ranges,offset:Long,length:Int):ByteArray {
        val out=java.io.ByteArrayOutputStream(length);var at=offset
        while(out.size()<length){val part=ranges.read(at,length-out.size());if(part.isEmpty())break;out.write(part,0,minOf(part.size,length-out.size()));at+=part.size}
        check(out.size()==length) {"ZIP 범위를 끝까지 읽지 못했습니다"};return out.toByteArray()
    }
    private class Entry(val method:Int,val flags:Int,val crc:Long,val compressed:Long,val size:Long,val local:Long)
    fun ids(size:Long,ranges:Ranges):Identity = runCatching {
        require(size in 22..(512L*1024*1024))
        val tailLength=minOf(size,65_557L).toInt();val tailStart=size-tailLength;val tail=fully(ranges,tailStart,tailLength)
        // The end record must be the only one whose comment ends exactly at the end of the file.
        val ends=(tail.size-22 downTo 0).filter {le(tail,it).getInt(0)==0x06054b50 && it+22+u16(le(tail,it),20)==tail.size}
        require(ends.size==1)
        val end=ends.single();val eocd=le(tail,end)
        require(u16(eocd,4)==0 && u16(eocd,6)==0) // single disk only
        val count=u16(eocd,10);require(count==u16(eocd,8) && count in 1..65534)
        val directorySize=u32(eocd,12);val directoryOffset=u32(eocd,16)
        require(directorySize in 46..MAX_DIRECTORY && directoryOffset!=0xffffffffL && directoryOffset+directorySize==tailStart+end)
        val directory=fully(ranges,directoryOffset,directorySize.toInt());var p=0
        val found=mutableMapOf<String,Entry>()
        repeat(count) {
            require(p+46<=directory.size)
            val h=le(directory,p);require(h.getInt(0)==0x02014b50)
            val nameLength=u16(h,28);val extra=u16(h,30);val comment=u16(h,32)
            require(p+46+nameLength+extra+comment<=directory.size && u16(h,34)==0)
            val name=String(directory,p+46,nameLength,Charsets.UTF_8)
            if(name in names) {
                val entry=Entry(u16(h,10),u16(h,8),u32(h,16),u32(h,20),u32(h,24),u32(h,42))
                require(found.put(name,entry)==null) // a duplicate metadata entry is ambiguous
            }
            p+=46+nameLength+extra+comment
        }
        require(p==directory.size)
        require(found.isNotEmpty())
        val ids=sortedSetOf<String>();val provides=sortedSetOf<String>()
        for((name,entry) in found) {
            require((entry.flags and 1)==0 && entry.method in setOf(0,8)) // encrypted or unsupported compression
            require(entry.compressed in 1..MAX_META && entry.size in 1..MAX_META && entry.local+30<=directoryOffset)
            if(entry.method==0)require(entry.compressed==entry.size)
            val header=le(fully(ranges,entry.local,30));require(header.getInt(0)==0x04034b50)
            val nameLength=u16(header,26);val extra=u16(header,28)
            require(u16(header,8)==entry.method && (u16(header,6) and 1)==0)
            if((u16(header,6) and 8)==0)require(u32(header,14)==entry.crc && u32(header,18)==entry.compressed && u32(header,22)==entry.size)
            require(String(fully(ranges,entry.local+30,nameLength),Charsets.UTF_8)==name)
            val start=entry.local+30+nameLength+extra;require(start+entry.compressed<=directoryOffset)
            val raw=fully(ranges,start,entry.compressed.toInt())
            val data=if(entry.method==0)raw else java.util.zip.Inflater(true).run {
                try {
                    setInput(raw);val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(65536)
                    while(!finished()){val n=inflate(buffer);if(n==0){require(!needsDictionary());if(needsInput())break};out.write(buffer,0,n);require(out.size()<=entry.size)}
                    require(finished() && remaining==0);out.toByteArray()
                } finally {end()}
            }
            require(data.size.toLong()==entry.size && java.util.zip.CRC32().apply {update(data)}.value==entry.crc)
            val parsed=parse(name,data);require(parsed.known)
            ids+=parsed.ids;provides+=parsed.provides
        }
        Identity(ids,provides-ids)
    }.getOrDefault(Identity.NONE)
    /** Strict: every declared ID must be valid, otherwise the whole file is unidentified. */
    internal fun parse(name:String,data:ByteArray):Identity = runCatching {
        fun id(value:com.fasterxml.jackson.databind.JsonNode):String {require(value.isTextual && valid.matches(value.asText()));return value.asText()}
        fun aliases(node:com.fasterxml.jackson.databind.JsonNode,objects:Boolean):Set<String> {
            if(node.isMissingNode || node.isNull)return emptySet();require(node.isArray)
            return node.map {if(objects && it.isObject)id(it.path("id")) else id(it)}.toSet()
        }
        val text=String(data,Charsets.UTF_8)
        when(name) {
            "fabric.mod.json" -> strict.readTree(text).let {node->require(node.isObject);Identity(setOf(id(node.path("id"))),aliases(node.path("provides"),false))}
            "quilt.mod.json" -> strict.readTree(text).let {root->require(root.isObject);val node=root.path("quilt_loader");require(node.isObject);Identity(setOf(id(node.path("id"))),aliases(node.path("provides"),true))}
            else -> {
                val toml=org.tomlj.Toml.parse(text);require(!toml.hasErrors())
                val mods=toml.getArray("mods");require(mods!=null && mods.size() in 1..64)
                Identity((0 until mods.size()).map {val value=mods.getTable(it)?.getString("modId");require(value!=null && valid.matches(value));value}.toSet())
            }
        }
    }.getOrDefault(Identity.NONE)
    fun local(file:java.nio.file.Path):Identity = runCatching {
        java.nio.channels.FileChannel.open(file,java.nio.file.StandardOpenOption.READ,java.nio.file.LinkOption.NOFOLLOW_LINKS).use {channel->
            ids(channel.size()) {offset,length->val buffer=ByteBuffer.allocate(minOf(length,1024*1024));val n=channel.read(buffer,offset);if(n<=0)ByteArray(0) else buffer.array().copyOf(n)}
        }
    }.getOrDefault(Identity.NONE)
}
