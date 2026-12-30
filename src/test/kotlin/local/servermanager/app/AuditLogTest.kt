package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*

class AuditLogTest {
    @TempDir lateinit var temp:Path
    @Suppress("UNCHECKED_CAST") private fun AuditLog.actions()=recent().map {(it as Map<String,Any?>)["action"]}
    @Test fun `an entry cut off by a crash hides only itself`() {
        val file=temp.resolve("security/audit.jsonl");val log=AuditLog(file)
        log.append("owner","POST /first",200,"127.0.0.1");file.appendText("{\"at\":\"2026-12-27T0\n");log.append("owner","POST /second",200,"127.0.0.1")
        assertEquals(listOf<Any?>("POST /second","POST /first"),log.actions())
    }
    @Test fun `an action that already happened is not reported as failed when its entry cannot be written`() {
        val blocked=temp.resolve("audit.jsonl").createDirectory().also {it.resolve("in-the-way").writeText("")};val log=AuditLog(blocked)
        repeat(2){log.append("owner","POST /stop",200,"127.0.0.1")}
        blocked.resolve("in-the-way").deleteExisting();blocked.deleteExisting()
        log.append("owner","POST /start",200,"127.0.0.1");assertEquals(listOf<Any?>("POST /start"),log.actions())
    }
}
