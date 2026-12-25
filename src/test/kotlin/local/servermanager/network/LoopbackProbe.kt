package local.servermanager

import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.test.assertFailsWith

/** Exclude Linux TCP self-connect to an unused ephemeral port, while requiring a real refusal. */
internal fun assertLoopbackListenerClosed(port:Int) {
    repeat(16) {
        Socket().use {probe->
            probe.bind(InetSocketAddress("127.0.0.1",0))
            if(probe.localPort==port)return@use
            assertFailsWith<ConnectException> {
                probe.connect(InetSocketAddress("127.0.0.1",port),2000)
            }
            return
        }
    }
    error("Unable to reserve a distinct loopback source port")
}
