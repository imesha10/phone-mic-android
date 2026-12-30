package com.phonemic.handy

import com.phonemic.handy.ui.StandbyFrameTiming
import org.junit.Assert.assertEquals
import org.junit.Test

class StandbyFrameTimingTest {

    @Test
    fun viewsDrawnAtDifferentMomentsWakeOnTheSameTick() {
        val waveformDrawnAt = 1_000_003L
        val haloDrawnAt = 1_000_009L
        for (level in listOf(0f, 0.5f)) {
            assertEquals(
                waveformDrawnAt + StandbyFrameTiming.delayMs(waveformDrawnAt, level),
                haloDrawnAt + StandbyFrameTiming.delayMs(haloDrawnAt, level)
            )
        }
    }

    @Test
    fun frameRateHalvesWhileQuiet() {
        val onTick = 66L * 1_000L
        assertEquals(66L, StandbyFrameTiming.delayMs(onTick, voiceLevel = 0f))
        assertEquals(33L, StandbyFrameTiming.delayMs(onTick, voiceLevel = 0.5f))
    }
}
