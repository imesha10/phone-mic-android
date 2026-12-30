package com.phonemic.handy.ui

/**
 * Frame pacing shared by the views that animate while connected or searching but not dictating.
 *
 * Delays land on a common clock grid, so the waveform and orb halo invalidate together and cost one
 * screen redraw instead of two. The rate halves while nobody is speaking.
 */
internal object StandbyFrameTiming {
    private const val VOICE_PERIOD_MS = 33L // ~30 fps
    private const val QUIET_PERIOD_MS = 2 * VOICE_PERIOD_MS // ~15 fps, always on a voice-rate tick
    private const val QUIET_LEVEL = 0.05f

    fun delayMs(nowMs: Long, voiceLevel: Float): Long {
        val periodMs = if (voiceLevel < QUIET_LEVEL) QUIET_PERIOD_MS else VOICE_PERIOD_MS
        return periodMs - (nowMs % periodMs)
    }
}
