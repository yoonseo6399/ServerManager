package local.servermanager

/**
 * Best-effort scrubbing for log lines handed to an agent. It removes common secret shapes, player IPs, e-mail addresses
 * and local user names from paths. It is a filter, not a guarantee, which is why log access is a separate scope.
 */
object AgentLogRedactor {
    const val MAX_LINE=1000
    private val rules:List<Pair<Regex,String>> = listOf(
        Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]") to "",
        Regex("sma1\\.[A-Za-z0-9._-]+") to "[REDACTED]",
        Regex("(?i)\\bbearer\\s+[A-Za-z0-9._~+/=-]+") to "Bearer [REDACTED]",
        Regex("eyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}") to "[REDACTED]",
        Regex("(?i)\\b(password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|authorization|cookie|session[_-]?id|rcon\\.password)(\\s*[:=]\\s*|\\s+)(\"[^\"]*\"|'[^']*'|\\S+)") to "$1$2[REDACTED]",
        Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}") to "[EMAIL]",
        Regex("\\b(?:(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)(?::\\d{1,5})?\\b") to "[IP]",
        Regex("(?i)\\b(?:[0-9a-f]{1,4}:){4,7}[0-9a-f]{1,4}\\b") to "[IP]",
        Regex("(/Users/|/home/)[^/\\s]+") to "$1[USER]",
        Regex("(?i)([A-Z]:\\\\Users\\\\)[^\\\\\\s]+") to "$1[USER]",
        Regex("\\b[A-Za-z0-9+/_-]{40,}={0,2}") to "[REDACTED]",
    )
    fun line(raw:String):String {
        var text=raw
        for((pattern,replacement) in rules)text=pattern.replace(text,replacement)
        text=text.filter {!it.isISOControl() || it=='\t'}
        return if(text.length>MAX_LINE)text.take(MAX_LINE)+"…[truncated]" else text
    }
}

/** The one way server logs leave for an agent or the local CLI: numbered, limited and scrubbed, never console input. */
internal object AgentLogs {
    fun page(manager:ServerManager,id:String,limit:Int,after:Long?):Map<String,Any?> {
        val instance=manager.instance(id)
        val console=manager.profileDir(id).resolve("console.log")
        if(instance.runnerId==null && java.nio.file.Files.isRegularFile(console,java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            val files=LogFiles(manager.profileDir(id))
            val total=files.window("console.log",1,1).total
            val from=if(after!=null)after+1 else maxOf(1L,total-limit+1)
            val window=if(total==0L || from>total)LogFiles.Window(emptyList(),total,0,0,null) else files.window("console.log",from,limit)
            return linkedMapOf("source" to "console.log","cursor" to "line","lines" to window.lines.map {mapOf("no" to it.no,"kind" to it.kind,"text" to AgentLogRedactor.line(it.text))},
                "next" to window.last.takeIf {it>0},"total" to total,"redacted" to true)
        }
        @Suppress("UNCHECKED_CAST")
        val events=(manager.eventPage(id,null,after,limit)["events"] as List<Event>).filter {it.kind!="input"}
        return linkedMapOf("source" to "events","cursor" to "seq","lines" to events.map {mapOf("no" to it.seq,"time" to it.time,"kind" to it.kind,"text" to AgentLogRedactor.line(it.text))},
            "next" to events.lastOrNull()?.seq,"redacted" to true)
    }
}
