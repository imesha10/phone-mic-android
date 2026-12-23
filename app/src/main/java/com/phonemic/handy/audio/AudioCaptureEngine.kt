package com.phonemic.handy.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.os.Process
import android.util.Log
import com.phonemic.handy.prefs.AudioSourceOption
import com.phonemic.handy.protocol.Protocol
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Captures 48 kHz mono 16-bit little-endian PCM in exact 20 ms frames (1,920 bytes).
 *
 * Stopping completely releases `AudioRecord`, turning off Android's green microphone
 * privacy indicator and conserving battery whenever muted or disconnected.
 */
class AudioCaptureEngine(
    private val onAudioFrame: (bytes: ByteArray, length: Int, normalizedLevel: Float) -> Unit,
    private val onError: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
    @Volatile
    private var audioRecord: AudioRecord? = null
    @Volatile
    private var captureThread: Thread? = null

    val isCapturing: Boolean
        get() = running.get()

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

        val recorder = try {
            createRecorderWithFallback(source, format, bufferBytes)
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
                    val level = computeNormalizedRms(frameBuf, offset)
                    onAudioFrame(frameBuf, offset, level)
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
            // Boost speech RMS so normal talking fills ~35%-85% of the live meter.
            return (rms * 4.5).toFloat().coerceIn(0f, 1f)
        }
    }
}
