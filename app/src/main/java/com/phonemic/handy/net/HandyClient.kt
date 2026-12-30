package com.phonemic.handy.net

import com.phonemic.handy.pairing.Fingerprint
import com.phonemic.handy.pairing.Identity
import com.phonemic.handy.protocol.FrameReader
import com.phonemic.handy.protocol.Protocol
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

enum class ConnectionTransport {
    NONE,
    USB,
    WIFI
}

/** An address where the PC might be. */
data class PcRoute(
    val host: String,
    val port: Int,
    val transport: ConnectionTransport,
    val connectTimeoutMs: Int
)

/** Why there is no connection even though a PC answered. */
enum class Refusal {
    /** Someone else answered. Nothing about this phone was revealed. */
    WRONG_PC,

    /** The right PC answered, but has forgotten this phone. */
    NOT_PAIRED,

    /** The PC isn't waiting for a phone to pair. */
    NOT_PAIRING,
    UPDATE_HANDY,
    UPDATE_PHONE
}

sealed interface ConnectResult {
    class Connected(val link: SecureLink, val hello: Protocol.HelloAck) : ConnectResult
    data class Refused(val reason: Refusal) : ConnectResult
    data object Failed : ConnectResult
}

/**
 * Opens encrypted connections to Handy: version check, TLS 1.3 with certificates on both sides,
 * then `HELLO`. Free of Android types, so the tests run it against Handy's real server.
 */
class HandyClient(private val identity: Identity, private val deviceName: String) {
    val fingerprint: Fingerprint
        get() = identity.fingerprint

    /** Connects to the paired PC. Any other PC is refused before it learns anything. */
    fun connect(route: PcRoute, pc: Fingerprint): ConnectResult = open(route, Protocol.MODE_CONNECT, pc)

    /** Asks a PC to pair. Whoever answers is unknown until the user has compared the codes. */
    fun requestPairing(route: PcRoute): ConnectResult = open(route, Protocol.MODE_PAIR, expected = null)

    private fun open(route: PcRoute, mode: String, expected: Fingerprint?): ConnectResult {
        val socket = Socket()
        var result: ConnectResult = ConnectResult.Failed
        try {
            socket.connect(InetSocketAddress(route.host, route.port), route.connectTimeoutMs)
            socket.tcpNoDelay = true
            result = checkVersion(socket)?.let { ConnectResult.Refused(it) }
                ?: greet(socket, route, mode, expected)
        } catch (_: Exception) {
            // Mostly nobody there. The phone's key store reports its own failures in many ways.
        } finally {
            if (result !is ConnectResult.Connected) socket.closeQuietly()
        }
        return result
    }

    /** The only unencrypted exchange. Returns which app is too old, or null if they match. */
    private fun checkVersion(socket: Socket): Refusal? {
        socket.soTimeout = VERSION_TIMEOUT_MS
        Protocol.writeFrame(socket.getOutputStream(), Protocol.FRAME_HELLO, Protocol.buildVersionHello())
        val frame = FrameReader(socket.getInputStream()).readFrame()
        val ack = Protocol.parseVersionAck(frame.payload)
        if (frame.type != Protocol.FRAME_HELLO_ACK || ack == null) throw IOException("Not Handy")
        return when {
            ack.ok && ack.version == Protocol.PROTOCOL_VERSION -> null
            ack.error == Protocol.ERROR_UPDATE_PHONE -> Refusal.UPDATE_PHONE
            // Version 1 answers without a version.
            ack.version == null || ack.error == Protocol.ERROR_UPDATE_HANDY -> Refusal.UPDATE_HANDY
            else -> throw IOException("Version check failed: ${ack.error}")
        }
    }

    private fun greet(socket: Socket, route: PcRoute, mode: String, expected: Fingerprint?): ConnectResult {
        val trust = PcTrust(expected)
        // A new context each time: nothing is ever resumed from an earlier connection.
        val context = SSLContext.getInstance("TLSv1.3").apply {
            init(arrayOf(OwnCertificate(identity)), arrayOf(trust), null)
        }
        val tls = context.socketFactory.createSocket(socket, route.host, route.port, true) as SSLSocket
        tls.enabledProtocols = arrayOf("TLSv1.3")
        tls.soTimeout = HANDSHAKE_TIMEOUT_MS
        try {
            tls.startHandshake()
        } catch (e: IOException) {
            if (trust.refused) return ConnectResult.Refused(Refusal.WRONG_PC)
            throw e
        }
        val pc = trust.accepted ?: throw IOException("The PC didn't identify itself")

        val link = SecureLink(socket, tls, pc)
        val transport = when (route.transport) {
            ConnectionTransport.USB -> Protocol.TRANSPORT_USB
            else -> Protocol.TRANSPORT_WIFI
        }
        link.send(Protocol.FRAME_HELLO, Protocol.buildHello(mode, deviceName, transport))
        val frame = link.receive(HANDSHAKE_TIMEOUT_MS.toLong())
        val ack = Protocol.parseHelloAck(frame.payload)
        return when {
            frame.type != Protocol.FRAME_HELLO_ACK || ack == null -> ConnectResult.Failed
            ack.ok -> ConnectResult.Connected(link, ack)
            ack.error == Protocol.ERROR_NOT_PAIRED -> ConnectResult.Refused(Refusal.NOT_PAIRED)
            ack.error == Protocol.ERROR_NOT_PAIRING -> ConnectResult.Refused(Refusal.NOT_PAIRING)
            else -> ConnectResult.Failed
        }
    }

    private companion object {
        const val VERSION_TIMEOUT_MS = 3_000
        const val HANDSHAKE_TIMEOUT_MS = 5_000
    }
}

/** An encrypted connection. One thread may receive while others send. */
class SecureLink(
    private val socket: Socket,
    private val tls: SSLSocket,
    /** Who is at the other end; proven by the TLS handshake. */
    val pc: Fingerprint
) : Closeable {
    private val frames = FrameReader(tls.inputStream)
    private val output = tls.outputStream

    @Throws(IOException::class)
    fun send(type: Byte, payload: ByteArray) {
        synchronized(output) { Protocol.writeFrame(output, type, payload) }
    }

    /**
     * Waits for a whole frame. It may arrive in pieces with pauses in between; only when it isn't
     * complete after [timeoutMs] does this throw [SocketTimeoutException].
     */
    @Throws(IOException::class)
    fun receive(timeoutMs: Long): Protocol.Frame {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) throw SocketTimeoutException("No message for $timeoutMs ms")
            tls.soTimeout = remainingMs.toInt()
            frames.readSome()?.let { return it }
        }
    }

    /** Never waits for the other side, and ends any [send] or [receive] in progress. */
    override fun close() {
        // The TCP socket first: closing TLS politely could block on a dead connection.
        socket.closeQuietly()
        tls.closeQuietly()
    }
}

private fun Closeable.closeQuietly() {
    try {
        close()
    } catch (_: Exception) {
    }
}

/** Presents this phone's certificate, whatever the PC asks for. */
private class OwnCertificate(private val identity: Identity) : X509ExtendedKeyManager() {
    override fun chooseClientAlias(keyTypes: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
        ALIAS

    override fun chooseEngineClientAlias(
        keyTypes: Array<out String>?,
        issuers: Array<out Principal>?,
        engine: SSLEngine?
    ) = ALIAS

    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
    override fun getCertificateChain(alias: String?): Array<X509Certificate> = arrayOf(identity.certificate)
    override fun getPrivateKey(alias: String?): PrivateKey = identity.privateKey

    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null

    private companion object {
        const val ALIAS = "phone"
    }
}

/**
 * Accepts the [expected] PC only. With no expectation, while pairing, it accepts anyone and
 * remembers who it was. That the PC holds the certificate's key is checked by TLS itself.
 */
private class PcTrust(private val expected: Fingerprint?) : X509ExtendedTrustManager() {
    @Volatile
    var accepted: Fingerprint? = null
        private set

    @Volatile
    var refused = false
        private set

    private fun check(chain: Array<out X509Certificate>?) {
        val pc = chain?.firstOrNull()?.let { Fingerprint.of(it) } ?: throw CertificateException("No certificate")
        if (expected != null && pc != expected) {
            refused = true
            throw CertificateException("Not the paired PC")
        }
        accepted = pc
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) =
        check(chain)

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) =
        check(chain)

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = refuseClients()
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) =
        refuseClients()

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) =
        refuseClients()

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    private fun refuseClients(): Nothing = throw CertificateException("The phone is never the server")
}
