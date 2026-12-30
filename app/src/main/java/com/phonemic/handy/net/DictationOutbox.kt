package com.phonemic.handy.net

import com.phonemic.handy.protocol.Protocol
import java.util.ArrayDeque

/** A dictation whose audio is wanted right now. */
data class RunningDictation(val startedOnPc: Boolean, val startedAtMs: Long)

/** One dictation, for as long as its audio is being sent. */
internal class Take(val startedOnPc: Boolean, val startedAtMs: Long, var id: Long?) {
    /** The PC knows about it. Always true for one started there. */
    var announced = startedOnPc

    /** The user ended the phone's own dictation, and whether the PC has been told. */
    var stopped = false
    var stopSent = false

    /** After a stop, audio still follows until the PC's own stop, or this moment. */
    var endsAtMs = Long.MAX_VALUE
    var takesAudio = true

    /** The user ended a dictation of the PC's on the phone. */
    var finishRequested = false

    /** Ended here, although the PC may still be recording. */
    val isOver get() = stopped || finishRequested

    /** Nothing of it may be sent any more. */
    var dropped = false
}

/** Something waiting to be sent, in the order it has to arrive. */
sealed class OutboundPacket {
    internal abstract val take: Take?

    class Audio internal constructor(val bytes: ByteArray, override val take: Take) : OutboundPacket()

    class Control internal constructor(
        val cmd: String,
        val id: Long? = null,
        override val take: Take? = null
    ) : OutboundPacket()
}

/**
 * Decides which microphone audio leaves the phone: only what belongs to a dictation. The rest
 * stays in [memory] for a moment, so the first words aren't lost, and is then forgotten.
 *
 * Also keeps the microphone from ever waiting for the network, and holds up to 12 seconds of a
 * dictation through an outage. See `PROTOCOL.md`, section 6. [onDictationChanged] is called without
 * any lock held, whenever the PC changed [running].
 */
class DictationOutbox(
    private val clock: () -> Long,
    private val onDictationChanged: () -> Unit = {}
) {
    private class Remembered(val bytes: ByteArray, val capturedAtMs: Long)

    private val lock = Object()
    private val queue = ArrayDeque<OutboundPacket>()

    /** Recent audio that has not been sent. Whatever a dictation takes from here is removed. */
    private val memory = ArrayDeque<Remembered>()
    private var take: Take? = null
    private var lastPcDictationId: Long? = null
    private var connected = false
    private var muted = false

    /** The dictation to show on screen, or null. */
    val running: RunningDictation?
        get() = synchronized(lock) {
            take?.takeUnless { it.isOver }?.let { RunningDictation(it.startedOnPc, it.startedAtMs) }
        }

    /** True while a dictation still needs the connection: also just after the user ends it. */
    val isBusy: Boolean
        get() = synchronized(lock) {
            expireTake()
            take?.takesAudio == true || queue.any { it.take != null || it.isStop }
        }

    // --- Microphone -------------------------------------------------------

    /** Takes a copy of one captured frame. Never waits for the network. */
    fun offerAudio(pcm: ByteArray, length: Int) {
        val bytes = pcm.copyOf(length)
        synchronized(lock) {
            if (muted) return
            expireTake()
            val current = take
            if (current != null && current.takesAudio) {
                enqueue(OutboundPacket.Audio(bytes, current))
                return
            }
            val now = clock()
            memory.addLast(Remembered(bytes, now))
            while (memory.first().capturedAtMs <= now - MEMORY_MS) memory.removeFirst()
        }
    }

    /** Forgets everything heard. What the PC is recording goes on without this phone's audio. */
    fun mute() {
        synchronized(lock) {
            muted = true
            memory.clear()
            queue.removeAll { it is OutboundPacket.Audio }
            val current = take
            if (current != null && !current.startedOnPc && !current.stopped) {
                drop(current)
                // The PC keeps recording. Treat it like any dictation running there, so that it
                // gets audio again after unmuting and can be ended from here.
                take = current.id?.let { Take(startedOnPc = true, current.startedAtMs, it) }
            }
            enqueue(OutboundPacket.Control(Protocol.CMD_MUTE))
        }
    }

    fun unmute() {
        synchronized(lock) {
            muted = false
            enqueue(OutboundPacket.Control(Protocol.CMD_UNMUTE))
        }
    }

    // --- The phone's button -----------------------------------------------

    /** Returns false if a dictation started on the PC is running. */
    fun startFromPhone(): Boolean {
        synchronized(lock) {
            expireTake()
            if (take?.let { it.startedOnPc && !it.isOver } == true) return false
            val now = clock()
            val next = Take(startedOnPc = false, startedAtMs = now, id = null)
            take = next
            enqueue(OutboundPacket.Control(Protocol.CMD_TRIGGER_START, take = next))
            sendMemorySince(now - PHONE_LOOKBACK_MS, next)
            return true
        }
    }

    /**
     * Ends the phone's own dictation. While connected, audio keeps following until the PC has
     * stopped recording, because Handy can be set to record a little longer.
     */
    fun stopFromPhone() {
        synchronized(lock) {
            val current = take ?: return
            if (current.startedOnPc || current.stopped) return
            current.stopped = true
            current.takesAudio = connected
            enqueue(OutboundPacket.Control(Protocol.CMD_TRIGGER_STOP, take = current))
        }
    }

    /** Asks the PC to end a dictation that was started there. Audio keeps following here too. */
    fun finishPcDictation() {
        synchronized(lock) {
            val current = take ?: return
            if (!current.startedOnPc || current.finishRequested) return
            current.finishRequested = true
            current.takesAudio = connected
            requestFinish(current)
        }
    }

    // --- The PC -----------------------------------------------------------

    /** The PC started recording [ageMs] after the user asked it to. */
    fun onDictationStart(id: Long, ageMs: Long) {
        synchronized(lock) {
            if (id == lastPcDictationId) return
            lastPcDictationId = id
            expireTake()
            val current = take
            if (current != null && !current.startedOnPc && current.id == null) {
                // The answer to our own trigger_start, unless it began before that: then it's the
                // late answer to an earlier one, which is already over.
                if (clock() - ageMs >= current.startedAtMs) current.id = id
                return
            }
            current?.let(::drop)
            startPcTake(id, ageMs)
        }
        onDictationChanged()
    }

    /** The PC stopped recording. Ignored unless it's about the dictation being sent. */
    fun onDictationStop(id: Long) {
        synchronized(lock) {
            val current = take
            if (current == null || current.id != id) return
            drop(current)
            take = null
        }
        onDictationChanged()
    }

    /** A new connection is ready; [dictation] is what the PC is recording right now. */
    fun onConnected(dictation: Protocol.DictationInfo?) {
        synchronized(lock) {
            connected = true
            expireTake()
            if (dictation != null) lastPcDictationId = dictation.id
            val current = take
            when {
                current == null -> dictation?.let { startPcTake(it.id, it.ageMs) }

                !current.startedOnPc && !current.stopSent -> {
                    current.id = dictation?.id.takeIf { current.announced }
                    val first = queue.peekFirst()
                    if (first !is OutboundPacket.Control || first.cmd != Protocol.CMD_TRIGGER_START) {
                        queue.addFirst(OutboundPacket.Control(Protocol.CMD_TRIGGER_START, take = current))
                    }
                }

                current.id == dictation?.id && (current.startedOnPc || current.takesAudio) -> {
                    // Carries on, on a new connection. The request to end it may have been lost.
                    if (current.finishRequested && queue.none { it.isFinishOf(current) }) requestFinish(current)
                }

                else -> {
                    drop(current)
                    take = null
                    when {
                        dictation == null -> {}
                        // Ended by the user, but the PC never heard and is still recording.
                        dictation.id == current.id -> requestFinish(current)
                        else -> startPcTake(dictation.id, dictation.ageMs)
                    }
                }
            }
            lock.notifyAll()
        }
        onDictationChanged()
    }

    fun onDisconnected() {
        synchronized(lock) {
            connected = false
            memory.clear()
            val current = take
            if (current != null && current.isOver) {
                current.takesAudio = false
                current.endsAtMs = Long.MAX_VALUE // Until the next connection tells how it went.
                if (current.stopSent) queue.removeAll { it.take === current }
            }
        }
    }

    // --- Sending ----------------------------------------------------------

    /** Waits up to [maxWaitMs] for something to send, or for [wake]. */
    @Throws(InterruptedException::class)
    fun takeNext(maxWaitMs: Long): OutboundPacket? {
        synchronized(lock) {
            if (queue.isEmpty() && maxWaitMs > 0L) lock.wait(maxWaitMs)
            return queue.pollFirst()
        }
    }

    fun onSent(packet: OutboundPacket) {
        if (packet !is OutboundPacket.Control) return
        synchronized(lock) {
            when (packet.cmd) {
                Protocol.CMD_TRIGGER_START -> packet.take?.announced = true
                Protocol.CMD_TRIGGER_STOP -> packet.take?.let {
                    it.stopSent = true
                    it.endsAtMs = clock() + TAIL_MS
                }
                Protocol.CMD_DICTATION_FINISH ->
                    take?.takeIf { it.id == packet.id }?.endsAtMs = clock() + TAIL_MS
                else -> {}
            }
        }
    }

    /** Sending [packet] failed. Keeps it for the next connection if it still matters. */
    fun putBack(packet: OutboundPacket) {
        synchronized(lock) {
            if (packet.take?.dropped != true) queue.addFirst(packet)
        }
    }

    fun wake() {
        synchronized(lock) { lock.notifyAll() }
    }

    /** True while the PC hasn't been told that the user ended a dictation. */
    fun hasUnsentStop(): Boolean = synchronized(lock) { queue.any { it.isStop } }

    fun bufferedAudioMs(): Int = synchronized(lock) {
        queue.count { it is OutboundPacket.Audio } * Protocol.FRAME_DURATION_MS
    }

    /** Gives up on the current dictation after too long without a connection. */
    fun dropDictation() {
        synchronized(lock) {
            queue.removeAll { it.take != null || it.isStop }
            val current = take ?: return
            current.dropped = true
            if (current.id == null || (current.startedOnPc && !current.finishRequested)) {
                take = null
            } else {
                // The user is done with it. If the PC is still recording it once we're back, it's
                // told to stop.
                current.stopped = true
                current.stopSent = true
                current.takesAudio = false
                current.endsAtMs = Long.MAX_VALUE
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            take?.dropped = true
            take = null
            connected = false
            muted = false
            queue.clear()
            memory.clear()
            lastPcDictationId = null
            lock.notifyAll()
        }
    }

    // --- With the lock held -------------------------------------------------

    private fun startPcTake(id: Long, ageMs: Long) {
        val now = clock()
        val next = Take(startedOnPc = true, startedAtMs = now - ageMs, id = id)
        take = next
        sendMemorySince(now - ageMs - PC_LOOKBACK_MS, next)
    }

    private fun sendMemorySince(sinceMs: Long, owner: Take) {
        for (heard in memory) {
            if (heard.capturedAtMs > sinceMs) enqueue(OutboundPacket.Audio(heard.bytes, owner))
        }
        memory.clear()
    }

    private fun enqueue(packet: OutboundPacket) {
        queue.addLast(packet)
        if (packet is OutboundPacket.Audio && queue.size > MAX_AUDIO_FRAMES) {
            // Rarely true, so counting only here is cheap enough.
            if (queue.count { it is OutboundPacket.Audio } > MAX_AUDIO_FRAMES) {
                queue.remove(queue.first { it is OutboundPacket.Audio })
            }
        }
        lock.notifyAll()
    }

    /** Not tied to the take: it has to arrive even after this phone is done with it. */
    private fun requestFinish(target: Take) {
        enqueue(OutboundPacket.Control(Protocol.CMD_DICTATION_FINISH, target.id))
    }

    private val OutboundPacket.isStop: Boolean
        get() = this is OutboundPacket.Control &&
            (cmd == Protocol.CMD_TRIGGER_STOP || cmd == Protocol.CMD_DICTATION_FINISH)

    private fun OutboundPacket.isFinishOf(target: Take): Boolean =
        this is OutboundPacket.Control && cmd == Protocol.CMD_DICTATION_FINISH && id == target.id

    private fun drop(unwanted: Take) {
        unwanted.dropped = true
        queue.removeAll { it.take === unwanted }
    }

    private fun expireTake() {
        if (take?.let { clock() >= it.endsAtMs } == true) take = null
    }

    companion object {
        /** How much audio is remembered between dictations. */
        const val MEMORY_MS = 1_500L

        /** Covers the network's delay, and people who talk while they press the key. */
        const val PC_LOOKBACK_MS = 500L
        const val PHONE_LOOKBACK_MS = 200L

        /** Longest wait for the PC to stop recording after the user's stop. */
        const val TAIL_MS = 2_000L

        /** 12 seconds, about 1.15 MB. */
        const val MAX_AUDIO_FRAMES = 600
    }
}
