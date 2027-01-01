package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*

class LogSearchTest {
    @TempDir lateinit var directory:Path
    private fun completed(search:LogSearch,id:String):LogSearch.View {
        val deadline=System.nanoTime()+30_000_000_000L
        while(true){val value=search.view(id);if(value.state in setOf("COMPLETE","FAILED","CANCELLED")){assertEquals("COMPLETE",value.state,value.error);return value};check(System.nanoTime()<deadline);Thread.sleep(10)}
    }
    @Test fun `whole million-line file is searched without scrolling or retaining raw results`() {
        directory.resolve("console.log").bufferedWriter().use {out->for(n in 1..1_200_000)out.appendLine(if(n==1_199_999)"[12:00:00] [Server thread/INFO] [Test]: far-away needle" else "ordinary line $n")}
        val search=LogSearch(directory);val job=search.start(LogSearch.Request("console.log","needle"));val done=completed(search,job.id)
        assertEquals(1_200_000L,done.scanned);assertEquals(1L,done.matches);assertEquals(1_199_999L,done.rows.single().no);assertEquals(done.totalBytes,done.bytes)
        search.cancel(job.id)
    }
    @Test fun `hidden logger and keyword records including stack continuations never match`() {
        directory.resolve("console.log").writeText("[12:00:00] [Server thread/ERROR] [Hidden]: needle hidden\n\tat pkg.Class.needle(File.java:1)\n[12:00:01] [Server thread/ERROR] [Visible]: discard needle\n\tat pkg.Class.needle(File.java:2)\n[12:00:02] [Server thread/ERROR] [Visible]: needle visible\n")
        val filters=LogFilterConfig(rules=LogFilterRules(listOf("discard"),listOf("hidden"),false))
        val search=LogSearch(directory);val done=completed(search,search.start(LogSearch.Request("console.log","needle",filters=filters)).id)
        assertEquals(1L,done.matches);assertEquals(5L,done.rows.single().no);assertEquals("Visible",done.rows.single().logger)
    }
    @Test fun `only-debug filters leave information logs searchable and gzip uses the same rules`() {
        val folder=directory.resolve("server/logs").createDirectories();java.util.zip.GZIPOutputStream(folder.resolve("old.log.gz").outputStream()).bufferedWriter().use {it.write("[12:00:00] [Server thread/DEBUG] [Hidden]: needle\n[12:00:00] [Server thread/INFO] [Hidden]: needle\n")}
        val search=LogSearch(directory);val result=completed(search,search.start(LogSearch.Request("server/logs/old.log.gz","needle",filters=LogFilterConfig(rules=LogFilterRules(mods=listOf("Hidden"))))).id)
        assertEquals(1L,result.matches);assertEquals(2L,result.rows.single().no)
    }
    @Test fun `escaped search pages fit the nested runner websocket response budget`() {
        directory.resolve("console.log").bufferedWriter().use {out->repeat(200){out.appendLine("[12:00:00] [Server thread/INFO] [Visible]: needle "+"\\".repeat(1000))}}
        val search=LogSearch(directory);val done=completed(search,search.start(LogSearch.Request("console.log","needle")).id)
        val mapper=com.fasterxml.jackson.module.kotlin.jacksonObjectMapper();val nested=mapper.writeValueAsString(mapOf("detail" to mapper.writeValueAsString(done)))
        assertTrue(nested.toByteArray().size<200000);assertEquals(200L,done.matches);assertNotNull(done.next);search.cancel(done.id)
    }
    @Test fun `replacement invalidates search and cancellation removes it`() {
        directory.resolve("console.log").writeText("needle\n");val search=LogSearch(directory);val first=search.start(LogSearch.Request("console.log","needle"));completed(search,first.id)
        directory.resolve("next").writeText("replacement\n");java.nio.file.Files.move(directory.resolve("next"),directory.resolve("console.log"),java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        assertFailsWith<IllegalStateException>{search.view(first.id)}
        search.cancel(first.id);assertFailsWith<IllegalStateException>{search.view(first.id)}
        assertFailsWith<IllegalArgumentException>{search.start(LogSearch.Request("../console.log","x"))}
    }
    @Test fun `a longer log of the next run ends the search also where the new file inherits the creation time`() {
        for(attributes in listOf(null,::windowsAttributes)) {
            directory.resolve("live.log").writeText("needle of the first run\n")
            val search=if(attributes==null)LogSearch(directory) else LogSearch(directory,attributes=attributes)
            val first=search.start(LogSearch.Request("live.log","needle"));assertEquals("needle of the first run",completed(search,first.id).rows.single().text)
            directory.resolve("live.log").appendText("needle again\n");assertEquals("needle of the first run",search.view(first.id).rows.single().text,"a log that only grew stays valid")
            directory.resolve("next").writeText("other words of the next run\n".repeat(50));java.nio.file.Files.move(directory.resolve("next"),directory.resolve("live.log"),java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            assertFailsWith<IllegalStateException>{search.view(first.id)}
        }
    }
    @Test fun `files without native keys remain searchable but creation identity changes invalidate snapshots`() {
        directory.resolve("console.log").writeText("needle\n")
        var generation=java.nio.file.attribute.FileTime.fromMillis(123L)
        val search=LogSearch(directory,attributes={path->
            val original=java.nio.file.Files.readAttributes(path,java.nio.file.attribute.BasicFileAttributes::class.java)
            object:java.nio.file.attribute.BasicFileAttributes by original {
                override fun fileKey():Any?=null
                override fun creationTime()=generation
            }
        })
        val done=completed(search,search.start(LogSearch.Request("console.log","needle")).id)
        assertEquals("needle",done.rows.single().text);assertEquals(1L,done.matches)
        directory.resolve("console.log").appendText("append outside snapshot\n")
        assertEquals(1L,search.view(done.id).matches)
        generation=java.nio.file.attribute.FileTime.fromMillis(456L)
        assertFailsWith<IllegalStateException>{search.view(done.id)}
        search.cancel(done.id)
    }
    @Test fun `live file resets on launch and survives a controller reattach without losing old history`() {
        directory.resolve("console.log").writeText("old history\n")
        val first=LiveConsole.open(directory,"100:one",true);first.appendText("current\n")
        assertEquals("current\n",LiveConsole.open(directory,"100:one").readText())
        assertEquals("",LiveConsole.open(directory,"101:two",true).readText());assertEquals("old history\n",directory.resolve("console.log").readText())
    }
    @Test fun `a start replaces the live log while somebody reads the old one`() {
        val live=LiveConsole.open(directory,"100:one",true);live.writeText("first run\n".repeat(20))
        val search=LogSearch(directory);val found=search.start(LogSearch.Request("live.log","first"));assertEquals(20,completed(search,found.id).rows.size)
        assertEquals(20L,LogFiles(directory).window("live.log",1,5).total)
        java.nio.file.Files.newInputStream(live,java.nio.file.LinkOption.NOFOLLOW_LINKS).use {reader->
            assertEquals('f'.code,reader.read())
            assertEquals("",LiveConsole.open(directory,"101:two",true).readText())
            live.appendText("the second run\n".repeat(30))
            val window=LogFiles(directory).window("live.log",1,2);assertEquals(30L,window.total);assertEquals(listOf("the second run","the second run"),window.lines.map {it.text})
            assertFailsWith<IllegalStateException>{search.view(found.id)}
        }
    }
    @Test fun `a live log that may not be replaced is emptied in place and one that may not be written is reported`() {
        val live=directory.resolve("live.log").also {it.writeText("first run\n")};val next=directory.resolve("next").also {it.writeText("second\n")}
        val refuse={_:java.nio.file.Path,to:java.nio.file.Path->throw java.nio.file.AccessDeniedException(to.toString())}
        LiveConsole.replace(next,live,refuse);assertEquals("second\n",live.readText())
        live.deleteExisting();assertFailsWith<java.nio.file.AccessDeniedException>{LiveConsole.replace(next,live,refuse)};assertFalse(live.exists())
    }
    @Test fun `fast-exiting process keeps one session identity even when process info is unavailable`() {
        val process=org.mockito.Mockito.mock(Process::class.java);org.mockito.Mockito.`when`(process.pid()).thenReturn(321L);org.mockito.Mockito.`when`(process.info()).thenThrow(IllegalStateException("already exited"))
        directory.resolve("console.log").writeText("--- 2026-11-21T10:00:00Z ---\nprevious session\n")
        val first=LiveConsole.identity(process);LiveConsole.open(directory,first,true).writeText("new startup failure\n")
        assertEquals(first,LiveConsole.identity(process));assertEquals("new startup failure\n",LiveConsole.open(directory,LiveConsole.identity(process)).readText())
        org.mockito.Mockito.verify(process,org.mockito.Mockito.times(1)).info()
    }
    @Test fun `migration ignores reattachment separators and never imports unknown cumulative history`() {
        directory.resolve("console.log").writeText("old\n--- 2026-11-21T10:00:00Z ---\nlast session\n--- 2026-11-21T11:00:00Z · 상주 서비스에서 다시 연결 ---\ncontinued\n")
        assertContains(LiveConsole.open(directory,"legacy").readText(),"last session")
        assertFalse(directory.resolve("live.log").readText().contains("old"))
        directory.resolve("console.log").writeText("unknown history\n");directory.resolve(".live-console-session").deleteExisting()
        assertEquals("",LiveConsole.open(directory,"other").readText())
    }
}
