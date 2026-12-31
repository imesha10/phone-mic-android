package com.phonemic.handy.pairing

import com.phonemic.handy.net.ConnectResult
import com.phonemic.handy.net.HandyClient
import com.phonemic.handy.net.PcRoute
import com.phonemic.handy.net.Refusal
import com.phonemic.handy.net.SecureLink
import com.phonemic.handy.protocol.Protocol
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom

enum class PairingFailure {
    TIMED_OUT,
    CANCELLED_ON_PC,
    CONNECTION_LOST,

    /** The PC's number doesn't match what it had committed to. */
    NOT_GENUINE,
    NOT_SAVED,

    /** The Android Keystore couldn't create or use this phone's key. */
    NO_KEY
}

/** What the pairing screen shows. */
sealed interface PairingState {
    data object Idle : PairingState

    /**
     * Looking for a PC that is waiting for a phone. [refusal] says what is still missing if one was
     * found that isn't, and [noAnswer] that there hasn't been any for a while.
     */
    data class Searching(val refusal: Refusal? = null, val noAnswer: Boolean = false) : PairingState

    /** Both screens show [code]. [confirmed] once the user accepted it here. */
    data class Comparing(val pcName: String, val code: String, val confirmed: Boolean = false) : PairingState
    data class Paired(val pcName: String) : PairingState
    data class Failed(val reason: PairingFailure) : PairingState
}

/**
 * Pairs with one PC: finds it, exchanges numbers, and saves it once the user has confirmed the code
 * on both screens. See `PROTOCOL.md`, section 5.
 *
 * Once this phone has sent its number, any failure ends the attempt. It must never try again by
 * itself, because every try is another chance to guess the code.
 */
class PairingAttempt(
    private val client: HandyClient,
    private val search: (visit: (PcRoute) -> Boolean) -> Unit,
    private val save: (PairedPc, PcRoute) -> Boolean,
    private val onState: (PairingState) -> Unit,
    private val searchWindowMs: Long = SEARCH_WINDOW_MS,
    private val noAnswerAfterMs: Long = NO_ANSWER_AFTER_MS
) {
    private class Comparison(val link: SecureLink, val pcName: String, val code: String) {
        var confirmedHere = false
        var confirmedOnPc = false
        val isConfirmed get() = confirmedHere && confirmedOnPc
    }

    private val lock = Object()
    private var comparison: Comparison? = null

    @Volatile
    private var cancelled = false

    /** Runs the whole attempt. Returns when it has ended, one way or the other. */
    fun run() {
        val end = try {
            pair()
        } catch (_: IOException) {
            PairingState.Failed(PairingFailure.CONNECTION_LOST)
        }
        onState(if (cancelled) PairingState.Idle else end)
    }

    /** The user says the codes match. Uses the network, so not for the main thread. */
    fun confirm() {
        synchronized(lock) {
            val current = comparison ?: return
            if (cancelled || current.confirmedHere) return
            // Sent with the lock held: when the PC answers by closing the connection, `run` has to
            // know that this side had confirmed.
            try {
                current.link.send(Protocol.FRAME_PAIR, Protocol.buildPairMessage(Protocol.PAIR_CONFIRM))
            } catch (_: IOException) {
                current.link.close()
                return
            }
            current.confirmedHere = true
            onState(PairingState.Comparing(current.pcName, current.code, confirmed = true))
        }
    }

    /** The user says no, or gives up. Uses the network, so not for the main thread. */
    fun cancel() {
        synchronized(lock) {
            if (cancelled || comparison?.isConfirmed == true) return
            cancelled = true
            lock.notifyAll()
            comparison?.link?.let { link ->
                try {
                    link.send(Protocol.FRAME_PAIR, Protocol.buildPairMessage(Protocol.PAIR_CANCEL))
                } catch (_: IOException) {
                }
                link.close()
            }
        }
    }

    private fun pair(): PairingState {
        val deadline = nowMs() + searchWindowMs
        var refusal: Refusal? = null
        var lastAnswerMs = nowMs()
        while (!cancelled && nowMs() < deadline) {
            val noAnswer = nowMs() - lastAnswerMs >= noAnswerAfterMs
            if (noAnswer) refusal = null // One lost answer doesn't mean that the PC is gone.
            onState(PairingState.Searching(refusal, noAnswer))
            val roundStart = nowMs()
            var found: Pair<PcRoute, ConnectResult.Connected>? = null
            var seen: Refusal? = null
            search visit@{ route ->
                if (cancelled) return@visit true
                when (val result = client.requestPairing(route)) {
                    is ConnectResult.Connected -> found = route to result
                    is ConnectResult.Refused ->
                        if (seen == null || result.reason != Refusal.NOT_PAIRING) seen = result.reason
                    ConnectResult.Failed -> {}
                }
                found != null
            }
            if (seen != null) {
                refusal = seen
                lastAnswerMs = nowMs()
            }
            found?.let { (route, connected) ->
                connected.link.use { link -> pairWith(route, link, connected.hello.hostName) }?.let { return it }
            }
            pause(roundStart + SEARCH_INTERVAL_MS - nowMs())
        }
        return PairingState.Failed(PairingFailure.TIMED_OUT)
    }

    /** Returns null if the PC went away before anything was at stake, so searching may go on. */
    private fun pairWith(route: PcRoute, link: SecureLink, pcName: String): PairingState? {
        val phone = client.fingerprint
        val commitment = try {
            link.receivePairMessage(REPLY_TIMEOUT_MS).valueOf(Protocol.PAIR_COMMIT)
        } catch (_: IOException) {
            null
        } ?: return null

        val phoneNonce = ByteArray(PairingCode.NONCE_LEN).also(SecureRandom()::nextBytes)
        link.send(Protocol.FRAME_PAIR, Protocol.buildPairMessage(Protocol.PAIR_NONCE, phoneNonce.toHex()))

        val answer = link.receivePairMessage(REPLY_TIMEOUT_MS)
        if (answer?.step == Protocol.PAIR_CANCEL) return PairingState.Failed(PairingFailure.CANCELLED_ON_PC)
        val pcNonce = answer.valueOf(Protocol.PAIR_NONCE)
        if (pcNonce == null ||
            !MessageDigest.isEqual(commitment, PairingCode.commitment(pcNonce, link.pc, phone))
        ) {
            return PairingState.Failed(PairingFailure.NOT_GENUINE)
        }

        val code = PairingCode.code(link.pc, phone, pcNonce, phoneNonce)
        val current = Comparison(link, pcName, code)
        synchronized(lock) {
            if (cancelled) return PairingState.Idle
            comparison = current
            onState(PairingState.Comparing(pcName, code))
        }
        waitForBoth(current)?.let { return it }

        if (!save(PairedPc(pcName, link.pc), route)) return PairingState.Failed(PairingFailure.NOT_SAVED)
        waitForClose(link)
        return PairingState.Paired(pcName)
    }

    /** Returns null once the user has confirmed on both devices. */
    private fun waitForBoth(current: Comparison): PairingState? {
        val deadline = nowMs() + COMPARE_WINDOW_MS
        while (true) {
            val step = try {
                current.link.receivePairMessage(deadline - nowMs())?.step
            } catch (e: IOException) {
                val confirmed = synchronized(lock) { current.isConfirmed }
                return when {
                    confirmed -> null
                    e is SocketTimeoutException -> PairingState.Failed(PairingFailure.TIMED_OUT)
                    else -> PairingState.Failed(PairingFailure.CONNECTION_LOST)
                }
            }
            synchronized(lock) {
                when (step) {
                    Protocol.PAIR_CONFIRM -> current.confirmedOnPc = true
                    Protocol.PAIR_CANCEL -> return PairingState.Failed(PairingFailure.CANCELLED_ON_PC)
                }
            }
            // The user may still have to confirm here. The PC then closes the connection, which
            // ends the wait above.
            if (synchronized(lock) { current.isConfirmed }) return null
        }
    }

    /** The PC closes the connection once it has saved this phone. Connecting sooner is too early. */
    private fun waitForClose(link: SecureLink) {
        val deadline = nowMs() + CLOSE_TIMEOUT_MS
        try {
            while (true) link.receive(deadline - nowMs())
        } catch (_: IOException) {
        }
    }

    private fun SecureLink.receivePairMessage(timeoutMs: Long): Protocol.PairMessage? {
        val frame = receive(timeoutMs)
        return if (frame.type == Protocol.FRAME_PAIR) Protocol.parsePairMessage(frame.payload) else null
    }

    private fun Protocol.PairMessage?.valueOf(step: String): ByteArray? =
        this?.takeIf { it.step == step }?.value?.hexToBytesOrNull()?.takeIf { it.size == PairingCode.NONCE_LEN }

    private fun pause(ms: Long) {
        synchronized(lock) {
            if (!cancelled && ms > 0L) lock.wait(ms)
        }
    }

    private fun nowMs() = System.nanoTime() / 1_000_000L

    companion object {
        const val SEARCH_WINDOW_MS = 120_000L
        const val NO_ANSWER_AFTER_MS = 10_000L
        private const val SEARCH_INTERVAL_MS = 1_500L
        private const val REPLY_TIMEOUT_MS = 10_000L

        /** A little longer than the PC's own limit, so that normally the PC decides. */
        private const val COMPARE_WINDOW_MS = 125_000L
        private const val CLOSE_TIMEOUT_MS = 2_000L
    }
}
