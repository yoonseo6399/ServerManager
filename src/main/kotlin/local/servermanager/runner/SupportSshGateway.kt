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
class SupportSshGateway(private val gateway:RunnerGateway,private val devices:RunnerRegistry,private val audit:AuditLog,manager:ServerManager?=null,private val accounts:AuthStore?=null):AbstractWebSocketHandler(),AutoCloseable {
    private val mapper=jacksonObjectMapper()
    private val sessions=ConcurrentHashMap<String,Lease>()
    private val standing=manager?.let {StandingSshStore(it.root)}
    private val standingWindow=90_000L
    private val maxStanding=16
    private val scheduler=Executors.newSingleThreadScheduledExecutor {r->Thread(r,"support-ssh-expiry").apply {isDaemon=true}}
    private val workers=Executors.newFixedThreadPool(maxStanding+6) {r->Thread(r,"support-ssh-bridge").apply {isDaemon=true}}
    private inner class Lease(val runner:String,val id:String,@Volatile var expiresAt:Long,val standingGrant:StandingSshGrant?=null,val control:WebSocketSession?=null):AutoCloseable {
        val listener=ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).apply { soTimeout=1000 }
        val port=listener.localPort
        val requestedAt=System.currentTimeMillis()
        @Volatile var deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos((expiresAt-requestedAt).coerceIn(0,1800000))
        @Volatile var lastTransportAt=requestedAt
        val ended=AtomicBoolean()
        val acceptLock=Any()
        @Volatile var socket:Socket?=null
        @Volatile var ws:WebSocketSession?=null
        @Volatile var transportOwner:WebSocketSession?=null
        @Volatile var stage="REQUESTED"
        @Volatile var hostPublicKey:String?=null
        @Volatile var fingerprint:String?=null
        @Volatile var runnerHome:String?=null
        fun view()=mapOf("standing" to (standingGrant!=null),"stage" to stage,"port" to port,"expiresAt" to expiresAt,"hostPublicKey" to hostPublicKey,"fingerprint" to fingerprint,"runnerHome" to runnerHome,"username" to "support")
        override fun close(){
            if(!ended.compareAndSet(false,true))return
            val transport=synchronized(this) {
                stage="CLOSED"
                runCatching {listener.close()}
                runCatching {socket?.close()}
                ws
            }
            runCatching {transport?.close()}
            if(standingGrant!=null)runCatching {standing?.clear(runner)}
            gateway.send(runner,RunnerMessage("support-ssh-stop",token=id))
            audit.append("system","runner support SSH closed $runner",200,"internal")
        }
    }
    init {
        gateway.standingSshDisconnected={runner,connection->
            sessions[runner]?.takeIf {it.standingGrant!=null && it.control===connection && !it.ended.get()}?.let {lease->
                // Shut the local listener and active stream immediately without taking the gateway lock.
                runCatching {lease.listener.close()};runCatching {lease.socket?.close()}
                runCatching {standing?.clear(runner)}
                runCatching {scheduler.execute {synchronized(this){if(sessions[runner]===lease)lease.close()}}}
            }
        }
        scheduler.scheduleAtFixedRate({runCatching {tick()}},1,1,TimeUnit.SECONDS)
    }
    private fun validOwner(grant:StandingSshGrant)=accounts?.account(grant.ownerId)?.let {it.owner && it.enabled && it.epoch==grant.ownerEpoch}==true
    private fun validStanding(grant:StandingSshGrant):Boolean =
        validOwner(grant) &&
        standing?.grant(grant.runnerId)==grant && devices.active(grant.runnerId)?.publicKey==grant.runnerSigningKey &&
        gateway.standingSshConsent(grant.runnerId)==grant.fingerprint && gateway.standingSshConsentId(grant.runnerId)==grant.consentId && gateway.standingSshConnection(grant.runnerId)!=null
    private fun validLease(lease:Lease):Boolean=lease.standingGrant?.let {validStanding(it) && gateway.standingSshConnection(lease.runner)===lease.control} ?: true
    private fun publish(lease:Lease) {
        val grant=lease.standingGrant ?: return
        val key=lease.hostPublicKey ?: return;val fp=lease.fingerprint ?: return
        standing?.publish(StandingSshInfo(lease.runner,lease.port,hostPublicKey=key,fingerprint=fp,expiresAt=lease.expiresAt,grantFingerprint=grant.fingerprint))
    }
    @Synchronized private fun tick(){
        val now=System.currentTimeMillis()
        sessions.values.filter {!it.ended.get()}.forEach {lease->
            if(System.nanoTime()>=lease.deadline || devices.active(lease.runner)==null || !validLease(lease) ||
                lease.stage=="REQUESTED" && now-lease.requestedAt>30000 ||
                lease.standingGrant!=null && lease.stage=="RECONNECTING" && now-lease.lastTransportAt>30000) {
                lease.close()
            } else if(lease.standingGrant!=null && lease.expiresAt-now<45_000) {
                if(gateway.send(lease.runner,RunnerMessage("support-ssh-renew",token=lease.id,detail=standingWindow.toString()))) {
                    lease.expiresAt=now+standingWindow;lease.deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(standingWindow)
                    if(lease.stage in setOf("READY","CONNECTED"))publish(lease)
                } else lease.close()
            }
        }
        standing?.all()?.forEach {grant->
            if(devices.active(grant.runnerId)?.publicKey!=grant.runnerSigningKey){standing.revoke(grant.runnerId);audit.append("system","standing support SSH device grant retired ${grant.runnerId}",200,"internal");return@forEach}
            if(validStanding(grant) && sessions[grant.runnerId]?.ended?.get()!=false) {
                val connection=gateway.standingSshConnection(grant.runnerId) ?: return@forEach
                val lease=Lease(grant.runnerId,UUID.randomUUID().toString(),now+standingWindow,grant,connection)
                sessions[grant.runnerId]=lease
                if(!gateway.send(grant.runnerId,RunnerMessage("support-ssh-start",detail=mapper.writeValueAsString(SupportSshCommand(lease.id,grant.publicKey,standingWindow,true,grant.consentId)))))lease.close()
            }
        }
    }
    @Synchronized fun authorizeStanding(runner:String,key:String,owner:String):Map<String,Any?> {
        val store=standing ?: error("상시 SSH 저장소가 없습니다")
        val fp=standingFingerprint(key);val device=devices.active(runner) ?: error("실행기를 찾을 수 없습니다")
        check(store.grant(runner)!=null || store.all().size<maxStanding) {"상시 SSH는 최대 ${maxStanding}개 실행기에 허용할 수 있습니다"}
        val creator=accounts?.account(owner)?.takeIf {it.owner && it.enabled} ?: error("소유자 권한을 확인하세요")
        val consentId=gateway.standingSshConsentId(runner)
        check(consentId!=null && gateway.standingSshConsent(runner)==fp && gateway.standingSshConnection(runner)!=null) {"실행기 설치자가 같은 공개키에 상시 SSH 동의한 뒤 다시 시도하세요"}
        sessions[runner]?.close()
        store.allow(StandingSshGrant(runner,device.publicKey,key,fp,owner,creator.epoch,consentId,System.currentTimeMillis()))
        audit.append(owner,"standing support SSH allowed $runner fingerprint=$fp",200,"web")
        tick();return standingStatus(runner)
    }
    @Synchronized fun revokeStanding(runner:String,owner:String) {
        standing?.revoke(runner)
        sessions[runner]?.takeIf {it.standingGrant!=null}?.close()
        audit.append(owner,"standing support SSH revoked $runner",200,"web")
    }
    @Synchronized fun standingStatus(runner:String):Map<String,Any?> {
        val grant=standing?.grant(runner);val lease=sessions[runner]?.takeIf {it.standingGrant==grant && grant!=null && !it.ended.get() && validLease(it)}
        val stage=when {grant==null->"OFF";!validOwner(grant)->"OWNER_REAPPROVAL_REQUIRED";!gateway.connected(runner)->"OFFLINE";!validStanding(grant)->"CONSENT_REQUIRED";lease==null->"WAITING";else->lease.stage}
        return mapOf("stage" to stage,"enabled" to (grant!=null),"consentFingerprint" to gateway.standingSshConsent(runner),"grantFingerprint" to grant?.fingerprint,
            "port" to lease?.port,"hostPublicKey" to lease?.hostPublicKey,"fingerprint" to lease?.fingerprint,"expiresAt" to lease?.expiresAt)
    }
    @Synchronized fun start(runner:String,request:SupportSshRequest):Map<String,Any?> {
        require(request.minutes in 1..30) {"진단 시간은 1~30분입니다"};SupportSshServer.parseKey(request.publicKey)
        val device=devices.active(runner) ?: error("실행기를 찾을 수 없습니다")
        check(gateway.connected(runner)) {"실행기를 연결하세요"}
        check(SignedUpdates.compare(device.version,"0.7.0-beta.49")>=0) {"실행기를 0.7.0-beta.49 이상으로 업데이트하세요"}
        check(standing?.grant(runner)==null) {"상시 SSH를 먼저 철회하세요"}
        sessions[runner]?.close()
        check(sessions.values.count {!it.ended.get() && it.standingGrant==null}<2) {"동시에 최대 두 실행기에서 SSH 진단을 사용할 수 있습니다"}
        val lease=Lease(runner,UUID.randomUUID().toString(),System.currentTimeMillis()+request.minutes*60000L);sessions[runner]=lease
        try {check(gateway.send(runner,RunnerMessage("support-ssh-start",detail=mapper.writeValueAsString(SupportSshCommand(lease.id,request.publicKey,request.minutes*60000L))))) {"실행기 연결이 끊겼습니다"}}
        catch(e:Exception){lease.close();throw e}
        return lease.view()
    }
    fun status(runner:String)=sessions[runner]?.takeIf {it.standingGrant==null}?.view() ?: mapOf("stage" to "OFF")
    fun stop(runner:String){sessions[runner]?.takeIf {it.standingGrant==null}?.close()}
    fun authorize(id:String,runner:String,token:String?):Boolean {
        val lease=sessions[runner] ?: return false
        return lease.id==id && !lease.ended.get() && lease.ws==null && System.nanoTime()<lease.deadline && validLease(lease) && gateway.authorized(runner,token)
    }
    override fun afterConnectionEstablished(session:WebSocketSession) {
        val lease=sessions[session.attributes["runner"]] ?: return session.close()
        synchronized(lease) {
            if(lease.id!=session.attributes["support"] || lease.ended.get() || lease.ws!=null || !validLease(lease)){session.close();return}
            session.binaryMessageSizeLimit=32768;session.textMessageSizeLimit=16384
            lease.transportOwner=session
            lease.ws=ConcurrentWebSocketSessionDecorator(session,10000,256*1024)
        }
    }
    private fun lease(session:WebSocketSession)=sessions[session.attributes["runner"]]?.takeIf {
        it.id==session.attributes["support"] && it.transportOwner===session && !it.ended.get() && validLease(it)
    }

    private fun disconnect(lease:Lease,session:WebSocketSession) {
        synchronized(lease) {
            if(lease.transportOwner!==session)return
            runCatching {lease.socket?.close()}
            lease.socket=null
            lease.transportOwner=null
            lease.ws=null
            lease.lastTransportAt=System.currentTimeMillis()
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
                lease.lastTransportAt=System.currentTimeMillis()
                publish(lease)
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
    @jakarta.annotation.PreDestroy override fun close(){gateway.standingSshDisconnected=null;sessions.values.forEach {it.close()};scheduler.shutdownNow();workers.shutdownNow()}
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
    data class StandingRequest(val publicKey:String,val confirmed:Boolean=false)
    @GetMapping("/standing") fun standing(@PathVariable id:String)=support.standingStatus(id)
    @PutMapping("/standing") fun enableStanding(@PathVariable id:String,@RequestBody body:StandingRequest,req:HttpServletRequest):Map<String,Any?>{
        freshDesktop(req);require(body.confirmed);return support.authorizeStanding(id,body.publicKey,req.userPrincipal.name)
    }
    @DeleteMapping("/standing") fun revokeStanding(@PathVariable id:String,req:HttpServletRequest)=support.revokeStanding(id,req.userPrincipal.name)
}
