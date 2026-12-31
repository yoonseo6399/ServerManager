package local.servermanager

import java.net.InetAddress
import java.net.ServerSocket

/**
 * A server for a test, on a free port of 127.0.0.1. A plain `ServerSocket(0)` listens on every address, and macOS may give it a port that
 * another program already has on 127.0.0.1. Connections of the test would then reach that program.
 */
internal fun localServer()=ServerSocket(0,50,InetAddress.getByName("127.0.0.1"))
internal fun freePort()=localServer().use {it.localPort}
