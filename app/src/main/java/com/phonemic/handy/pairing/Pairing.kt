package com.phonemic.handy.pairing

import android.content.Context
import android.util.Log
import com.phonemic.handy.net.HandyClient
import com.phonemic.handy.net.PcFinder
import com.phonemic.handy.net.TransportManager
import com.phonemic.handy.prefs.AppPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Runs pairing for the screen. Lives outside any activity, so turning the phone doesn't end it. */
object Pairing {
    private const val TAG = "Pairing"

    private val _state = MutableStateFlow<PairingState>(PairingState.Idle)
    val state: StateFlow<PairingState> = _state.asStateFlow()

    private var attempt: PairingAttempt? = null
    private var attemptId = 0

    /** Starts looking for a PC, replacing any attempt still going. */
    @Synchronized
    fun start(context: Context) {
        stopCurrent()
        val id = ++attemptId
        val app = context.applicationContext
        _state.value = PairingState.Searching()
        Thread({ run(app, id) }, "phone-mic-pairing").start()
    }

    private fun run(app: Context, id: Int) {
        val prefs = AppPrefs(app)
        val identity = try {
            PhoneIdentity.load()
        } catch (e: Exception) {
            Log.e(TAG, "Couldn't create this phone's key", e)
            show(id, PairingState.Failed(PairingFailure.NO_KEY))
            return
        }
        val finder = PcFinder(app, prefs)
        val current = PairingAttempt(
            client = HandyClient(identity, TransportManager.resolveFriendlyDeviceName(app)),
            search = finder::search,
            save = { pc, route ->
                PairingStore(app).save(pc).also { saved ->
                    if (saved) {
                        prefs.lastKnownPcIp = "" // It may have been another PC's.
                        finder.remember(route)
                    }
                }
            },
            onState = { show(id, it) }
        )
        synchronized(this) {
            if (id != attemptId) return
            attempt = current
        }
        current.run()
    }

    @Synchronized
    private fun show(id: Int, state: PairingState) {
        if (id == attemptId) _state.value = state
    }

    fun confirm() {
        val current = synchronized(this) { attempt } ?: return
        Thread({ current.confirm() }, "phone-mic-pairing-confirm").start()
    }

    /** The user gave up, or closed the result. */
    @Synchronized
    fun close() {
        stopCurrent()
        _state.value = PairingState.Idle
    }

    private fun stopCurrent() {
        attemptId++
        val current = attempt ?: return
        attempt = null
        Thread({ current.cancel() }, "phone-mic-pairing-cancel").start()
    }
}
