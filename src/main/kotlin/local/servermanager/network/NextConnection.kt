package local.servermanager

import java.net.BindException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

/**
 * The next connection, or null once the listener is closed or [active] turns false. accept() also fails for passing reasons,
 * such as a full file table or a client that is already gone; ending the loop then would leave an open port nobody serves.
 */
internal fun ServerSocket.nextConnection(pauseMillis:Long=200,active:()->Boolean={true}):Socket? {
    while(!isClosed && active()) {
        try {return accept()} catch(_:Exception) {
            if(isClosed || !active())return null
            try {Thread.sleep(pauseMillis)} catch(_:InterruptedException){Thread.currentThread().interrupt();return null}
        }
    }
    return null
}

/**
 * Opens the port that players connect to. macOS and Linux keep a port busy for about half a minute after this program has disconnected
 * a player on it, although nobody listens there any more; a server could then not be started again right after it was stopped.
 * A port that another program serves is still refused, also when that program listens on only one address of this computer.
 */
internal fun openGamePort(host:String,port:Int):ServerSocket {
    fun open(reuse:Boolean):ServerSocket {
        val listener=ServerSocket()
        try {listener.reuseAddress=reuse;listener.bind(InetSocketAddress(host,port),50);return listener} catch(e:Exception){listener.close();throw e}
    }
    return try {open(false)} catch(e:BindException) {
        // Windows does not keep such ports busy, and sharing an address there would let two programs listen at once.
        if(System.getProperty("os.name").startsWith("Windows") || served(port))throw e
        open(true)
    }
}
/** Only the IPv4 addresses, which game ports use. Tunnels often answer nothing on their IPv6 ones, and every start would wait for that. */
private fun served(port:Int)=NetworkInterface.networkInterfaces().flatMap {it.inetAddresses()}.filter {it is Inet4Address}.anyMatch {address->
    runCatching {Socket().use {it.connect(InetSocketAddress(address,port),200)}}.isSuccess
}
