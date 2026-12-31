package com.phonemic.handy.net

/**
 * Decides how long [TransportManager] waits between connection attempts.
 *
 * Kept free of Android types so the timing rules can be unit tested directly.
 */
internal object RetryPolicy {
    /** A connection that dies sooner than this counts as "short-lived" and triggers a growing delay. */
    const val SHORT_LIVED_CONNECTION_MS = 5_000L

    /** Searches in a row without any answer after which waiting alone won't help (~10 s). */
    private const val UNANSWERED_AFTER_MISSES = 6

    /** Consecutive failed searches after which a backgrounded search goes dormant (~3 minutes). */
    const val DORMANT_AFTER_MISSES = 40

    const val DORMANT_SEARCH_DELAY_MS = 30_000L

    private const val FIRST_DROP_DELAY_MS = 250L
    private const val MAX_DROP_DELAY_MS = 4_000L

    /** True once the user should hear that no PC answers, and what to do about it. */
    fun isUnanswered(misses: Int): Boolean = misses >= UNANSWERED_AFTER_MISSES

    /**
     * True once a background search has run long enough that the PC is probably off. While dormant
     * the app retries rarely and must not hold wake or Wi-Fi locks.
     */
    fun isDormant(misses: Int, appInBackground: Boolean): Boolean =
        appInBackground && misses > DORMANT_AFTER_MISSES

    /** Extra wait after the [misses]th consecutive failed search. */
    fun searchDelayMs(misses: Int, appInBackground: Boolean): Long = when {
        misses <= 6 -> 0L       // Fast discovery for first ~10 s
        misses <= 14 -> 1_500L  // Step down to ~3 s cadence
        isDormant(misses, appInBackground) -> DORMANT_SEARCH_DELAY_MS
        else -> 3_500L          // Gentle ~5 s cadence while PC is asleep/off
    }

    /**
     * Wait after [consecutiveDrops] short-lived connections in a row, so a PC that accepts and then
     * immediately drops us is not hammered. Zero after a healthy connection, keeping recovery from
     * an ordinary Wi-Fi blip instant.
     */
    fun shortLivedDropDelayMs(consecutiveDrops: Int): Long {
        if (consecutiveDrops <= 0) return 0L
        val doublings = (consecutiveDrops - 1).coerceAtMost(4)
        return (FIRST_DROP_DELAY_MS shl doublings).coerceAtMost(MAX_DROP_DELAY_MS)
    }
}
