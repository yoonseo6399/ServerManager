package local.servermanager

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import kotlin.io.path.*

/**
 * Scopes an owner can grant to a machine (agent) identity. Everything is read-only except [IMPORT_PLAN],
 * which is still a dry-run: it validates a proposed import and never writes, uploads, assigns or starts anything.
 */
object AgentScopes {
    const val INSTANCES_READ="instances:read"
    const val RUNNERS_READ="runners:read"
    const val LOGS_READ="logs:read"
    const val IMPORT_PLAN="import:plan"
    val all=setOf(INSTANCES_READ,RUNNERS_READ,LOGS_READ,IMPORT_PLAN)
    val defaults=setOf(INSTANCES_READ)
    /** A credential without an expiry may only hold these read-only diagnostic scopes (no dry-run planning either). */
    val noExpiryAllowed=setOf(INSTANCES_READ,RUNNERS_READ,LOGS_READ)
}

/**
 * Stored record. Only the SHA-256 of the secret is kept; the secret itself is shown to the owner once.
 * Expiry is explicit: either [noExpiry]=false with a finite [expiresAt], or [noExpiry]=true with [expiresAt]=null. Records written
 * before the no-expiry option have no `noExpiry` field and therefore load as finite. Any other combination is treated as expired.
 */
data class AgentCredential(val id:String,val name:String,val tokenHash:String,val createdBy:String,val creatorEpoch:Int,
    val createdAt:String,val expiresAt:String?,val scopes:Set<String>,val instanceIds:Set<String>,val runnerIds:Set<String>,
    val revokedAt:String?=null,val revokedBy:String?=null,val noExpiry:Boolean=false) {
    /** The finite end, or null for a valid no-expiry record. Throws for an inconsistent record so callers fail closed. */
    fun end():Instant? = when {
        noExpiry && expiresAt==null->null
        !noExpiry && expiresAt!=null->Instant.parse(expiresAt)
        else->throw IllegalStateException("inconsistent expiry")
    }
    fun expiredAt(now:Instant)=runCatching {end()?.let {!now.isBefore(it)} ?: false}.getOrDefault(true)
}
/**
 * Issuing request. Finite (default, backward compatible): omit [noExpiry] and optionally give [ttlMinutes] (default 60).
 * No expiry: [noExpiry]=true, [acknowledgeNoExpiry]=true and no [ttlMinutes]. Mixing the two is rejected rather than guessed.
 */
data class AgentCredentialRequest(val name:String,val ttlMinutes:Int?=null,val scopes:Set<String> = AgentScopes.defaults,
    val instanceIds:Set<String> = emptySet(),val runnerIds:Set<String> = emptySet(),
    /** Raw JSON values on purpose: only a literal JSON true/false is accepted, so "true", 1 or "yes" cannot be coerced into a no-expiry grant. */
    val noExpiry:Any?=null,val acknowledgeNoExpiry:Any?=null) {
    private fun flag(value:Any?,field:String):Boolean=when(value) {null->false;is Boolean->value;else->throw IllegalArgumentException("$field 은(는) JSON true/false여야 합니다")}
    fun noExpiryFlag()=flag(noExpiry,"noExpiry")
    fun acknowledgeFlag()=flag(acknowledgeNoExpiry,"acknowledgeNoExpiry")
}
data class AgentCredentialView(val id:String,val name:String,val createdBy:String,val createdAt:String,val expiresAt:String?,
    val scopes:Set<String>,val instanceIds:Set<String>,val runnerIds:Set<String>,val status:String,val revokedAt:String?,val lastUsedAt:String?,val noExpiry:Boolean=false)
data class AgentCredentialFile(val credentials:List<AgentCredential> = emptyList())

/** The authenticated machine identity for one request. Effective access is always the grant intersected with the issuing owner's current access. */
data class AgentPrincipal(val credential:AgentCredential,val creator:Account) {
    val id get()=credential.id
    fun has(scope:String)=scope in credential.scopes
}

/** [reason] is set only on failure: invalid_token, expired, revoked, credential_owner_changed. */
data class AgentAuthResult(val principal:AgentPrincipal?,val reason:String?)

class AgentCredentialStore(private val directory:Path,@Volatile internal var clock:()->Instant={Instant.now()}) {
    companion object {
        const val PREFIX="sma1"
        const val MIN_TTL_MINUTES=5
        const val MAX_TTL_MINUTES=24*60
        const val DEFAULT_TTL_MINUTES=60
        const val MAX_ACTIVE=20
        private val tokenPattern=Regex("$PREFIX\\.([a-f0-9]{32})\\.([A-Za-z0-9_-]{43})")
        private val idPattern=Regex("[a-f0-9]{32}")
        private val namePattern=Regex("[\\p{L}\\p{N} _.-]{1,60}")
        private val objectId=Regex("[A-Za-z0-9-]{1,64}")
    }
    private val mapper=jacksonObjectMapper()
    private val random=SecureRandom()
    private val file=directory.resolve("credentials.json")
    private val lastUsed=java.util.concurrent.ConcurrentHashMap<String,Instant>()
    private var data:AgentCredentialFile

    init {
        require(!Files.isSymbolicLink(directory) && !Files.isSymbolicLink(file)) {"에이전트 자격 증명 저장소에 심볼릭 링크를 사용할 수 없습니다"}
        directory.createDirectories()
        runCatching {Files.setPosixFilePermissions(directory,PosixFilePermissions.fromString("rwx------"))}
        data=if(file.exists(LinkOption.NOFOLLOW_LINKS)) mapper.readValue(file.readText()) else AgentCredentialFile()
    }
    private fun hash(secret:String)=MessageDigest.getInstance("SHA-256").digest(secret.toByteArray()).joinToString("") {"%02x".format(it)}
    private fun randomBytes(n:Int)=ByteArray(n).also {random.nextBytes(it)}
    private fun persist(next:AgentCredentialFile) {
        val tmp=Files.createTempFile(directory,".credentials-",".tmp",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        try {tmp.writeBytes(mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(next));Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)}
        finally {tmp.deleteIfExists()}
        data=next
    }
    private fun status(c:AgentCredential,now:Instant)=when {c.revokedAt!=null->"REVOKED";c.expiredAt(now)->"EXPIRED";else->"ACTIVE"}
    private fun view(c:AgentCredential,now:Instant)=AgentCredentialView(c.id,c.name,c.createdBy,c.createdAt,c.expiresAt,c.scopes,c.instanceIds,c.runnerIds,status(c,now),c.revokedAt,lastUsed[c.id]?.toString(),c.noExpiry)

    @Synchronized fun list():List<AgentCredentialView> {val now=clock();return data.credentials.sortedByDescending {it.createdAt}.map {view(it,now)}}

    /**
     * Issues a short-lived credential for [owner]. [instanceExists]/[instanceAllowed]/[runnerAllowed] come from the existing
     * authorization model, so an owner can never grant more than they can see. Returns the view and the one-time secret.
     */
    @Synchronized fun issue(owner:Account,request:AgentCredentialRequest,instanceAllowed:(String)->Boolean,runnerAllowed:(String)->Boolean):Pair<AgentCredentialView,String> {
        require(owner.owner && owner.enabled) {"소유자만 에이전트 자격 증명을 발급할 수 있습니다"}
        require(namePattern.matches(request.name) && request.name.isNotBlank()) {"이름은 문자·숫자·공백·._- 1~60자입니다"}
        val noExpiry=request.noExpiryFlag();val acknowledged=request.acknowledgeFlag()
        val ttl:Int?=if(noExpiry) {
            require(request.ttlMinutes==null) {"만료 없음과 유효 기간(ttlMinutes)을 함께 지정할 수 없습니다"}
            require(acknowledged) {"만료 없는 자격 증명은 acknowledgeNoExpiry=true로 위험을 확인해야 합니다"}
            null
        } else {
            require(!acknowledged) {"acknowledgeNoExpiry는 noExpiry=true일 때만 사용합니다"}
            (request.ttlMinutes ?: DEFAULT_TTL_MINUTES).also {require(it in MIN_TTL_MINUTES..MAX_TTL_MINUTES) {"유효 기간은 ${MIN_TTL_MINUTES}~${MAX_TTL_MINUTES}분입니다"}}
        }
        require(request.scopes.isNotEmpty() && AgentScopes.all.containsAll(request.scopes)) {"알 수 없는 권한 범위입니다. 사용 가능: ${AgentScopes.all.sorted().joinToString()}"}
        if(noExpiry)require(AgentScopes.noExpiryAllowed.containsAll(request.scopes)) {"만료 없는 자격 증명에는 조회 권한(${AgentScopes.noExpiryAllowed.sorted().joinToString()})만 줄 수 있습니다"}
        require(request.instanceIds.size<=50 && request.instanceIds.all {objectId.matches(it)}) {"서버 허용 목록은 50개까지입니다"}
        require(request.runnerIds.size<=20 && request.runnerIds.all {objectId.matches(it)}) {"실행기 허용 목록은 20개까지입니다"}
        if(request.scopes.any {it==AgentScopes.INSTANCES_READ || it==AgentScopes.LOGS_READ})require(request.instanceIds.isNotEmpty()) {"서버 조회·로그 권한에는 서버 허용 목록이 필요합니다"}
        if(AgentScopes.RUNNERS_READ in request.scopes)require(request.runnerIds.isNotEmpty()) {"실행기 조회 권한에는 실행기 허용 목록이 필요합니다"}
        request.instanceIds.forEach {require(instanceAllowed(it)) {"접근할 수 없거나 없는 서버입니다: $it"}}
        request.runnerIds.forEach {require(runnerAllowed(it)) {"접근할 수 없거나 폐기된 실행기입니다: $it"}}
        val now=clock()
        require(data.credentials.count {status(it,now)=="ACTIVE"}<MAX_ACTIVE) {"활성 에이전트 자격 증명은 ${MAX_ACTIVE}개까지입니다. 사용하지 않는 것을 폐기하세요"}
        val id=randomBytes(16).joinToString("") {"%02x".format(it)}
        val secret=Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(32))
        val record=AgentCredential(id,request.name.trim(),hash(secret),owner.id,owner.epoch,now.toString(),ttl?.let {now.plusSeconds(it*60L).toString()},
            request.scopes.toSortedSet(),request.instanceIds.toSortedSet(),request.runnerIds.toSortedSet(),noExpiry=ttl==null)
        // Drop records that ended more than 30 days ago so the file stays small but recent history remains reviewable.
        // A live no-expiry record has no end and is always kept; an inconsistent one is kept so it stays visible (and refused).
        val keep=data.credentials.filter {c->val end=c.revokedAt?.let(Instant::parse) ?: runCatching {c.end()}.getOrNull();end==null || now.isBefore(end.plusSeconds(30L*86400))}
        persist(AgentCredentialFile(keep+record))
        return view(record,now) to "$PREFIX.$id.$secret"
    }

    @Synchronized fun revoke(id:String,by:String):Boolean {
        if(!idPattern.matches(id))return false
        val now=clock();val target=data.credentials.find {it.id==id} ?: return false
        if(target.revokedAt!=null)return true
        persist(data.copy(credentials=data.credentials.map {if(it.id==id)it.copy(revokedAt=now.toString(),revokedBy=by) else it}));return true
    }
    @Synchronized fun revokeAll(by:String):Int {
        val now=clock();val active=data.credentials.filter {status(it,now)=="ACTIVE"}.map {it.id}.toSet()
        if(active.isNotEmpty())persist(data.copy(credentials=data.credentials.map {if(it.id in active)it.copy(revokedAt=now.toString(),revokedBy=by) else it}))
        return active.size
    }

    /** Constant-time secret check first; the specific failure reason is only revealed to a caller holding the real secret. */
    fun authenticate(token:String,accounts:(String)->Account?):AgentAuthResult {
        val match=tokenPattern.matchEntire(token.trim()) ?: return AgentAuthResult(null,"invalid_token")
        val (id,secret)=match.destructured
        val record=synchronized(this) {data.credentials.find {it.id==id}} ?: return AgentAuthResult(null,"invalid_token")
        if(!MessageDigest.isEqual(record.tokenHash.toByteArray(),hash(secret).toByteArray()))return AgentAuthResult(null,"invalid_token")
        val now=clock()
        if(record.revokedAt!=null)return AgentAuthResult(null,"revoked")
        if(record.expiredAt(now))return AgentAuthResult(null,"expired")
        // Revoking the owner's sessions, changing their role or disabling them also ends every credential they issued.
        val creator=accounts(record.createdBy)
        if(creator==null || !creator.enabled || !creator.owner || creator.epoch!=record.creatorEpoch)return AgentAuthResult(null,"credential_owner_changed")
        lastUsed[id]=now
        return AgentAuthResult(AgentPrincipal(record,creator),null)
    }
}
