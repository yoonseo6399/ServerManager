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
    private val workers=Executors.newFixedThreadPool(2) {r->Thread(r,"support-ssh-bridge").apply {isDaemon=true}}
    private inner class Lease(val runner:String,val id:String,val expiresAt:Long):AutoCloseable {
        val listener=ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))
        val port=listener.localPort
        val requestedAt=System.currentTimeMillis()
        val deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos((expiresAt-requestedAt).coerceIn(0,1800000))
        val ended=AtomicBoolean()
        @Volatile var socket:Socket?=null
        @Volatile var ws:WebSocketSession?=null
        @Volatile var stage="REQUESTED"
        @Volatile var hostPublicKey:String?=null
        @Volatile var fingerprint:String?=null
        @Volatile var runnerHome:String?=null
        fun view()=mapOf("stage" to stage,"port" to port,"expiresAt" to expiresAt,"hostPublicKey" to hostPublicKey,"fingerprint" to fingerprint,"runnerHome" to runnerHome,"username" to "support")
        override fun close(){if(ended.compareAndSet(false,true)){stage="CLOSED";runCatching {listener.close()};runCatching {socket?.close()};runCatching {ws?.close()};gateway.send(runner,RunnerMessage("support-ssh-stop",token=id));audit.append("system","runner support SSH closed $runner",200,"internal")}}
    }
    init {scheduler.scheduleAtFixedRate({sessions.values.filter {!it.ended.get() && (System.nanoTime()>=it.deadline || !gateway.connected(it.runner) || devices.active(it.runner)==null || it.stage=="REQUESTED" && System.currentTimeMillis()-it.requestedAt>30000)}.forEach {it.close()}},1,1,TimeUnit.SECONDS)}
    @Synchronized fun start(runner:String,request:SupportSshRequest):Map<String,Any?> {
        require(request.minutes in 1..30) {"진단 시간은 1~30분입니다"};SupportSshServer.parseKey(request.publicKey)
        val device=devices.active(runner) ?: error("실행기를 찾을 수 없습니다")
        check(gateway.connected(runner)) {"실행기를 연결하세요"}
        check(SignedUpdates.compare(device.version,"0.7.0-beta.48")>=0) {"실행기를 0.7.0-beta.48 이상으로 업데이트하세요"}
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
            lease.ws=ConcurrentWebSocketSessionDecorator(session,10000,256*1024)
        }
    }
    private fun lease(session:WebSocketSession)=sessions[session.attributes["runner"]]?.takeIf {it.id==session.attributes["support"] && !it.ended.get()}
    override fun handleTextMessage(session:WebSocketSession,message:TextMessage) {
        val lease=lease(session) ?: return session.close()
        try {
            check(lease.stage=="REQUESTED" && message.payloadLength<=16384)
            val data=mapper.readTree(message.payload);val key=data.path("hostPublicKey").asText();val fingerprint=data.path("fingerprint").asText()
            val parsed=SupportSshServer.parseKey(key)
            check(org.apache.sshd.common.config.keys.KeyUtils.getFingerPrint(parsed)==fingerprint)
            lease.hostPublicKey=key;lease.fingerprint=fingerprint;lease.runnerHome=data.path("runnerHome").asText().take(4096);lease.stage="READY"
            audit.append("system","runner support SSH ready ${lease.runner} port=${lease.port} fingerprint=$fingerprint hostPublicKey=$key",200,"internal")
            workers.submit {
                try {
                    val socket=lease.listener.accept();lease.socket=socket;lease.listener.close();lease.stage="CONNECTED"
                    lease.ws!!.sendMessage(TextMessage("connect"))
                    val input=socket.getInputStream();val buffer=ByteArray(32768)
                    while(!lease.ended.get()){val n=input.read(buffer);if(n<0)break;lease.ws!!.sendMessage(BinaryMessage(buffer.copyOf(n)))}
                } catch(e:Exception){/* closed, expired, or lost transport */} finally {lease.close()}
            }
        } catch(e:Exception){lease.close()}
    }
    override fun handleBinaryMessage(session:WebSocketSession,message:BinaryMessage) {
        val lease=lease(session) ?: return session.close()
        if(message.payloadLength>32768 || lease.socket==null){lease.close();return}
        val deadline=scheduler.schedule({lease.close()},10,TimeUnit.SECONDS)
        try {val bytes=ByteArray(message.payload.remaining());message.payload.get(bytes);lease.socket!!.getOutputStream().write(bytes)}
        catch(e:Exception){lease.close()}finally {deadline.cancel(false)}
    }
    override fun afterConnectionClosed(session:WebSocketSession,status:CloseStatus){lease(session)?.close()}
    override fun handleTransportError(session:WebSocketSession,exception:Throwable){lease(session)?.close()}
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
