package local.servermanager

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.security.auth.module.UnixSystem
import jakarta.annotation.PreDestroy
import jdk.net.ExtendedSocketOptions
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ConnectException
import java.net.StandardProtocolFamily.UNIX
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.*

/** Both ends verify the kernel peer. No loopback HTTP, token authentication or filesystem fallback. */
internal object LocalFiles {
    const val ENV="SERVER_MANAGER_LOCAL_ADMIN_DIR"
    val privateMode=PosixFilePermissions.fromString("rw-------")
    fun verify(path:Path,type:Int) {
        require(path.isAbsolute && path.normalize()==path && path.toRealPath()==path)
        val a=Files.readAttributes(path,"unix:uid,mode,nlink",NOFOLLOW_LINKS)
        require((a["uid"] as Number).toLong()==UnixSystem().uid)
        require((a["mode"] as Int) and 0xffff == type)
        if(type!=0x41c0) require((a["nlink"] as Number).toInt()==1)
    }
    fun directory(path:Path)=verify(path,0x41c0) // directory 0700
    fun file(path:Path)=verify(path,0x8180) // regular 0600
    fun socket(path:Path)=verify(path,0xc180) // socket 0600
    fun peer(dir:Path,connection:SocketChannel) {
        directory(dir)
        socket(dir.resolve("admin.sock"))
        val peer=connection.getOption(ExtendedSocketOptions.SO_PEERCRED)
        require(peer.user()==Files.getOwner(dir,NOFOLLOW_LINKS))
    }
    fun token(dir:Path,name:String,issue:()->Pair<AgentCredentialView,String>,revoke:(String)->Unit):AgentCredentialView {
        directory(dir)
        require(name.matches(Regex("[a-zA-Z0-9_-]{1,64}\\.token")))
        val file=dir.resolve(name)
        var created=false
        var issued:AgentCredentialView?=null
        try {
            Files.newByteChannel(file,setOf(CREATE_NEW,WRITE,NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(privateMode)).use {channel->
                created=true
                LocalFiles.file(file)
                val (view,secret)=issue()
                issued=view
                Channels.newOutputStream(channel).write((secret+"\n").toByteArray())
                LocalFiles.file(file)
            }
            return checkNotNull(issued)
        } catch(e:Exception) {
            issued?.let {revoke(it.id)}
            if(created) runCatching {file.deleteIfExists()}
            throw e
        }
    }
}

private val json=jacksonObjectMapper()
private const val MAX_REPLY=2*1024*1024
private fun SocketChannel.receive(max:Int):ByteArray {
    val input=DataInputStream(Channels.newInputStream(this))
    val n=input.readInt()
    require(n in 1..max)
    return ByteArray(n).also(input::readFully)
}
private fun SocketChannel.send(bytes:ByteArray) {
    val out=DataOutputStream(Channels.newOutputStream(this))
    out.writeInt(bytes.size);out.write(bytes);out.flush()
}

internal class LocalAdminSocket(private val dir:Path,private val dispatch:(List<String>)->Any):AutoCloseable {
    private val path=dir.resolve("admin.sock")
    private val server=ServerSocketChannel.open(UNIX)
    private val timer=Executors.newSingleThreadScheduledExecutor {Thread(it,"local-admin-timeout").apply {isDaemon=true}}
    // One slow catalogue lookup must not hold up an emergency command.
    private val slots=Semaphore(8)
    private val workers=Executors.newCachedThreadPool {Thread(it,"local-admin-request").apply {isDaemon=true}}
    private var inode:Any?=null
    private var lock:FileChannel?=null
    /**
     * A killed manager leaves its socket file behind, which kept the CLI off exactly when it is needed. The lock shows that no
     * other manager uses this folder and the connection test covers older versions without it. Only our own private socket that
     * nobody answers is removed; a link, a foreign file or a live manager still stops the start.
     */
    private fun clearStale() {
        val file=dir.resolve("admin.lock")
        lock=FileChannel.open(file,setOf(CREATE,WRITE,NOFOLLOW_LINKS),PosixFilePermissions.asFileAttribute(LocalFiles.privateMode))
        LocalFiles.file(file)
        requireNotNull(lock!!.tryLock())
        if(!path.exists(NOFOLLOW_LINKS))return
        LocalFiles.socket(path)
        repeat(3) {
            require(SocketChannel.open(UNIX).use {probe->try {probe.connect(UnixDomainSocketAddress.of(path));false} catch(_:ConnectException) {true}})
            Thread.sleep(50)
        }
        path.deleteExisting()
    }
    fun start() {
        try {
            LocalFiles.directory(dir)
            require(ExtendedSocketOptions.SO_PEERCRED in SocketChannel.open(UNIX).use {it.supportedOptions()})
            clearStale()
            server.bind(UnixDomainSocketAddress.of(path),8)
            inode=Files.getAttribute(path,"unix:ino",NOFOLLOW_LINKS)
            Files.setPosixFilePermissions(path,LocalFiles.privateMode)
            LocalFiles.socket(path)
            thread(name="local-admin",isDaemon=true) {
                while(server.isOpen) {
                    slots.acquireUninterruptibly()
                    val connection=runCatching {server.accept()}.getOrNull() ?: break
                    runCatching {workers.execute {try {runCatching {connection.use(::serve)}} finally {slots.release()}}}
                        .onFailure {connection.close();slots.release()}
                }
            }
        } catch(e:Exception) {close();throw e}
    }
    private fun serve(connection:SocketChannel) {
        val timeout=timer.schedule({connection.close()},30,TimeUnit.SECONDS)
        try {
            LocalFiles.peer(dir,connection)
            val args=json.readValue(connection.receive(16384),Array<String>::class.java)
            LocalFiles.peer(dir,connection)
            val response=try {mapOf("ok" to true,"data" to dispatch(args.toList()))}
            catch(e:LocalAdminError) {refusal(e)}
            catch(_:Exception) {mapOf("ok" to false,"error" to "denied_or_invalid")}
            val bytes=json.writeValueAsBytes(response)
            connection.send(if(bytes.size<=MAX_REPLY)bytes else json.writeValueAsBytes(refusal(LocalAdminError("too_large","결과가 너무 큽니다. --limit으로 줄이세요"))))
        } finally {timeout.cancel(false)}
    }
    override fun close() {
        server.close();timer.shutdownNow();workers.shutdown()
        runCatching {
            if(inode!=null && Files.getAttribute(path,"unix:ino",NOFOLLOW_LINKS)==inode) path.deleteIfExists()
        }
        runCatching {lock?.close()}
    }
}

@Component
class LocalAdminListener(private val commands:LocalAdminCommands) {
    private var socket:LocalAdminSocket?=null
    @EventListener(ApplicationReadyEvent::class) fun start() {
        val value=System.getenv(LocalFiles.ENV)?.takeIf {it.isNotBlank()} ?: return
        try {
            val dir=Path.of(value)
            socket=LocalAdminSocket(dir){commands.execute(dir,it)}.also {it.start()}
        } catch(_:Exception) {System.err.println("Local admin disabled: check Unix socket support, owner, permissions and path.")}
          catch(_:LinkageError) {System.err.println("Local admin disabled: unsupported runtime.")}
    }
    @PreDestroy fun close(){socket?.close()}
}

private fun refusal(e:LocalAdminError):Map<String,Any> =linkedMapOf<String,Any>("ok" to false,"error" to e.code,"message" to e.message,"exit" to e.exit).also {
    if(e.data!=null)it["data"]=e.data
}

internal object LocalAdminClient {
    private val finished=setOf("SUCCEEDED","FAILED","CANCELLED","INTERRUPTED")
    fun run(args:List<String>,env:Map<String,String>,out:(String)->Unit,pause:(Long)->Unit={Thread.sleep(it)}):Int {
        fun refused():Int {out("""{"ok":false,"error":"local_admin_unavailable","message":"관리 앱이 꺼져 있거나 ${LocalFiles.ENV} 폴더의 소켓을 쓸 수 없습니다","exit":${AgentCli.UNAVAILABLE}}""");return AgentCli.UNAVAILABLE}
        return try {
            if(args.isEmpty() || args.first() in setOf("help","--help","-h"))return print(out,LocalCommands.help(args.getOrNull(1)))
            if("--help" in args)return print(out,LocalCommands.help(args.first()))
            LocalCommands.check(args)
            val dir=Path.of(env.getValue(LocalFiles.ENV))
            LocalFiles.directory(dir)
            if(args.first()=="stage")return print(out,LocalStaging.command(dir,LocalOptions(args.drop(1))))
            val at=args.indexOf("--${LocalCommands.WAIT}")
            if(at<0) {
                val reply=call(dir,args)
                out(json.writeValueAsString(reply));exit(reply)
            } else {
                val seconds=args[at+1].toIntOrNull()?.takeIf {it in 1..7200} ?: throw LocalAdminError("usage","--${LocalCommands.WAIT} 은(는) 1~7200초입니다",AgentCli.USAGE)
                val reply=waitFor(dir,args.filterIndexed {i,_->i!=at && i!=at+1},seconds,pause)
                out(json.writeValueAsString(reply));exit(reply)
            }
        } catch(e:LocalAdminError) {out(json.writeValueAsString(refusal(e)));e.exit}
          catch(_:Exception) {refused()} catch(_:LinkageError) {refused()}
    }
    private fun print(out:(String)->Unit,data:Any):Int {out(json.writeValueAsString(mapOf("ok" to true,"data" to data)));return AgentCli.OK}
    private fun exit(reply:JsonNode)=if(reply.path("ok").asBoolean(false))AgentCli.OK else reply.path("exit").asInt(AgentCli.FORBIDDEN).takeIf {it in 1..9} ?: AgentCli.FORBIDDEN
    private fun call(dir:Path,args:List<String>):JsonNode {
        val path=dir.resolve("admin.sock")
        LocalFiles.socket(path)
        return SocketChannel.open(UNIX).use {connection->
            connection.connect(UnixDomainSocketAddress.of(path))
            LocalFiles.peer(dir,connection)
            connection.send(json.writeValueAsBytes(args))
            json.readTree(connection.receive(MAX_REPLY))
        }
    }
    /** Only the first request changes anything. Waiting repeats `job`, so a lost connection never repeats the work. */
    private fun waitFor(dir:Path,args:List<String>,seconds:Int,pause:(Long)->Unit):JsonNode {
        val first=call(dir,args)
        if(!first.path("ok").asBoolean(false))return first
        val id=first.path("data").path("job").path("id").asText("").ifEmpty {return first}
        val poll=if(args.first()=="job")args else listOf("job","--owner",args[args.indexOf("--owner")+1],"--id",id)
        val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds.toLong())
        var reply=first;var lost=0
        while(true) {
            val job=reply.path("data").path("job")
            val state=job.path("state").asText()
            if(state=="SUCCEEDED")return reply
            if(state in finished)return failure("job_${state.lowercase()}",job.path("message").asText(),AgentCli.INVALID,reply)
            if(System.nanoTime()>=end)return failure("still_running","아직 진행 중입니다. `sm-agent local job --id $id --wait N`으로 이어서 기다릴 수 있습니다",AgentCli.STILL_RUNNING,reply)
            pause(1000)
            // The manager may be restarting. The job record survives that.
            val next=try {call(dir,poll)} catch(e:Exception) {if(++lost>=60)return failure("local_admin_unavailable","관리 앱과 연결이 끊겼습니다. 작업 ID $id 를 나중에 확인하세요",AgentCli.UNAVAILABLE,reply);continue}
            lost=0
            if(!next.path("ok").asBoolean(false))return next
            reply=next
        }
    }
    private fun failure(code:String,message:String,exit:Int,reply:JsonNode)=json.valueToTree<JsonNode>(linkedMapOf("ok" to false,"error" to code,"message" to message,"exit" to exit,"data" to reply.path("data")))
}
