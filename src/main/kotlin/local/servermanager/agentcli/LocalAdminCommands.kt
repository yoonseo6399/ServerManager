package local.servermanager

import org.springframework.stereotype.Service
import java.nio.file.Path
import kotlin.concurrent.read

/** Private wire format is a bounded argv array, parsed here, never passed to a shell. */
internal class LocalOptions(args:List<String>) {
    private val values=mutableMapOf<String,String>()
    init {
        var n=0
        while(n<args.size) {
            val key=args[n++]
            require(key.startsWith("--") && key !in values)
            val value=if(key.removePrefix("--") in LocalCommands.flags) "true" else args[n++]
            require(value.isNotBlank() && !value.startsWith("--"))
            values[key]=value
        }
    }
    fun optional(key:String)=values.remove("--$key")
    fun need(key:String)=requireNotNull(optional(key))
    fun ids(key:String)=optional(key)?.split(',')?.toSet().orEmpty()
    fun flag(key:String)=optional(key)!=null
    fun number(key:String):Int?=optional(key)?.let {it.toIntOrNull() ?: throw LocalAdminError("invalid_request","--$key 은(는) 정수입니다")}
    fun done()=require(values.isEmpty())
}

@Service
class LocalAdminCommands(private val accounts:AuthStore,private val store:AgentCredentialStore,
    private val settings:AgentApiSettings,private val audit:AuditLog,private val gateway:CollaborationGateway,
    private val bot:DiscordBot,private val manager:ServerManager,private val runners:RunnerRegistry,
    private val desktop:DesktopLifecycle,private val updates:AppUpdates,private val operations:LocalAdminOperations?=null) {

    private fun owner(selection:String):Account {
        val account=accounts.account(selection.substringBefore('@')) ?: denied()
        if(!account.enabled || !account.owner || selection!="${account.id}@${account.epoch}") denied()
        return account
    }
    private fun <T> mutate(selected:String,action:String,block:(Account)->T):T {
        val user=owner(selected)
        audit.append(user.id,"local request $action",202,"unix")
        val value=try {block(owner(selected))} catch(e:Exception) {
            audit.append(user.id,"local rejected $action",409,"unix");throw e
        }
        audit.append(user.id,"local accepted $action",200,"unix")
        return value
    }

    internal fun execute(dir:Path,args:List<String>):Any=desktop.gate.read {
        check(!desktop.stopping)
        if(args==listOf("owners")) return@read accounts.accounts().filter {it.owner && it.enabled}
            .map {mapOf("owner" to "${it.id}@${it.epoch}","name" to it.displayName)}
        val op=args.first()
        val options=LocalOptions(args.drop(1))
        val selected=options.need("owner")
        val user=owner(selected)
        when(op) {
            "guilds"->{options.done();bot.status().guilds}
            "channels"->{
                val guild=options.need("guild");options.done();require(snowflake(guild))
                mapOf("untrusted" to true,"channels" to gateway.catalog(guild))
            }
            "member"->{
                val guild=options.need("guild");val id=options.need("id");options.done()
                require(snowflake(guild) && snowflake(id))
                mapOf("untrusted" to true,"identity" to gateway.member(guild,id))
            }
            "credentials"->{options.done();store.list().filter {it.createdBy==user.id}}
            "revoke"->{
                val id=options.need("id");options.done()
                require(store.list().any {it.id==id && it.createdBy==user.id})
                mutate(selected,"revoke $id") {mapOf("revoked" to store.revoke(id,it.id))}
            }
            "issue-discord","issue-dm","issue-diagnostic"->reasoned {issue(dir,selected,op,options)}
            "instances"->{
                options.done()
                manager.list().filter {accounts.allowed(user.id,(it["config"] as Instance).id,false)}.map(::summary)
            }
            "runners"->{
                options.done()
                runners.views(user.id).map {mapOf("id" to it.id,"name" to it.name,"online" to it.online,
                    "version" to it.version,"enabled" to it.enabled,"update" to it.update)}
            }
            "status"->{
                options.done()
                mapOf("version" to updates.current,"restart" to desktop.serviceRestartStatus(),
                    "agentApi" to settings.enabled,"credentialLimit" to AgentCredentialStore.MAX_ACTIVE,"update" to desktop.updates.current(UpdateComponents.MANAGER_APP)?.stage)
            }
            "manager-restart"->{
                options.done()
                mutate(selected,"manager-restart ${updates.current}") {desktop.requestServiceRestart()}
            }
            "manager-update"->{
                val version=options.need("version");options.done()
                require(SignedUpdates.compare(version,updates.current)>0)
                mutate(selected,"manager-update $version") {updates.installLocal(dir,version)}
            }
            "edit","start","stop","restart","instance"->{
                val id=options.need("id")
                require(id.matches(Regex("[A-Za-z0-9-]{1,64}")) && accounts.allowed(user.id,id,op!="instance"))
                if(op!="edit")options.done()
                if(op=="instance")return@read summary(manager.view(id))
                mutate(selected,"$op instance=$id") {
                    val actor=StartActor("LOCAL","로컬 관리자")
                    explained {when(op) {
                        "start"->manager.startAs(id,actor)
                        "stop"->manager.stop(id,false)
                        "restart"->manager.restartAs(id,actor)
                        "edit"->edit(id,options)
                    }}
                    mapOf("accepted" to true,"instance" to summary(manager.view(id)))
                }
            }
            else->operations?.execute(dir,user,op,options) {action,block->mutate(selected,action,block)} ?: denied()
        }
    }

    /** The owner is already verified here, so the domain reason may be shown. The code and exit stay what beta.61 returned. */
    private fun explained(block:()->Unit) = try {block()} catch(e:Exception) {
        if(e is IllegalArgumentException || e is IllegalStateException)throw LocalAdminError("denied_or_invalid",e.message ?: "요청을 처리할 수 없습니다",AgentCli.FORBIDDEN)
        throw e
    }

    /**
     * Why no credential was issued. The owner is already verified here. Code and exit stay `denied_or_invalid` and 4, so older scripts
     * keep working; `data.reason` is the stable word for new ones. Anything without a text written for people stays unexplained.
     */
    private fun <T> reasoned(block:()->T):T {
        fun refuse(reason:String,message:String,more:Map<String,Any> = emptyMap()):Nothing =
            throw LocalAdminError("denied_or_invalid",message,AgentCli.FORBIDDEN,mapOf("reason" to reason)+more)
        if(!settings.enabled)refuse("agent_api_disabled","에이전트 API가 꺼져 있어 자격 증명을 발급할 수 없습니다")
        return try {block()}
            catch(e:CredentialLimitReached) {refuse("credential_limit",e.message!!,mapOf("limit" to AgentCredentialStore.MAX_ACTIVE))}
            catch(e:AgentApiException) {refuse(e.code,e.message)}
            catch(_:java.nio.file.FileAlreadyExistsException) {refuse("output_exists","같은 이름의 토큰 파일이 이미 있습니다. --out에 새 이름을 쓰세요")}
            catch(e:IllegalArgumentException) {
                val text=e.message
                if(text==null || text.none {it in '가'..'힣'})throw e
                refuse("invalid_request",text)
            }
    }

    private fun summary(row:Map<String,Any?>):Map<String,Any?> {
        val i=row["config"] as Instance
        return mapOf("id" to i.id,"name" to i.name,"state" to row["state"],"memoryMb" to i.memoryMb,
            "port" to i.port,"runnerId" to i.runnerId,"loader" to i.loader,"minecraft" to i.minecraft)
    }
    private fun edit(id:String,o:LocalOptions) {
        val name=o.optional("name")
        val port=o.optional("port")?.toInt()
        val memory=o.optional("memory")?.toInt()
        o.done()
        require(name!=null || port!=null || memory!=null)
        synchronized(manager) {
            val i=manager.instance(id)
            manager.update(id,CreateRequest(name ?: i.name,i.loaderVersion,port ?: i.port,memory ?: i.memoryMb,
                i.javaPath,i.loader,i.minecraft,i.runnerJava,i.jvmArgs))
        }
    }

    private fun issue(dir:Path,selected:String,op:String,o:LocalOptions):Map<String,Any> {
        check(settings.enabled)
        val name=o.need("name")
        val filename=o.need("out")
        val permanent=o.optional("no-expiry")!=null
        val ttl=o.optional("ttl")?.toInt()
        require(!permanent || ttl==null)
        val duration=if(permanent)null else ttl ?: 60
        val targets:String
        val create:(Account)->Pair<AgentCredentialView,String>
        if(op!="issue-diagnostic") {
            val guild=o.need("guild")
            val direct=op=="issue-dm"
            val id=if(direct) o.need("recipient") else o.optional("peer")
            val peer=id?.let {
                require(o.need("consent")=="yes")
                DiscordPeer(it,o.need("kind"))
            }
            val grants=if(direct) listOf(CollaborationGrant(guild,requireNotNull(id),
                o.need("scopes").split(',').toSet().also {require("dm-send" in it || "dm-read" in it)},emptySet(),peer))
            else o.need("grants").split(',').map {entry->
                val fields=entry.split(':')
                require(fields.size in 2..3)
                CollaborationGrant(guild,fields[0],fields[1].split('+').toSet(),fields.getOrNull(2)?.split('+')?.toSet().orEmpty(),peer).also {require(!it.direct())}
            }
            val request=DiscordIssue(name,duration,grants,permanent,permanent)
            o.done();request.validate();grants.forEach(gateway::checkGrant)
            targets="guild=$guild peer=${peer?.id ?: "-"} channels="+grants.joinToString(","){it.channelId+":"+it.access.joinToString("+")+":"+it.threadIds.joinToString("+")}
            create={store.issueDiscord(it,request)}
        } else {
            val scopes=o.need("scopes").split(',').toSet()
            val instances=o.ids("instances");val devices=o.ids("runners")
            o.done()
            require(AgentScopes.all.containsAll(scopes) && (instances+devices).all {it.matches(Regex("[a-zA-Z0-9-]{1,64}"))})
            targets="scopes=${scopes.sorted()} instances=${instances.sorted()} runners=${devices.sorted()}"
            val request=AgentCredentialRequest(name,duration,scopes,instances,devices,permanent,permanent)
            create={owner->store.issue(owner,request,
                {id->runCatching {manager.instance(id)}.isSuccess && accounts.allowed(owner.id,id,false)},
                {id->runners.active(id)!=null && runners.views(owner.id).any {it.id==id}})}
        }
        val view=mutate(selected,"$op $targets expiry=${duration ?: "never"}") {user->
            LocalFiles.token(dir,filename,{create(user)},{store.revoke(it,user.id)})
        }
        audit.append(view.createdBy,"local credential issued ${view.id}",200,"unix")
        return mapOf("credential" to view,"file" to filename)
    }
}
