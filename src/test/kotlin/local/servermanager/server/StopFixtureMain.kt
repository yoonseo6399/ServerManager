package local.servermanager

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import kotlin.io.path.*

/**
 * Stands in for Minecraft's shutdown in a real JVM: holds the world's session.lock, prints the console lines recorded from a
 * Forge 47.4.29 server and then stays alive because of a non-daemon thread, as it happened with an unfinished pregeneration.
 */
object StopFixtureMain {
    /** Like a real server for as long as it lives. Held by a variable only, the next garbage collection would close the file and free the lock. */
    @Volatile private var held:Any?=null
    fun shutdown(world:String="world")=listOf("Stopping the server","Stopping server","Saving players","Saving worlds",
        "Saving chunks for level 'ServerLevel[$world]'/minecraft:overworld","ThreadedAnvilChunkStorage ($world): All chunks are saved",
        "ThreadedAnvilChunkStorage (DIM1): All chunks are saved",StopFixture.SAVED)
    @JvmStatic fun main(args:Array<String>) {
        // Started the way the manager starts a server JAR, it reads its behaviour from the server folder.
        val dir=if(args[0]=="nogui")Path.of("").toAbsolutePath() else Path.of(args[0])
        val mode=args.getOrNull(1) ?: dir.resolve("mode.txt").readText().trim()
        dir.resolve("launches.txt").writeText(ProcessHandle.current().pid().toString()+"\n",options=arrayOf(CREATE,APPEND))
        val world=dir.resolve("world");world.resolve("region").createDirectories();world.resolve("level.dat").writeText("fixture")
        val channel=FileChannel.open(world.resolve("session.lock"),CREATE,WRITE);val lock=channel.tryLock() ?: error("world is already open");held=channel to lock
        if(mode=="ignore")Runtime.getRuntime().addShutdownHook(Thread {Thread.sleep(Long.MAX_VALUE)})
        println("[12:00:00] [Server thread/INFO] [minecraft/DedicatedServer]: Done (1.0s)! For help, type \"help\"")
        val input=System.`in`.bufferedReader()
        while(input.readLine().also {if(it==null)return}!="stop") {}
        if(mode=="child")ProcessBuilder("/bin/sleep","600").start()
        if(mode=="flush")println(StopFixture.line(StopFixture.SAVED))
        shutdown().forEach {text->
            if(mode in setOf("unsaved","flush") && text==StopFixture.SAVED)return@forEach
            println(StopFixture.line(text))
            if(mode=="error" && text=="Saving worlds")println("[12:00:01] [IO-Worker-3/ERROR] [minecraft/IOWorker]: Failed to store chunk [3, 4]")
        }
        world.resolve("region/r.0.0.mca").writeText("saved by "+ProcessHandle.current().pid())
        if(mode!="locked"){lock.release();channel.close()}
        if(mode=="clean")return
        repeat(if(mode=="busy")3 else 1) {Thread({if(mode=="busy")while(true)Thread.onSpinWait() else Thread.sleep(Long.MAX_VALUE)},"DH-World Gen Thread[$it]").start()}
    }
}

internal object StopFixture {
    const val SAVED="ThreadedAnvilChunkStorage: All dimensions are saved"
    fun line(text:String,thread:String="Server thread",level:String="INFO",logger:String="minecraft/MinecraftServer")="[12:00:00] [$thread/$level] [$logger]: $text"
    fun java()=Path.of(System.getProperty("java.home"),"bin","java").toString()
    fun command(dir:Path,mode:String)=listOf(java(),"-Xmx64m","-cp",System.getProperty("java.class.path"),"local.servermanager.StopFixtureMain",dir.toString(),mode)
}
