package local.servermanager

import java.nio.file.Path

/** Separate-JVM controller used to prove a crashed control layer does not take the game with it. */
object GameHostControllerMain {
    @JvmStatic fun main(args:Array<String>) {
        val home=Path.of(args[0]);val game=Path.of(args[1])
        val client=GameHostClient.connect(home,"controller-crashing")
        val java=Path.of(System.getProperty("java.home"),"bin","java").toString()
        val started=client.start("srv",listOf(java,"-cp",System.getProperty("java.class.path"),"local.servermanager.FakeGameMain",game.toString(),"chatter"),game,System.getenv())
        println("PID ${started.process.pid()}");System.out.flush()
        Thread.sleep(600_000)
    }
}

/** Runs the real host entry point in its own JVM, as the installer-started service would. */
object GameHostProcessMain {
    @JvmStatic fun main(args:Array<String>) {
        // As if the Java this host runs on were another one than that of its controller.
        args.firstOrNull {it.startsWith("--java=")}?.let {System.setProperty("java.runtime.version",it.substringAfter('='))}
        val service=GameHostService(Path.of(args[0]),args[1])
        if(!service.start())return
        // The command line must contain the marker the controller uses to recognise a host process.
        Thread.sleep(600_000)
    }
}
object GameHostControllerMainSleep {@JvmStatic fun main(args:Array<String>){Thread.sleep(600_000)}}

object DetachedHostLauncherFixture {
    @JvmStatic fun main(args:Array<String>) {
        val java=Path.of(System.getProperty("java.home"),"bin","java").toString()
        check(GameHostMain.spawnDetached(Path.of(args[0]),java,args[1],false))
        println("HOST_STARTED");System.out.flush()
    }
}
