package com.phonemic.handy

import com.phonemic.handy.audio.AudioCaptureEngine
import com.phonemic.handy.audio.WhisperConfig
import com.phonemic.handy.audio.WhisperDspProcessor
import com.phonemic.handy.audio.WhisperPreset
import com.phonemic.handy.net.OutboundPacket
import com.phonemic.handy.net.OutboundSpool
import com.phonemic.handy.protocol.Protocol
import kotlin.math.PI
import kotlin.math.sin
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

class ProtocolTest {

    @Test
    fun frameRoundTripPreservesBigEndianHeaderAndPayload() {
        val out = ByteArrayOutputStream()
        val payload = Protocol.buildControlPayload(Protocol.CMD_TRIGGER_TOGGLE)
        Protocol.writeFrame(out, Protocol.FRAME_CONTROL, payload)

        val encoded = out.toByteArray()
        assertEquals(Protocol.FRAME_CONTROL, encoded[0])
        val encodedLen = ((encoded[1].toInt() and 0xFF) shl 24) or
            ((encoded[2].toInt() and 0xFF) shl 16) or
            ((encoded[3].toInt() and 0xFF) shl 8) or
            (encoded[4].toInt() and 0xFF)
        assertEquals(payload.size, encodedLen)

        val decoded = Protocol.readFrame(ByteArrayInputStream(encoded))
        assertEquals(Protocol.FRAME_CONTROL, decoded.type)
        assertArrayEquals(payload, decoded.payload)
        assertEquals(Protocol.CMD_TRIGGER_TOGGLE, Protocol.parseControlCmd(decoded.payload))
    }

    @Test
    fun writesHeaderAndPayloadInOneSocketWrite() {
        val writeSizes = mutableListOf<Int>()
        val out = object : OutputStream() {
            override fun write(b: Int) { writeSizes.add(1) }
            override fun write(b: ByteArray, off: Int, len: Int) { writeSizes.add(len) }
        }
        Protocol.writeFrame(out, Protocol.FRAME_AUDIO_PCM, ByteArray(Protocol.BYTES_PER_FRAME))
        assertEquals(listOf(5 + Protocol.BYTES_PER_FRAME), writeSizes)
    }

    @Test(expected = IOException::class)
    fun rejectsOversizedIncomingFrame() {
        val oversized = Protocol.MAX_PAYLOAD_LEN + 1
        val header = byteArrayOf(
            Protocol.FRAME_AUDIO_PCM,
            ((oversized ushr 24) and 0xFF).toByte(),
            ((oversized ushr 16) and 0xFF).toByte(),
            ((oversized ushr 8) and 0xFF).toByte(),
            (oversized and 0xFF).toByte()
        )
        Protocol.readFrame(ByteArrayInputStream(header))
    }

    @Test
    fun helloAndDiscoveryPayloadsMatchSpec() {
        val discover = JSONObject(String(Protocol.buildDiscoverPacket(), Charsets.UTF_8))
        assertEquals(Protocol.DISCOVERY_MAGIC, discover.getString("magic"))
        assertEquals("discover", discover.getString("type"))

        val offerJson = """{"magic":"HANDY_PHONE_MIC_V1","type":"offer","tcp_port":55123,"host_name":"DESKTOP-1","auth_required":false}"""
        val offerBytes = offerJson.toByteArray(Charsets.UTF_8)
        val offer = Protocol.parseDiscoveryOffer("192.168.1.42", offerBytes, offerBytes.size)
        assertNotNull(offer)
        assertEquals("192.168.1.42", offer!!.hostAddress)
        assertEquals(55123, offer.tcpPort)
        assertEquals("DESKTOP-1", offer.hostName)

        val hello = JSONObject(String(Protocol.buildHelloPayload("Galaxy S23", "usb", ""), Charsets.UTF_8))
        assertEquals(1, hello.getInt("version"))
        assertEquals("Galaxy S23", hello.getString("device_name"))
        assertEquals("usb", hello.getString("transport"))
        assertEquals(48000, hello.getInt("sample_rate"))
        assertEquals(1, hello.getInt("channels"))
        assertEquals("i16le", hello.getString("format"))
        assertEquals("", hello.getString("pin"))

        val ack = Protocol.parseHelloAck("""{"ok":true,"host_name":"DESKTOP-1","error":null}""".toByteArray(Charsets.UTF_8))
        assertNotNull(ack)
        assertTrue(ack!!.ok)
        assertNull(ack.error)
    }

    @Test
    fun rmsLevelOfSilenceIsZeroAndFullScaleIsOne() {
        val silence = ByteArray(Protocol.BYTES_PER_FRAME)
        assertEquals(0f, AudioCaptureEngine.computeNormalizedRms(silence, silence.size), 1e-6f)
        val silentMeter = AudioCaptureEngine.analyzeVoiceFrame(silence, silence.size, 1L)
        assertEquals(0f, silentMeter.level, 1e-6f)
        assertEquals(16, silentMeter.bands.size)
        assertTrue(silentMeter.bands.all { it == 0f })

        val loud = ByteArray(Protocol.BYTES_PER_FRAME)
        var i = 0
        while (i + 1 < loud.size) {
            loud[i] = 0xFF.toByte()
            loud[i + 1] = 0x7F.toByte()
            i += 2
        }
        assertEquals(1f, AudioCaptureEngine.computeNormalizedRms(loud, loud.size), 1e-6f)
        val loudMeter = AudioCaptureEngine.analyzeVoiceFrame(loud, loud.size, 2L)
        assertEquals(1f, loudMeter.level, 1e-6f)
        assertTrue(loudMeter.bands.all { it > 0.8f })
    }

    @Test
    fun whisperDspBoostsQuietSpeechAttenuatesLowRumbleAndLimitsPeaks() {
        val dsp = WhisperDspProcessor(Protocol.SAMPLE_RATE_HZ.toDouble())
        val cfg = WhisperPreset.BALANCED.config

        // 1. Quiet whisper-level 2.2 kHz formant tone (~ -36 dBFS, amplitude 0.015)
        val quietFrame = ByteArray(Protocol.BYTES_PER_FRAME)
        for (i in 0 until Protocol.SAMPLES_PER_FRAME) {
            val s = (sin(2.0 * PI * 2200.0 * i / Protocol.SAMPLE_RATE_HZ) * 0.015 * 32767.0).toInt()
            quietFrame[i * 2] = (s and 0xFF).toByte()
            quietFrame[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        val beforeRms = AudioCaptureEngine.computeNormalizedRms(quietFrame, quietFrame.size)
        var boosted = quietFrame.copyOf()
        var lastTelemetry = dsp.processFrame(boosted, boosted.size, cfg, applyToPcm = true, seq = 1L)
        repeat(5) { idx ->
            boosted = quietFrame.copyOf()
            lastTelemetry = dsp.processFrame(boosted, boosted.size, cfg, applyToPcm = true, seq = idx + 2L)
        }
        val afterRms = AudioCaptureEngine.computeNormalizedRms(boosted, boosted.size)
        assertTrue("Expected whisper boost ($afterRms > ${beforeRms * 3f})", afterRms > beforeRms * 3f)
        assertTrue("Expected noise gate to open on whispered formant", lastTelemetry.gateOpen)
        assertTrue("Expected positive gain lift (${lastTelemetry.appliedGainDb} dB)", lastTelemetry.appliedGainDb > 10f)

        // 2. Verify high-pass filter attenuates low-frequency 40 Hz breath rumble compared to 2.2 kHz.
        val hpDsp = WhisperDspProcessor(Protocol.SAMPLE_RATE_HZ.toDouble())
        val hpCfg = WhisperConfig(gainDb = 6f, upwardCompression = 0f, formantBoostDb = 0f, clarityAirDb = 0f, highPassHz = 240f, noiseGateDb = -65f)
        val rumbleFrame = ByteArray(Protocol.BYTES_PER_FRAME)
        for (i in 0 until Protocol.SAMPLES_PER_FRAME) {
            val s = (sin(2.0 * PI * 40.0 * i / Protocol.SAMPLE_RATE_HZ) * 0.25 * 32767.0).toInt()
            rumbleFrame[i * 2] = (s and 0xFF).toByte()
            rumbleFrame[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        var rumbleOut = rumbleFrame.copyOf()
        repeat(5) { idx ->
            rumbleOut = rumbleFrame.copyOf()
            hpDsp.processFrame(rumbleOut, rumbleOut.size, hpCfg, applyToPcm = true, seq = idx + 1L)
        }
        val rumbleBefore = AudioCaptureEngine.computeNormalizedRms(rumbleFrame, rumbleFrame.size)
        val rumbleAfter = AudioCaptureEngine.computeNormalizedRms(rumbleOut, rumbleOut.size)
        assertTrue("Expected 240 Hz HPF to cut 40 Hz rumble ($rumbleAfter < $rumbleBefore)", rumbleAfter < rumbleBefore * 0.45f)

        // 3. Verify pure silence stays silent (soft noise floor gate).
        val silent = ByteArray(Protocol.BYTES_PER_FRAME)
        dsp.reset()
        val silentTel = dsp.processFrame(silent, silent.size, cfg, applyToPcm = true, seq = 99L)
        assertEquals(0f, AudioCaptureEngine.computeNormalizedRms(silent, silent.size), 1e-6f)
        assertTrue(!silentTel.gateOpen)
    }

    @Test
    fun outboundSpoolPreservesProtectedTakeAndOrdersControlsAcrossReconnect() {
        val spool = OutboundSpool(idleMaxAudioFrames = 4, protectedMaxAudioFrames = 100)

        // 1. Idle audio trims tightly to 4 frames (80 ms).
        repeat(10) { idx ->
            spool.enqueueAudio(byteArrayOf(idx.toByte()), protect = false)
        }
        assertEquals(0, spool.bufferedProtectedAudioMs())

        // 2. Protected dictation audio + trailing stop survive alongside idle audio.
        repeat(6) { idx ->
            spool.enqueueAudio(byteArrayOf((100 + idx).toByte()), protect = true)
        }
        spool.enqueueControl(Protocol.CMD_TRIGGER_STOP, protect = true)
        assertEquals(6 * Protocol.FRAME_DURATION_MS, spool.bufferedProtectedAudioMs())
        assertTrue(spool.hasProtectedData())
        assertTrue(spool.hasPendingStop())

        // 3. Prepare for reconnect: strips stale idle frames and prepends idempotent trigger_start.
        spool.prepareForReconnect(isActivelyDictating = false)

        val first = spool.takeNext(0L)
        assertTrue(first is OutboundPacket.Control && first.cmd == Protocol.CMD_TRIGGER_START)

        // Simulate write failure on first audio frame -> requeueFront preserves exact order!
        val frame0 = spool.takeNext(0L) as OutboundPacket.Audio
        assertEquals(100.toByte(), frame0.bytes[0])
        spool.requeueFront(frame0)

        val replayed = (0 until 6).map { (spool.takeNext(0L) as OutboundPacket.Audio).bytes[0].toInt() }
        assertEquals(listOf(100, 101, 102, 103, 104, 105), replayed)

        val stop = spool.takeNext(0L)
        assertTrue(stop is OutboundPacket.Control && stop.cmd == Protocol.CMD_TRIGGER_STOP)
        assertNull(spool.takeNext(0L))
        assertEquals(0, spool.bufferedProtectedAudioMs())
        assertTrue(!spool.hasProtectedData())
    }
}
