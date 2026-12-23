package local.servermanager

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.time.Duration

/**
 * `sm-agent`: JSON-in/JSON-out client for the agent API. Every invocation prints exactly one JSON object on stdout.
 * The token is read from a 0600 file (or stdin), never from argv, and is never printed.
 */
object AgentCli {
    const val OK=0;const val FAILURE=1;const val USAGE=2;const val AUTH=3;const val FORBIDDEN=4;const val NOT_FOUND=5;const val INVALID=6;const val UNAVAILABLE=7;const val RATE_LIMITED=8
    private val mapper=jacksonObjectMapper()
    class CliError(val exit:Int,val code:String,override val message:String,val status:Int?=null):Exception(message)

    val usage="""
        sm-agent — ServerManager agent CLI (read-only, JSON output)

        Usage: sm-agent [--url URL] [--token-file PATH | --token-stdin] <command>

          whoami                          Show this credential's scopes, allow-lists and expiry
                                          (expiresAt=null and noExpiry=true for a no-expiry token)
          runners list                    Allow-listed runners: online, version, last heartbeat,
                                          assigned server states, relay link states (scope runners:read)
          runners status <id>             One runner from the same list (exit 5 if not visible)
          instances list                  Allow-listed servers            (scope instances:read)
          instances status <id>           One server's status             (scope instances:read)
          logs <id> [--limit N] [--after CURSOR]
                                          Sanitized recent log lines      (scope logs:read)
          import plan --zip PATH --name NAME --loader L --minecraft V --loader-version V
                      [--runner ID] [--port P] [--memory MB]
                                          Dry-run a new-server ZIP import (scope import:plan). Inspects
                                          the ZIP locally, uploads nothing, creates/starts nothing.

        Environment: SM_AGENT_URL (default http://127.0.0.1:8787), SM_AGENT_TOKEN_FILE.
        The token file must be readable only by you (chmod 600). Tokens are never accepted as arguments.
        A file saved with the web UI's "파일로 저장" button works as-is after: chmod 600 <file>.
        Exit codes: 0 ok, 2 usage, 3 auth (invalid/expired/revoked), 4 forbidden (scope/allow-list),
                    5 not found, 6 invalid request or failed plan, 7 unavailable, 8 rate limited, 1 other.
    """.trimIndent()

    fun run(args:Array<String>,env:Map<String,String> = System.getenv(),stdin:()->String={System.`in`.bufferedReader().readLine() ?: ""},out:(String)->Unit={ System.out.write((it+"\n").toByteArray(Charsets.UTF_8)); System.out.flush() }):Int {
        return try {
            val parsed=parse(args.toList())
            if(parsed.command.isEmpty() || parsed.command.first() in setOf("help","--help","-h")) {out(mapper.writeValueAsString(mapOf("ok" to true,"usage" to usage)));return OK}
            val (data,exit)=execute(parsed,env,stdin)
            out(mapper.writeValueAsString(mapOf("ok" to (exit==OK),"data" to data)));exit
        } catch(e:CliError) {
            out(mapper.writeValueAsString(mapOf("ok" to false,"error" to linkedMapOf("code" to e.code,"message" to e.message,"status" to e.status))));e.exit
        } catch(e:Exception) {
            out(mapper.writeValueAsString(mapOf("ok" to false,"error" to mapOf("code" to "client_error","message" to (e.message ?: e.javaClass.simpleName).take(500)))));FAILURE
        }
    }

    data class Parsed(val command:List<String>,val options:Map<String,String>,val flags:Set<String>)
    private val valued=setOf("url","token-file","limit","after","zip","name","loader","minecraft","loader-version","runner","port","memory")
    private val switches=setOf("token-stdin")
    fun parse(args:List<String>):Parsed {
        val command=mutableListOf<String>();val options=mutableMapOf<String,String>();val flags=mutableSetOf<String>()
        var i=0
        while(i<args.size) {
            val a=args[i]
            if(a.startsWith("--") && a!="--help") {
                val key=a.removePrefix("--").substringBefore('=')
                if(key in setOf("token","bearer","api-key","password"))throw CliError(USAGE,"token_in_argv","토큰을 인수로 넘기지 마세요. --token-file 또는 --token-stdin을 사용하세요")
                if(key in switches){flags+=key;i++;continue}
                if(key !in valued)throw CliError(USAGE,"usage","알 수 없는 옵션 --$key")
                val value=if('=' in a)a.substringAfter('=') else args.getOrNull(++i) ?: throw CliError(USAGE,"usage","--$key 값이 필요합니다")
                options[key]=value
            } else command+=a
            i++
        }
        return Parsed(command,options,flags)
    }

    private fun baseUrl(raw:String):URI {
        val uri=runCatching {URI(raw.trimEnd('/'))}.getOrNull() ?: throw CliError(USAGE,"usage","잘못된 URL입니다")
        val host=uri.host ?: throw CliError(USAGE,"usage","잘못된 URL입니다")
        if(uri.userInfo!=null || uri.query!=null || uri.fragment!=null || !uri.path.isNullOrEmpty())throw CliError(USAGE,"usage","URL에는 경로·쿼리·인증 정보를 넣지 마세요")
        val loopback=host in setOf("127.0.0.1","localhost","[::1]","::1")
        if(!(uri.scheme=="https" || (uri.scheme=="http" && loopback)))throw CliError(USAGE,"insecure_url","루프백이 아닌 주소는 https만 허용합니다")
        return uri
    }

    /** Refuses group/other-readable or symlinked token files, the same rule ssh applies to private keys. */
    fun readToken(path:Path):String {
        if(Files.isSymbolicLink(path) || !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))throw CliError(USAGE,"token_file","토큰 파일이 없거나 일반 파일이 아닙니다")
        val perms=runCatching {Files.getPosixFilePermissions(path,LinkOption.NOFOLLOW_LINKS)}.getOrNull()
        if(perms!=null && perms.any {it in setOf(PosixFilePermission.GROUP_READ,PosixFilePermission.GROUP_WRITE,PosixFilePermission.OTHERS_READ,PosixFilePermission.OTHERS_WRITE)})
            throw CliError(USAGE,"token_file_permissions","토큰 파일 권한이 너무 넓습니다. chmod 600 <토큰 파일> 로 바꾸세요")
        if(Files.size(path)>512)throw CliError(USAGE,"token_file","토큰 파일 형식이 잘못되었습니다")
        return Files.readString(path).trim()
    }

    private fun token(p:Parsed,env:Map<String,String>,stdin:()->String):String {
        val value=when {
            "token-stdin" in p.flags->stdin().trim()
            p.options["token-file"]!=null->readToken(Path.of(p.options.getValue("token-file")))
            env["SM_AGENT_TOKEN_FILE"]?.isNotBlank()==true->readToken(Path.of(env.getValue("SM_AGENT_TOKEN_FILE")))
            else->throw CliError(USAGE,"missing_token","SM_AGENT_TOKEN_FILE, --token-file 또는 --token-stdin으로 토큰을 지정하세요")
        }
        if(!value.matches(Regex("sma1\\.[a-f0-9]{32}\\.[A-Za-z0-9_-]{43}")))throw CliError(AUTH,"invalid_token","토큰 형식이 올바르지 않습니다")
        return value
    }

    private fun execute(p:Parsed,env:Map<String,String>,stdin:()->String):Pair<Any?,Int> {
        val c=p.command
        fun arg(n:Int,what:String)=c.getOrNull(n) ?: throw CliError(USAGE,"usage","$what 이(가) 필요합니다. sm-agent help 참고")
        fun option(name:String)=p.options[name] ?: throw CliError(USAGE,"usage","--$name 이(가) 필요합니다")
        fun int(name:String,default:Int?)=(p.options[name] ?: default?.toString())?.let {it.toIntOrNull() ?: throw CliError(USAGE,"usage","--$name 은(는) 정수입니다")}
        fun enc(s:String)=URLEncoder.encode(s,Charsets.UTF_8)
        // Validate the command before touching the token so usage errors never need a credential.
        val request:Pair<String,Any?> = when {
            c==listOf("whoami")->"GET /whoami" to null
            c==listOf("runners","list")->"GET /runners" to null
            c.size==3 && c[0]=="runners" && c[1]=="status"->"GET /runners" to c[2]
            c==listOf("instances","list")->"GET /instances" to null
            c.size==3 && c[0]=="instances" && c[1]=="status"->"GET /instances/${enc(arg(2,"서버 ID"))}" to null
            c.size==2 && c[0]=="logs"->{
                val limit=int("limit",100)!!;if(limit !in 1..500)throw CliError(USAGE,"usage","--limit 은 1~500입니다")
                val after=p.options["after"]?.let {it.toLongOrNull()?.takeIf {v->v>=0} ?: throw CliError(USAGE,"usage","--after 는 0 이상의 정수입니다")}
                "GET /instances/${enc(c[1])}/logs?limit=$limit"+(after?.let {"&after=$it"} ?: "") to null
            }
            c==listOf("import","plan")->"POST /import-plan" to importBody(p,::option,::int)
            else->throw CliError(USAGE,"usage","알 수 없는 명령입니다: ${c.joinToString(" ").take(100)}. sm-agent help 참고")
        }
        val base=baseUrl(p.options["url"] ?: env["SM_AGENT_URL"] ?: "http://127.0.0.1:8787")
        val runnerFilter=if(request.first=="GET /runners")request.second as String? else null
        val response=call(base,token(p,env,stdin),request.first,if(runnerFilter!=null)null else request.second).let {r->
            if(runnerFilter==null)r else r.firstOrNull {it.path("id").asText()==runnerFilter} ?: throw CliError(NOT_FOUND,"runner_not_visible","이 자격 증명으로 볼 수 있는 실행기가 아닙니다")
        }
        val exit=if(request.first=="POST /import-plan" && response.path("ok").asBoolean(false).not()) INVALID else OK
        return mapper.convertValue(response,Any::class.java) to exit
    }

    private fun importBody(p:Parsed,option:(String)->String,int:(String,Int?)->Int?):Map<String,Any?> {
        val zip=Path.of(option("zip"))
        if(!Files.isRegularFile(zip) || !zip.fileName.toString().endsWith(".zip",true))throw CliError(USAGE,"usage","--zip 은 존재하는 .zip 파일이어야 합니다")
        // Local, read-only inspection: entries are validated but nothing is extracted or executed.
        val plan=try {ServerArchiveFormat.inspect(zip,zip.fileName.toString())} catch(e:Exception) {throw CliError(INVALID,"invalid_archive",(e.message ?: "ZIP을 읽을 수 없습니다").take(300))}
        val archive=linkedMapOf("filename" to zip.fileName.toString(),"size" to Files.size(zip),"files" to plan.files,"bytes" to plan.bytes,"root" to plan.root,
            "loader" to plan.loader,"minecraft" to plan.minecraft,"loaderVersion" to plan.loaderVersion,"entryJar" to plan.entryJar,"warnings" to plan.warnings.take(20))
        return linkedMapOf("name" to option("name"),"loader" to option("loader"),"minecraft" to option("minecraft"),"loaderVersion" to option("loader-version"),
            "runnerId" to p.options["runner"],"port" to int("port",25565),"memoryMb" to int("memory",2048),"archive" to archive)
    }

    private val http=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(10)).build()
    private fun call(base:URI,token:String,request:String,body:Any?):JsonNode {
        val (method,path)=request.split(' ',limit=2)
        val builder=HttpRequest.newBuilder(URI.create(base.toString()+"/api/agent/v1"+path)).timeout(Duration.ofSeconds(30))
            .header("Authorization","Bearer $token").header("Accept","application/json")
        if(method=="POST")builder.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))) else builder.GET()
        val response=try {http.send(builder.build(),HttpResponse.BodyHandlers.ofString())}
            catch(e:java.io.IOException) {throw CliError(UNAVAILABLE,"unreachable","서버에 연결할 수 없습니다: ${base}")}
        val json=runCatching {mapper.readTree(response.body())}.getOrNull()
        val status=response.statusCode()
        if(status in 200..299 && json!=null)return json
        val code=json?.path("error")?.asText()?.takeIf {it.isNotEmpty()} ?: "http_$status"
        val message=(json?.path("message")?.asText()?.takeIf {it.isNotEmpty()} ?: "HTTP $status").replace(Regex("sma1\\.[A-Za-z0-9._-]+"),"[REDACTED]").take(500)
        throw CliError(when(status) {401->AUTH;403->FORBIDDEN;404->NOT_FOUND;400,409,422->INVALID;429->RATE_LIMITED;in 300..399,in 500..599->UNAVAILABLE;else->FAILURE},code,message,status)
    }
}
