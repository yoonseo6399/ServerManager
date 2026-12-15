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
