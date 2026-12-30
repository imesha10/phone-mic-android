package com.phonemic.handy

import com.phonemic.handy.net.ConnectionTransport
import com.phonemic.handy.net.PcRoute
import org.json.JSONObject
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import java.io.Closeable
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Handy's real connection code, from `tests/remote-mic` in its repository. Each instance is a PC of
 * its own that has never been paired, and that this controls like Handy's user would.
 */
class HandyServer : Closeable {
    private val host: String
    private val control: Socket
    private val port: Int

    init {
        val address = TestPlatform.handyServer
        assumeTrue("Needs Handy's test server", !address.isNullOrBlank())
        host = address!!.substringBefore(':')
        control = Socket(host, address.substringAfter(':').toInt()).apply { soTimeout = 10_000 }
    }

    private val answers = control.getInputStream().bufferedReader()

    init {
        port = JSONObject(answers.readLine()).getInt("port")
    }

    val route = PcRoute(host, port, ConnectionTransport.WIFI, connectTimeoutMs = 2_000)

    @Synchronized
    fun tell(command: String): JSONObject {
        control.getOutputStream().write("$command\n".toByteArray())
        return JSONObject(answers.readLine())
    }

    val status: JSONObject get() = tell("status").getJSONObject("status")
    val pairing: JSONObject get() = status.getJSONObject("pairing")

    val triggers: List<String>
        get() = tell("status").getJSONArray("triggers").let { all -> List(all.length()) { all.getString(it) } }

    /** Whether the phone has said that it's muted. */
    val isPhoneMuted: Boolean get() = tell("status").getBoolean("muted")

    /** The frames of the last recording. The tests fill each with one number. */
    val recordedFrames: List<Int>
        get() = tell("recorded").getJSONArray("recorded").let { all -> List(all.length()) { all.getInt(it) } }

    override fun close() = control.close()
}

/** A connection between the phone and the PC that can be interrupted and slowed down. */
class Proxy(private val target: PcRoute, port: Int = 0) : Closeable {
    private val server = listen(port)
    private val open = CopyOnWriteArrayList<Socket>()

    /** Holds back what the PC sends for this long, after its first few bytes. Applies once. */
    @Volatile
    var stallMs = 0L

    val route = target.copy(host = "127.0.0.1", port = server.localPort)

    init {
        thread(isDaemon = true) {
            while (true) {
                val phone = try {
                    server.accept()
                } catch (_: IOException) {
                    return@thread
                }
                val pc = try {
                    Socket(target.host, target.port)
                } catch (_: IOException) {
                    phone.close()
                    continue
                }
                open += phone
                open += pc
                pump(phone, pc) { false }
                pump(pc, phone) { stallMs > 0L }
            }
        }
    }

    /** The previous proxy may have been closed a moment ago, and Android still be freeing its port. */
    private fun listen(port: Int): ServerSocket {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (true) {
            try {
                return ServerSocket(port, 5, InetAddress.getByName("127.0.0.1"))
            } catch (e: BindException) {
                if (System.nanoTime() > deadline) throw e
                Thread.sleep(50)
            }
        }
    }

    private fun pump(from: Socket, to: Socket, stalls: () -> Boolean) = thread(isDaemon = true) {
        try {
            from.tcpNoDelay = true
            to.tcpNoDelay = true
            val buffer = ByteArray(4096)
            while (true) {
                val count = from.getInputStream().read(buffer)
                if (count < 0) break
                var sent = 0
                if (stalls()) {
                    sent = minOf(3, count)
                    to.getOutputStream().write(buffer, 0, sent)
                    Thread.sleep(stallMs)
                    stallMs = 0L
                }
                to.getOutputStream().write(buffer, sent, count - sent)
            }
        } catch (_: IOException) {
        }
        from.close()
        to.close()
    }

    /** Drops the connections there are, as when the cable is pulled out. */
    fun interrupt() {
        open.forEach { it.close() }
        open.clear()
    }

    override fun close() {
        server.close()
        interrupt()
    }
}

fun waitFor(what: String, timeoutMs: Long = 10_000L, condition: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (!condition()) {
        if (System.nanoTime() > deadline) fail("Waited too long: $what")
        Thread.sleep(20)
    }
}
