package local.servermanager

import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

data class DmNotice(val botId:String,val peer:String,val channelId:String,val messageId:String,val time:Instant)
data class DmMessage(val id:String,val authorId:String,val time:String,val body:String,val attachments:Int,val truncated:Boolean)
data class DmSnapshot(val identity:DiscordIdentity,val botId:String,val channelId:String?,val eventsEnabled:Boolean,
                      val items:List<DmMessage> = emptyList(),val next:String?=null)
data class DmRead(val peer:String,val through:String)
internal const val DM_WINDOW=86400L

/** Keep only the newest event ID and a small set of IDs actually served to each credential.
 * Body text is fetched on demand from the verified private channel and never cached here. */
internal class DiscordInbox(private val file:Path,private val gateway:CollaborationGateway,
    private val clock:()->Instant={Instant.now()}) {
    private data class Mark(val through:String,val expires:String) {
        fun usable()=snowflake(through) && runCatching {Instant.parse(expires)}.isSuccess
    }
    /** The marks only say what was read already. Whatever is wrong with them, the manager itself has to start; a link is never followed. */
    private val marks:MutableMap<String,Mark> =
        if(Files.isSymbolicLink(file) || Files.exists(file) && Files.size(file)>65536) mutableMapOf()
        else discordJson.loadOptional<Map<String,Mark>>(file,"Discord DM 읽음 표시") {emptyMap()}.filterValues {it.usable()}.toMutableMap()
    private val latest=linkedMapOf<String,DmNotice>()
    private val offered=linkedMapOf<String,MutableMap<String,Instant>>()
    private fun key(id:String,bot:String,channel:String)="$id/$bot/$channel"

    @Synchronized fun notice(credential:String,n:DmNotice) {
        if(n.time<=clock().minusSeconds(DM_WINDOW) || n.time>clock().plusSeconds(60)) return
        val k=key(credential,n.botId,n.channelId)
        if((latest[k]?.messageId?.toULong() ?: 0uL)<n.messageId.toULong()) latest[k]=n
        if(latest.size>64) latest.remove(latest.keys.first())
    }

    @Synchronized fun prune() {
        val cutoff=clock().minusSeconds(DM_WINDOW)
        latest.values.removeIf {it.time<=cutoff}
        offered.values.removeIf {rows->rows.values.removeIf {it<=cutoff};rows.isEmpty()}
        if(marks.values.removeIf {Instant.parse(it.expires)<=clock()}) save()
    }
    private fun save()=atomicText(file,discordJson.writeValueAsString(marks))

    fun query(p:AgentPrincipal,peer:String,before:String?,limit:Int,unread:Boolean,through:String?=null,
              current:()->Boolean):Map<String,Any?> {
        val reading=limit>0 || through!=null || p.has("discord:dm-read")
        val grant=p.discordGrant(peer,null,if(reading)"dm-read" else "dm-send")
        if(!grant.direct() || grant.peer!=DiscordPeer(peer,"user")) denied()
        require(limit in 0..50 && (before==null || snowflake(before)) && (through==null || snowflake(through)))
        val page=gateway.dmPage(grant,before,limit)
        if(page.identity.id!=peer || page.identity.kind!="user" || !snowflake(page.botId) ||
            reading && !snowflake(page.channelId.orEmpty())) denied()
        synchronized(this) {
            if(!current()) denied()
            prune()
            val k=key(p.id,page.botId,page.channelId.orEmpty())
            val previous=marks[k]?.through
            if(through!=null && through!=previous) {
                val time=offered[k]?.get(through) ?: denied()
                if(previous==null || previous.toULong()<through.toULong()) {
                    if(marks.size>=128 && k !in marks) marks.remove(marks.keys.first())
                    marks[k]=Mark(through,time.plusSeconds(DM_WINDOW).toString())
                    save()
                }
            }
            val cursor=marks[k]?.through
            fun fresh(id:String)=cursor==null || id.toULong()>cursor.toULong()
            val signal=latest[k]?.takeIf {it.peer==peer}?.messageId
            val rows=page.items.take(limit).distinctBy {it.id}.filter {
                it.authorId==peer && snowflake(it.id) && Instant.parse(it.time)>clock().minusSeconds(DM_WINDOW) &&
                    (before==null || it.id.toULong()<before.toULong())
            }.sortedByDescending {it.id.toULong()}
            val items=rows.filter {!unread || fresh(it.id)}
            if(items.isNotEmpty()) {
                val ids=offered.getOrPut(k){linkedMapOf()}
                items.forEach {ids[it.id]=Instant.parse(it.time)}
                while(ids.size>200) ids.remove(ids.keys.first())
                if(offered.size>64) offered.remove(offered.keys.first())
            }
            return mapOf("guildId" to grant.guildId,"identity" to page.identity,"botId" to page.botId,
                "channelId" to page.channelId,"access" to grant.access,"eventsEnabled" to page.eventsEnabled,
                "latestEventId" to signal,"unreadEvent" to signal?.let(::fresh),"readThrough" to cursor,
                "unreadOnPage" to rows.count {fresh(it.id)},"items" to items,
                "next" to page.next?.takeIf {!unread || fresh(it)},"untrusted" to true)
        }
    }
}
