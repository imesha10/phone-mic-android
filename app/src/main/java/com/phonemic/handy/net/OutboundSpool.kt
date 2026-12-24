package com.phonemic.handy.net

import com.phonemic.handy.protocol.Protocol
import java.util.ArrayDeque

/**
 * Unified packet item stored in [OutboundSpool] so audio frames and control
 * commands are always delivered over TCP in strict chronological order.
 */
sealed class OutboundPacket {
    abstract val protected: Boolean

    class Audio(
        val bytes: ByteArray,
        override val protected: Boolean
    ) : OutboundPacket()

    data class Control(
        val cmd: String,
        override val protected: Boolean = true
    ) : OutboundPacket()
}

/**
 * Thread-safe bounded outbound queue decoupling [com.phonemic.handy.audio.AudioCaptureEngine]
 * from blocking TCP socket writes and protecting active dictation audio across
 * transient Wi-Fi stutters and short disconnects (up to 12 seconds / ~1.15 MB).
 *
 * - Idle standby audio (`protected == false`): tightly capped to 4 frames (80 ms)
 *   so standby latency stays minimal.
 * - Active dictation audio (`protected == true`): capped to 600 frames (12 s) so
 *   every spoken word survives brief outages and flushes in order on reconnect.
 */
class OutboundSpool(
    private val idleMaxAudioFrames: Int = IDLE_MAX_AUDIO_FRAMES,
    private val protectedMaxAudioFrames: Int = PROTECTED_MAX_AUDIO_FRAMES
) {
    private val lock = Object()
    private val deque = ArrayDeque<OutboundPacket>()
    private var idleAudioCount = 0
    private var protectedAudioCount = 0
    private var pendingStopCount = 0

    fun enqueueAudio(pcmCopy: ByteArray, protect: Boolean) {
        synchronized(lock) {
            deque.addLast(OutboundPacket.Audio(pcmCopy, protect))
            if (protect) {
                protectedAudioCount++
                while (protectedAudioCount > protectedMaxAudioFrames) {
                    if (!dropOldestAudio(protectedOnly = true)) break
                }
            } else {
                idleAudioCount++
                while (idleAudioCount > idleMaxAudioFrames) {
                    if (!dropOldestAudio(protectedOnly = false)) break
                }
            }
            lock.notifyAll()
        }
    }

    fun enqueueControl(cmd: String, protect: Boolean = true) {
        synchronized(lock) {
            deque.addLast(OutboundPacket.Control(cmd, protect))
            if (cmd == Protocol.CMD_TRIGGER_STOP) {
                pendingStopCount++
            }
            lock.notifyAll()
        }
    }

    /**
     * Prepares the spool right as a new TCP socket becomes active:
     * 1. Drops stale unprotected standby audio so idle latency stays tight.
     * 2. If a dictation take is active (or has protected audio/stop waiting to
     *    flush), guarantees an idempotent `trigger_start` sits at the front so
     *    Handy is recording before any spooled PCM frames arrive.
     */
    fun prepareForReconnect(isActivelyDictating: Boolean) {
        synchronized(lock) {
            // Strip stale unprotected idle frames while preserving all protected
            // dictation audio and control commands in exact chronological order.
            if (idleAudioCount > 0) {
                val it = deque.iterator()
                while (it.hasNext()) {
                    val item = it.next()
                    if (item is OutboundPacket.Audio && !item.protected) {
                        it.remove()
                        idleAudioCount--
                    }
                }
            }

            val needsStart = isActivelyDictating || protectedAudioCount > 0 || pendingStopCount > 0
            if (needsStart) {
                val first = deque.peekFirst()
                val alreadyStartsWithTriggerStart =
                    first is OutboundPacket.Control && first.cmd == Protocol.CMD_TRIGGER_START
                if (!alreadyStartsWithTriggerStart) {
                    deque.addFirst(OutboundPacket.Control(Protocol.CMD_TRIGGER_START, protected = true))
                }
            }
            lock.notifyAll()
        }
    }

    /**
     * Blocks up to [maxWaitMs] until a packet is available, then pops and returns it.
     */
    @Throws(InterruptedException::class)
    fun takeNext(maxWaitMs: Long): OutboundPacket? {
        synchronized(lock) {
            if (deque.isEmpty() && maxWaitMs > 0L) {
                lock.wait(maxWaitMs)
            }
            val pkt = deque.pollFirst() ?: return null
            decrementCounters(pkt)
            return pkt
        }
    }

    /**
     * Puts a packet back at the front when a TCP socket write fails mid-flight,
     * ensuring even the single 20 ms frame that hit a broken socket is preserved
     * for active dictation. Unprotected idle standby frames are dropped cleanly.
     */
    fun requeueFront(packet: OutboundPacket) {
        if (!packet.protected) return
        synchronized(lock) {
            deque.addFirst(packet)
            when (packet) {
                is OutboundPacket.Audio -> {
                    protectedAudioCount++
                    while (protectedAudioCount > protectedMaxAudioFrames) {
                        if (!dropOldestAudio(protectedOnly = true)) break
                    }
                }
                is OutboundPacket.Control -> {
                    if (packet.cmd == Protocol.CMD_TRIGGER_STOP) {
                        pendingStopCount++
                    }
                }
            }
            lock.notifyAll()
        }
    }

    fun wake() {
        synchronized(lock) {
            lock.notifyAll()
        }
    }

    /**
     * Discards protected dictation audio and pending start/stop triggers (e.g.
     * on explicit mute or offline recovery timeout).
     */
    fun clearProtectedTake() {
        synchronized(lock) {
            val it = deque.iterator()
            while (it.hasNext()) {
                val item = it.next()
                val remove = when (item) {
                    is OutboundPacket.Audio -> true
                    is OutboundPacket.Control -> item.cmd == Protocol.CMD_TRIGGER_START ||
                        item.cmd == Protocol.CMD_TRIGGER_STOP ||
                        item.cmd == Protocol.CMD_TRIGGER_TOGGLE
                }
                if (remove) {
                    it.remove()
                    decrementCounters(item)
                }
            }
            lock.notifyAll()
        }
    }

    fun clearAll() {
        synchronized(lock) {
            deque.clear()
            idleAudioCount = 0
            protectedAudioCount = 0
            pendingStopCount = 0
            lock.notifyAll()
        }
    }

    fun bufferedProtectedAudioMs(): Int {
        synchronized(lock) {
            return protectedAudioCount * Protocol.FRAME_DURATION_MS
        }
    }

    fun hasProtectedData(): Boolean {
        synchronized(lock) {
            return protectedAudioCount > 0 || pendingStopCount > 0
        }
    }

    fun hasPendingStop(): Boolean {
        synchronized(lock) {
            return pendingStopCount > 0
        }
    }

    private fun decrementCounters(pkt: OutboundPacket) {
        when (pkt) {
            is OutboundPacket.Audio -> {
                if (pkt.protected) {
                    protectedAudioCount = (protectedAudioCount - 1).coerceAtLeast(0)
                } else {
                    idleAudioCount = (idleAudioCount - 1).coerceAtLeast(0)
                }
            }
            is OutboundPacket.Control -> {
                if (pkt.cmd == Protocol.CMD_TRIGGER_STOP) {
                    pendingStopCount = (pendingStopCount - 1).coerceAtLeast(0)
                }
            }
        }
    }

    private fun dropOldestAudio(protectedOnly: Boolean): Boolean {
        val it = deque.iterator()
        while (it.hasNext()) {
            val item = it.next()
            if (item is OutboundPacket.Audio && item.protected == protectedOnly) {
                it.remove()
                if (protectedOnly) {
                    protectedAudioCount = (protectedAudioCount - 1).coerceAtLeast(0)
                } else {
                    idleAudioCount = (idleAudioCount - 1).coerceAtLeast(0)
                }
                return true
            }
        }
        return false
    }

    companion object {
        const val IDLE_MAX_AUDIO_FRAMES = 4          // 80 ms
        const val PROTECTED_MAX_AUDIO_FRAMES = 600   // 12.0 s (~1.15 MB at 48 kHz mono i16le)
    }
}
