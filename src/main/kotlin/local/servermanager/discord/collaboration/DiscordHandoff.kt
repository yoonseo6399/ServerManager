package local.servermanager

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.time.Instant

internal val discordJson=jacksonObjectMapper()
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    .disable(com.fasterxml.jackson.databind.MapperFeature.ALLOW_COERCION_OF_SCALARS)

private const val PREFIX="LUONNOTAR/1 "

data class DiscordTask(val taskId:String,val expiresAt:String,val goal:String,val branch:String,
                       val acceptance:String,val status:String,val output:String) {
    fun route(recipient:DiscordRecipient,now:Instant):TaskRoute {
        require(taskId.matches(Regex("[A-Za-z0-9_-]{8,64}")))
        require(goal.isNotBlank() && goal.length<=400 && branch.isNotBlank() && branch.length<=120)
        require(acceptance.isNotBlank() && acceptance.length<=400 && status=="requested" && output.length<=400)
        val expiration=runCatching {Instant.parse(expiresAt)}.getOrNull() ?: throw IllegalArgumentException()
        require(expiration>now && expiration<=now.plusSeconds(86400))
        return TaskRoute(taskId,expiresAt,recipient.botId,recipient.identity?.id ?: denied())
    }
}

// Only these four fields are retained with the delivery receipt. No goal, reply, file or content.
data class TaskRoute(val taskId:String,val expiresAt:String,val origin:String,val identity:String) {
    fun content(task:DiscordTask)=PREFIX+discordJson.writeValueAsString(mapOf(
        "taskId" to taskId,"expiresAt" to expiresAt,"origin" to origin,"identity" to identity,"depth" to 0,
        "goal" to task.goal,"branch" to task.branch,"acceptance" to task.acceptance,
        "status" to task.status,"output" to task.output))

    // Decode only a single terminal response. Author verification happens before parsing.
    fun parse(raw:String,deliveryId:String):TaskReply? {
        if(!raw.startsWith(PREFIX) || raw.length>2000) return null
        val reply=runCatching {discordJson.readValue(raw.removePrefix(PREFIX),TaskReply::class.java)}.getOrNull() ?: return null
        if(reply.taskId!=taskId || reply.origin!=origin || reply.identity!=identity ||
            reply.depth!=1 || reply.replyTo!=deliveryId || reply.status !in setOf("accepted","blocked","done","declined") ||
            reply.output.length !in 1..800) return null
        return reply
    }
}

data class TaskReply(val taskId:String,val origin:String,val identity:String,val depth:Int,
                     val replyTo:String,val status:String,val output:String)
