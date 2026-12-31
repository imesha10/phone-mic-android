package com.phonemic.handy.net

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.phonemic.handy.pairing.PairedPc
import com.phonemic.handy.pairing.PhoneIdentity
import com.phonemic.handy.prefs.AppPrefs
import com.phonemic.handy.protocol.Protocol
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class ConnectionSnapshot(
    val connected: Boolean,
    val transport: ConnectionTransport = ConnectionTransport.NONE,
    val hostName: String = "",
    /** Why the PC can't be used, although one was found. */
    val refusal: Refusal? = null,
    /** Nothing has answered for a while. */
    val noAnswer: Boolean = false
)

/**
 * Keeps this phone connected to its paired PC, over USB (`127.0.0.1:55123`) when possible and
 * otherwise over Wi-Fi, with:
 * - One writer thread per connection, fed by [outbox], so the microphone never waits for the network.
 * - One reader thread per connection that never writes, so the 3.5 s dead-peer rule still works when
 *   the network has stopped taking data.
 * - Up to 12 s of dictation audio kept across Wi-Fi stutters, brief disconnects, and switching
 *   between Wi-Fi and USB.
 */
class TransportManager(
    private val context: Context,
    private val prefs: AppPrefs,
    private val isMutedProvider: () -> Boolean,
    private val onControlDelivered: (String) -> Unit = {},
    onDictationChanged: () -> Unit = {},
    private val onStateChanged: (ConnectionSnapshot) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val upgradingToUsb = AtomicBoolean(false)
    private val nextConnId = AtomicLong(1L)
    private val activeConnRef = AtomicReference<ActiveConnection?>(null)
    private val finder = PcFinder(context, prefs)

    /** What goes to the PC, and the decision which audio does. */
    val outbox = DictationOutbox(SystemClock::elapsedRealtime, onDictationChanged)

    @Volatile
    private var pc: PairedPc? = null
    @Volatile
    private var coordinatorThread: Thread? = null
    @Volatile
    private var disconnectLatch = CountDownLatch(1)

    /** What the last search ran into. Stays on screen while the next one is under way. */
    @Volatile
    private var lastRefusal: Refusal? = null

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

    /** Opens this phone's key on first use, which can fail. Trying again is fine. */
    private val client: HandyClient by lazy {
        HandyClient(PhoneIdentity.load(), resolveFriendlyDeviceName(context))
    }

    private inner class ActiveConnection(
        val link: SecureLink,
        val transport: ConnectionTransport,
        val hostName: String,
        val dictation: Protocol.DictationInfo?
    ) {
        val id = nextConnId.getAndIncrement()
        val closed = AtomicBoolean(false)
        val establishedMs = SystemClock.elapsedRealtime()
        val pendingPongPayload = AtomicReference<ByteArray?>(null)
        @Volatile
        var writerThread: Thread? = null

        val isCurrent: Boolean
            get() = running.get() && !closed.get() && activeConnRef.get() === this

        fun closeQuietly() {
            if (closed.compareAndSet(false, true)) {
                link.close()
                outbox.wake()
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

    /** Starts looking for [pairedPc] and stays connected to it until [stop]. */
    fun start(pairedPc: PairedPc) {
        if (!running.compareAndSet(false, true)) return
        pc = pairedPc
        lastRefusal = null
        finder.reset()
        restartFastSearch()
        shortLivedDropCount.set(0)
        pendingReconnectDelayMs.set(0L)
        disconnectLatch = CountDownLatch(1)
        val thread = Thread({ runCoordinatorLoop() }, "phone-mic-transport")
        coordinatorThread = thread
        thread.start()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        outbox.clear()
        activeConnRef.getAndSet(null)?.closeQuietly()
        disconnectLatch.countDown()
        coordinatorThread?.interrupt()
        coordinatorThread = null
        onStateChanged(ConnectionSnapshot(false))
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
     * Looks for the PC on USB if we are currently on Wi-Fi (called when the PC sends
     * `switch_to_usb` or when a USB cable is plugged in).
     */
    fun triggerUsbUpgradeProbe() {
        if (!running.get() || activeConnRef.get()?.transport == ConnectionTransport.USB) return
        if (!upgradingToUsb.compareAndSet(false, true)) return
        Thread({
            try {
                // Retry briefly because `adb reverse` on the PC may take ~1-2s after USB attach.
                for (attempt in 0 until USB_PROBE_ATTEMPTS) {
                    if (attempt > 0) Thread.sleep(USB_PROBE_INTERVAL_MS)
                    if (!running.get() || activeConnRef.get()?.transport == ConnectionTransport.USB) break
                    when (val result = attemptConnect(PcFinder.USB)) {
                        is ConnectResult.Connected -> {
                            promoteConnection(PcFinder.USB, result)
                            break
                        }
                        // Not our PC, or not usable. The search loop tells the user if it matters.
                        is ConnectResult.Refused -> break
                        ConnectResult.Failed -> {}
                    }
                }
            } catch (_: InterruptedException) {
            } finally {
                upgradingToUsb.set(false)
            }
        }, "phone-mic-usb-upgrade").start()
    }

    /** False once [stop] was called, also when [start] has already followed. */
    private val isSearching: Boolean
        get() = running.get() && coordinatorThread === Thread.currentThread()

    private fun runCoordinatorLoop() {
        while (isSearching) {
            if (activeConnRef.get() != null) {
                try {
                    disconnectLatch.await(500, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    // Only stop() interrupts this thread.
                }
                continue
            }

            val reconnectDelayMs = pendingReconnectDelayMs.getAndSet(0L)
            if (reconnectDelayMs > 0L) {
                pauseSearch(reconnectDelayMs)
                continue
            }

            val noAnswer = lastRefusal == null && RetryPolicy.isUnanswered(searchMissCount)
            onStateChanged(ConnectionSnapshot(false, refusal = lastRefusal, noAnswer = noAnswer))
            val roundStart = SystemClock.elapsedRealtime()
            var refusal: Refusal? = null
            finder.search visit@{ route ->
                // The USB probe may have connected in the meantime.
                if (!isSearching || activeConnRef.get() != null) return@visit true
                when (val result = attemptConnect(route)) {
                    is ConnectResult.Connected -> {
                        finder.remember(route)
                        promoteConnection(route, result)
                        true
                    }
                    is ConnectResult.Refused -> {
                        refusal = result.reason
                        result.reason == Refusal.NOT_PAIRED
                    }
                    ConnectResult.Failed -> false
                }
            }
            if (!isSearching) break
            if (activeConnRef.get() != null) {
                lastRefusal = null
                continue
            }
            lastRefusal = refusal
            if (refusal != null) onStateChanged(ConnectionSnapshot(false, refusal = refusal))
            // Without an answer to wait for, a search can be over in no time.
            val minimumMs = if (refusal != null) REFUSED_RETRY_DELAY_MS else PcFinder.DISCOVERY_WINDOW_MS
            pauseAfterMiss(minimumMs - (SystemClock.elapsedRealtime() - roundStart))
        }
    }

    private fun attemptConnect(route: PcRoute): ConnectResult {
        val pairedPc = pc ?: return ConnectResult.Failed
        val handy = try {
            client
        } catch (e: Exception) {
            Log.e(TAG, "Couldn't open this phone's key", e)
            return ConnectResult.Failed
        }
        return handy.connect(route, pairedPc.fingerprint)
    }

    private fun promoteConnection(route: PcRoute, result: ConnectResult.Connected) {
        val hello = result.hello
        val newConn = ActiveConnection(result.link, route.transport, hello.hostName, hello.dictation)
        if (!running.get() || result.link.pc != pc?.fingerprint) {
            newConn.closeQuietly() // Connecting took longer than the user's interest in it.
            return
        }
        disconnectLatch = CountDownLatch(1)
        val previous = activeConnRef.getAndSet(newConn)
        if (!running.get()) {
            // stop() came in between and couldn't see this connection.
            activeConnRef.set(null)
            newConn.closeQuietly()
            return
        }
        // A USB probe can connect while the search loop is pausing; let the loop go back to
        // watching this connection instead of sleeping through a later drop.
        restartFastSearch()

        // Shut down any superseded socket first and let its writer thread put back a frame it
        // couldn't send before starting the new writer, so that nothing is lost or out of order
        // when switching (e.g. Wi-Fi -> USB).
        if (previous != null) {
            previous.closeQuietly()
            previous.joinWriterBriefly(150)
        }

        if (isMutedProvider()) {
            try {
                newConn.link.send(Protocol.FRAME_CONTROL, Protocol.buildControl(Protocol.CMD_MUTE))
            } catch (e: IOException) {
                Log.d(TAG, "Failed to send initial mute on #${newConn.id}: ${e.message}")
                handleConnectionLost(newConn)
                return
            }
        }
        outbox.onConnected(newConn.dictation)

        Log.i(TAG, "Connected #${newConn.id} via ${newConn.transport}")
        onStateChanged(ConnectionSnapshot(true, newConn.transport, newConn.hostName))

        startReader(newConn)
        startWriterLoop(newConn)
    }

    /**
     * Reads messages, however slowly they arrive, and gives up on a PC that hasn't completed one
     * for [DEAD_PEER_TIMEOUT_MS]. Never writes to the socket, so a full TCP send buffer can't keep
     * it from noticing; closing the dead socket then unblocks the writer thread.
     */
    private fun startReader(conn: ActiveConnection) {
        Thread({
            try {
                while (conn.isCurrent) {
                    val frame = conn.link.receive(DEAD_PEER_TIMEOUT_MS)
                    if (conn.isCurrent) handleFrame(conn, frame)
                }
            } catch (e: SocketTimeoutException) {
                Log.w(TAG, "Connection #${conn.id} timed out: ${e.message}")
                handleConnectionLost(conn)
            } catch (e: IOException) {
                Log.d(TAG, "Connection #${conn.id} closed: ${e.message}")
                handleConnectionLost(conn)
            }
            conn.closeQuietly()
        }, "phone-mic-reader-${conn.id}").start()
    }

    private fun handleFrame(conn: ActiveConnection, frame: Protocol.Frame) {
        when (frame.type) {
            Protocol.FRAME_PING -> {
                conn.pendingPongPayload.set(frame.payload)
                outbox.wake()
            }
            Protocol.FRAME_CONTROL -> {
                val control = Protocol.parseControl(frame.payload) ?: return
                when (control.cmd) {
                    Protocol.CMD_DICTATION_START -> control.id?.let { outbox.onDictationStart(it, control.ageMs) }
                    Protocol.CMD_DICTATION_STOP -> control.id?.let { outbox.onDictationStop(it) }
                    Protocol.CMD_SWITCH_TO_USB -> if (conn.transport == ConnectionTransport.WIFI) {
                        Log.i(TAG, "PC requested switch_to_usb; probing USB reverse tunnel")
                        triggerUsbUpgradeProbe()
                    }
                }
            }
        }
    }

    /**
     * Single dedicated writer thread per connection. Sends PING/PONG and whatever [outbox] hands
     * out, and otherwise sleeps until the next PING is due.
     */
    private fun startWriterLoop(conn: ActiveConnection) {
        val thread = Thread({
            var lastPingSentMs = SystemClock.elapsedRealtime()
            try {
                while (conn.isCurrent) {
                    conn.pendingPongPayload.getAndSet(null)?.let { conn.link.send(Protocol.FRAME_PONG, it) }

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastPingSentMs >= PING_INTERVAL_MS) {
                        conn.link.send(
                            Protocol.FRAME_PING,
                            Protocol.encodeTimestampBe(System.currentTimeMillis())
                        )
                        lastPingSentMs = now
                    }

                    val packet = outbox.takeNext(lastPingSentMs + PING_INTERVAL_MS - now) ?: continue
                    if (!conn.isCurrent) {
                        outbox.putBack(packet)
                        break
                    }
                    try {
                        send(conn, packet)
                    } catch (e: IOException) {
                        outbox.putBack(packet)
                        throw e
                    }
                }
            } catch (_: InterruptedException) {
            } catch (e: IOException) {
                Log.d(TAG, "Connection #${conn.id} write failed: ${e.message}")
                handleConnectionLost(conn)
            }
            conn.closeQuietly()
        }, "phone-mic-writer-${conn.id}")
        conn.writerThread = thread
        thread.start()
    }

    private fun send(conn: ActiveConnection, packet: OutboundPacket) {
        when (packet) {
            is OutboundPacket.Audio -> conn.link.send(Protocol.FRAME_AUDIO_PCM, packet.bytes)
            is OutboundPacket.Control -> {
                conn.link.send(Protocol.FRAME_CONTROL, Protocol.buildControl(packet.cmd, packet.id))
                outbox.onSent(packet)
                onControlDelivered(packet.cmd)
                // When replaying a dictation that ended offline all at once, give Handy's
                // coordinator a brief moment to open the recorder before the stop follows.
                if (packet.cmd == Protocol.CMD_TRIGGER_START && outbox.hasUnsentStop()) {
                    Thread.sleep(40L)
                }
            }
        }
    }

    private fun handleConnectionLost(conn: ActiveConnection) {
        conn.closeQuietly()
        if (activeConnRef.compareAndSet(conn, null)) {
            // Its writer may still be putting back what it couldn't send.
            conn.joinWriterBriefly(150)
            outbox.onDisconnected()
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
                onStateChanged(ConnectionSnapshot(false))
            }
            disconnectLatch.countDown()
        }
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

    companion object {
        private const val TAG = "TransportManager"
        private const val USB_PROBE_ATTEMPTS = 4
        private const val USB_PROBE_INTERVAL_MS = 600L
        private const val PING_INTERVAL_MS = 1_000L
        private const val DEAD_PEER_TIMEOUT_MS = 3_500L
        private const val REFUSED_RETRY_DELAY_MS = 3_000L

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
    }
}
