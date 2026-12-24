package com.phonemic.handy.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Full tunable configuration for the 6-stage real-time Whisper Mode DSP chain.
 */
data class WhisperConfig(
    val presetId: String = WhisperPreset.BALANCED.id,
    /** Overall whisper makeup boost in dB (+6 dB .. +26 dB). */
    val gainDb: Float = 18f,
    /** Upward compression strength (0f .. 1f) lifting quiet syllables/consonants toward ASR sweet spot. */
    val upwardCompression: Float = 0.65f,
    /** Mid-band vowel formant presence boost around 2.2 kHz (0 dB .. +9 dB). */
    val formantBoostDb: Float = 4.5f,
    /** High-shelf consonant clarity/air boost above 3.8 kHz (0 dB .. +8 dB). */
    val clarityAirDb: Float = 3.5f,
    /** 2nd-order Butterworth high-pass cutoff in Hz (80 Hz .. 300 Hz) to cut breath puffs & rumble. */
    val highPassHz: Float = 160f,
    /** Soft downward-expander noise floor threshold in dBFS (-65 dB .. -30 dB). */
    val noiseGateDb: Float = -52f,
    /** Enables soft-knee tanh saturation ceiling so sudden pops/breaths never clip harshly. */
    val softLimiter: Boolean = true,
    /** Prefers UNPROCESSED / VOICE_RECOGNITION so Android's aggressive voice NS doesn't suppress whispers. */
    val bypassAndroidNs: Boolean = true
)

enum class WhisperPreset(
    val id: String,
    val label: String,
    val summary: String,
    val config: WhisperConfig
) {
    BALANCED(
        id = "balanced",
        label = "Balanced",
        summary = "Everyday quiet speech & clear consonants",
        config = WhisperConfig(
            presetId = "balanced",
            gainDb = 18f,
            upwardCompression = 0.65f,
            formantBoostDb = 4.5f,
            clarityAirDb = 3.5f,
            highPassHz = 160f,
            noiseGateDb = -52f,
            softLimiter = true,
            bypassAndroidNs = true
        )
    ),
    ULTRA_QUIET(
        id = "ultra_quiet",
        label = "Ultra-Quiet",
        summary = "Library / late-night barely audible whispers",
        config = WhisperConfig(
            presetId = "ultra_quiet",
            gainDb = 24f,
            upwardCompression = 0.85f,
            formantBoostDb = 6.0f,
            clarityAirDb = 5.0f,
            highPassHz = 180f,
            noiseGateDb = -58f,
            softLimiter = true,
            bypassAndroidNs = true
        )
    ),
    CLOSE_MIC(
        id = "close_mic",
        label = "Close-Mic",
        summary = "Stronger breath-puff & plosive protection",
        config = WhisperConfig(
            presetId = "close_mic",
            gainDb = 14f,
            upwardCompression = 0.50f,
            formantBoostDb = 4.0f,
            clarityAirDb = 2.5f,
            highPassHz = 240f,
            noiseGateDb = -48f,
            softLimiter = true,
            bypassAndroidNs = true
        )
    ),
    NATURAL(
        id = "natural",
        label = "Natural",
        summary = "Gentle clean gain with minimal EQ shaping",
        config = WhisperConfig(
            presetId = "natural",
            gainDb = 12f,
            upwardCompression = 0.30f,
            formantBoostDb = 1.5f,
            clarityAirDb = 1.0f,
            highPassHz = 120f,
            noiseGateDb = -54f,
            softLimiter = true,
            bypassAndroidNs = true
        )
    );

    companion object {
        const val CUSTOM_ID = "custom"
        fun byId(id: String?): WhisperPreset? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Live per-frame diagnostics emitted for the Whisper Lab Before/After test waveform.
 */
data class WhisperTelemetry(
    val rawLevel: Float = 0f,
    val enhancedLevel: Float = 0f,
    val rawDb: Float = -60f,
    val enhancedDb: Float = -60f,
    val appliedGainDb: Float = 0f,
    val gateOpen: Boolean = false,
    val limiterActive: Boolean = false,
    val whisperActive: Boolean = false,
    val seq: Long = 0L
) {
    companion object {
        val IDLE = WhisperTelemetry()
    }
}

/**
 * Standard Direct Form II Transposed 2nd-order Biquad IIR filter (RBJ Audio EQ Cookbook).
 */
internal class BiquadFilter {
    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0
    private var z1 = 0.0
    private var z2 = 0.0

    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }

    fun configureHighPass(sampleRate: Double, cutoffHz: Double, q: Double = 0.70710678) {
        val fc = cutoffHz.coerceIn(20.0, sampleRate * 0.45)
        val w0 = 2.0 * PI * fc / sampleRate
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val alpha = sinW0 / (2.0 * q)
        val a0 = 1.0 + alpha
        b0 = ((1.0 + cosW0) / 2.0) / a0
        b1 = (-(1.0 + cosW0)) / a0
        b2 = ((1.0 + cosW0) / 2.0) / a0
        a1 = (-2.0 * cosW0) / a0
        a2 = (1.0 - alpha) / a0
    }

    fun configurePeakingEq(sampleRate: Double, centerHz: Double, q: Double, gainDb: Double) {
        if (abs(gainDb) < 0.05) {
            setUnity()
            return
        }
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * centerHz.coerceIn(100.0, sampleRate * 0.45) / sampleRate
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val alpha = sinW0 / (2.0 * q)
        val a0 = 1.0 + alpha / a
        b0 = (1.0 + alpha * a) / a0
        b1 = (-2.0 * cosW0) / a0
        b2 = (1.0 - alpha * a) / a0
        a1 = (-2.0 * cosW0) / a0
        a2 = (1.0 - alpha / a) / a0
    }

    fun configureHighShelf(sampleRate: Double, shelfHz: Double, gainDb: Double, slope: Double = 0.85) {
        if (abs(gainDb) < 0.05) {
            setUnity()
            return
        }
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * shelfHz.coerceIn(500.0, sampleRate * 0.45) / sampleRate
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val sqrtA = sqrt(a)
        val alpha = sinW0 / 2.0 * sqrt((a + 1.0 / a) * (1.0 / slope - 1.0) + 2.0)
        val a0 = (a + 1.0) - (a - 1.0) * cosW0 + 2.0 * sqrtA * alpha
        b0 = (a * ((a + 1.0) + (a - 1.0) * cosW0 + 2.0 * sqrtA * alpha)) / a0
        b1 = (-2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)) / a0
        b2 = (a * ((a + 1.0) + (a - 1.0) * cosW0 - 2.0 * sqrtA * alpha)) / a0
        a1 = (2.0 * ((a - 1.0) - (a + 1.0) * cosW0)) / a0
        a2 = ((a + 1.0) - (a - 1.0) * cosW0 - 2.0 * sqrtA * alpha) / a0
    }

    private fun setUnity() {
        b0 = 1.0
        b1 = 0.0
        b2 = 0.0
        a1 = 0.0
        a2 = 0.0
    }

    fun process(x: Double): Double {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }
}

/**
 * Real-time 6-stage Whisper Mode DSP engine tuned for ASR (Whisper / Parakeet) & Silero VAD:
 * 1. 2nd-order Butterworth High-Pass Filter (breath puffs, proximity thumps, room rumble)
 * 2. Formant Presence Peak EQ @ 2.2 kHz (recovers whispered F2/F3 vowel formants)
 * 3. Consonant Clarity High-Shelf @ 3.8 kHz (restores unvoiced /s/, /sh/, /f/, /t/ boundaries)
 * 4. Soft-Knee Downward Expander / Noise Gate (drops HVAC/fan floor without slicing whisper starts)
 * 5. Upward Compressor + Adaptive Makeup Gain (lifts quiet whispers into the -18..-12 dBFS ASR sweet spot)
 * 6. Optional Soft-Knee `tanh` Saturation Limiter (zero harsh clipping on sudden louder sounds)
 */
class WhisperDspProcessor(private val sampleRateHz: Double = 48_000.0) {

    private val highPass = BiquadFilter()
    private val formantEq = BiquadFilter()
    private val clarityShelf = BiquadFilter()

    private var appliedConfig: WhisperConfig? = null
    private var eqBuf = DoubleArray(0)
    private var smoothedGainLin = 1.0
    private var smoothedGateLin = 1.0
    private var gateHoldFrames = 0

    fun reset() {
        highPass.reset()
        formantEq.reset()
        clarityShelf.reset()
        smoothedGainLin = 1.0
        smoothedGateLin = 1.0
        gateHoldFrames = 0
    }

    private fun ensureConfigured(config: WhisperConfig) {
        if (appliedConfig == config) return
        appliedConfig = config
        highPass.configureHighPass(sampleRateHz, config.highPassHz.toDouble())
        formantEq.configurePeakingEq(sampleRateHz, FORMANT_CENTER_HZ, FORMANT_Q, config.formantBoostDb.toDouble())
        clarityShelf.configureHighShelf(sampleRateHz, CLARITY_SHELF_HZ, config.clarityAirDb.toDouble())
    }

    /**
     * Processes a 16-bit little-endian mono PCM frame in-place when [applyToPcm] is true,
     * or computes non-destructive preview telemetry when [applyToPcm] is false.
     */
    fun processFrame(
        pcmLe: ByteArray,
        length: Int,
        config: WhisperConfig,
        applyToPcm: Boolean,
        seq: Long
    ): WhisperTelemetry {
        if (length < 2) return WhisperTelemetry.IDLE
        ensureConfigured(config)

        val sampleCount = length / 2
        if (eqBuf.size < sampleCount) {
            eqBuf = DoubleArray(sampleCount)
        }

        var rawSumSq = 0.0
        var eqSumSq = 0.0

        for (i in 0 until sampleCount) {
            val idx = i * 2
            val lo = pcmLe[idx].toInt() and 0xFF
            val hi = pcmLe[idx + 1].toInt()
            val raw = ((hi shl 8) or lo).toShort().toDouble() / 32768.0
            rawSumSq += raw * raw

            var y = highPass.process(raw)
            y = formantEq.process(y)
            y = clarityShelf.process(y)
            eqBuf[i] = y
            eqSumSq += y * y
        }

        val rawRms = sqrt(rawSumSq / sampleCount)
        val eqRms = sqrt(eqSumSq / sampleCount)
        val rawDb = rmsToDb(rawRms)
        val eqDb = rmsToDb(eqRms)

        // Stage 4: Soft-knee downward expander (gentle 2:1 attenuation below noiseGateDb,
        // with ~140 ms hold hangover so quiet trailing whisper syllables are never chopped).
        val gateThreshDb = config.noiseGateDb.toDouble()
        val aboveGate = eqDb >= gateThreshDb
        if (aboveGate) {
            gateHoldFrames = GATE_HOLD_FRAMES
        } else if (gateHoldFrames > 0) {
            gateHoldFrames--
        }

        val gateOpen = gateHoldFrames > 0
        val desiredGateDb = if (gateOpen) {
            0.0
        } else {
            val belowDb = (gateThreshDb - eqDb).coerceAtLeast(0.0)
            // Soft 2.2:1 downward expansion capped at -18 dB so ambient transitions sound natural.
            -(belowDb * 1.2).coerceAtMost(18.0)
        }
        val desiredGateLin = dbToLin(desiredGateDb)
        val gateAlpha = if (desiredGateLin > smoothedGateLin) 0.65 else 0.16
        smoothedGateLin += (desiredGateLin - smoothedGateLin) * gateAlpha

        // Stage 5: Upward compressor + adaptive makeup gain.
        // Targets a comfortable ASR speech level (~ -15 dBFS) while respecting the user's
        // max gain ceiling and upward-compression ratio.
        val maxBoostDb = config.gainDb.toDouble().coerceIn(0.0, 28.0)
        val compAmount = config.upwardCompression.toDouble().coerceIn(0.0, 1.0)
        val desiredGainDb = if (!gateOpen && eqDb < gateThreshDb - 6.0) {
            // Very quiet room floor: keep boost gentle so fan noise stays low.
            (maxBoostDb * 0.25)
        } else {
            // Base boost plus upward compression pulling weak whispered syllables toward -14 dBFS.
            val deficitToTarget = (ASR_TARGET_DB - eqDb).coerceAtLeast(0.0)
            val upwardLift = deficitToTarget * (0.35 + compAmount * 0.65)
            // Smoothly pull back gain if the user suddenly speaks at normal loud volume.
            val headroomCap = (ASR_CEILING_DB - eqDb).coerceAtLeast(0.0)
            val combined = minOf(maxBoostDb, upwardLift).coerceAtLeast(maxBoostDb * (1.0 - compAmount) * 0.65)
            minOf(combined, headroomCap.coerceAtLeast(0.0))
        }

        val desiredGainLin = dbToLin(desiredGainDb)
        // Fast downward attack (prevent sudden blasts), smooth upward release (no pumping).
        val gainAlpha = if (desiredGainLin < smoothedGainLin) 0.58 else 0.22
        smoothedGainLin += (desiredGainLin - smoothedGainLin) * gainAlpha

        val totalLin = smoothedGainLin * smoothedGateLin
        var outSumSq = 0.0
        var limiterTriggered = false

        // Stage 6: Apply gain + optional soft-knee tanh limiter.
        for (i in 0 until sampleCount) {
            val driven = eqBuf[i] * totalLin
            val outSample = if (config.softLimiter) {
                if (abs(driven) > 0.72) limiterTriggered = true
                tanh(driven * 1.12) * 0.94
            } else {
                if (abs(driven) >= 0.99) limiterTriggered = true
                driven.coerceIn(-0.999, 0.999)
            }
            outSumSq += outSample * outSample

            if (applyToPcm) {
                val scaled = (outSample * 32767.0).roundToInt().coerceIn(-32768, 32767)
                val idx = i * 2
                pcmLe[idx] = (scaled and 0xFF).toByte()
                pcmLe[idx + 1] = ((scaled ushr 8) and 0xFF).toByte()
            }
        }

        val outRms = sqrt(outSumSq / sampleCount)
        val outDb = rmsToDb(outRms)
        val appliedGainDb = (outDb - rawDb).coerceIn(-24f, 36f)

        return WhisperTelemetry(
            rawLevel = dbToVisualLevel(rawDb),
            enhancedLevel = dbToVisualLevel(outDb),
            rawDb = rawDb,
            enhancedDb = outDb,
            appliedGainDb = appliedGainDb,
            gateOpen = gateOpen,
            limiterActive = limiterTriggered,
            whisperActive = applyToPcm,
            seq = seq
        )
    }

    companion object {
        private const val FORMANT_CENTER_HZ = 2200.0
        private const val FORMANT_Q = 0.95
        private const val CLARITY_SHELF_HZ = 3800.0
        private const val ASR_TARGET_DB = -14.5
        private const val ASR_CEILING_DB = -3.0
        private const val GATE_HOLD_FRAMES = 7 // 7 * 20 ms = 140 ms syllable tail hold

        fun rmsToDb(rms: Double): Float {
            if (rms <= 1e-6) return -65f
            return (20.0 * log10(rms)).toFloat().coerceIn(-65f, 0f)
        }

        fun dbToLin(db: Double): Double = 10.0.pow(db / 20.0)

        /** Maps -62 dBFS.. -4 dBFS smoothly onto 0f..1f for intuitive human-readable waveform height. */
        fun dbToVisualLevel(db: Float): Float {
            return ((db + 62f) / 58f).coerceIn(0f, 1f)
        }
    }
}
