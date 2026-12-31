package com.phonemic.handy

import com.phonemic.handy.net.ConnectResult
import com.phonemic.handy.net.ConnectionTransport
import com.phonemic.handy.net.HandyClient
import com.phonemic.handy.net.PcRoute
import com.phonemic.handy.net.Refusal
import com.phonemic.handy.pairing.Fingerprint
import com.phonemic.handy.pairing.PairingAttempt
import com.phonemic.handy.pairing.PairingFailure
import com.phonemic.handy.pairing.PairingState
import com.phonemic.handy.protocol.FrameReader
import com.phonemic.handy.protocol.Protocol
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/** How the phone treats PCs that Handy's real server can't play: old, new and dishonest ones. */
class HandyClientTest {
    private val phone = HandyClient(TestPlatform.newIdentity(), "Test phone")
    private val anyPc = Fingerprint("11".repeat(32))
    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    private val visits = AtomicInteger()

    @After
    fun tearDown() = server.close()

    private fun pc(talk: (Socket) -> Unit): PcRoute {
        thread(isDaemon = true) {
            while (true) {
                try {
                    server.accept().use {
                        visits.incrementAndGet()
                        talk(it)
                    }
                } catch (_: IOException) {
                    if (server.isClosed) return@thread
                }
            }
        }
        return PcRoute("127.0.0.1", server.localPort, ConnectionTransport.WIFI, connectTimeoutMs = 1_000)
    }

    private fun Socket.answerVersion(json: String): String {
        val hello = FrameReader(getInputStream()).readFrame()
        Protocol.writeFrame(getOutputStream(), Protocol.FRAME_HELLO_ACK, json.toByteArray())
        return String(hello.payload)
    }

    @Test
    fun saysWhichAppIsTooOld() {
        val seen = CompletableFuture<String>()
        // What Handy answered before there was encryption.
        val old = pc { seen.complete(it.answerVersion("""{"ok":false,"host_name":"PC","error":"unsupported version"}""")) }
        assertEquals(ConnectResult.Refused(Refusal.UPDATE_HANDY), phone.connect(old, anyPc))
        assertEquals("""{"version":2}""", seen.get(5, TimeUnit.SECONDS))
    }

    @Test
    fun oldHandyThatAcceptsAnyoneIsStillTooOld() {
        val old = pc { it.answerVersion("""{"ok":true,"host_name":"PC","error":null}""") }
        assertEquals(ConnectResult.Refused(Refusal.UPDATE_HANDY), phone.connect(old, anyPc))
    }

    @Test
    fun saysWhenThisAppIsTooOld() {
        val new = pc { it.answerVersion("""{"ok":false,"version":3,"error":"update_phone"}""") }
        assertEquals(ConnectResult.Refused(Refusal.UPDATE_PHONE), phone.connect(new, anyPc))
    }

    @Test
    fun ignoresWhateverIsNotHandy() {
        val other = pc { it.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray()) }
        assertEquals(ConnectResult.Failed, phone.connect(other, anyPc))
    }

    @Test
    fun neverShowsACodeThatThePcCouldHaveChosen() {
        val identity = TestPlatform.newIdentity()
        val dishonest = pc { socket ->
            socket.answerVersion("""{"ok":true,"version":2}""")
            val keys = KeyStore.getInstance("PKCS12").apply {
                load(null)
                setKeyEntry("pc", identity.privateKey, CharArray(0), arrayOf(identity.certificate))
            }
            val keyManagers = KeyManagerFactory.getInstance("PKIX").apply { init(keys, CharArray(0)) }.keyManagers
            val context = SSLContext.getInstance("TLSv1.3").apply { init(keyManagers, arrayOf(TrustAnyone), null) }
            val tls = context.socketFactory.createSocket(socket, "phone", socket.port, true) as SSLSocket
            tls.useClientMode = false
            tls.needClientAuth = true
            val frames = FrameReader(tls.inputStream)
            fun say(type: Byte, json: String) = Protocol.writeFrame(tls.outputStream, type, json.toByteArray())

            frames.readFrame()
            say(Protocol.FRAME_HELLO_ACK, """{"ok":true,"host_name":"Not your PC","error":null}""")
            say(Protocol.FRAME_PAIR, """{"step":"commit","value":"${"00".repeat(32)}"}""")
            frames.readFrame()
            // Knowing the phone's number, it now picks one that leads to the code it wants.
            say(Protocol.FRAME_PAIR, """{"step":"nonce","value":"${"11".repeat(32)}"}""")
            frames.readFrame()
        }
        val states = CopyOnWriteArrayList<PairingState>()
        PairingAttempt(
            client = phone,
            search = { visit -> visit(dishonest) },
            save = { _, _ -> throw AssertionError("Must not be saved") },
            onState = { states += it }
        ).run()
        assertEquals(listOf(PairingState.Searching(), PairingState.Failed(PairingFailure.NOT_GENUINE)), states.toList())
        assertEquals("Every try is another chance to guess", 1, visits.get())
    }

    @Test
    fun saysWhenNoPcAnswersThePairing() {
        val states = CopyOnWriteArrayList<PairingState>()
        var rounds = 0
        val old = pc { it.answerVersion("""{"ok":false,"host_name":"PC","error":"unsupported version"}""") }
        PairingAttempt(
            client = phone,
            search = { visit -> if (++rounds == 1) visit(old) },
            save = { _, _ -> throw AssertionError("Must not be saved") },
            onState = { states += it },
            searchWindowMs = 5_500L,
            noAnswerAfterMs = 3_750L
        ).run()
        val expected = listOf(
            PairingState.Searching(),
            PairingState.Searching(Refusal.UPDATE_HANDY),
            PairingState.Searching(Refusal.UPDATE_HANDY), // One search without an answer proves nothing.
            PairingState.Searching(noAnswer = true),
            PairingState.Failed(PairingFailure.TIMED_OUT)
        )
        assertEquals(expected, states.toList())
    }

    private object TrustAnyone : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
