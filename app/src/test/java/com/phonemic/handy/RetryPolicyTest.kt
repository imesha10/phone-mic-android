package com.phonemic.handy

import com.phonemic.handy.net.RetryPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RetryPolicyTest {

    @Test
    fun searchStartsFastAndNeverGoesDormantWhileAppIsOnScreen() {
        assertEquals(0L, RetryPolicy.searchDelayMs(misses = 1, appInBackground = false))
        assertEquals(1_500L, RetryPolicy.searchDelayMs(misses = 7, appInBackground = false))
        assertEquals(3_500L, RetryPolicy.searchDelayMs(misses = 1_000, appInBackground = false))
        assertFalse(RetryPolicy.isDormant(misses = 1_000, appInBackground = false))
    }

    @Test
    fun saysThatNothingAnswersAfterAFewSearches() {
        assertFalse(RetryPolicy.isUnanswered(misses = 5))
        assertTrue(RetryPolicy.isUnanswered(misses = 6))
    }

    @Test
    fun longBackgroundSearchGoesDormant() {
        val limit = RetryPolicy.DORMANT_AFTER_MISSES
        assertFalse(RetryPolicy.isDormant(limit, appInBackground = true))
        assertEquals(3_500L, RetryPolicy.searchDelayMs(limit, appInBackground = true))

        assertTrue(RetryPolicy.isDormant(limit + 1, appInBackground = true))
        assertEquals(
            RetryPolicy.DORMANT_SEARCH_DELAY_MS,
            RetryPolicy.searchDelayMs(limit + 1, appInBackground = true)
        )
    }

    @Test
    fun reconnectIsInstantAfterHealthyConnectionAndBacksOffAfterRepeatedDrops() {
        val delays = (0..7).map { RetryPolicy.shortLivedDropDelayMs(it) }
        assertEquals(listOf(0L, 250L, 500L, 1_000L, 2_000L, 4_000L, 4_000L, 4_000L), delays)
    }
}
