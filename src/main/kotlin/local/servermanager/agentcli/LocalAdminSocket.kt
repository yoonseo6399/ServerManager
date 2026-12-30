package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.security.auth.module.UnixSystem
import jakarta.annotation.PreDestroy
import jdk.net.ExtendedSocketOptions
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.StandardProtocolFamily.UNIX
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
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
    private var inode:Any?=null
    fun start() {
        try {
            LocalFiles.directory(dir)
            require(ExtendedSocketOptions.SO_PEERCRED in SocketChannel.open(UNIX).use {it.supportedOptions()})
            require(!path.exists(NOFOLLOW_LINKS))
            server.bind(UnixDomainSocketAddress.of(path),8)
            inode=Files.getAttribute(path,"unix:ino",NOFOLLOW_LINKS)
            Files.setPosixFilePermissions(path,LocalFiles.privateMode)
            LocalFiles.socket(path)
            thread(name="local-admin",isDaemon=true) {
                while(server.isOpen) {
                    val connection=runCatching {server.accept()}.getOrNull() ?: break
                    runCatching {connection.use(::serve)}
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
            catch(_:Exception) {mapOf("ok" to false,"error" to "denied_or_invalid")}
            connection.send(json.writeValueAsBytes(response))
        } finally {timeout.cancel(false)}
    }
    override fun close() {
        server.close();timer.shutdownNow()
        runCatching {
            if(inode!=null && Files.getAttribute(path,"unix:ino",NOFOLLOW_LINKS)==inode) path.deleteIfExists()
        }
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

internal object LocalAdminClient {
    fun run(args:List<String>,env:Map<String,String>,out:(String)->Unit):Int {
        fun refused():Int {out("""{"ok":false,"error":"local_admin_unavailable"}""");return AgentCli.UNAVAILABLE}
        return try {
            val dir=Path.of(env.getValue(LocalFiles.ENV))
            LocalFiles.directory(dir)
            val path=dir.resolve("admin.sock")
            LocalFiles.socket(path)
            SocketChannel.open(UNIX).use {connection->
                connection.connect(UnixDomainSocketAddress.of(path))
                LocalFiles.peer(dir,connection)
                connection.send(json.writeValueAsBytes(args))
                val reply=json.readTree(connection.receive(2*1024*1024))
                out(json.writeValueAsString(reply))
                if(reply.path("ok").asBoolean(false)) AgentCli.OK else AgentCli.FORBIDDEN
            }
        } catch(_:Exception) {refused()} catch(_:LinkageError) {refused()}
    }
}
