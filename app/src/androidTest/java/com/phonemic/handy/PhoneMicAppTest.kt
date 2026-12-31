package com.phonemic.handy

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.phonemic.handy.net.DictationOutbox
import com.phonemic.handy.net.Refusal
import com.phonemic.handy.pairing.Pairing
import com.phonemic.handy.pairing.PairingState
import com.phonemic.handy.pairing.PairingStore
import com.phonemic.handy.protocol.Protocol
import com.phonemic.handy.prefs.AppPrefs
import com.phonemic.handy.service.MicStreamService
import com.phonemic.handy.service.ServiceConnectionStatus
import com.phonemic.handy.ui.PairingBottomSheet
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Uses the app like a person would, with Handy at the other end of the "USB cable". */
@RunWith(AndroidJUnit4::class)
class PhoneMicAppTest {
    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        *listOfNotNull(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.POST_NOTIFICATIONS.takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU }
        ).toTypedArray()
    )

    private lateinit var handy: HandyServer
    private lateinit var usb: Proxy
    private lateinit var app: ActivityScenario<MainActivity>
    private val store = PairingStore(ApplicationProvider.getApplicationContext())
    private val state get() = MicStreamService.uiState.value

    @Before
    fun setUp() {
        handy = HandyServer()
        usb = Proxy(handy.route, Protocol.DEFAULT_TCP_PORT)
        store.forget()
        AppPrefs(ApplicationProvider.getApplicationContext()).run {
            hasCompletedSetup = false
            micMuted = false
            lastKnownPcIp = ""
        }
        app = ActivityScenario.launch(MainActivity::class.java)
    }

    @After
    fun tearDown() {
        if (::app.isInitialized) {
            // The service outlives the screen, and would still be connected in the next test.
            if (state.isActive) {
                onScreen {
                    it.startService(
                        Intent(it, MicStreamService::class.java).setAction(MicStreamService.ACTION_DISCONNECT)
                    )
                }
                waitFor("the app to disconnect") { !state.isActive }
            }
            app.close()
        }
        if (::usb.isInitialized) usb.close()
        if (::handy.isInitialized) handy.close()
    }

    private fun <T> onScreen(block: (MainActivity) -> T): T {
        var result: Result<T>? = null
        app.onActivity { result = runCatching { block(it) } }
        return result!!.getOrThrow()
    }

    private fun MainActivity.sheet(): View? =
        supportFragmentManager.findFragmentByTag(PairingBottomSheet.TAG)?.view

    private fun textOf(id: Int): String = onScreen { it.findViewById<TextView>(id).text.toString() }
    private fun string(id: Int): String = onScreen { it.getString(id) }
    private fun tap(id: Int) = onScreen { it.findViewById<View>(id).performClick() }

    private fun screenshot(name: String) {
        val folder = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
        Thread.sleep(700) // Animations.
        val image = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        File(folder).mkdirs()
        File(folder, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun pair() {
        assertEquals(string(R.string.setup_pair_button), textOf(R.id.btnSetupConnect))
        tap(R.id.btnSetupConnect)
        // The PC was found, but nobody has clicked there yet. Both have to say so.
        waitFor("what to do on the PC") {
            onScreen { it.sheet()?.findViewById<TextView>(R.id.tvPairingTitle)?.text?.toString() } ==
                string(R.string.pairing_found_title)
        }
        assertTrue(!handy.status.isNull("pair_request"))
        screenshot("1-searching")

        handy.tell("pair")
        waitFor("the code") { Pairing.state.value is PairingState.Comparing }
        val code = handy.pairing.getString("code")
        waitFor("the same code") {
            onScreen { it.sheet()?.findViewById<TextView>(R.id.tvPairingCode)?.text?.toString() } ==
                "${code.take(3)} ${code.drop(3)}"
        }
        screenshot("2-code")
        onScreen { it.sheet()!!.findViewById<View>(R.id.btnPairingAction).performClick() }
        waitFor("the confirmation") { (Pairing.state.value as? PairingState.Comparing)?.confirmed == true }
        screenshot("3-confirmed")
        assertNull(store.pc)

        handy.tell("confirm")
        waitFor("the connection") { state.status == ServiceConnectionStatus.CONNECTED_USB }
        assertNotNull(store.pc)
        assertEquals("usb", handy.status.getString("connected_via"))
        waitFor("the sheet to go away") { onScreen { it.sheet() } == null }
        screenshot("4-ready")
    }

    @Test
    fun pairsDictatesAndSurvivesALostConnection() {
        pair()

        // Started on the PC, ended on the phone.
        Thread.sleep(1_000)
        val startedAt = SystemClock.elapsedRealtime()
        handy.tell("start 0")
        waitFor("the PC's dictation") { state.isDictating && state.dictationFromPc }
        assertEquals(string(R.string.orb_hint_tap_active), textOf(R.id.tvOrbHint))
        Thread.sleep(1_000)
        screenshot("5-dictating-from-pc")
        val untilTapMs = SystemClock.elapsedRealtime() - startedAt
        tap(R.id.btnHeroDictate)
        waitFor("the end of it") { handy.triggers == listOf("Finish") }
        val untilEndMs = SystemClock.elapsedRealtime() - startedAt
        waitFor("the phone to show that") { !state.isDictating }
        // All of it, plus half a second from before the start, and nothing twice. Emulators can
        // lose some audio when they are busy.
        val heardMs = handy.recordedFrames.size * Protocol.FRAME_DURATION_MS.toLong()
        val expected = untilTapMs / 2..untilEndMs + DictationOutbox.PC_LOOKBACK_MS + 500
        assertTrue("$heardMs ms, expected $expected", heardMs in expected)

        // Started on the phone, with the cable pulled out in the middle.
        tap(R.id.btnHeroDictate)
        waitFor("the phone's dictation") { handy.triggers.last() == "Start" }
        assertTrue(state.isDictating && !state.dictationFromPc)
        Thread.sleep(500)
        usb.interrupt()
        waitFor("the outage") { !state.isConnected }
        waitFor("a new connection") { state.isConnected }
        assertTrue(state.isDictating)
        tap(R.id.btnHeroDictate)
        waitFor("the stop") { handy.triggers.last() == "Stop" }
        waitFor("the phone to show it") { !state.isDictating }

        // Nothing is sent for a dictation while muted. The end of the last one may still be on its
        // way, but it arrives before the PC hears about the mute.
        tap(R.id.btnStudioMute)
        waitFor("mute") { state.isMuted && handy.isPhoneMuted }
        handy.tell("start 0")
        Thread.sleep(500)
        assertTrue(!state.isDictating)
        handy.tell("stop")
        assertEquals(emptyList<Int>(), handy.recordedFrames)
    }

    @Test
    fun saysWhenNothingAnswersAndKeepsTryingTheAddressUsedLast() {
        pair()
        // Nobody ever answers the emulator's broadcasts, as on a network that loses them.
        val port = Proxy(handy.route).use { it.route.port }
        AppPrefs(ApplicationProvider.getApplicationContext()).run {
            lastKnownPcIp = "127.0.0.1"
            lastKnownPcPort = port
        }
        usb.close()
        waitFor("the advice", timeoutMs = 60_000L) { textOf(R.id.tvStudioState) == string(R.string.no_answer) }
        assertEquals(string(R.string.no_answer_detail), textOf(R.id.tvStudioSubtitle))
        screenshot("8-no-answer")

        Proxy(handy.route, port).use {
            waitFor("the PC at its old address", timeoutMs = 20_000L) {
                state.status == ServiceConnectionStatus.CONNECTED_WIFI
            }
            assertTrue(!state.noAnswer)
        }
    }

    @Test
    fun refusesAnotherPcAndNoticesWhenThePcForgotIt() {
        pair()

        usb.close()
        HandyServer().use { fake ->
            Proxy(fake.route, Protocol.DEFAULT_TCP_PORT).use {
                waitFor("the refusal") { state.refusal == Refusal.WRONG_PC }
                waitFor("the reason") { textOf(R.id.tvStudioState) == string(R.string.refusal_wrong_pc) }
                screenshot("6-wrong-pc")

                // Being muted mustn't hide it.
                tap(R.id.btnStudioMute)
                waitFor("mute") { state.isMuted }
                Thread.sleep(500)
                assertEquals(string(R.string.refusal_wrong_pc), textOf(R.id.tvStudioState))
                tap(R.id.btnStudioMute)
                waitFor("unmute") { !state.isMuted }
                assertTrue(fake.status.isNull("connected_via"))
            }
        }

        usb = Proxy(handy.route, Protocol.DEFAULT_TCP_PORT)
        waitFor("the right PC") { state.isConnected }
        assertNull(state.refusal)
        handy.tell("unpair")
        waitFor("the phone to notice") { state.refusal == Refusal.NOT_PAIRED && !state.isActive }
        assertNull(store.pc)
        waitFor("the way out") { textOf(R.id.tvOrbHint) == string(R.string.orb_hint_pair) }
        screenshot("7-forgotten")
    }
}
