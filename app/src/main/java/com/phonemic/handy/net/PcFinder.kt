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
    /** Skips the address used last once it has failed, so searching doesn't wait for it again. */
    private var skipLastAddress = false

    /** Passes each possibility to [visit] until it returns true. */
    fun search(visit: (PcRoute) -> Boolean) {
        if (visit(USB)) return

        val manualIp = prefs.manualHostIp.trim()
        if (manualIp.isNotEmpty()) {
            visit(wifi(manualIp, Protocol.DEFAULT_TCP_PORT))
            return
        }

        val lastIp = prefs.lastKnownPcIp
        if (lastIp.isNotBlank() && !skipLastAddress) {
            if (visit(wifi(lastIp, prefs.lastKnownPcPort).copy(connectTimeoutMs = FAST_WIFI_TIMEOUT_MS))) return
            skipLastAddress = true
        }
        discover(visit)
    }

    /** Tries the address used last again, even if it has failed before. */
    fun reset() {
        skipLastAddress = false
    }

    /** Remembers an address that worked, for reconnecting without a search. */
    fun remember(route: PcRoute) {
        if (route.transport != ConnectionTransport.WIFI) return
        prefs.lastKnownPcIp = route.host
        prefs.lastKnownPcPort = route.port
        skipLastAddress = false
    }

    private fun wifi(host: String, port: Int) =
        PcRoute(host, port, ConnectionTransport.WIFI, WIFI_CONNECT_TIMEOUT_MS)

    /**
     * Asks on the local network for [DISCOVERY_WINDOW_MS]. Goes on to the next answer when one
     * turns out to be the wrong PC, so nobody can get in the way by answering first.
     */
    private fun discover(visit: (PcRoute) -> Boolean) {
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
                val visited = HashSet<String>()
                val deadline = SystemClock.elapsedRealtime() + DISCOVERY_WINDOW_MS
                while (visited.size < MAX_OFFERS) {
                    // Answers that came in during a slow visit are still read after the deadline.
                    socket.soTimeout = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L).toInt()
                    val answer = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(answer)
                    } catch (_: SocketTimeoutException) {
                        return
                    }
                    val ip = answer.address?.hostAddress ?: continue
                    val offer = Protocol.parseDiscoveryOffer(ip, answer.data, answer.length)
                    if (offer != null && visited.add(ip)) {
                        if (visit(wifi(ip, offer.tcpPort))) return
                    } else if (SystemClock.elapsedRealtime() >= deadline) {
                        return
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
