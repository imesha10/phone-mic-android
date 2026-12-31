package com.phonemic.handy

import com.phonemic.handy.net.ConnectResult
import com.phonemic.handy.net.DictationOutbox
import com.phonemic.handy.net.HandyClient
import com.phonemic.handy.net.OutboundPacket
import com.phonemic.handy.net.PcRoute
import com.phonemic.handy.net.Refusal
import com.phonemic.handy.net.SecureLink
import com.phonemic.handy.pairing.Fingerprint
import com.phonemic.handy.pairing.PairedPc
import com.phonemic.handy.pairing.PairingAttempt
import com.phonemic.handy.pairing.PairingFailure
import com.phonemic.handy.pairing.PairingState
import com.phonemic.handy.protocol.Protocol
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** The phone's connection code against Handy's. Runs on a PC and, with a Keystore key, on a phone. */
class HandyInteropTest {
    private lateinit var handy: HandyServer
    private lateinit var phone: HandyClient

    @Before
    fun setUp() {
        handy = HandyServer()
        phone = HandyClient(TestPlatform.newIdentity(), "Test phone")
    }

    @After
    fun tearDown() {
        if (::handy.isInitialized) handy.close()
    }

    /** A pairing attempt on its own thread, with everything it showed and saved. */
    private inner class Attempt(route: PcRoute = handy.route, searchWindowMs: Long = 20_000L) {
        val states = CopyOnWriteArrayList<PairingState>()
        val state get() = states.lastOrNull()

        @Volatile
        var saved: PairedPc? = null
        private val attempt = PairingAttempt(
            client = phone,
            search = { visit -> visit(route) },
            save = { pc, _ -> saved = pc; true },
            onState = { states += it },
            searchWindowMs = searchWindowMs
        )
        private val running = thread { attempt.run() }

        fun compare(): PairingState.Comparing {
            waitFor("the code") { state is PairingState.Comparing }
            return state as PairingState.Comparing
        }

        fun confirm() = attempt.confirm()
        fun cancel() = attempt.cancel()

        fun end(): PairingState? {
            running.join(10_000)
            return state
        }
    }

    private fun pair(): Fingerprint {
        handy.tell("pair")
        val attempt = Attempt()
        attempt.compare()
        attempt.confirm()
        handy.tell("confirm")
        assertTrue("${attempt.end()}", attempt.end() is PairingState.Paired)
        return attempt.saved!!.fingerprint
    }

    private fun connect(pc: Fingerprint, route: PcRoute = handy.route): ConnectResult.Connected {
        val result = phone.connect(route, pc)
        assertTrue("$result", result is ConnectResult.Connected)
        return result as ConnectResult.Connected
    }

    @Test
    fun pairsOnceBothUsersHaveConfirmedAndThenConnects() {
        assertEquals(ConnectResult.Refused(Refusal.NOT_PAIRING), phone.requestPairing(handy.route))

        handy.tell("pair")
        val attempt = Attempt()
        val shown = attempt.compare()
        val onPc = handy.pairing
        assertEquals("comparing", onPc.getString("state"))
        assertEquals(onPc.getString("code"), shown.code)
        assertEquals("Test phone", onPc.getString("phone_name"))

        handy.tell("confirm")
        Thread.sleep(300)
        assertNull("The phone's user hasn't confirmed yet", attempt.saved)
        assertTrue(handy.status.isNull("phone_name"))
        attempt.confirm()

        assertEquals(PairingState.Paired(shown.pcName), attempt.end())
        assertEquals(shown.pcName, attempt.saved!!.name)
        // At once, as the app does.
        val connected = connect(attempt.saved!!.fingerprint)
        assertNull(connected.hello.dictation)
        assertEquals("Test phone", handy.status.getString("phone_name"))
        assertEquals("wifi", handy.status.getString("connected_via"))
        connected.link.close()
    }

    @Test
    fun waitsForThePcToStartPairing() {
        val attempt = Attempt()
        waitFor("both to say what's missing") {
            attempt.state == PairingState.Searching(Refusal.NOT_PAIRING) &&
                handy.status.optString("pair_request") == "Test phone"
        }
        handy.tell("pair")
        attempt.compare()
        attempt.cancel()
        assertEquals(PairingState.Idle, attempt.end())
        waitFor("the PC to notice") { handy.pairing.optString("reason") == "cancelled_on_phone" }
        assertNull(attempt.saved)
    }

    @Test
    fun cancellingOnThePcEndsItOnThePhone() {
        handy.tell("pair")
        val attempt = Attempt()
        attempt.compare()
        attempt.confirm()
        handy.tell("cancel")
        assertEquals(PairingState.Failed(PairingFailure.CANCELLED_ON_PC), attempt.end())
        assertNull(attempt.saved)
    }

    @Test
    fun givesUpWhenNoPcIsWaiting() {
        assertEquals(PairingState.Failed(PairingFailure.TIMED_OUT), Attempt(searchWindowMs = 1_000L).end())
    }

    @Test
    fun eachSideRefusesAnyoneElse() {
        val pc = pair()

        // Another PC in its place, for example a fake one on 127.0.0.1.
        HandyServer().use { fake ->
            assertEquals(ConnectResult.Refused(Refusal.WRONG_PC), phone.connect(fake.route, pc))
            assertTrue(fake.status.isNull("connected_via"))
        }

        // Another phone.
        phone = HandyClient(TestPlatform.newIdentity(), "Someone else's phone")
        assertEquals(ConnectResult.Refused(Refusal.NOT_PAIRED), phone.connect(handy.route, pc))
        assertTrue(handy.status.isNull("connected_via"))
    }

    @Test
    fun unpairingOnThePcIsNoticed() {
        val pc = pair()
        val link = connect(pc).link
        handy.tell("unpair")
        try {
            while (true) link.receive(2_000)
        } catch (_: IOException) {
        }
        assertEquals(ConnectResult.Refused(Refusal.NOT_PAIRED), phone.connect(handy.route, pc))
    }

    @Test
    fun aMessageThatStallsHalfwayStillArrives() {
        val pc = pair()
        Proxy(handy.route).use { proxy ->
            val link = connect(pc, proxy.route).link
            proxy.stallMs = 900L
            handy.tell("start 0")
            assertEquals(Protocol.CMD_DICTATION_START, link.receiveControl().cmd)
            handy.tell("stop")
            assertEquals(Protocol.CMD_DICTATION_STOP, link.receiveControl().cmd)
            link.close()
        }
    }

    @Test
    fun sendsOnlyTheAudioOfADictationIncludingItsFirstWords() {
        val connected = connect(pair())
        val sender = Sender(connected)

        sender.speak(100) // Two seconds that nobody asked for.
        val lastBeforeKey = sender.frame
        handy.tell("start 200")
        sender.receive(Protocol.CMD_DICTATION_START)
        sender.speak(20)
        val last = sender.frame
        sender.flush()
        Thread.sleep(300) // The stop takes another way than the audio.
        handy.tell("stop")
        sender.receive(Protocol.CMD_DICTATION_STOP)
        sender.speak(20)

        val recorded = handy.recordedFrames
        assertEquals("Everything from the first word on, in order", (recorded.first()..last).toList(), recorded)
        val before = lastBeforeKey - recorded.first() + 1
        assertTrue("$before frames from before the signal", before in 10..50)

        // Started on the phone.
        sender.outbox.startFromPhone()
        sender.speak(10)
        val lastBeforeStop = sender.frame
        sender.outbox.stopFromPhone()
        sender.flush()
        sender.receive(Protocol.CMD_DICTATION_START)
        sender.receive(Protocol.CMD_DICTATION_STOP)
        val second = handy.recordedFrames
        assertEquals((second.first()..lastBeforeStop).toList(), second)
        assertTrue("Nothing is sent twice", second.first() > last)

        // Started on the PC and ended on the phone.
        handy.tell("start 0")
        sender.receive(Protocol.CMD_DICTATION_START)
        sender.speak(5)
        sender.outbox.finishPcDictation()
        sender.flush()
        sender.receive(Protocol.CMD_DICTATION_STOP)
        assertEquals(sender.frame, handy.recordedFrames.last())
        assertEquals(listOf("Start", "Stop", "Finish"), handy.triggers)
        connected.link.close()
    }

    @Test
    fun learnsOfARunningDictationWhenConnecting() {
        val pc = pair()
        handy.tell("start 5000")
        val dictation = connect(pc).hello.dictation!!
        assertTrue("$dictation", dictation.ageMs in 5_000..15_000)
    }

    private fun SecureLink.receiveControl(): Protocol.Control {
        while (true) {
            val frame = receive(3_500)
            if (frame.type == Protocol.FRAME_CONTROL) return Protocol.parseControl(frame.payload)!!
        }
    }

    /** Stands in for the microphone and `TransportManager`. Each audio frame is filled with its number. */
    private inner class Sender(private val connected: ConnectResult.Connected) {
        private var nowMs = 0L
        val outbox = DictationOutbox({ nowMs })
        var frame = 0
            private set

        init {
            outbox.onConnected(connected.hello.dictation)
        }

        fun speak(frames: Int) = repeat(frames) {
            nowMs += 20
            frame++
            val samples = ByteArray(Protocol.BYTES_PER_FRAME) { i -> (if (i % 2 == 0) frame else frame shr 8).toByte() }
            outbox.offerAudio(samples, samples.size)
        }

        fun flush() {
            while (true) {
                val packet = outbox.takeNext(0L) ?: break
                when (packet) {
                    is OutboundPacket.Audio -> connected.link.send(Protocol.FRAME_AUDIO_PCM, packet.bytes)
                    is OutboundPacket.Control ->
                        connected.link.send(Protocol.FRAME_CONTROL, Protocol.buildControl(packet.cmd, packet.id))
                }
                outbox.onSent(packet)
            }
        }

        fun receive(cmd: String) {
            val control = connected.link.receiveControl()
            assertEquals(cmd, control.cmd)
            when (cmd) {
                Protocol.CMD_DICTATION_START -> outbox.onDictationStart(control.id!!, control.ageMs)
                Protocol.CMD_DICTATION_STOP -> outbox.onDictationStop(control.id!!)
            }
            flush()
        }
    }
}
