package com.phonemic.handy

import com.phonemic.handy.audio.AudioCaptureEngine
import com.phonemic.handy.audio.WhisperConfig
import com.phonemic.handy.audio.WhisperDspProcessor
import com.phonemic.handy.audio.WhisperPreset
import com.phonemic.handy.net.PcFinder
import com.phonemic.handy.protocol.FrameReader
import com.phonemic.handy.protocol.Protocol
import kotlin.math.PI
import kotlin.math.sin
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.SocketTimeoutException

class ProtocolTest {

    @Test
    fun frameRoundTripPreservesBigEndianHeaderAndPayload() {
        val out = ByteArrayOutputStream()
        val payload = Protocol.buildControl(Protocol.CMD_DICTATION_FINISH, 7L)
        Protocol.writeFrame(out, Protocol.FRAME_CONTROL, payload)

        val encoded = out.toByteArray()
        assertEquals(Protocol.FRAME_CONTROL, encoded[0])
        val encodedLen = ((encoded[1].toInt() and 0xFF) shl 24) or
            ((encoded[2].toInt() and 0xFF) shl 16) or
            ((encoded[3].toInt() and 0xFF) shl 8) or
            (encoded[4].toInt() and 0xFF)
        assertEquals(payload.size, encodedLen)

        val decoded = FrameReader(ByteArrayInputStream(encoded)).readFrame()
        assertEquals(Protocol.FRAME_CONTROL, decoded.type)
        assertArrayEquals(payload, decoded.payload)
        assertEquals(Protocol.Control(Protocol.CMD_DICTATION_FINISH, 7L), Protocol.parseControl(decoded.payload))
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
        FrameReader(ByteArrayInputStream(header)).readFrame()
    }

    @Test
    fun helloAndDiscoveryPayloadsMatchSpec() {
        val discover = JSONObject(String(Protocol.buildDiscoverPacket(), Charsets.UTF_8))
        assertEquals(Protocol.DISCOVERY_MAGIC, discover.getString("magic"))
        assertEquals("discover", discover.getString("type"))

        val offerJson = """{"magic":"HANDY_PHONE_MIC_V1","type":"offer","tcp_port":55123,"host_name":"DESKTOP-1"}"""
        val offerBytes = offerJson.toByteArray(Charsets.UTF_8)
        val offer = Protocol.parseDiscoveryOffer("192.168.1.42", offerBytes, offerBytes.size)
        assertNotNull(offer)
        assertEquals("192.168.1.42", offer!!.hostAddress)
        assertEquals(55123, offer.tcpPort)
        assertEquals("DESKTOP-1", offer.hostName)

        val version = JSONObject(String(Protocol.buildVersionHello(), Charsets.UTF_8))
        assertEquals(2, version.getInt("version"))
        assertEquals("Nothing about this phone may be sent unencrypted", 1, version.length())

        val hello = JSONObject(String(Protocol.buildHello("connect", "Galaxy S23", "usb"), Charsets.UTF_8))
        assertEquals("connect", hello.getString("mode"))
        assertEquals("Galaxy S23", hello.getString("device_name"))
        assertEquals("usb", hello.getString("transport"))
        assertEquals(48000, hello.getInt("sample_rate"))
        assertEquals(1, hello.getInt("channels"))
        assertEquals("i16le", hello.getString("format"))

        val ack = Protocol.parseHelloAck(
            """{"ok":true,"host_name":"DESK\nTOP-1","error":null,"dictation":{"id":7,"age_ms":120}}""".toByteArray()
        )
        assertEquals(Protocol.HelloAck(true, "DESKTOP-1", null, Protocol.DictationInfo(7L, 120L)), ack)
        val idle = Protocol.parseHelloAck("""{"ok":true,"host_name":"","dictation":null}""".toByteArray())
        assertEquals(Protocol.HelloAck(true, "Handy PC", null, null), idle)
    }

    @Test
    fun versionAckOfAnOlderHandyHasNoVersion() {
        val old = Protocol.parseVersionAck("""{"ok":false,"host_name":"DESKTOP-1","error":"unsupported"}""".toByteArray())
        assertEquals(Protocol.VersionAck(false, null, "unsupported"), old)
        assertNull(Protocol.parseVersionAck("not json".toByteArray()))
    }

    @Test
    fun readsFramesThatArriveInPiecesWithTimeoutsInBetween() {
        val sent = ByteArrayOutputStream()
        val control = Protocol.buildControl(Protocol.CMD_SWITCH_TO_USB)
        Protocol.writeFrame(sent, Protocol.FRAME_CONTROL, control)
        Protocol.writeFrame(sent, Protocol.FRAME_PONG, ByteArray(0))
        Protocol.writeFrame(sent, Protocol.FRAME_PING, Protocol.encodeTimestampBe(42L))

        // One byte at a time, and nothing for a while after each of them.
        val bytes = ByteArrayInputStream(sent.toByteArray())
        var stalled = false
        val reader = FrameReader(object : InputStream() {
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                stalled = !stalled
                if (stalled) throw SocketTimeoutException()
                return bytes.read(b, off, 1)
            }
        })
        val received = mutableListOf<Protocol.Frame>()
        while (received.size < 3) {
            try {
                reader.readSome()?.let(received::add)
            } catch (_: SocketTimeoutException) {
            }
        }
        assertEquals(
            listOf(
                Protocol.Frame(Protocol.FRAME_CONTROL, control),
                Protocol.Frame(Protocol.FRAME_PONG, ByteArray(0)),
                Protocol.Frame(Protocol.FRAME_PING, Protocol.encodeTimestampBe(42L))
            ),
            received
        )
        assertThrows(EOFException::class.java) { while (true) try { reader.readSome() } catch (_: SocketTimeoutException) {} }
    }

    @Test
    fun broadcastsReachTheWholeSubnet() {
        fun broadcast(ip: String, prefix: Int) =
            InetAddress.getByAddress(PcFinder.subnetBroadcast(InetAddress.getByName(ip).address, prefix)).hostAddress
        assertEquals("192.168.1.255", broadcast("192.168.1.42", 24))
        assertEquals("10.0.3.255", broadcast("10.0.1.7", 22))
        assertEquals("172.31.255.255", broadcast("172.16.0.1", 12))
        assertEquals("192.168.1.47", broadcast("192.168.1.42", 28))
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
}
