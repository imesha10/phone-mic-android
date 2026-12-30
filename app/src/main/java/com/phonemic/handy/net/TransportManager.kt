package com.phonemic.handy.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.phonemic.handy.prefs.AppPrefs
import com.phonemic.handy.protocol.Protocol
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class ConnectionTransport {
    NONE,
    USB,
    WIFI
}

data class ConnectionSnapshot(
    val connected: Boolean,
    val transport: ConnectionTransport,
    val hostName: String,
    val errorMessage: String? = null
)

/**
 * Manages USB-priority (`127.0.0.1:55123`) and LAN Wi-Fi (UDP `55124` auto-discovery
 * + TCP `55123`) connections with:
 * - Decoupled non-blocking [OutboundSpool] so `AudioCaptureEngine` never stalls on TCP writes.
 * - Dedicated single-writer + non-blocking reader/watchdog threads per connection so the
 *   3.5 s dead-peer detector can never deadlock on a full TCP send buffer.
 * - Up to 12 s of protected dictation audio buffering and idempotent control-command
 *   resync across Wi-Fi stutters, brief disconnects, and live Wi-Fi <-> USB failover.
 */
class TransportManager(
    private val context: Context,
    private val prefs: AppPrefs,
    private val isMutedProvider: () -> Boolean,
    private val isDictatingProvider: () -> Boolean = { false },
    private val onControlDelivered: (String) -> Unit = {},
    private val onStateChanged: (ConnectionSnapshot) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val upgradingToUsb = AtomicBoolean(false)
    private val nextConnId = AtomicLong(1L)
    private val activeConnRef = AtomicReference<ActiveConnection?>(null)
    private val outboundSpool = OutboundSpool()

    @Volatile
    private var lastKnownWifiHost: String? = prefs.lastKnownPcIp.ifBlank { null }
    @Volatile
    private var lastKnownWifiPort: Int = prefs.lastKnownPcPort
    @Volatile
    private var coordinatorThread: Thread? = null
    @Volatile
    private var disconnectLatch = CountDownLatch(1)

    // Search pacing. Written only under searchPauseLock, so a foreground/background change can't
    // slip in between the loop choosing a delay and starting to wait.
    private val searchPauseLock = Object()
    private var searchWakeCount = 0L
    @Volatile
    private var searchMissCount = 0
    @Volatile
    private var appInBackground = false

    private val shortLivedDropCount = AtomicInteger(0)
    private val pendingReconnectDelayMs = AtomicLong(0L)

    /**
     * True when a background search has gone on so long that the PC is probably off. The service
     * releases its wake and Wi-Fi locks while this holds.
     */
    val isSearchDormant: Boolean
        get() = activeConnRef.get() == null &&
            RetryPolicy.isDormant(searchMissCount, appInBackground)

    val deviceName: String by lazy { resolveFriendlyDeviceName(context) }

    private inner class ActiveConnection(
        val id: Long,
        val socket: Socket,
        val input: DataInputStream,
        val output: OutputStream,
        val transport: ConnectionTransport,
        val hostName: String
    ) {
        val closed = AtomicBoolean(false)
        val establishedMs = SystemClock.elapsedRealtime()
        val lastRxMs = AtomicLong(SystemClock.elapsedRealtime())
        val pendingPongPayload = AtomicReference<ByteArray?>(null)
        @Volatile
        var writerThread: Thread? = null

        fun closeQuietly() {
            if (closed.compareAndSet(false, true)) {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
                outboundSpool.wake()
            }
        }

        fun joinWriterBriefly(timeoutMs: Long) {
            val t = writerThread
            if (t != null && t !== Thread.currentThread()) {
                try {
                    t.join(timeoutMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        restartFastSearch()
        shortLivedDropCount.set(0)
        pendingReconnectDelayMs.set(0L)
        if (lastKnownWifiHost.isNullOrBlank()) {
            lastKnownWifiHost = prefs.lastKnownPcIp.ifBlank { null }
            lastKnownWifiPort = prefs.lastKnownPcPort
        }
        disconnectLatch = CountDownLatch(1)
        val thread = Thread({ runCoordinatorLoop() }, "phone-mic-transport")
        coordinatorThread = thread
        thread.start()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        outboundSpool.clearAll()
        activeConnRef.getAndSet(null)?.closeQuietly()
        disconnectLatch.countDown()
        coordinatorThread?.interrupt()
        coordinatorThread = null
        onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, ""))
    }

    /**
     * Tells the search loop whether the app is on screen. Either change restarts fast searching:
     * returning to the app should reconnect at once, and leaving it gets a few minutes of normal
     * searching before going dormant.
     */
    fun setAppInBackground(inBackground: Boolean) {
        synchronized(searchPauseLock) {
            if (appInBackground == inBackground) return
            appInBackground = inBackground
            restartFastSearch()
        }
    }

    /**
     * Non-blocking O(1) enqueue of a 20 ms PCM frame copy. Never touches the
     * network socket on the audio capture thread.
     */
    fun enqueueAudioPcm(bytes: ByteArray, length: Int, protect: Boolean) {
        val copy = if (length == bytes.size) bytes.copyOf() else bytes.copyOf(length)
        outboundSpool.enqueueAudio(copy, protect)
    }

    /**
     * Enqueues a control command strictly ordered relative to queued audio frames.
     */
    fun enqueueControl(cmd: String, protect: Boolean = true) {
        outboundSpool.enqueueControl(cmd, protect)
    }

    fun clearProtectedSpool() {
        outboundSpool.clearProtectedTake()
    }

    fun bufferedProtectedAudioMs(): Int = outboundSpool.bufferedProtectedAudioMs()

    fun hasProtectedSpool(): Boolean = outboundSpool.hasProtectedData()

    /**
     * Triggers an asynchronous USB upgrade probe if we are currently on Wi-Fi
     * (called when the PC sends `switch_to_usb` or when a USB cable is plugged in).
     */
    fun triggerUsbUpgradeProbe() {
        if (!running.get()) return
        val current = activeConnRef.get()
        if (current != null && current.transport == ConnectionTransport.USB) {
            return
        }
        if (!upgradingToUsb.compareAndSet(false, true)) {
            return
        }
        Thread({
            try {
                // Retry briefly because `adb reverse` on the PC may take ~1-2s after USB attach.
                repeat(4) { attempt ->
                    if (!running.get()) return@Thread
                    val active = activeConnRef.get()
                    if (active != null && active.transport == ConnectionTransport.USB) {
                        return@Thread
                    }
                    when (val res = attemptConnect("127.0.0.1", Protocol.DEFAULT_TCP_PORT, ConnectionTransport.USB, USB_CONNECT_TIMEOUT_MS)) {
                        is ConnectAttempt.Success -> {
                            promoteConnection(res.connection)
                            return@Thread
                        }
                        is ConnectAttempt.AuthRejected -> {
                            onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, res.hostName, "Invalid PIN"))
                            return@Thread
                        }
                        ConnectAttempt.Failed -> {
                            if (attempt < 3) {
                                try {
                                    Thread.sleep(600)
                                } catch (_: InterruptedException) {
                                    return@Thread
                                }
                            }
                        }
                    }
                }
            } finally {
                upgradingToUsb.set(false)
            }
        }, "phone-mic-usb-upgrade").start()
    }

    private fun runCoordinatorLoop() {
        while (running.get()) {
            if (activeConnRef.get() != null) {
                try {
                    disconnectLatch.await(500, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    if (!running.get()) break
                }
                continue
            }

            val reconnectDelayMs = pendingReconnectDelayMs.getAndSet(0L)
            if (reconnectDelayMs > 0L) {
                pauseSearch(reconnectDelayMs)
                continue
            }

            onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, ""))

            // 1. Always try USB (`127.0.0.1:55123`) first with a short 300 ms timeout.
            when (val usb = attemptConnect("127.0.0.1", Protocol.DEFAULT_TCP_PORT, ConnectionTransport.USB, USB_CONNECT_TIMEOUT_MS)) {
                is ConnectAttempt.Success -> {
                    promoteConnection(usb.connection)
                    continue
                }
                is ConnectAttempt.AuthRejected -> {
                    onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, usb.hostName, "Invalid PIN"))
                    pauseAfterMiss(minimumMs = AUTH_RETRY_DELAY_MS)
                    continue
                }
                ConnectAttempt.Failed -> {}
            }
            if (!running.get()) break

            // 2. Manual host IP (if configured) bypasses UDP discovery.
            val manualIp = prefs.manualHostIp.trim()
            if (manualIp.isNotEmpty()) {
                when (val manual = attemptConnect(manualIp, Protocol.DEFAULT_TCP_PORT, ConnectionTransport.WIFI, WIFI_CONNECT_TIMEOUT_MS)) {
                    is ConnectAttempt.Success -> {
                        lastKnownWifiHost = manualIp
                        lastKnownWifiPort = Protocol.DEFAULT_TCP_PORT
                        prefs.lastKnownPcIp = manualIp
                        prefs.lastKnownPcPort = Protocol.DEFAULT_TCP_PORT
                        promoteConnection(manual.connection)
                        continue
                    }
                    is ConnectAttempt.AuthRejected -> {
                        onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, manual.hostName, "Invalid PIN"))
                        pauseAfterMiss(minimumMs = AUTH_RETRY_DELAY_MS)
                        continue
                    }
                    ConnectAttempt.Failed -> {
                        pauseAfterMiss(minimumMs = DISCOVERY_INTERVAL_MS)
                        continue
                    }
                }
            }

            // 3. Fast failover / instant return using persisted last-known PC LAN IP (~30 ms).
            val cachedHost = lastKnownWifiHost
            if (!cachedHost.isNullOrBlank()) {
                when (val cached = attemptConnect(cachedHost, lastKnownWifiPort, ConnectionTransport.WIFI, FAST_WIFI_TIMEOUT_MS)) {
                    is ConnectAttempt.Success -> {
                        promoteConnection(cached.connection)
                        continue
                    }
                    is ConnectAttempt.AuthRejected -> {
                        onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, cached.hostName, "Invalid PIN"))
                        pauseAfterMiss(minimumMs = AUTH_RETRY_DELAY_MS)
                        continue
                    }
                    ConnectAttempt.Failed -> {
                        // Fall through to fresh UDP LAN discovery.
                        lastKnownWifiHost = null
                    }
                }
            }
            if (!running.get()) break

            // 4. UDP LAN broadcast discovery (`55124`) with battery-friendly backoff if PC is off.
            val offer = discoverPcOverUdp()
            if (!running.get()) break
            if (offer != null) {
                when (val wifi = attemptConnect(offer.hostAddress, offer.tcpPort, ConnectionTransport.WIFI, WIFI_CONNECT_TIMEOUT_MS)) {
                    is ConnectAttempt.Success -> {
                        lastKnownWifiHost = offer.hostAddress
                        lastKnownWifiPort = offer.tcpPort
                        prefs.lastKnownPcIp = offer.hostAddress
                        prefs.lastKnownPcPort = offer.tcpPort
                        promoteConnection(wifi.connection)
                        continue
                    }
                    is ConnectAttempt.AuthRejected -> {
                        onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, wifi.hostName, "Invalid PIN"))
                        pauseAfterMiss(minimumMs = AUTH_RETRY_DELAY_MS)
                        continue
                    }
                    ConnectAttempt.Failed -> {
                        pauseAfterMiss(minimumMs = 500L)
                    }
                }
            } else {
                pauseAfterMiss()
            }
        }
    }

    private sealed class ConnectAttempt {
        data class Success(val connection: ActiveConnection) : ConnectAttempt()
        data class AuthRejected(val hostName: String) : ConnectAttempt()
        data object Failed : ConnectAttempt()
    }

    private fun attemptConnect(
        host: String,
        port: Int,
        transport: ConnectionTransport,
        connectTimeoutMs: Int
    ): ConnectAttempt {
        val socket = Socket()
        return try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.tcpNoDelay = true
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS

            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val transportLabel = if (transport == ConnectionTransport.USB) {
                Protocol.TRANSPORT_USB
            } else {
                Protocol.TRANSPORT_WIFI
            }
            val helloBytes = Protocol.buildHelloPayload(deviceName, transportLabel, prefs.pin)
            Protocol.writeFrame(output, Protocol.FRAME_HELLO, helloBytes)

            val ackFrame = Protocol.readFrame(input)
            if (ackFrame.type != Protocol.FRAME_HELLO_ACK) {
                socket.close()
                return ConnectAttempt.Failed
            }
            val ack = Protocol.parseHelloAck(ackFrame.payload)
            if (ack == null) {
                socket.close()
                return ConnectAttempt.Failed
            }
            if (!ack.ok) {
                socket.close()
                return if (ack.error == "invalid_pin") {
                    ConnectAttempt.AuthRejected(ack.hostName)
                } else {
                    ConnectAttempt.Failed
                }
            }

            socket.soTimeout = READ_POLL_TIMEOUT_MS
            val conn = ActiveConnection(
                id = nextConnId.getAndIncrement(),
                socket = socket,
                input = input,
                output = output,
                transport = transport,
                hostName = ack.hostName
            )
            ConnectAttempt.Success(conn)
        } catch (_: Exception) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            ConnectAttempt.Failed
        }
    }

    private fun promoteConnection(newConn: ActiveConnection) {
        disconnectLatch = CountDownLatch(1)
        val previous = activeConnRef.getAndSet(newConn)
        // A USB probe can connect while the search loop is pausing; let the loop go back to
        // watching this connection instead of sleeping through a later drop.
        restartFastSearch()

        // Shut down any superseded socket first and let its writer thread
        // requeue any in-flight protected frame before starting the new writer,
        // guaranteeing strict in-order zero-gap failover (e.g. Wi-Fi -> USB).
        if (previous != null) {
            previous.closeQuietly()
            previous.joinWriterBriefly(150)
        }

        if (isMutedProvider()) {
            try {
                Protocol.writeFrame(
                    newConn.output,
                    Protocol.FRAME_CONTROL,
                    Protocol.buildControlPayload(Protocol.CMD_MUTE)
                )
            } catch (e: IOException) {
                Log.d(TAG, "Failed to send initial mute on #${newConn.id}: ${e.message}")
                handleConnectionLost(newConn)
                return
            }
        } else {
            outboundSpool.prepareForReconnect(isActivelyDictating = isDictatingProvider())
        }

        Log.i(TAG, "Connected #${newConn.id} via ${newConn.transport} to ${newConn.hostName}")
        onStateChanged(ConnectionSnapshot(true, newConn.transport, newConn.hostName))

        startReaderWatchdog(newConn)
        startWriterLoop(newConn)
    }

    /**
     * Dedicated reader + dead-peer watchdog thread. Never writes to the socket
     * or acquires any write lock, so even if the kernel TCP send buffer fills up
     * during a Wi-Fi stall, the 3.5 s timeout still fires reliably and closes the
     * dead socket to unblock the writer thread.
     */
    private fun startReaderWatchdog(conn: ActiveConnection) {
        Thread({
            while (running.get() && !conn.closed.get() && activeConnRef.get()?.id == conn.id) {
                val now = SystemClock.elapsedRealtime()
                if (now - conn.lastRxMs.get() >= DEAD_PEER_TIMEOUT_MS) {
                    Log.w(TAG, "Connection #${conn.id} timed out (no pong/data for ${DEAD_PEER_TIMEOUT_MS}ms)")
                    handleConnectionLost(conn)
                    break
                }

                try {
                    val frame = Protocol.readFrame(conn.input)
                    conn.lastRxMs.set(SystemClock.elapsedRealtime())
                    when (frame.type) {
                        Protocol.FRAME_PING -> {
                            conn.pendingPongPayload.set(frame.payload)
                            outboundSpool.wake()
                        }
                        Protocol.FRAME_PONG -> {
                            // lastRxMs already refreshed above.
                        }
                        Protocol.FRAME_CONTROL -> {
                            val cmd = Protocol.parseControlCmd(frame.payload)
                            if (cmd == Protocol.CMD_SWITCH_TO_USB && conn.transport == ConnectionTransport.WIFI) {
                                Log.i(TAG, "PC requested switch_to_usb; probing USB reverse tunnel")
                                triggerUsbUpgradeProbe()
                            }
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    // Normal 250 ms poll timeout so watchdog timer stays responsive.
                } catch (e: IOException) {
                    if (!conn.closed.get()) {
                        Log.d(TAG, "Connection #${conn.id} closed: ${e.message}")
                        handleConnectionLost(conn)
                    }
                    break
                }
            }
            conn.closeQuietly()
        }, "phone-mic-reader-${conn.id}").start()
    }

    /**
     * Single dedicated writer thread owning `conn.output`. Drains PING/PONG,
     * ordered control commands, and PCM frames (including full outage bursts).
     */
    private fun startWriterLoop(conn: ActiveConnection) {
        val thread = Thread({
            var lastPingSentMs = SystemClock.elapsedRealtime()
            while (running.get() && !conn.closed.get() && activeConnRef.get()?.id == conn.id) {
                try {
                    val pongPayload = conn.pendingPongPayload.getAndSet(null)
                    if (pongPayload != null) {
                        Protocol.writeFrame(conn.output, Protocol.FRAME_PONG, pongPayload)
                    }

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastPingSentMs >= PING_INTERVAL_MS) {
                        Protocol.writeFrame(
                            conn.output,
                            Protocol.FRAME_PING,
                            Protocol.encodeTimestampBe(System.currentTimeMillis())
                        )
                        lastPingSentMs = now
                    }

                    val packet = try {
                        outboundSpool.takeNext(WRITER_POLL_MS)
                    } catch (_: InterruptedException) {
                        break
                    } ?: continue

                    if (conn.closed.get() || activeConnRef.get()?.id != conn.id) {
                        outboundSpool.requeueFront(packet)
                        break
                    }

                    try {
                        when (packet) {
                            is OutboundPacket.Audio -> {
                                Protocol.writeFrame(conn.output, Protocol.FRAME_AUDIO_PCM, packet.bytes)
                            }
                            is OutboundPacket.Control -> {
                                Protocol.writeFrame(
                                    conn.output,
                                    Protocol.FRAME_CONTROL,
                                    Protocol.buildControlPayload(packet.cmd)
                                )
                                onControlDelivered(packet.cmd)
                                // When replaying an offline-completed take all at once,
                                // give Handy's coordinator a brief moment to open the
                                // recorder before a queued stop immediately follows.
                                if (packet.cmd == Protocol.CMD_TRIGGER_START && outboundSpool.hasPendingStop()) {
                                    sleepInterruptible(40L)
                                }
                            }
                        }
                    } catch (e: IOException) {
                        outboundSpool.requeueFront(packet)
                        throw e
                    }
                } catch (e: IOException) {
                    if (!conn.closed.get()) {
                        Log.d(TAG, "Connection #${conn.id} write failed: ${e.message}")
                        handleConnectionLost(conn)
                    }
                    break
                }
            }
            conn.closeQuietly()
        }, "phone-mic-writer-${conn.id}")
        conn.writerThread = thread
        thread.start()
    }

    private fun handleConnectionLost(conn: ActiveConnection) {
        conn.closeQuietly()
        if (activeConnRef.compareAndSet(conn, null)) {
            val livedMs = SystemClock.elapsedRealtime() - conn.establishedMs
            val drops = if (livedMs < RetryPolicy.SHORT_LIVED_CONNECTION_MS) {
                shortLivedDropCount.incrementAndGet()
            } else {
                shortLivedDropCount.set(0)
                0
            }
            pendingReconnectDelayMs.set(RetryPolicy.shortLivedDropDelayMs(drops))
            Log.i(TAG, "Active connection #${conn.id} (${conn.transport}) lost; reconnecting")
            if (running.get()) {
                onStateChanged(ConnectionSnapshot(false, ConnectionTransport.NONE, ""))
            }
            disconnectLatch.countDown()
        }
    }

    private fun discoverPcOverUdp(): Protocol.DiscoveryOffer? {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = try {
            wifiManager?.createMulticastLock("phone-mic-udp-discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            null
        }

        val payload = Protocol.buildDiscoverPacket()
        val targets = collectBroadcastAddresses()
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = DISCOVERY_INTERVAL_MS.toInt()
            }
            for (addr in targets) {
                try {
                    socket.send(DatagramPacket(payload, payload.size, addr, Protocol.DEFAULT_UDP_PORT))
                } catch (e: Exception) {
                    Log.d(TAG, "UDP broadcast to ${addr.hostAddress} failed: ${e.message}")
                }
            }

            val buf = ByteArray(2048)
            val deadline = SystemClock.elapsedRealtime() + DISCOVERY_INTERVAL_MS
            while (running.get() && SystemClock.elapsedRealtime() < deadline) {
                val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L).toInt()
                socket.soTimeout = remaining
                val response = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(response)
                    val senderIp = response.address?.hostAddress ?: continue
                    val offer = Protocol.parseDiscoveryOffer(senderIp, response.data, response.length)
                    if (offer != null) {
                        Log.i(TAG, "Discovered PC '${offer.hostName}' at $senderIp:${offer.tcpPort}")
                        return offer
                    }
                } catch (_: SocketTimeoutException) {
                    break
                }
            }
            null
        } catch (e: Exception) {
            Log.d(TAG, "UDP discovery error: ${e.message}")
            null
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            try {
                if (multicastLock?.isHeld == true) {
                    multicastLock.release()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun collectBroadcastAddresses(): List<InetAddress> {
        val result = LinkedHashSet<InetAddress>()
        try {
            result.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }

        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val activeNetwork = cm?.activeNetwork
            val caps = activeNetwork?.let { cm.getNetworkCapabilities(it) }
            if (activeNetwork != null && caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                val props = cm.getLinkProperties(activeNetwork)
                props?.linkAddresses?.forEach { linkAddr ->
                    val inet = linkAddr.address
                    val prefix = linkAddr.prefixLength
                    if (inet is Inet4Address && prefix in 1..30) {
                        val ipInt = byteArrayToInt(inet.address)
                        val mask = (-1) shl (32 - prefix)
                        val bcastInt = ipInt or mask.inv()
                        val bcastBytes = intToByteArray(bcastInt)
                        result.add(InetAddress.getByAddress(bcastBytes))
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "Failed to compute Wi-Fi subnet broadcast: ${e.message}")
        }

        return result.toList()
    }

    /** Counts a failed search and waits before the next one; see [RetryPolicy.searchDelayMs]. */
    private fun pauseAfterMiss(minimumMs: Long = 0L) {
        synchronized(searchPauseLock) {
            searchMissCount++
            pauseSearch(maxOf(minimumMs, RetryPolicy.searchDelayMs(searchMissCount, appInBackground)))
        }
    }

    /** Sleeps the search loop for [ms], returning early on [restartFastSearch] or [stop]. */
    private fun pauseSearch(ms: Long) {
        if (ms <= 0L) return
        val deadline = SystemClock.elapsedRealtime() + ms
        synchronized(searchPauseLock) {
            val wakeCountAtStart = searchWakeCount
            while (running.get() && searchWakeCount == wakeCountAtStart) {
                val remainingMs = deadline - SystemClock.elapsedRealtime()
                if (remainingMs <= 0L) return
                try {
                    searchPauseLock.wait(remainingMs)
                } catch (_: InterruptedException) {
                    return // Only stop() interrupts this thread.
                }
            }
        }
    }

    /** Forgets past failures and ends any pause in progress. */
    private fun restartFastSearch() {
        synchronized(searchPauseLock) {
            searchMissCount = 0
            searchWakeCount++
            searchPauseLock.notifyAll()
        }
    }

    private fun sleepInterruptible(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        private const val TAG = "TransportManager"
        private const val USB_CONNECT_TIMEOUT_MS = 300
        private const val FAST_WIFI_TIMEOUT_MS = 700
        private const val WIFI_CONNECT_TIMEOUT_MS = 2_000
        private const val HANDSHAKE_TIMEOUT_MS = 3_000
        private const val READ_POLL_TIMEOUT_MS = 250
        private const val WRITER_POLL_MS = 100L
        private const val PING_INTERVAL_MS = 1_000L
        private const val DEAD_PEER_TIMEOUT_MS = 3_500L
        private const val DISCOVERY_INTERVAL_MS = 1_500L
        private const val AUTH_RETRY_DELAY_MS = 3_000L

        fun resolveFriendlyDeviceName(context: Context): String {
            val globalName = try {
                Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
            } catch (_: Exception) {
                null
            }
            if (!globalName.isNullOrBlank()) {
                return globalName.trim()
            }
            val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
            val model = Build.MODEL?.trim().orEmpty()
            return when {
                model.startsWith(manufacturer, ignoreCase = true) && model.isNotEmpty() -> model
                manufacturer.isNotEmpty() && model.isNotEmpty() -> "$manufacturer $model"
                model.isNotEmpty() -> model
                else -> "Android Phone"
            }
        }

        private fun byteArrayToInt(bytes: ByteArray): Int {
            return ((bytes[0].toInt() and 0xFF) shl 24) or
                ((bytes[1].toInt() and 0xFF) shl 16) or
                ((bytes[2].toInt() and 0xFF) shl 8) or
                (bytes[3].toInt() and 0xFF)
        }

        private fun intToByteArray(value: Int): ByteArray {
            return byteArrayOf(
                ((value ushr 24) and 0xFF).toByte(),
                ((value ushr 16) and 0xFF).toByte(),
                ((value ushr 8) and 0xFF).toByte(),
                (value and 0xFF).toByte()
            )
        }
    }
}
