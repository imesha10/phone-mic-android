package com.phonemic.handy.protocol

import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object Protocol {
    const val DISCOVERY_MAGIC = "HANDY_PHONE_MIC_V1"
    const val DEFAULT_TCP_PORT = 55123
    const val DEFAULT_UDP_PORT = 55124

    const val PROTOCOL_VERSION = 1
    const val SAMPLE_RATE_HZ = 48_000
    const val CHANNELS = 1
    const val FORMAT = "i16le"
    const val FRAME_DURATION_MS = 20
    const val SAMPLES_PER_FRAME = 960
    const val BYTES_PER_FRAME = SAMPLES_PER_FRAME * 2 // 1,920 bytes

    const val MAX_PAYLOAD_LEN = 65_536
    private const val FRAME_HEADER_LEN = 5

    const val FRAME_HELLO: Byte = 0x01
    const val FRAME_HELLO_ACK: Byte = 0x02
    const val FRAME_AUDIO_PCM: Byte = 0x03
    const val FRAME_PING: Byte = 0x04
    const val FRAME_PONG: Byte = 0x05
    const val FRAME_CONTROL: Byte = 0x06

    const val TRANSPORT_USB = "usb"
    const val TRANSPORT_WIFI = "wifi"

    const val CMD_SWITCH_TO_USB = "switch_to_usb"
    const val CMD_MUTE = "mute"
    const val CMD_UNMUTE = "unmute"
    const val CMD_TRIGGER_TOGGLE = "trigger_toggle"
    const val CMD_TRIGGER_START = "trigger_start"
    const val CMD_TRIGGER_STOP = "trigger_stop"

    data class Frame(
        val type: Byte,
        val payload: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Frame) return false
            return type == other.type && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            return 31 * type.toInt() + payload.contentHashCode()
        }
    }

    data class DiscoveryOffer(
        val hostAddress: String,
        val tcpPort: Int,
        val hostName: String,
        val authRequired: Boolean
    )

    data class HelloAck(
        val ok: Boolean,
        val hostName: String,
        val error: String?
    )

    fun buildDiscoverPacket(): ByteArray {
        val json = JSONObject()
            .put("magic", DISCOVERY_MAGIC)
            .put("type", "discover")
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    fun parseDiscoveryOffer(hostAddress: String, bytes: ByteArray, length: Int): DiscoveryOffer? {
        return try {
            val text = String(bytes, 0, length, Charsets.UTF_8)
            val json = JSONObject(text)
            if (json.optString("magic") != DISCOVERY_MAGIC) return null
            if (json.optString("type") != "offer") return null
            val tcpPort = json.optInt("tcp_port", DEFAULT_TCP_PORT)
            if (tcpPort !in 1..65535) return null
            val hostName = json.optString("host_name").ifBlank { hostAddress }
            val authRequired = json.optBoolean("auth_required", false)
            DiscoveryOffer(hostAddress, tcpPort, hostName, authRequired)
        } catch (_: Exception) {
            null
        }
    }

    fun buildHelloPayload(deviceName: String, transport: String, pin: String): ByteArray {
        val json = JSONObject()
            .put("version", PROTOCOL_VERSION)
            .put("device_name", deviceName)
            .put("transport", transport)
            .put("sample_rate", SAMPLE_RATE_HZ)
            .put("channels", CHANNELS)
            .put("format", FORMAT)
            .put("pin", pin)
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    fun parseHelloAck(payload: ByteArray): HelloAck? {
        return try {
            val json = JSONObject(String(payload, Charsets.UTF_8))
            val ok = json.optBoolean("ok", false)
            val hostName = json.optString("host_name", "Handy PC")
            val error = if (json.isNull("error")) null else json.optString("error").ifBlank { null }
            HelloAck(ok, hostName, error)
        } catch (_: Exception) {
            null
        }
    }

    fun buildControlPayload(cmd: String): ByteArray {
        return JSONObject().put("cmd", cmd).toString().toByteArray(Charsets.UTF_8)
    }

    fun parseControlCmd(payload: ByteArray): String? {
        return try {
            JSONObject(String(payload, Charsets.UTF_8)).optString("cmd").ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    fun encodeTimestampBe(timestampMs: Long): ByteArray {
        return ByteBuffer.allocate(8)
            .order(ByteOrder.BIG_ENDIAN)
            .putLong(timestampMs)
            .array()
    }

    @Throws(IOException::class)
    fun writeFrame(out: OutputStream, frameType: Byte, payload: ByteArray, offset: Int = 0, length: Int = payload.size) {
        if (length < 0 || length > MAX_PAYLOAD_LEN) {
            throw IOException("Outgoing frame payload length $length exceeds max $MAX_PAYLOAD_LEN")
        }
        // Send header + payload in a single write: with TCP_NODELAY on, a separate header write
        // goes out as its own tiny packet and wakes the Wi-Fi radio for an extra transmission.
        val frame = ByteArray(FRAME_HEADER_LEN + length)
        frame[0] = frameType
        frame[1] = ((length ushr 24) and 0xFF).toByte()
        frame[2] = ((length ushr 16) and 0xFF).toByte()
        frame[3] = ((length ushr 8) and 0xFF).toByte()
        frame[4] = (length and 0xFF).toByte()
        System.arraycopy(payload, offset, frame, FRAME_HEADER_LEN, length)
        out.write(frame)
        out.flush()
    }

    @Throws(IOException::class)
    fun readFrame(input: InputStream): Frame {
        val dataIn = if (input is DataInputStream) input else DataInputStream(input)
        val type = try {
            dataIn.readByte()
        } catch (e: EOFException) {
            throw e
        }
        val len = dataIn.readInt()
        if (len < 0 || len > MAX_PAYLOAD_LEN) {
            throw IOException("Incoming frame payload length $len exceeds max $MAX_PAYLOAD_LEN")
        }
        val payload = ByteArray(len)
        if (len > 0) {
            dataIn.readFully(payload)
        }
        return Frame(type, payload)
    }
}
