package com.phonemic.handy

import com.phonemic.handy.net.DictationOutbox
import com.phonemic.handy.net.OutboundPacket
import com.phonemic.handy.net.RunningDictation
import com.phonemic.handy.protocol.Protocol.DictationInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Audio frames are numbered by when they were captured: frame 50 is from 1000 ms. */
class DictationOutboxTest {
    private var now = 0L
    private var changes = 0
    private val outbox = DictationOutbox({ now }, { changes++ })

    @Before
    fun connect() {
        outbox.onConnected(null)
        changes = 0
    }

    /** Captures audio until [untilMs]. */
    private fun hear(untilMs: Long) {
        while (now < untilMs) {
            now += 20
            outbox.offerAudio(byteArrayOf((now / 20).toByte()), 1)
        }
    }

    /** Sends everything that is waiting, and describes it: `start 50-52 stop`. */
    private fun send(): String {
        val sent = mutableListOf<String>()
        var first = 0
        var last = 0
        fun endRun() {
            if (first > 0) sent += if (first == last) "$first" else "$first-$last"
            first = 0
        }
        while (true) {
            val packet = outbox.takeNext(0L) ?: break
            if (packet is OutboundPacket.Audio) {
                val number = packet.bytes[0].toInt() and 0xFF
                if (first == 0 || number != last + 1) {
                    endRun()
                    first = number
                }
                last = number
            } else if (packet is OutboundPacket.Control) {
                endRun()
                sent += packet.cmd.removePrefix("trigger_").removePrefix("dictation_") + (packet.id?.let { "#$it" } ?: "")
            }
            outbox.onSent(packet)
        }
        endRun()
        return sent.joinToString(" ")
    }

    private fun reconnect(dictation: DictationInfo?) {
        outbox.onDisconnected()
        outbox.onConnected(dictation)
    }

    @Test
    fun sendsNothingBetweenDictations() {
        hear(1_000)
        assertEquals("", send())
        assertFalse(outbox.isBusy)
        assertNull(outbox.running)
    }

    @Test
    fun aDictationFromThePcIncludesTheWordsBeforeTheSignalArrived() {
        hear(1_000)
        outbox.onDictationStart(id = 7, ageMs = 200)
        assertEquals(RunningDictation(startedOnPc = true, startedAtMs = 800), outbox.running)
        hear(1_100)
        // The key was pressed at 800; people start talking a little before that.
        assertEquals("16-55", send())

        outbox.onDictationStop(7)
        assertNull(outbox.running)
        assertFalse(outbox.isBusy)
        assertEquals(2, changes)
        hear(2_000)
        assertEquals("", send())
    }

    @Test
    fun neverSendsTheSameAudioTwice() {
        hear(1_000)
        outbox.onDictationStart(1, 0)
        hear(1_040)
        outbox.onDictationStop(1)
        send()
        hear(1_100)
        outbox.onDictationStart(2, 0)
        // Its lookback would reach into the first dictation, which already has that audio.
        assertEquals("53-55", send())
    }

    @Test
    fun remembersOnlyTheLastMoments() {
        hear(4_000)
        outbox.onDictationStart(1, ageMs = 3_000)
        assertEquals("126-200", send()) // 1.5 seconds.
    }

    @Test
    fun aDictationFromThePhoneRunsUntilThePcHasStopped() {
        hear(1_000)
        assertTrue(outbox.startFromPhone())
        assertEquals(RunningDictation(startedOnPc = false, startedAtMs = 1_000), outbox.running)
        assertEquals("start 41-50", send())
        outbox.onDictationStart(7, 0)
        assertEquals("Its own start is no news", 0, changes)

        hear(1_100)
        outbox.stopFromPhone()
        assertNull(outbox.running)
        hear(1_200)
        // Handy may be set to record a little longer than the user asked.
        assertEquals("51-55 stop 56-60", send())
        assertTrue(outbox.isBusy)
        outbox.onDictationStop(7)
        hear(1_300)
        assertEquals("", send())
        assertFalse(outbox.isBusy)
    }

    @Test
    fun stopsAnywayWhenThePcNeverSaysSo() {
        outbox.startFromPhone()
        outbox.stopFromPhone()
        send()
        hear(3_000)
        assertEquals("1-99", send())
        assertFalse(outbox.isBusy)
    }

    @Test
    fun thePhoneCanEndADictationFromThePc() {
        outbox.onDictationStart(7, 0)
        assertFalse("One is running already", outbox.startFromPhone())
        outbox.finishPcDictation()
        outbox.finishPcDictation()
        assertNull(outbox.running)
        hear(100)
        assertEquals("finish#7 1-5", send())
        outbox.onDictationStop(7)
        hear(200)
        assertEquals("", send())
    }

    @Test
    fun aNewDictationCanFollowAtOnce() {
        outbox.onDictationStart(7, 0)
        hear(40)
        outbox.finishPcDictation()
        hear(80)
        assertTrue(outbox.startFromPhone())
        hear(120)
        assertEquals("1-2 finish#7 3-4 start 5-6", send())
        outbox.onDictationStop(7)
        assertEquals(RunningDictation(startedOnPc = false, startedAtMs = 80), outbox.running)
        now += 10
        outbox.onDictationStart(8, 0)
        outbox.onDictationStop(8)
        assertNull(outbox.running)
    }

    @Test
    fun aLateAnswerToAnEarlierStartIsNotTakenForTheNewOne() {
        outbox.startFromPhone()
        send()
        hear(100)
        outbox.stopFromPhone()
        assertTrue(outbox.startFromPhone())
        now += 100
        outbox.onDictationStart(7, ageMs = 200) // Began before the second start.
        outbox.onDictationStop(7)
        assertEquals(RunningDictation(startedOnPc = false, startedAtMs = 100), outbox.running)
    }

    @Test
    fun keepsADictationThroughAnOutage() {
        outbox.startFromPhone()
        hear(100)
        assertEquals("start 1-5", send())
        outbox.onDictationStart(7, 0)
        outbox.onDisconnected()
        hear(200)
        assertEquals(100, outbox.bufferedAudioMs())
        outbox.onConnected(DictationInfo(7, 200))
        // Starting again changes nothing on the PC if it's still recording.
        assertEquals("start 6-10", send())
        outbox.onDictationStop(7)
        assertFalse(outbox.isBusy)
    }

    @Test
    fun aDictationThatEndedOfflineArrivesWhole() {
        outbox.startFromPhone()
        hear(40)
        assertEquals("start 1-2", send())
        outbox.onDisconnected()
        hear(80)
        outbox.stopFromPhone()
        hear(400)
        assertTrue(outbox.hasUnsentStop())
        outbox.onConnected(DictationInfo(7, 80))
        assertEquals("start 3-4 stop", send())
        assertFalse(outbox.hasUnsentStop())
    }

    @Test
    fun aStopThatGotLostIsRepeated() {
        outbox.startFromPhone()
        outbox.onDictationStart(7, 0)
        outbox.stopFromPhone()
        assertEquals("start stop", send())
        reconnect(DictationInfo(7, 500))
        assertEquals("finish#7", send())
        assertNull(outbox.running)

        outbox.onDictationStart(8, 0)
        outbox.finishPcDictation()
        assertEquals("finish#8", send())
        reconnect(DictationInfo(8, 500))
        assertEquals("finish#8", send())
        reconnect(null)
        assertEquals("", send())
        assertFalse(outbox.isBusy)
    }

    @Test
    fun aDictationFromThePcContinuesOnANewConnection() {
        outbox.onDictationStart(7, 0)
        hear(40)
        outbox.onDisconnected()
        hear(80)
        outbox.onConnected(DictationInfo(7, 80))
        assertEquals("1-4", send())

        reconnect(DictationInfo(8, 20))
        hear(120)
        assertEquals("A different one", "5-6", send())
        reconnect(null)
        assertNull(outbox.running)
    }

    @Test
    fun joinsADictationThatIsAlreadyRunning() {
        outbox.onDisconnected()
        outbox.onConnected(DictationInfo(7, 5_000))
        assertEquals(RunningDictation(startedOnPc = true, startedAtMs = -5_000), outbox.running)
        outbox.onDictationStart(7, 5_010) // It may be announced twice.
        hear(40)
        assertEquals("1-2", send())
    }

    @Test
    fun audioIsDroppedBeforeItsStopIs() {
        outbox.startFromPhone()
        hear(13_000)
        outbox.stopFromPhone()
        val commands = generateSequence { outbox.takeNext(0L) }.toList()
        assertEquals(600, commands.count { it is OutboundPacket.Audio })
        assertEquals("trigger_start", (commands.first() as OutboundPacket.Control).cmd)
        assertEquals("trigger_stop", (commands.last() as OutboundPacket.Control).cmd)
    }

    @Test
    fun aFrameThatCouldNotBeSentStaysFirst() {
        outbox.onDictationStart(7, 0)
        hear(60)
        outbox.putBack(outbox.takeNext(0L)!!)
        assertEquals("1-3", send())
        hear(80)
        val late = outbox.takeNext(0L)!!
        outbox.onDictationStop(7)
        outbox.putBack(late)
        assertEquals("", send())
    }

    @Test
    fun mutingForgetsEverythingHeard() {
        hear(1_000)
        outbox.mute()
        outbox.offerAudio(byteArrayOf(1), 1)
        outbox.onDictationStart(7, 0)
        assertEquals("mute", send())

        // Unmuting joins the dictation still running on the PC.
        outbox.unmute()
        hear(1_040)
        assertEquals("unmute 51-52", send())
    }

    @Test
    fun mutingDuringAPhoneDictationLeavesItToThePc() {
        outbox.startFromPhone()
        send()
        outbox.onDictationStart(7, 0)
        hear(40)
        outbox.mute()
        assertEquals("mute", send())
        assertEquals(RunningDictation(startedOnPc = true, startedAtMs = 0), outbox.running)
        outbox.unmute()
        outbox.finishPcDictation()
        assertEquals("unmute finish#7", send())
    }

    @Test
    fun givingUpAfterALongOutageEndsItOnThePcLater() {
        outbox.startFromPhone()
        outbox.onDictationStart(7, 0)
        hear(40)
        send()
        outbox.onDisconnected()
        hear(200)
        outbox.dropDictation()
        assertNull(outbox.running)
        assertFalse(outbox.isBusy)
        outbox.onConnected(DictationInfo(7, 20_000))
        assertEquals("finish#7", send())

        // The same for one from the PC that the user ended here.
        outbox.onDictationStart(8, 0)
        outbox.onDisconnected()
        outbox.finishPcDictation()
        outbox.dropDictation()
        assertFalse(outbox.hasUnsentStop())
        assertFalse(outbox.isBusy)
        outbox.onConnected(DictationInfo(8, 20_000))
        assertEquals("finish#8", send())
        assertNull(outbox.running)
    }
}
