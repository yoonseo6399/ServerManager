package local.servermanager

import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Per-source-IP limits in front of the shared relay slots, so one address cannot exhaust the global handshake
 * semaphore or the per-tunnel stream cap and lock everyone else out. Limits are generous enough for a household
 * behind one NAT address (several players plus server-list pings).
 */
internal class RelayIpGuard(
    private val maxHandshakes:Int=8,
    private val maxStreams:Int=16,
    private val maxConnects:Int=30,
    private val windowMillis:Long=10_000,
    private val nanoTime:()->Long=System::nanoTime,
) {
    private class Entry {var handshakes=0;var streams=0;var windowStart=0L;var connects=0;var lastNoticeAt=Long.MIN_VALUE;var lastSeen=0L}
    private val entries=ConcurrentHashMap<InetAddress,Entry>()
    private var lastSweep=0L

    /** New TCP connection from [ip]: counts towards the rate window. */
    fun allowConnect(ip:InetAddress):Boolean=update(ip) {e,now->
        if(now-e.windowStart>=TimeUnit.MILLISECONDS.toNanos(windowMillis)){e.windowStart=now;e.connects=0}
        if(e.connects>=maxConnects)false else {e.connects++;true}
    }
    fun tryHandshake(ip:InetAddress):Boolean=update(ip) {e,_->if(e.handshakes>=maxHandshakes)false else {e.handshakes++;true}}
    fun releaseHandshake(ip:InetAddress){update(ip) {e,_->e.handshakes=maxOf(0,e.handshakes-1);true}}
    fun tryStream(ip:InetAddress):Boolean=update(ip) {e,_->if(e.streams>=maxStreams)false else {e.streams++;true}}
    fun releaseStream(ip:InetAddress){update(ip) {e,_->e.streams=maxOf(0,e.streams-1);true}}
    /** True at most once a minute per address, so a flood leaves one log line per IP instead of thousands. */
    fun shouldReport(ip:InetAddress):Boolean=update(ip) {e,now->
        if(e.lastNoticeAt!=Long.MIN_VALUE && now-e.lastNoticeAt<TimeUnit.MINUTES.toNanos(1))false else {e.lastNoticeAt=now;true}
    }
    fun trackedAddresses()=entries.size

    private fun update(ip:InetAddress,action:(Entry,Long)->Boolean):Boolean {
        val now=nanoTime()
        val result=synchronized(this) {
            val e=entries.getOrPut(ip){Entry().also {it.windowStart=now}}
            e.lastSeen=now
            action(e,now)
        }
        sweep(now)
        return result
    }
    /** Drops idle addresses so a scan from many IPs does not grow the map forever. */
    private fun sweep(now:Long) {
        synchronized(this) {
            if(now-lastSweep<TimeUnit.SECONDS.toNanos(30))return
            lastSweep=now
            val idle=TimeUnit.MINUTES.toNanos(2)
            entries.entries.removeIf {(_,e)->e.handshakes==0 && e.streams==0 && now-e.lastSeen>idle}
        }
    }
}
