package com.phonemic.handy.protocol

import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Message formats shared with Handy. `PROTOCOL.md` is the reference. */
object Protocol {
    const val DISCOVERY_MAGIC = "HANDY_PHONE_MIC_V1"
    const val DEFAULT_TCP_PORT = 55123
    const val DEFAULT_UDP_PORT = 55124

    const val PROTOCOL_VERSION = 2
    const val SAMPLE_RATE_HZ = 48_000
    const val CHANNELS = 1
    const val FORMAT = "i16le"
    const val FRAME_DURATION_MS = 20
    const val SAMPLES_PER_FRAME = 960
    const val BYTES_PER_FRAME = SAMPLES_PER_FRAME * 2 // 1,920 bytes

    const val MAX_PAYLOAD_LEN = 65_536
    const val FRAME_HEADER_LEN = 5
    private const val MAX_NAME_LEN = 64

    const val FRAME_HELLO: Byte = 0x01
    const val FRAME_HELLO_ACK: Byte = 0x02
    const val FRAME_AUDIO_PCM: Byte = 0x03
    const val FRAME_PING: Byte = 0x04
    const val FRAME_PONG: Byte = 0x05
    const val FRAME_CONTROL: Byte = 0x06
    const val FRAME_PAIR: Byte = 0x07

    const val TRANSPORT_USB = "usb"
    const val TRANSPORT_WIFI = "wifi"

    const val MODE_CONNECT = "connect"
    const val MODE_PAIR = "pair"

    const val ERROR_NOT_PAIRED = "not_paired"
    const val ERROR_NOT_PAIRING = "not_pairing"
    const val ERROR_UPDATE_PHONE = "update_phone"
    const val ERROR_UPDATE_HANDY = "update_handy"

    const val CMD_SWITCH_TO_USB = "switch_to_usb"
    const val CMD_DICTATION_START = "dictation_start"
    const val CMD_DICTATION_STOP = "dictation_stop"
    const val CMD_MUTE = "mute"
    const val CMD_UNMUTE = "unmute"
    const val CMD_TRIGGER_START = "trigger_start"
    const val CMD_TRIGGER_STOP = "trigger_stop"
    const val CMD_DICTATION_FINISH = "dictation_finish"

    const val PAIR_COMMIT = "commit"
    const val PAIR_NONCE = "nonce"
    const val PAIR_CONFIRM = "confirm"
    const val PAIR_CANCEL = "cancel"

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
        val hostName: String
    )

    /** The answer to the unencrypted version check. [version] is null from Handy's version 1. */
    data class VersionAck(
        val ok: Boolean,
        val version: Int?,
        val error: String?
    )

    /** A dictation running on the PC; [ageMs] is how long ago the user started it. */
    data class DictationInfo(
        val id: Long,
        val ageMs: Long
    )

    /** The encrypted `HELLO_ACK`. */
    data class HelloAck(
        val ok: Boolean,
        val hostName: String,
        val error: String?,
        val dictation: DictationInfo?
    )

    data class Control(
        val cmd: String,
        val id: Long? = null,
        val ageMs: Long = 0L
    )

    data class PairMessage(
        val step: String,
        val value: String? = null
    )

    fun buildDiscoverPacket(): ByteArray =
        JSONObject().put("magic", DISCOVERY_MAGIC).put("type", "discover").encode()

    fun parseDiscoveryOffer(hostAddress: String, bytes: ByteArray, length: Int): DiscoveryOffer? {
        val json = parseJson(bytes, length) ?: return null
        if (json.optString("magic") != DISCOVERY_MAGIC || json.optString("type") != "offer") return null
        val tcpPort = json.optInt("tcp_port", DEFAULT_TCP_PORT)
        if (tcpPort !in 1..65535) return null
        return DiscoveryOffer(hostAddress, tcpPort, json.optString("host_name").ifBlank { hostAddress })
    }

    fun buildVersionHello(): ByteArray = JSONObject().put("version", PROTOCOL_VERSION).encode()

    fun parseVersionAck(payload: ByteArray): VersionAck? {
        val json = parseJson(payload) ?: return null
        return VersionAck(
            ok = json.optBoolean("ok", false),
            version = if (json.has("version")) json.optInt("version") else null,
            error = json.stringOrNull("error")
        )
    }

    fun buildHello(mode: String, deviceName: String, transport: String): ByteArray =
        JSONObject()
            .put("mode", mode)
            .put("device_name", deviceName)
            .put("transport", transport)
            .put("sample_rate", SAMPLE_RATE_HZ)
            .put("channels", CHANNELS)
            .put("format", FORMAT)
            .encode()

    fun parseHelloAck(payload: ByteArray): HelloAck? {
        val json = parseJson(payload) ?: return null
        return HelloAck(
            ok = json.optBoolean("ok", false),
            hostName = cleanName(json.optString("host_name")).ifBlank { "Handy PC" },
            error = json.stringOrNull("error"),
            dictation = json.optJSONObject("dictation")
                ?.takeIf { it.has("id") }
                ?.let { DictationInfo(it.optLong("id"), it.optLong("age_ms").coerceAtLeast(0L)) }
        )
    }

    fun buildControl(cmd: String, id: Long? = null): ByteArray {
        val json = JSONObject().put("cmd", cmd)
        if (id != null) json.put("id", id)
        return json.encode()
    }

    fun parseControl(payload: ByteArray): Control? {
        val json = parseJson(payload) ?: return null
        return Control(
            cmd = json.stringOrNull("cmd") ?: return null,
            id = if (json.has("id")) json.optLong("id") else null,
            ageMs = json.optLong("age_ms").coerceAtLeast(0L)
        )
    }

    fun buildPairMessage(step: String, value: String? = null): ByteArray {
        val json = JSONObject().put("step", step)
        if (value != null) json.put("value", value)
        return json.encode()
    }

    fun parsePairMessage(payload: ByteArray): PairMessage? {
        val json = parseJson(payload) ?: return null
        return PairMessage(json.stringOrNull("step") ?: return null, json.stringOrNull("value"))
    }

    fun encodeTimestampBe(timestampMs: Long): ByteArray {
        return ByteBuffer.allocate(8)
            .order(ByteOrder.BIG_ENDIAN)
            .putLong(timestampMs)
            .array()
    }

    @Throws(IOException::class)
    fun writeFrame(out: OutputStream, frameType: Byte, payload: ByteArray) {
        val length = payload.size
        if (length > MAX_PAYLOAD_LEN) {
            throw IOException("Outgoing frame payload length $length exceeds max $MAX_PAYLOAD_LEN")
        }
        // Send header + payload in a single write: with TCP_NODELAY on, a separate header write
        // goes out as its own tiny packet and wakes the Wi-Fi radio for an extra transmission.
        val frame = ByteBuffer.allocate(FRAME_HEADER_LEN + length)
            .order(ByteOrder.BIG_ENDIAN)
            .put(frameType)
            .putInt(length)
            .put(payload)
            .array()
        out.write(frame)
        out.flush()
    }

    /** While pairing, the PC's name comes from a stranger. */
    private fun cleanName(name: String): String =
        name.filterNot { it.isISOControl() }.trim().take(MAX_NAME_LEN)

    private fun JSONObject.encode(): ByteArray = toString().toByteArray(Charsets.UTF_8)

    private fun JSONObject.stringOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).ifBlank { null }

    private fun parseJson(bytes: ByteArray, length: Int = bytes.size): JSONObject? = try {
        JSONObject(String(bytes, 0, length, Charsets.UTF_8))
    } catch (_: Exception) {
        null
    }
}

/**
 * Reads frames from [input], however slowly and in however many pieces they arrive.
 *
 * Bytes already received are kept when a read times out or fails, so the next call carries on in
 * the middle of the frame. It never reads past the end of a frame, which lets TLS take over the
 * same socket after the version check.
 */
class FrameReader(private val input: InputStream) {
    private val header = ByteArray(Protocol.FRAME_HEADER_LEN)
    private var payload: ByteArray? = null
    private var filled = 0

    /** Waits for one piece of data. Returns the frame if that completed it, otherwise null. */
    @Throws(IOException::class)
    fun readSome(): Protocol.Frame? {
        var body = payload
        if (body == null) {
            fill(header)
            if (filled < header.size) return null
            val length = ByteBuffer.wrap(header, 1, 4).order(ByteOrder.BIG_ENDIAN).int
            if (length < 0 || length > Protocol.MAX_PAYLOAD_LEN) {
                throw IOException("Incoming frame payload length $length exceeds max ${Protocol.MAX_PAYLOAD_LEN}")
            }
            body = ByteArray(length)
            payload = body
            filled = 0
            if (length > 0) return null
        } else {
            fill(body)
            if (filled < body.size) return null
        }
        payload = null
        filled = 0
        return Protocol.Frame(header[0], body)
    }

    /** Waits for a whole frame. */
    @Throws(IOException::class)
    fun readFrame(): Protocol.Frame {
        while (true) {
            readSome()?.let { return it }
        }
    }

    private fun fill(target: ByteArray) {
        val count = input.read(target, filled, target.size - filled)
        if (count < 0) throw EOFException()
        filled += count
    }
}
