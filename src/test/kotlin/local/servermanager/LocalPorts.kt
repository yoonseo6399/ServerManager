package local.servermanager

import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket

/**
 * A server for a test, on a free port of 127.0.0.1. A plain `ServerSocket(0)` listens on every address, and macOS may give it a port that
 * another program already has on 127.0.0.1. Connections of the test would then reach that program.
 */
internal fun localServer()=ServerSocket(0,50,InetAddress.getByName("127.0.0.1"))

/**
 * A port that can be opened on 127.0.0.1 and on every address. macOS also offers the numbers that connections of the system use as their
 * own end. Such a number looks free on 127.0.0.1, but a relay that opens it for every address is refused for as long as that connection lasts.
 */
internal fun freePort()=generateSequence {localServer().use {it.localPort}}.first {port->runCatching {ServerSocket(port).close()}.isSuccess}
/** The same for UDP. */
internal fun freeUdpPort()=generateSequence {DatagramSocket(0).use {it.localPort}}.first {port->runCatching {DatagramSocket(port).close()}.isSuccess}
