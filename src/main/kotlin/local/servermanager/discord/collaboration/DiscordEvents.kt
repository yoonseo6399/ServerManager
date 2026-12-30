package local.servermanager

import org.springframework.http.HttpStatus
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore

data class EventInfo(val botId:String,val guildId:String,val channelId:String,val identity:DiscordIdentity,val direct:Boolean)
internal const val PROJECT_GUILD="1324016411466797108"
internal const val PROJECT_FORUM="1586733212514787338"
internal const val PROJECT_BOT="1559368501565718580"
internal const val HANDLED_POST="1587515784429838408"
data class EventNotice(val guild:String?,val channel:String,val peer:String,val id:String,
                       val project:Boolean=false,val mention:Boolean=true)
data class ForumHint(val thread:String,val message:String,val arrivedAt:Long)
data class ForumWake(val cursor:String,val reset:Boolean,val changes:List<ForumHint>,val review:List<String>)
data class EventFile(val id:String,val name:String,val type:String?,val size:Int,val eligible:Boolean)
data class EventRow(val id:String,val authorId:String,val time:String,val body:String,val files:List<EventFile>,
                    val truncated:Boolean,val arrivedAt:Long?=null)
data class EventPage(val botId:String,val guildId:String,val channelId:String,val identity:DiscordIdentity,
                     val direct:Boolean,val items:List<EventRow>,val after:String,val more:Boolean)
data class EventReply(val cursor:String?,val page:EventPage?,val untrusted:Boolean=true)
data class FileRequest(val message:String,val attachment:String)

/** Wake a single authenticated reader per route. The durable checkpoint is committed
 * together with the batch on the receiving host. A lost wake token forces REST recovery. */
internal class DiscordEvents(private val gateway:CollaborationGateway,private val clock:()->Instant={Instant.now()}) {
    private class Route(val grant:CollaborationGrant) {
        val lock=Object()
        val busy=Semaphore(1)
        var revision=UUID.randomUUID().toString()
        val changes=linkedMapOf<String,ForumHint>()
        val arrivals=linkedMapOf<String,Long>()
        val pending=linkedSetOf<String>()
        var lastUsed=Instant.EPOCH
    }
    private val routes=ConcurrentHashMap<String,Route>()
    private val slots=Semaphore(16)
    init {
        gateway.watchEvents {notice->
            if(notice==null) {
                routes.values.forEach {route->synchronized(route.lock) {
                    route.changes.clear()
                    route.revision=UUID.randomUUID().toString()
                    route.lock.notifyAll()
                }}
            } else signal(notice)
        }
    }

    private fun signal(n:EventNotice) {
        for(route in routes.values) {
            val g=route.grant
            if(g.peer?.id!=n.peer)continue
            if(g.projectForum()) {
                if(!n.project || n.guild!=g.guildId || n.id==HANDLED_POST ||
                    (n.channel !in g.threadIds && n.id!=n.channel))continue
                synchronized(route.lock) {
                    if(route.changes.values.none {it.message==n.id}) {
                        route.changes[route.revision]=ForumHint(n.channel,n.id,clock().toEpochMilli())
                        if(route.changes.size>128)route.changes.remove(route.changes.keys.first())
                        route.revision=UUID.randomUUID().toString()
                        route.lock.notifyAll()
                    }
                }
                continue
            }
            if((if(g.direct()) n.guild!=null
                else !n.mention || n.guild!=g.guildId || n.channel!=(g.threadIds.singleOrNull() ?: g.channelId))) continue
            synchronized(route.lock) {
                if(route.arrivals.putIfAbsent(n.id,clock().toEpochMilli())==null) {
                    route.pending.add(n.id)
                    if(route.arrivals.size>256) {
                        val oldest=route.arrivals.keys.first()
                        route.arrivals.remove(oldest)
                        route.pending.remove(oldest)
                    }
                    route.revision=UUID.randomUUID().toString()
                    route.lock.notifyAll()
                }
            }
        }
    }
    fun prune() {
        routes.values.removeIf {r->synchronized(r.lock) {
            r.busy.availablePermits()>0 && r.lastUsed<clock().minusSeconds(120)
        }}
    }
    fun grant(p:AgentPrincipal):CollaborationGrant {
        val g=p.credential.discord.singleOrNull() ?: denied()
        if(g.peer?.kind!="user" || "events" !in g.access || !p.has("discord:events")) denied()
        if(g.direct() && !p.has("discord:dm-read")) denied()
        return g
    }
    fun since(p:AgentPrincipal):Instant=maxOf(Instant.parse(p.credential.createdAt),clock().minusSeconds(DM_WINDOW))
    private fun forumGrant(p:AgentPrincipal):CollaborationGrant {
        val g=p.credential.discord.singleOrNull() ?: denied()
        if(!g.projectForum() || p.credential.scopes!=setOf("discord:forum-events"))denied()
        g.validate()
        return g
    }

    /** One slot per consenting author, independent of the number of approved threads.
     * The bounded hint ring contains no text. Missing revisions require a REST catch-up. */
    fun forumWake(p:AgentPrincipal,cursor:String?,wait:Int,current:()->Boolean):ForumWake {
        val g=forumGrant(p)
        require(wait in 0..20 && (cursor==null || cursor.length==36))
        val route=routes.computeIfAbsent(p.id) {Route(g)}
        if(!route.busy.tryAcquire())busy()
        try {
            if(!slots.tryAcquire())busy()
            try {
                val (revision,reset,hints)=synchronized(route.lock) {
                    route.lastUsed=clock()
                    if(cursor==route.revision && wait>0)route.lock.wait(wait*1000L)
                    val reset=cursor!=route.revision && cursor !in route.changes
                    val delta=if(reset || cursor==route.revision) emptyList()
                        else route.changes.entries.dropWhile {it.key!=cursor}.map {it.value}
                    Triple(route.revision,reset,delta)
                }
                if(!current()) denied()
                val start=since(p)
                val active=if(reset || hints.isNotEmpty())
                    gateway.forumCandidates(g,start) else emptyList()
                // A starter may precede JDA cache insertion. Only report its ID, never its text.
                val review=hints.filter {it.thread==it.message && it.arrivedAt>=start.toEpochMilli()}.map {it.thread}+active
                if(!current())denied()
                return ForumWake(revision,reset,hints.filter {it.thread in g.threadIds && it.arrivedAt>=start.toEpochMilli()},
                    review.filter {snowflake(it) && it !in g.threadIds && it!=HANDLED_POST}.distinct().take(16))
            } finally {slots.release()}
        } finally {route.busy.release()}
    }

    fun forumPage(p:AgentPrincipal,thread:String,after:String?,current:()->Boolean):EventPage {
        val g=forumGrant(p)
        if(thread !in g.threadIds)denied()
        require(after==null || snowflake(after))
        val start=since(p)
        val floor=((start.toEpochMilli()-1420070400000L).coerceAtLeast(1) shl 22).toULong()
        val from=maxOf(after?.toULong() ?: floor,floor)
        val page=gateway.eventPage(g.copy(threadIds=setOf(thread)),from.toString(),start)
        if(!current() || page.botId!=PROJECT_BOT || page.direct || page.guildId!=g.guildId ||
            page.channelId!=thread || page.identity.kind!="user" || page.identity.id!=g.peer?.id)denied()
        return page.copy(items=page.items.filter {it.authorId==page.identity.id && it.id!=HANDLED_POST &&
            it.id.toULong()>from && Instant.parse(it.time)>=start}.distinctBy {it.id}.sortedBy {it.id.toULong()})
    }

    fun poll(p:AgentPrincipal,after:String?,cursor:String?,wait:Int,current:()->Boolean):EventReply {
        val g=grant(p)
        require(wait in 0..20 && (after==null || snowflake(after)) && (cursor==null || cursor.length==36))
        val route=routes.computeIfAbsent(p.id) {Route(g)}
        if(!route.busy.tryAcquire()) busy()
        try {
            if(!slots.tryAcquire()) busy()
            try {
                val (revision,arrivals,pending)=synchronized(route.lock) {
                    route.lastUsed=clock()
                    if(cursor==route.revision && wait>0) route.lock.wait(wait*1000L)
                    if(!current()) denied()
                    if(cursor==route.revision) return EventReply(cursor,null)
                    Triple(route.revision,route.arrivals.toMap(),route.pending.toSet())
                }
                val start=since(p)
                val floor=((start.toEpochMilli()-1420070400000L).coerceAtLeast(1) shl 22).toULong()
                val checkpoint=maxOf(after?.toULong() ?: floor,floor)
                // A gateway dispatch can lag an already scanned page. Re-read a bounded overlap;
                // the bridge deduplicates by conversation + ID, including after reconnect.
                val earliest=pending.minOfOrNull {it.toULong()} ?: checkpoint+1u
                val scan=maxOf(floor,minOf(checkpoint,earliest-1u))
                val page=gateway.eventPage(g,scan.toString(),start)
                if(!current() || page.identity.id!=g.peer?.id || page.identity.kind!="user" ||
                    page.guildId!=g.guildId || page.direct!=g.direct() || !snowflake(page.channelId) ||
                    !g.direct() && page.channelId!=(g.threadIds.singleOrNull() ?: g.channelId)) denied()
                val rows=page.items.filter {it.authorId==page.identity.id && Instant.parse(it.time)>=start}
                    .distinctBy {it.id}.sortedBy {it.id.toULong()}.map {it.copy(arrivedAt=arrivals[it.id])}
                val high=maxOf(checkpoint,page.after.toULong())
                val retry=synchronized(route.lock) {
                    val found=rows.map {it.id}.toSet()
                    val stale=clock().minusSeconds(8).toEpochMilli()
                    route.pending.removeIf {id->id in pending && (id in found ||
                        id.toULong()<=floor || (arrivals[id] ?: 0L)<stale)}
                    route.pending.any {it in pending}
                }
                // REST may trail the gateway briefly. Do not acknowledge that wake too early.
                return EventReply(revision.takeUnless {page.more || retry},
                    page.copy(items=rows,after=high.toString()))
            } finally {slots.release()}
        } finally {route.busy.release()}
    }
    private fun busy():Nothing=discordError(HttpStatus.TOO_MANY_REQUESTS,"subscription_busy","구독 대기 중입니다")
}
