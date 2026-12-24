package com.phonemic.handy.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.os.Process
import android.util.Log
import com.phonemic.handy.prefs.AudioSourceOption
import com.phonemic.handy.protocol.Protocol
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Snapshot of live voice energy for driving the 60 fps waveform visualization.
 */
data class AudioMeterFrame(
    val level: Float = 0f,
    val bands: FloatArray = FloatArray(BAND_COUNT),
    val seq: Long = 0L
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioMeterFrame) return false
        return seq == other.seq && level == other.level
    }

    override fun hashCode(): Int = 31 * seq.hashCode() + level.hashCode()

    companion object {
        const val BAND_COUNT = 16
        val SILENT = AudioMeterFrame(0f, FloatArray(BAND_COUNT), 0L)
    }
}

/**
 * Real-time Whisper Mode DSP processor for 48 kHz mono PCM:
 * 1. 1-pole high-pass filter (~140 Hz) to suppress low-end breath rumble & desk noise.
 * 2. Smooth adaptive auto-gain (up to +19 dB / ~9x) targeting comfortable speech RMS
 *    so quiet whispers easily clear Handy's Silero VAD and transcribe accurately.
 * 3. Ultra-low silence floor gate so pure room silence doesn't hiss.
 * 4. Soft-knee `tanh` saturation limiter so sudden loud sounds never harshly clip.
 */
class WhisperDspProcessor {
    private var prevIn = 0.0
    private var prevHp = 0.0
    private var smoothedGain = 1.0

    fun reset() {
        prevIn = 0.0
        prevHp = 0.0
        smoothedGain = 1.0
    }

    fun processInPlace(pcmLe: ByteArray, length: Int) {
        if (length < 2) return
        val sampleCount = length / 2
        val filtered = DoubleArray(sampleCount)

        // 1. High-pass filter (~140 Hz @ 48 kHz -> RC alpha ~= 0.982)
        var sumSq = 0.0
        for (i in 0 until sampleCount) {
            val idx = i * 2
            val lo = pcmLe[idx].toInt() and 0xFF
            val hi = pcmLe[idx + 1].toInt()
            val x = ((hi shl 8) or lo).toShort().toDouble() / 32768.0
            val hp = HP_ALPHA * (prevHp + x - prevIn)
            prevIn = x
            prevHp = hp
            filtered[i] = hp
            sumSq += hp * hp
        }

        val frameRms = sqrt(sumSq / sampleCount)

        // 2. Adaptive gain targeting speech-friendly RMS (~0.18) with noise-floor guard.
        val desiredGain = when {
            frameRms < NOISE_FLOOR_RMS -> 1.0 // Quiet room noise: do not amplify hiss
            frameRms < WHISPER_RAMP_RMS -> {
                val t = (frameRms - NOISE_FLOOR_RMS) / (WHISPER_RAMP_RMS - NOISE_FLOOR_RMS)
                1.0 + t * (MAX_WHISPER_GAIN - 1.0)
            }
            else -> (TARGET_SPEECH_RMS / frameRms).coerceIn(1.0, MAX_WHISPER_GAIN)
        }

        // Fast attack when level suddenly jumps (prevent blasts), smooth gentle boost release.
        val alpha = if (desiredGain < smoothedGain) 0.55 else 0.22
        smoothedGain += (desiredGain - smoothedGain) * alpha

        // 3. Apply smoothed gain + soft-knee tanh limiter and write back as i16le.
        for (i in 0 until sampleCount) {
            val boosted = filtered[i] * smoothedGain
            // Linear below ~0.5, smoothly compresses approaching +/- 1.0 without harsh clipping.
            val limited = tanh(boosted * 1.15) * 0.94
            val scaled = (limited * 32767.0).roundToInt().coerceIn(-32768, 32767)
            val idx = i * 2
            pcmLe[idx] = (scaled and 0xFF).toByte()
            pcmLe[idx + 1] = ((scaled ushr 8) and 0xFF).toByte()
        }
    }

    companion object {
        private const val HP_ALPHA = 0.982
        private const val NOISE_FLOOR_RMS = 0.0012 // ~ -58 dBFS
        private const val WHISPER_RAMP_RMS = 0.0045 // ~ -47 dBFS
        private const val TARGET_SPEECH_RMS = 0.19
        private const val MAX_WHISPER_GAIN = 9.0 // ~ +19 dB clean boost
    }
}

/**
 * Captures 48 kHz mono 16-bit little-endian PCM in exact 20 ms frames (1,920 bytes).
 *
 * Supports hot-toggling Whisper Mode DSP with zero stream interruption, and
 * completely releases `AudioRecord` when stopped/muted so Android's green mic dot turns off.
 */
class AudioCaptureEngine(
    private val onAudioFrame: (bytes: ByteArray, length: Int, meter: AudioMeterFrame) -> Unit,
    private val onError: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
    @Volatile
    private var whisperModeEnabled = false
    @Volatile
    private var audioRecord: AudioRecord? = null
    @Volatile
    private var captureThread: Thread? = null
    private var frameSeq = 0L

    val isCapturing: Boolean
        get() = running.get()

    fun setWhisperMode(enabled: Boolean) {
        whisperModeEnabled = enabled
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun start(source: AudioSourceOption) {
        if (running.get()) return

        val minBuf = AudioRecord.getMinBufferSize(
            Protocol.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            onError("Microphone capture unavailable on this device (minBuf=$minBuf)")
            return
        }

        val bufferBytes = maxOf(minBuf, Protocol.BYTES_PER_FRAME * 4)
        val format = AudioFormat.Builder()
            .setSampleRate(Protocol.SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        // In Whisper Mode, prefer VOICE_RECOGNITION over aggressive VOICE_COMMUNICATION noise gates.
        val effectiveSource = if (whisperModeEnabled && source == AudioSourceOption.VOICE_COMMUNICATION) {
            AudioSourceOption.VOICE_RECOGNITION
        } else {
            source
        }

        val recorder = try {
            createRecorderWithFallback(effectiveSource, format, bufferBytes)
        } catch (e: SecurityException) {
            onError("Microphone permission denied")
            return
        } catch (e: Exception) {
            onError("Failed to initialize microphone: ${e.message}")
            return
        }

        if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder?.release()
            onError("AudioRecord failed to initialize")
            return
        }

        try {
            recorder.startRecording()
        } catch (e: Exception) {
            recorder.release()
            onError("Failed to start AudioRecord: ${e.message}")
            return
        }

        audioRecord = recorder
        running.set(true)

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val frameBuf = ByteArray(Protocol.BYTES_PER_FRAME)
            val whisperDsp = WhisperDspProcessor()
            var lastWhisperState = whisperModeEnabled

            while (running.get()) {
                var offset = 0
                var failed = false
                while (offset < Protocol.BYTES_PER_FRAME && running.get()) {
                    val read = recorder.read(
                        frameBuf,
                        offset,
                        Protocol.BYTES_PER_FRAME - offset,
                        AudioRecord.READ_BLOCKING
                    )
                    if (read > 0) {
                        offset += read
                    } else if (read == 0) {
                        continue
                    } else {
                        if (running.get()) {
                            Log.w(TAG, "AudioRecord.read returned error code $read")
                        }
                        failed = true
                        break
                    }
                }
                if (failed || !running.get()) {
                    break
                }
                if (offset == Protocol.BYTES_PER_FRAME) {
                    val whisperNow = whisperModeEnabled
                    if (whisperNow != lastWhisperState) {
                        whisperDsp.reset()
                        lastWhisperState = whisperNow
                    }
                    if (whisperNow) {
                        whisperDsp.processInPlace(frameBuf, offset)
                    }
                    val meter = analyzeVoiceFrame(frameBuf, offset, ++frameSeq)
                    onAudioFrame(frameBuf, offset, meter)
                }
            }
        }, "phone-mic-capture")
        captureThread = thread
        thread.start()
    }

    @SuppressLint("MissingPermission")
    private fun createRecorderWithFallback(
        requested: AudioSourceOption,
        format: AudioFormat,
        bufferBytes: Int
    ): AudioRecord? {
        val candidates = if (requested == AudioSourceOption.VOICE_RECOGNITION) {
            listOf(requested.androidSource)
        } else {
            listOf(requested.androidSource, AudioSourceOption.VOICE_RECOGNITION.androidSource)
        }

        for (src in candidates) {
            val rec = try {
                AudioRecord.Builder()
                    .setAudioSource(src)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferBytes)
                    .build()
            } catch (e: Exception) {
                Log.w(TAG, "AudioSource $src failed, trying fallback", e)
                null
            }
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec
            }
            rec?.release()
        }
        return null
    }

    @Synchronized
    fun stop() {
        running.set(false)
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            try {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            } catch (_: Exception) {
            }
        }

        val thread = captureThread
        captureThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(500)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        if (rec != null) {
            try {
                rec.release()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "AudioCaptureEngine"

        fun computeNormalizedRms(pcmLe: ByteArray, length: Int): Float {
            if (length < 2) return 0f
            var sumSq = 0.0
            val count = length / 2
            var i = 0
            while (i + 1 < length) {
                val lo = pcmLe[i].toInt() and 0xFF
                val hi = pcmLe[i + 1].toInt()
                val sample = ((hi shl 8) or lo).toShort().toDouble() / 32768.0
                sumSq += sample * sample
                i += 2
            }
            val rms = sqrt(sumSq / count)
            return (rms * 4.5).toFloat().coerceIn(0f, 1f)
        }

        fun analyzeVoiceFrame(pcmLe: ByteArray, length: Int, seq: Long): AudioMeterFrame {
            if (length < 2) return AudioMeterFrame.SILENT
            val sampleCount = length / 2
            val bandCount = AudioMeterFrame.BAND_COUNT
            val samplesPerSlice = (sampleCount / bandCount).coerceAtLeast(1)
            val bands = FloatArray(bandCount)

            var totalSumSq = 0.0
            var prevSample = 0.0

            for (b in 0 until bandCount) {
                val startSample = b * samplesPerSlice
                val endSample = if (b == bandCount - 1) sampleCount else minOf(sampleCount, startSample + samplesPerSlice)
                val sliceLen = (endSample - startSample).coerceAtLeast(1)
                var sliceSumSq = 0.0
                var diffSum = 0.0
                for (s in startSample until endSample) {
                    val idx = s * 2
                    val lo = pcmLe[idx].toInt() and 0xFF
                    val hi = pcmLe[idx + 1].toInt()
                    val sample = ((hi shl 8) or lo).toShort().toDouble() / 32768.0
                    sliceSumSq += sample * sample
                    diffSum += abs(sample - prevSample)
                    prevSample = sample
                }
                totalSumSq += sliceSumSq
                val sliceRms = sqrt(sliceSumSq / sliceLen)
                val hfTexture = (diffSum / sliceLen) * 1.8
                val blended = if (b % 3 == 0) sliceRms * 5.2 else sliceRms * 4.2 + hfTexture * 2.4
                bands[b] = blended.toFloat().coerceIn(0f, 1f)
            }

            val overallRms = sqrt(totalSumSq / sampleCount)
            val level = (overallRms * 4.8).toFloat().coerceIn(0f, 1f)
            return AudioMeterFrame(level = level, bands = bands, seq = seq)
        }
    }
}
