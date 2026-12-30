package local.servermanager

import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * launchd restarts a submitted host for ever, also when the test that started it has failed or its folder is gone.
 * Every test that starts the real host ends it here, whatever has happened before.
 */
internal object TestHosts {
    val mac=System.getProperty("os.name").startsWith("Mac")
    fun remove(home:Path) {
        runCatching {HostLifecycle.replaceIfIdle(home)}
        if(mac)launchctl("remove",GameHostMain.launchLabel(home))
    }
    fun launched(home:Path)=mac && launchctl("list",GameHostMain.launchLabel(home))==0
    private fun launchctl(vararg args:String):Int {
        val process=ProcessBuilder("/bin/launchctl",*args).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        check(process.waitFor(10,TimeUnit.SECONDS)) {process.destroyForcibly();"launchctl ${args.first()} does not answer"}
        return process.exitValue()
    }
}
