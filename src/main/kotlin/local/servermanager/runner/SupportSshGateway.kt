package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import jakarta.servlet.http.HttpServletRequest
import org.springframework.stereotype.Service
import org.springframework.context.annotation.Configuration
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException
import org.springframework.http.HttpStatus
import org.springframework.http.server.ServerHttpRequest
import org.springframework.http.server.ServerHttpResponse
import org.springframework.web.socket.*
import org.springframework.web.socket.handler.AbstractWebSocketHandler
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator
import org.springframework.web.socket.config.annotation.*
import org.springframework.web.socket.server.HandshakeInterceptor
import java.net.ServerSocket
import java.net.InetAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

@Service
class SupportSshGateway(private val gateway:RunnerGateway,private val devices:RunnerRegistry,private val audit:AuditLog):AbstractWebSocketHandler(),AutoCloseable {
    private val mapper=jacksonObjectMapper()
    private val sessions=ConcurrentHashMap<String,Lease>()
    private val scheduler=Executors.newSingleThreadScheduledExecutor {r->Thread(r,"support-ssh-expiry").apply {isDaemon=true}}
    private val workers=Executors.newFixedThreadPool(4) {r->Thread(r,"support-ssh-bridge").apply {isDaemon=true}}
    private inner class Lease(val runner:String,val id:String,val expiresAt:Long):AutoCloseable {
        val listener=ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).apply { soTimeout=1000 }
        val port=listener.localPort
        val requestedAt=System.currentTimeMillis()
        val deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos((expiresAt-requestedAt).coerceIn(0,1800000))
        val ended=AtomicBoolean()
        val acceptLock=Any()
        @Volatile var socket:Socket?=null
        @Volatile var ws:WebSocketSession?=null
        @Volatile var transportOwner:WebSocketSession?=null
        @Volatile var stage="REQUESTED"
        @Volatile var hostPublicKey:String?=null
        @Volatile var fingerprint:String?=null
        @Volatile var runnerHome:String?=null
        fun view()=mapOf("stage" to stage,"port" to port,"expiresAt" to expiresAt,"hostPublicKey" to hostPublicKey,"fingerprint" to fingerprint,"runnerHome" to runnerHome,"username" to "support")
        override fun close(){
            if(!ended.compareAndSet(false,true))return
            val transport=synchronized(this) {
                stage="CLOSED"
                runCatching {listener.close()}
                runCatching {socket?.close()}
                ws
            }
            runCatching {transport?.close()}
            gateway.send(runner,RunnerMessage("support-ssh-stop",token=id))
            audit.append("system","runner support SSH closed $runner",200,"internal")
        }
    }
    init {scheduler.scheduleAtFixedRate({sessions.values.filter {!it.ended.get() && (System.nanoTime()>=it.deadline || devices.active(it.runner)==null || it.stage=="REQUESTED" && System.currentTimeMillis()-it.requestedAt>30000)}.forEach {it.close()}},1,1,TimeUnit.SECONDS)}
    @Synchronized fun start(runner:String,request:SupportSshRequest):Map<String,Any?> {
        require(request.minutes in 1..30) {"진단 시간은 1~30분입니다"};SupportSshServer.parseKey(request.publicKey)
        val device=devices.active(runner) ?: error("실행기를 찾을 수 없습니다")
        check(gateway.connected(runner)) {"실행기를 연결하세요"}
        check(SignedUpdates.compare(device.version,"0.7.0-beta.49")>=0) {"실행기를 0.7.0-beta.49 이상으로 업데이트하세요"}
        sessions[runner]?.close()
        check(sessions.values.count {!it.ended.get()}<2) {"동시에 최대 두 실행기에서 SSH 진단을 사용할 수 있습니다"}
        val lease=Lease(runner,UUID.randomUUID().toString(),System.currentTimeMillis()+request.minutes*60000L);sessions[runner]=lease
        try {check(gateway.send(runner,RunnerMessage("support-ssh-start",detail=mapper.writeValueAsString(SupportSshCommand(lease.id,request.publicKey,request.minutes*60000L))))) {"실행기 연결이 끊겼습니다"}}
        catch(e:Exception){lease.close();throw e}
        return lease.view()
    }
    fun status(runner:String)=sessions[runner]?.view() ?: mapOf("stage" to "OFF")
    fun stop(runner:String){sessions[runner]?.close()}
    fun authorize(id:String,runner:String,token:String?):Boolean {
        val lease=sessions[runner] ?: return false
        return lease.id==id && !lease.ended.get() && lease.ws==null && System.nanoTime()<lease.deadline && gateway.authorized(runner,token)
    }
    override fun afterConnectionEstablished(session:WebSocketSession) {
        val lease=sessions[session.attributes["runner"]] ?: return session.close()
        synchronized(lease) {
            if(lease.id!=session.attributes["support"] || lease.ended.get() || lease.ws!=null){session.close();return}
            session.binaryMessageSizeLimit=32768;session.textMessageSizeLimit=16384
            lease.transportOwner=session
            lease.ws=ConcurrentWebSocketSessionDecorator(session,10000,256*1024)
        }
    }
    private fun lease(session:WebSocketSession)=sessions[session.attributes["runner"]]?.takeIf {
        it.id==session.attributes["support"] && it.transportOwner===session && !it.ended.get()
    }

    private fun disconnect(lease:Lease,session:WebSocketSession) {
        synchronized(lease) {
            if(lease.transportOwner!==session)return
            runCatching {lease.socket?.close()}
            lease.socket=null
            lease.transportOwner=null
            lease.ws=null
            if(!lease.ended.get())lease.stage=if(lease.hostPublicKey==null)"REQUESTED" else "RECONNECTING"
        }
        runCatching {session.close()}
    }

    override fun handleTextMessage(session:WebSocketSession,message:TextMessage) {
        val lease=lease(session) ?: return session.close()
        try {
            val transport=synchronized(lease) {
                check(lease.transportOwner===session && lease.stage in setOf("REQUESTED","RECONNECTING") && message.payloadLength<=16384)
                val data=mapper.readTree(message.payload)
                val key=data.path("hostPublicKey").asText()
                val fingerprint=data.path("fingerprint").asText()
                val parsed=SupportSshServer.parseKey(key)
                check(org.apache.sshd.common.config.keys.KeyUtils.getFingerPrint(parsed)==fingerprint)
                check(lease.hostPublicKey==null || lease.hostPublicKey==key)
                if(lease.hostPublicKey==null) {
                    audit.append("system","runner support SSH ready ${lease.runner} port=${lease.port} fingerprint=$fingerprint hostPublicKey=$key",200,"internal")
                }
                lease.hostPublicKey=key
                lease.fingerprint=fingerprint
                lease.runnerHome=data.path("runnerHome").asText().take(4096)
                lease.stage="READY"
                checkNotNull(lease.ws)
            }
            workers.submit {
                try {
                    while(lease(session)===lease) {
                        val socket=try {
                            synchronized(lease.acceptLock) {
                                if(lease(session)!==lease)return@submit
                                lease.listener.accept()
                            }
                        } catch(_:java.net.SocketTimeoutException){continue}
                        socket.use {
                            synchronized(lease) {
                                if(lease(session)!==lease)return@submit
                                lease.socket=socket
                                lease.stage="CONNECTED"
                            }
                            transport.sendMessage(TextMessage("connect"))
                            val input=socket.getInputStream()
                            val buffer=ByteArray(32768)
                            while(lease(session)===lease) {
                                val n=input.read(buffer)
                                if(n<0)break
                                transport.sendMessage(BinaryMessage(buffer.copyOf(n)))
                            }
                        }
                        break
                    }
                } catch(_:Exception) {
                    // Transport or SSH stream ended. The runner can reconnect on the same grant.
                } finally {disconnect(lease,session)}
            }
        } catch(_:Exception){disconnect(lease,session)}
    }

    override fun handleBinaryMessage(session:WebSocketSession,message:BinaryMessage) {
        val lease=lease(session) ?: return session.close()
        val socket=lease.socket
        if(message.payloadLength>32768 || socket==null){disconnect(lease,session);return}
        val deadline=scheduler.schedule({disconnect(lease,session)},10,TimeUnit.SECONDS)
        try {
            val bytes=ByteArray(message.payload.remaining())
            message.payload.get(bytes)
            socket.getOutputStream().write(bytes)
        } catch(_:Exception){disconnect(lease,session)} finally {deadline.cancel(false)}
    }

    override fun afterConnectionClosed(session:WebSocketSession,status:CloseStatus){lease(session)?.let {disconnect(it,session)}}
    override fun handleTransportError(session:WebSocketSession,exception:Throwable){lease(session)?.let {disconnect(it,session)}}
    @jakarta.annotation.PreDestroy override fun close(){sessions.values.forEach {it.close()};scheduler.shutdownNow();workers.shutdownNow()}
}

@Configuration
class SupportSshSocketConfig(private val support:SupportSshGateway,private val settings:SecuritySettings):WebSocketConfigurer {
    override fun registerWebSocketHandlers(registry:WebSocketHandlerRegistry) {
        registry.addHandler(support,"/api/runners/support-ssh/socket/*").setAllowedOrigins(settings.origin).addInterceptors(object:HandshakeInterceptor {
            override fun beforeHandshake(request:ServerHttpRequest,response:ServerHttpResponse,handler:WebSocketHandler,attributes:MutableMap<String,Any>):Boolean {
                val id=request.uri.path.substringAfterLast('/');val runner=request.headers.getFirst("X-SM-Runner-Id")
                if(runner==null || !support.authorize(id,runner,request.headers.getFirst("X-SM-Session"))){response.setStatusCode(HttpStatus.FORBIDDEN);return false}
                attributes["runner"]=runner;attributes["support"]=id;return true
            }
            override fun afterHandshake(request:ServerHttpRequest,response:ServerHttpResponse,handler:WebSocketHandler,exception:Exception?){}
        })
    }
}

@RestController
@RequestMapping("/api/admin/runners/{id}/support-ssh")
class SupportSshApi(private val support:SupportSshGateway,private val audit:AuditLog) {
    @GetMapping fun status(@PathVariable id:String)=support.status(id)
    @PostMapping fun start(@PathVariable id:String,@RequestBody body:SupportSshRequest,req:HttpServletRequest):Map<String,Any?> {
        val verified=req.getSession(false)?.getAttribute("sm.verified") as? Long ?: 0
        if(System.currentTimeMillis()-verified>300000)throw ResponseStatusException(HttpStatus.PRECONDITION_REQUIRED,"패스키로 다시 인증하세요")
        val result=support.start(id,body);audit.append(req.userPrincipal.name,"runner support SSH enabled $id ${body.minutes}min",200,"web");return result
    }
    @DeleteMapping fun stop(@PathVariable id:String,req:HttpServletRequest){support.stop(id);audit.append(req.userPrincipal.name,"runner support SSH stopped $id",200,"web")}
}
