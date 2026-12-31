package com.phonemic.handy.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.util.Log
import com.phonemic.handy.prefs.AppPrefs
import com.phonemic.handy.protocol.Protocol
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException

/**
 * Suggests where the PC might be: USB, then the address used last, then whoever answers on the
 * network. It can't tell whether it's the right one; [HandyClient] does.
 */
class PcFinder(private val context: Context, private val prefs: AppPrefs) {
    /** Set once the address used last has failed. Searching then no longer waits for it first. */
    private var lastAddressFailed = false

    /** Passes each possibility to [visit] until it returns true. */
    fun search(visit: (PcRoute) -> Boolean) {
        if (visit(USB)) return

        val manualIp = prefs.manualHostIp.trim()
        if (manualIp.isNotEmpty()) {
            visit(wifi(manualIp, Protocol.DEFAULT_TCP_PORT))
            return
        }

        val last = prefs.lastKnownPcIp.takeIf { it.isNotBlank() }
            ?.let { wifi(it, prefs.lastKnownPcPort).copy(connectTimeoutMs = FAST_WIFI_TIMEOUT_MS) }
        val lastComesFirst = last != null && !lastAddressFailed
        if (last != null && lastComesFirst) {
            if (visit(last)) return
            lastAddressFailed = true
        }
        val answered = HashSet<String>()
        if (discover(answered, visit)) return
        // Never give up on it. Networks lose broadcasts and the answers to them, and a PC that no
        // longer knows how to reach this phone learns it from being contacted directly.
        if (last != null && !lastComesFirst && last.host !in answered) visit(last)
    }

    /** Tries the address used last first again, even if it has failed before. */
    fun reset() {
        lastAddressFailed = false
    }

    /** Remembers an address that worked, for reconnecting without a search. */
    fun remember(route: PcRoute) {
        if (route.transport != ConnectionTransport.WIFI) return
        prefs.lastKnownPcIp = route.host
        prefs.lastKnownPcPort = route.port
        lastAddressFailed = false
    }

    private fun wifi(host: String, port: Int) =
        PcRoute(host, port, ConnectionTransport.WIFI, WIFI_CONNECT_TIMEOUT_MS)

    /**
     * Asks on the local network for [DISCOVERY_WINDOW_MS]. Goes on to the next answer when one
     * turns out to be the wrong PC, so nobody can get in the way by answering first. Adds who
     * answered to [answered], and returns true once [visit] has.
     */
    private fun discover(answered: MutableSet<String>, visit: (PcRoute) -> Boolean): Boolean {
        val multicastLock = acquireMulticastLock()
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                val question = Protocol.buildDiscoverPacket()
                for (address in broadcastAddresses()) {
                    try {
                        socket.send(DatagramPacket(question, question.size, address, Protocol.DEFAULT_UDP_PORT))
                    } catch (e: Exception) {
                        Log.d(TAG, "UDP broadcast to ${address.hostAddress} failed: ${e.message}")
                    }
                }

                val buffer = ByteArray(2048)
                val deadline = SystemClock.elapsedRealtime() + DISCOVERY_WINDOW_MS
                while (answered.size < MAX_OFFERS) {
                    // Answers that came in during a slow visit are still read after the deadline.
                    socket.soTimeout = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L).toInt()
                    val answer = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(answer)
                    } catch (_: SocketTimeoutException) {
                        return false
                    }
                    val ip = answer.address?.hostAddress ?: continue
                    val offer = Protocol.parseDiscoveryOffer(ip, answer.data, answer.length)
                    if (offer != null && answered.add(ip)) {
                        if (visit(wifi(ip, offer.tcpPort))) return true
                    } else if (SystemClock.elapsedRealtime() >= deadline) {
                        return false
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "UDP discovery error: ${e.message}")
        } finally {
            try {
                multicastLock?.release()
            } catch (_: Exception) {
            }
        }
        return false
    }

    private fun acquireMulticastLock(): WifiManager.MulticastLock? = try {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wifiManager?.createMulticastLock("phone-mic-udp-discovery")?.apply {
            setReferenceCounted(false)
            acquire()
        }
    } catch (_: Exception) {
        null
    }

    private fun broadcastAddresses(): Set<InetAddress> {
        val result = LinkedHashSet<InetAddress>()
        result.add(InetAddress.getByAddress(ByteArray(4) { -1 }))
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val network = cm?.activeNetwork
            if (cm?.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                for (link in cm.getLinkProperties(network)?.linkAddresses.orEmpty()) {
                    val ip = link.address
                    if (ip is Inet4Address && link.prefixLength in 1..30) {
                        result.add(InetAddress.getByAddress(subnetBroadcast(ip.address, link.prefixLength)))
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "Failed to compute Wi-Fi subnet broadcast: ${e.message}")
        }
        return result
    }

    companion object {
        private const val TAG = "PcFinder"
        private const val WIFI_CONNECT_TIMEOUT_MS = 2_000
        private const val FAST_WIFI_TIMEOUT_MS = 700
        private const val MAX_OFFERS = 8
        const val DISCOVERY_WINDOW_MS = 1_500L

        /** The PC end of `adb reverse`. Any app on this phone could be listening there instead. */
        val USB = PcRoute("127.0.0.1", Protocol.DEFAULT_TCP_PORT, ConnectionTransport.USB, connectTimeoutMs = 300)

        internal fun subnetBroadcast(ip: ByteArray, prefixLength: Int): ByteArray =
            ByteArray(4) { i ->
                val hostBits = (0xFF shr (prefixLength - 8 * i).coerceIn(0, 8))
                (ip[i].toInt() or hostBits).toByte()
            }
    }
}
