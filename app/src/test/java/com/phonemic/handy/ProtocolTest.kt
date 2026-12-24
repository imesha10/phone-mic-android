package com.phonemic.handy

import com.phonemic.handy.audio.AudioCaptureEngine
import com.phonemic.handy.protocol.Protocol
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
}
