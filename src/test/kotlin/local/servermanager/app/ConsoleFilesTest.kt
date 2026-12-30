package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*

class ConsoleFilesTest {
    @TempDir lateinit var temp:Path
    @Test fun `every line goes to the history and the live view`() {
        val history=temp.resolve("logs/console.log");val live=temp.resolve("live.log")
        ConsoleFiles(history,"--- start ---") {live}.use {files->assertTrue(files.line("one"));assertTrue(files.line("둘"))}
        assertEquals("\n--- start ---\none\n둘\n",history.readText());assertEquals("one\n둘\n",live.readText())
    }
    @Test fun `an unwritable folder is reported once and noted when writing works again`() {
        val folder=temp.resolve("logs").also {it.writeText("a file where the folder should be")};val live=temp.resolve("live.log")
        var now=0L;val failures=mutableListOf<String>()
        ConsoleFiles(folder.resolve("console.log"),"--- start ---",retryMillis=100,clock={now},onFailure={failures.add(it)}) {live}.use {files->
            repeat(3){assertFalse(files.line("lost $it"))}
            now=150;assertFalse(files.line("lost 3"));assertEquals(1,failures.size,"one message per outage");assertEquals(4,files.skipped)
            folder.deleteExisting();now=200;assertFalse(files.line("lost 4"),"not retried for every line")
            now=300;assertTrue(files.line("back"));assertEquals(0,files.skipped)
        }
        val text=folder.resolve("console.log").readText()
        assertContains(text,"--- start ---");assertContains(text,"5줄을 기록하지 못했습니다");assertTrue(text.endsWith("\nback\n"));assertFalse("lost" in text)
        assertTrue(live.readText().endsWith("\nback\n"))
    }
    @Test fun `a throwing failure handler or live view cannot stop the reader`() {
        ConsoleFiles(temp.resolve("console.log"),"--- start ---",onFailure={error("handler")}) {error("live view")}.use {assertFalse(it.line("one"));assertFalse(it.line("two"))}
    }
}
