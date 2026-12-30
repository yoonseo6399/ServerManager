package local.servermanager

import java.io.BufferedWriter
import java.io.FileOutputStream
import java.nio.file.Path
import kotlin.io.path.createDirectories

/**
 * The console history of one running game. The files are a record, never a condition for running or finishing the game:
 * a full disk or an unwritable folder must not stop the reader that drains the game's output, because everything after the
 * last line (exit state, file handoff, stop notifications) depends on that reader reaching the end.
 * Lines that could not be stored are counted, and the gap is noted in the files as soon as they can be written again.
 */
class ConsoleFiles(private val history:Path,private val header:String,private val retryMillis:Long=5000,
        private val clock:()->Long={System.nanoTime()/1_000_000},private val onFailure:(String)->Unit={},private val live:()->Path):AutoCloseable {
    private var writers:List<BufferedWriter> =emptyList()
    private var started=false
    private var failedAt:Long?=null
    /** Lines lost since the files could last be written. */
    var skipped=0L;private set

    init {store {}}
    /** False when the line could not be stored. The caller carries on either way. */
    fun line(text:String):Boolean {
        val stored=store {writers.forEach {it.append(text).append('\n');it.flush()}}
        if(!stored)skipped++
        return stored
    }
    private fun store(write:()->Unit):Boolean {
        val failed=failedAt
        if(failed!=null && clock()-failed<retryMillis)return false
        return try {
            if(writers.isEmpty())open()
            write();failedAt=null;true
        } catch(e:Exception) {
            closeWriters();failedAt=clock()
            // Reported once per outage, not once per console line.
            if(failed==null)runCatching {onFailure((e.message ?: e.javaClass.simpleName).take(200))}
            false
        }
    }
    private fun open() {
        history.parent.createDirectories()
        val opened=mutableListOf<BufferedWriter>()
        try {
            // The live view may copy the current session out of the history, so it is prepared before the new header is written.
            opened+=FileOutputStream(live().toFile(),true).bufferedWriter()
            val log=FileOutputStream(history.toFile(),true).bufferedWriter().also {opened+=it}
            if(!started)log.append("\n").append(header).append("\n")
            if(skipped>0)opened.forEach {it.append("\n[Server Manager] 저장 공간 또는 권한 문제로 콘솔 로그 ").append(skipped.toString()).append("줄을 기록하지 못했습니다\n")}
            opened.forEach {it.flush()}
            started=true;skipped=0;writers=opened
        } catch(e:Exception) {opened.forEach {runCatching {it.close()}};throw e}
    }
    private fun closeWriters(){writers.forEach {runCatching {it.close()}};writers=emptyList()}
    override fun close()=closeWriters()
}
