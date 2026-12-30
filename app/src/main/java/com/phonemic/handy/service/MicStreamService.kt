package com.phonemic.handy.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.phonemic.handy.MainActivity
import com.phonemic.handy.PhoneMicApp
import com.phonemic.handy.R
import com.phonemic.handy.audio.AudioCaptureEngine
import com.phonemic.handy.audio.AudioMeterFrame
import com.phonemic.handy.audio.WhisperConfig
import com.phonemic.handy.audio.WhisperTelemetry
import com.phonemic.handy.net.ConnectionSnapshot
import com.phonemic.handy.net.ConnectionTransport
import com.phonemic.handy.net.TransportManager
import com.phonemic.handy.prefs.AppPrefs
import com.phonemic.handy.prefs.AudioSourceOption
import com.phonemic.handy.protocol.Protocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

enum class ServiceConnectionStatus {
    DISCONNECTED,
    SEARCHING,
    CONNECTED_USB,
    CONNECTED_WIFI
}

data class ServiceUiState(
    val status: ServiceConnectionStatus = ServiceConnectionStatus.DISCONNECTED,
    val hostName: String = "",
    val deviceName: String = "",
    val isMuted: Boolean = false,
    val isDictating: Boolean = false,
    val isFinishing: Boolean = false,
    val finishingEndsElapsedMs: Long = 0L,
    val isBufferingOffline: Boolean = false,
    val bufferedAudioMs: Int = 0,
    val whisperMode: Boolean = false,
    val dictationStartedElapsedMs: Long = 0L,
    val errorMessage: String? = null
) {
    val isActive: Boolean
        get() = status != ServiceConnectionStatus.DISCONNECTED

    val isConnected: Boolean
        get() = status == ServiceConnectionStatus.CONNECTED_USB || status == ServiceConnectionStatus.CONNECTED_WIFI
}

class MicStreamService : Service() {

    private lateinit var prefs: AppPrefs
    private lateinit var transportManager: TransportManager
    private lateinit var audioEngine: AudioCaptureEngine
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stopGeneration = AtomicLong(0L)
    private var pendingStopRunnable: Runnable? = null
    private var offlineRecoveryRunnable: Runnable? = null
    private var backgroundStopRunnable: Runnable? = null
    private var backgroundTakeLimitRunnable: Runnable? = null
    @Volatile
    private var lastNotifiedState: ServiceUiState? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var usbReceiverRegistered = false
    private var offlineUiTick = 0
    @Volatile
    private var isMuted = false
    @Volatile
    private var isRunning = false
    @Volatile
    private var pendingOfflineStop = false
    @Volatile
    private var stopWhenTakeFinishes = false

    private val usbAttachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_POWER_CONNECTED || action == ACTION_USB_STATE) {
                val usbConnected = if (action == ACTION_USB_STATE) {
                    intent.getBooleanExtra("connected", false)
                } else {
                    true
                }
                if (usbConnected && isRunning) {
                    Log.d(TAG, "USB attach broadcast received; probing USB upgrade")
                    transportManager.triggerUsbUpgradeProbe()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        prefs = AppPrefs(this)
        val deviceName = TransportManager.resolveFriendlyDeviceName(this)
        val initialWhisper = prefs.whisperMode
        val initialConfig = prefs.whisperConfig
        _uiState.update { it.copy(deviceName = deviceName, whisperMode = initialWhisper) }

        audioEngine = AudioCaptureEngine(
            onAudioFrame = { bytes, length, meter, telemetry ->
                if (!isMuted) {
                    val state = _uiState.value
                    val protect = state.isDictating || pendingOfflineStop
                    transportManager.enqueueAudioPcm(bytes, length, protect)
                    _audioMeter.value = meter
                    if (telemetry.seq > 0L) {
                        _whisperTelemetry.value = telemetry
                    }
                    if (!state.isConnected && protect && (++offlineUiTick % 5 == 0)) {
                        _uiState.update {
                            it.copy(
                                isBufferingOffline = true,
                                bufferedAudioMs = transportManager.bufferedProtectedAudioMs()
                            )
                        }
                    }
                }
            },
            onError = { message ->
                Log.e(TAG, "Audio capture error: $message")
                _audioMeter.value = AudioMeterFrame.SILENT
                _whisperTelemetry.value = WhisperTelemetry.IDLE
                _uiState.update { it.copy(errorMessage = message) }
            }
        ).apply {
            setWhisperConfig(initialConfig)
            setWhisperMode(initialWhisper)
            setTelemetryAlwaysEnabled(labTelemetryRequested)
        }

        transportManager = TransportManager(
            context = this,
            prefs = prefs,
            isMutedProvider = { isMuted },
            isDictatingProvider = { _uiState.value.isDictating },
            onControlDelivered = { cmd -> handleControlDelivered(cmd) },
            onStateChanged = { snapshot -> handleConnectionSnapshot(snapshot) }
        )

        registerUsbReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Strict Android 14+ requirement: enter foreground with microphone type immediately.
        if (!isRunning || intent?.action == ACTION_CONNECT) {
            startForegroundCompliant(buildNotification(_uiState.value))
        }

        when (intent?.action) {
            ACTION_DISCONNECT -> {
                stopStreamingAndSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_MUTE -> {
                if (isRunning) {
                    setMuted(!isMuted)
                }
            }
            ACTION_TOGGLE_WHISPER -> {
                setWhisperEnabled(!prefs.whisperMode)
            }
            ACTION_SET_WHISPER -> {
                val enabled = intent.getBooleanExtra(EXTRA_WHISPER_ENABLED, prefs.whisperMode)
                setWhisperEnabled(enabled)
            }
            ACTION_TRIGGER_TOGGLE -> {
                handleTriggerToggle()
            }
            ACTION_TRIGGER_START -> {
                handleTriggerStart()
            }
            ACTION_TRIGGER_STOP -> {
                handleTriggerStop()
            }
            ACTION_SETTINGS_UPDATED -> {
                audioEngine.setWhisperConfig(prefs.whisperConfig)
                if (isRunning && !isMuted && (_uiState.value.isConnected || _uiState.value.isDictating)) {
                    audioEngine.stop()
                    audioEngine.start(prefs.audioSource)
                }
            }
            ACTION_CONNECT, null -> {
                startStreaming()
            }
        }

        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app out of Recents always stops everything cleanly (0% background drain).
        Log.i(TAG, "Task removed; shutting down MicStreamService cleanly")
        stopStreamingAndSelf()
        super.onTaskRemoved(rootIntent)
    }

    private fun onAppForegrounded() {
        transportManager.setAppInBackground(false)
        mainHandler.post {
            backgroundStopRunnable?.let { mainHandler.removeCallbacks(it) }
            backgroundStopRunnable = null
            cancelBackgroundTakeLimit()
            stopWhenTakeFinishes = false
        }
    }

    private fun onAppBackgrounded() {
        transportManager.setAppInBackground(true)
        if (!isRunning || prefs.runInBackground) return
        mainHandler.post {
            if (!isRunning || prefs.runInBackground) return@post
            backgroundStopRunnable?.let { mainHandler.removeCallbacks(it) }
            val task = Runnable {
                backgroundStopRunnable = null
                if (!isRunning || prefs.runInBackground) return@Runnable
                val state = _uiState.value
                if (state.isDictating || state.isFinishing || pendingOfflineStop) {
                    // Finish delivering the active take before stopping.
                    stopWhenTakeFinishes = true
                    scheduleBackgroundTakeLimit()
                } else {
                    Log.i(TAG, "App left foreground; disconnecting to save battery")
                    stopStreamingAndSelf()
                }
            }
            backgroundStopRunnable = task
            mainHandler.postDelayed(task, BACKGROUND_GRACE_MS)
        }
    }

    /**
     * Caps how long a take can keep recording after the user leaves the app, so a forgotten
     * tap-to-toggle dictation cannot leave the microphone live indefinitely. The take is finished
     * normally, so everything said up to that point is still delivered.
     */
    private fun scheduleBackgroundTakeLimit() {
        cancelBackgroundTakeLimit()
        val task = Runnable {
            backgroundTakeLimitRunnable = null
            if (!isRunning || !stopWhenTakeFinishes || !_uiState.value.isDictating) return@Runnable
            Log.i(TAG, "Background take reached ${BACKGROUND_TAKE_MAX_MS}ms; finishing it")
            cancelPendingStop()
            finishDictationNow(Protocol.CMD_TRIGGER_STOP)
        }
        backgroundTakeLimitRunnable = task
        mainHandler.postDelayed(task, BACKGROUND_TAKE_MAX_MS)
    }

    private fun cancelBackgroundTakeLimit() {
        backgroundTakeLimitRunnable?.let { mainHandler.removeCallbacks(it) }
        backgroundTakeLimitRunnable = null
    }

    private fun maybeStopAfterBackgroundTake() {
        if (!stopWhenTakeFinishes || prefs.runInBackground) return
        val state = _uiState.value
        if (!state.isDictating && !state.isFinishing && !pendingOfflineStop) {
            stopWhenTakeFinishes = false
            mainHandler.post {
                if (isRunning && !prefs.runInBackground) {
                    Log.i(TAG, "Active take finished in background; stopping MicStreamService")
                    stopStreamingAndSelf()
                }
            }
        }
    }

    private fun setWhisperEnabled(enabled: Boolean) {
        prefs.whisperMode = enabled
        audioEngine.setWhisperConfig(prefs.whisperConfig)
        audioEngine.setWhisperMode(enabled)
        _uiState.update { it.copy(whisperMode = enabled) }
        // If user selected VOICE_COMMUNICATION, restart AudioRecord so Whisper Mode can bypass its noise gate.
        if (isRunning && !isMuted && (_uiState.value.isConnected || _uiState.value.isDictating) &&
            prefs.audioSource == AudioSourceOption.VOICE_COMMUNICATION
        ) {
            audioEngine.stop()
            audioEngine.start(prefs.audioSource)
        }
        if (isRunning) {
            updateNotification()
        }
    }

    private fun handleTriggerToggle() {
        if (!isRunning) return
        val state = _uiState.value
        when {
            !state.isDictating -> {
                if (!state.isConnected) return
                if (isMuted) {
                    setMuted(false)
                }
                pendingOfflineStop = false
                cancelOfflineRecoveryTimeout()
                cancelPendingStop()
                _uiState.update {
                    it.copy(
                        isDictating = true,
                        isFinishing = false,
                        finishingEndsElapsedMs = 0L,
                        isBufferingOffline = false,
                        bufferedAudioMs = 0,
                        dictationStartedElapsedMs = SystemClock.elapsedRealtime(),
                        errorMessage = null
                    )
                }
                // Use idempotent trigger_start / trigger_stop so reconnect resync never flips parity.
                transportManager.enqueueControl(Protocol.CMD_TRIGGER_START)
                syncPowerLocks()
                updateNotification()
            }
            state.isFinishing -> {
                // Second tap during tail countdown: finish immediately (even while reconnecting).
                cancelPendingStop()
                finishDictationNow(Protocol.CMD_TRIGGER_STOP)
            }
            else -> {
                // First tap to stop: honor customizable end-of-recording delay (even while reconnecting).
                scheduleStopWithDelay(Protocol.CMD_TRIGGER_STOP)
            }
        }
    }

    private fun handleTriggerStart() {
        if (!isRunning) return
        val state = _uiState.value
        if (state.isDictating && state.isFinishing) {
            // User re-pressed Hold-to-Talk during the tail countdown -> seamlessly continue the same take!
            cancelPendingStop()
            _uiState.update {
                it.copy(isFinishing = false, finishingEndsElapsedMs = 0L)
            }
            updateNotification()
            return
        }
        if (!state.isConnected) return
        if (isMuted) {
            setMuted(false)
        }
        pendingOfflineStop = false
        cancelOfflineRecoveryTimeout()
        cancelPendingStop()
        _uiState.update {
            it.copy(
                isDictating = true,
                isFinishing = false,
                finishingEndsElapsedMs = 0L,
                isBufferingOffline = false,
                bufferedAudioMs = 0,
                dictationStartedElapsedMs = SystemClock.elapsedRealtime(),
                errorMessage = null
            )
        }
        transportManager.enqueueControl(Protocol.CMD_TRIGGER_START)
        syncPowerLocks()
        updateNotification()
    }

    private fun handleTriggerStop() {
        if (!isRunning || !_uiState.value.isDictating) return
        scheduleStopWithDelay(Protocol.CMD_TRIGGER_STOP)
    }

    private fun scheduleStopWithDelay(stopCmd: String) {
        val delayMs = prefs.stopDelayMs.toLong().coerceIn(0L, AppPrefs.MAX_STOP_DELAY_MS.toLong())
        if (delayMs <= 0L) {
            cancelPendingStop()
            finishDictationNow(stopCmd)
            return
        }

        val gen = stopGeneration.incrementAndGet()
        pendingStopRunnable?.let { mainHandler.removeCallbacks(it) }

        val endsAt = SystemClock.elapsedRealtime() + delayMs
        _uiState.update {
            it.copy(isFinishing = true, finishingEndsElapsedMs = endsAt)
        }
        updateNotification()

        val task = Runnable {
            // Intentionally runs even if Wi-Fi dipped during the tail delay so the
            // queued stop flushes right behind the buffered tail upon reconnect.
            if (stopGeneration.get() == gen && isRunning && _uiState.value.isDictating) {
                finishDictationNow(stopCmd)
            }
        }
        pendingStopRunnable = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun finishDictationNow(stopCmd: String) {
        // Strictly enqueued after all audio frames captured up to this exact moment.
        transportManager.enqueueControl(stopCmd)

        val connectedNow = _uiState.value.isConnected
        if (connectedNow) {
            pendingOfflineStop = false
            cancelOfflineRecoveryTimeout()
            _uiState.update {
                it.copy(
                    isDictating = false,
                    isFinishing = false,
                    finishingEndsElapsedMs = 0L,
                    isBufferingOffline = false,
                    bufferedAudioMs = 0,
                    dictationStartedElapsedMs = 0L
                )
            }
            syncPowerLocks()
            // Stopping clears the outbound queue, so wait for handleControlDelivered() to confirm
            // the PC got trigger_stop. The delayed check covers a link that dies before then.
            mainHandler.postDelayed({ maybeStopAfterBackgroundTake() }, BACKGROUND_GRACE_MS)
        } else {
            // Finished speaking during a brief outage: keep the spooled audio + stop
            // command safe while TransportManager reconnects within the grace window.
            pendingOfflineStop = true
            audioEngine.stop()
            _audioMeter.value = AudioMeterFrame.SILENT
            _whisperTelemetry.value = WhisperTelemetry.IDLE
            scheduleOfflineRecoveryTimeout()
            _uiState.update {
                it.copy(
                    isDictating = false,
                    isFinishing = false,
                    finishingEndsElapsedMs = 0L,
                    isBufferingOffline = true,
                    bufferedAudioMs = transportManager.bufferedProtectedAudioMs(),
                    dictationStartedElapsedMs = 0L
                )
            }
            syncPowerLocks()
        }
        updateNotification()
    }

    private fun handleControlDelivered(cmd: String) {
        if (cmd != Protocol.CMD_TRIGGER_STOP) return
        if (!pendingOfflineStop) {
            mainHandler.post { maybeStopAfterBackgroundTake() }
        } else {
            pendingOfflineStop = false
            mainHandler.post {
                cancelOfflineRecoveryTimeout()
                _uiState.update {
                    it.copy(isBufferingOffline = false, bufferedAudioMs = 0)
                }
                syncPowerLocks()
                if (isRunning) {
                    updateNotification()
                }
                maybeStopAfterBackgroundTake()
            }
        }
    }

    private fun scheduleOfflineRecoveryTimeout() {
        mainHandler.post {
            if (offlineRecoveryRunnable != null) return@post
            val task = Runnable {
                offlineRecoveryRunnable = null
                if (!isRunning || _uiState.value.isConnected) return@Runnable
                Log.w(TAG, "Offline recovery timeout (${OFFLINE_RECOVERY_TIMEOUT_MS}ms) expired; clearing buffered take")
                pendingOfflineStop = false
                cancelPendingStop()
                transportManager.clearProtectedSpool()
                audioEngine.stop()
                _audioMeter.value = AudioMeterFrame.SILENT
                _whisperTelemetry.value = WhisperTelemetry.IDLE
                _uiState.update {
                    it.copy(
                        isDictating = false,
                        isFinishing = false,
                        finishingEndsElapsedMs = 0L,
                        isBufferingOffline = false,
                        bufferedAudioMs = 0,
                        dictationStartedElapsedMs = 0L,
                        errorMessage = getString(R.string.error_offline_sync_timeout)
                    )
                }
                syncPowerLocks()
                updateNotification()
                maybeStopAfterBackgroundTake()
            }
            offlineRecoveryRunnable = task
            mainHandler.postDelayed(task, OFFLINE_RECOVERY_TIMEOUT_MS)
        }
    }

    private fun cancelOfflineRecoveryTimeout() {
        mainHandler.post {
            offlineRecoveryRunnable?.let { mainHandler.removeCallbacks(it) }
            offlineRecoveryRunnable = null
        }
    }

    private fun cancelPendingStop() {
        stopGeneration.incrementAndGet()
        pendingStopRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingStopRunnable = null
    }

    private fun applyLiveWhisperConfig(config: WhisperConfig) {
        if (::audioEngine.isInitialized) {
            audioEngine.setWhisperConfig(config)
        }
    }

    private fun applyLabTelemetryFlag(enabled: Boolean) {
        if (::audioEngine.isInitialized) {
            audioEngine.setTelemetryAlwaysEnabled(enabled)
        }
    }

    private fun startForegroundCompliant(notification: Notification) {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )
    }

    private fun startStreaming() {
        val currentWhisper = prefs.whisperMode
        audioEngine.setWhisperConfig(prefs.whisperConfig)
        audioEngine.setWhisperMode(currentWhisper)
        if (isRunning) {
            _uiState.update { it.copy(whisperMode = currentWhisper) }
            updateNotification()
            return
        }
        isRunning = true
        // Mute is a privacy choice: only the user undoes it, never an automatic reconnect.
        isMuted = prefs.micMuted
        pendingOfflineStop = false
        stopWhenTakeFinishes = false
        backgroundStopRunnable?.let { mainHandler.removeCallbacks(it) }
        backgroundStopRunnable = null
        cancelPendingStop()
        cancelOfflineRecoveryTimeout()
        _audioMeter.value = AudioMeterFrame.SILENT
        _whisperTelemetry.value = WhisperTelemetry.IDLE
        _uiState.update {
            it.copy(
                status = ServiceConnectionStatus.SEARCHING,
                hostName = "",
                isMuted = isMuted,
                isDictating = false,
                isFinishing = false,
                finishingEndsElapsedMs = 0L,
                isBufferingOffline = false,
                bufferedAudioMs = 0,
                whisperMode = currentWhisper,
                dictationStartedElapsedMs = 0L,
                errorMessage = null
            )
        }
        syncPowerLocks()
        updateNotification()
        transportManager.start()
    }

    private fun handleConnectionSnapshot(snapshot: ConnectionSnapshot) {
        if (!isRunning) return

        val nextStatus = when {
            snapshot.connected && snapshot.transport == ConnectionTransport.USB ->
                ServiceConnectionStatus.CONNECTED_USB
            snapshot.connected && snapshot.transport == ConnectionTransport.WIFI ->
                ServiceConnectionStatus.CONNECTED_WIFI
            else -> ServiceConnectionStatus.SEARCHING
        }

        if (snapshot.connected) {
            prefs.hasCompletedSetup = true
            cancelOfflineRecoveryTimeout()
            if (!transportManager.hasProtectedSpool()) {
                pendingOfflineStop = false
            }
            _uiState.update {
                it.copy(
                    status = nextStatus,
                    hostName = snapshot.hostName,
                    isBufferingOffline = pendingOfflineStop,
                    bufferedAudioMs = if (pendingOfflineStop) transportManager.bufferedProtectedAudioMs() else 0,
                    errorMessage = snapshot.errorMessage
                )
            }
            if (!isMuted && !audioEngine.isCapturing) {
                audioEngine.start(prefs.audioSource)
            }
        } else {
            val current = _uiState.value
            val keepCapturingForActiveTake = current.isDictating && !isMuted
            val waitingToFlushCompletedTake = pendingOfflineStop && transportManager.hasProtectedSpool()

            when {
                keepCapturingForActiveTake -> {
                    // Keep capturing seamlessly into the 12 s outage spool while
                    // TransportManager reconnects in the background!
                    scheduleOfflineRecoveryTimeout()
                    _uiState.update {
                        it.copy(
                            status = nextStatus,
                            hostName = snapshot.hostName,
                            isBufferingOffline = true,
                            bufferedAudioMs = transportManager.bufferedProtectedAudioMs(),
                            errorMessage = snapshot.errorMessage
                        )
                    }
                    if (!audioEngine.isCapturing) {
                        audioEngine.start(prefs.audioSource)
                    }
                }
                waitingToFlushCompletedTake -> {
                    scheduleOfflineRecoveryTimeout()
                    _audioMeter.value = AudioMeterFrame.SILENT
                    _whisperTelemetry.value = WhisperTelemetry.IDLE
                    if (audioEngine.isCapturing) {
                        audioEngine.stop()
                    }
                    _uiState.update {
                        it.copy(
                            status = nextStatus,
                            hostName = snapshot.hostName,
                            isBufferingOffline = true,
                            bufferedAudioMs = transportManager.bufferedProtectedAudioMs(),
                            errorMessage = snapshot.errorMessage
                        )
                    }
                }
                else -> {
                    cancelPendingStop()
                    _audioMeter.value = AudioMeterFrame.SILENT
                    _whisperTelemetry.value = WhisperTelemetry.IDLE
                    if (audioEngine.isCapturing) {
                        audioEngine.stop()
                    }
                    _uiState.update {
                        it.copy(
                            status = nextStatus,
                            hostName = snapshot.hostName,
                            isDictating = false,
                            isFinishing = false,
                            finishingEndsElapsedMs = 0L,
                            isBufferingOffline = false,
                            bufferedAudioMs = 0,
                            dictationStartedElapsedMs = 0L,
                            errorMessage = snapshot.errorMessage
                        )
                    }
                }
            }
        }

        syncPowerLocks()
        updateNotification()
    }

    private fun setMuted(muted: Boolean) {
        isMuted = muted
        prefs.micMuted = muted
        if (muted) {
            pendingOfflineStop = false
            cancelPendingStop()
            cancelOfflineRecoveryTimeout()
            audioEngine.stop()
            transportManager.clearProtectedSpool()
            _audioMeter.value = AudioMeterFrame.SILENT
            _whisperTelemetry.value = WhisperTelemetry.IDLE
            transportManager.enqueueControl(Protocol.CMD_MUTE)
        } else {
            transportManager.enqueueControl(Protocol.CMD_UNMUTE)
            if (_uiState.value.isConnected) {
                audioEngine.start(prefs.audioSource)
            }
        }
        _uiState.update {
            it.copy(
                isMuted = muted,
                isDictating = if (muted) false else it.isDictating,
                isFinishing = if (muted) false else it.isFinishing,
                finishingEndsElapsedMs = if (muted) 0L else it.finishingEndsElapsedMs,
                isBufferingOffline = if (muted) false else it.isBufferingOffline,
                bufferedAudioMs = if (muted) 0 else it.bufferedAudioMs,
                dictationStartedElapsedMs = if (muted) 0L else it.dictationStartedElapsedMs
            )
        }
        updateNotification()
        if (muted) {
            // Muting from the notification ends a background take, so nothing is left to wait for.
            maybeStopAfterBackgroundTake()
        }
    }

    private fun stopStreamingAndSelf() {
        isRunning = false
        isMuted = false
        pendingOfflineStop = false
        stopWhenTakeFinishes = false
        backgroundStopRunnable?.let { mainHandler.removeCallbacks(it) }
        backgroundStopRunnable = null
        cancelBackgroundTakeLimit()
        cancelPendingStop()
        cancelOfflineRecoveryTimeout()
        audioEngine.stop()
        transportManager.stop()
        releaseLocks()
        lastNotifiedState = null
        _audioMeter.value = AudioMeterFrame.SILENT
        _whisperTelemetry.value = WhisperTelemetry.IDLE
        _uiState.update {
            it.copy(
                status = ServiceConnectionStatus.DISCONNECTED,
                hostName = "",
                isMuted = false,
                isDictating = false,
                isFinishing = false,
                finishingEndsElapsedMs = 0L,
                isBufferingOffline = false,
                bufferedAudioMs = 0,
                dictationStartedElapsedMs = 0L,
                errorMessage = null
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(state: ServiceUiState): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val muteIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MicStreamService::class.java).setAction(ACTION_TOGGLE_MUTE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val disconnectIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, MicStreamService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val baseTitle = when {
            state.isMuted && state.isConnected -> getString(R.string.notif_muted)
            state.isBufferingOffline -> getString(R.string.notif_buffering_offline)
            state.isFinishing && state.isConnected -> getString(R.string.notif_finishing)
            state.isDictating && state.isConnected -> getString(R.string.notif_dictating)
            state.status == ServiceConnectionStatus.CONNECTED_USB -> getString(R.string.notif_streaming_usb)
            state.status == ServiceConnectionStatus.CONNECTED_WIFI -> getString(R.string.notif_streaming_wifi)
            else -> getString(R.string.notif_searching)
        }
        val title = if (state.whisperMode && (state.isConnected || state.isDictating) && !state.isMuted) {
            "$baseTitle · Whisper"
        } else {
            baseTitle
        }

        val subtitle = when {
            state.isBufferingOffline -> getString(R.string.notif_subtitle_buffering)
            state.errorMessage != null -> state.errorMessage
            state.hostName.isNotBlank() -> state.hostName
            else -> getString(R.string.notif_subtitle_waiting)
        }

        val muteActionTitle = if (state.isMuted) {
            getString(R.string.action_resume)
        } else {
            getString(R.string.action_mute)
        }

        val smallIcon = if (state.isMuted) R.drawable.ic_mic_off else R.drawable.ic_mic

        return NotificationCompat.Builder(this, PhoneMicApp.CHANNEL_ID_STREAMING)
            .setSmallIcon(smallIcon)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openAppIntent)
            .addAction(smallIcon, muteActionTitle, muteIntent)
            .addAction(R.drawable.ic_mic_off, getString(R.string.action_disconnect), disconnectIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    @Synchronized
    private fun updateNotification() {
        // The search loop reports "still searching" on every retry; don't re-post an unchanged
        // notification each time.
        val state = _uiState.value
        if (state == lastNotifiedState) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(state))
        lastNotifiedState = state
    }

    /**
     * Battery-aware lock management:
     * - `PARTIAL_WAKE_LOCK` is held only while actively dictating/finishing/flushing
     *   (or when the user explicitly opted into background streaming).
     * - `WifiLock` is held only when on Wi-Fi or searching (released immediately over USB).
     * - Neither is held for a background search that has gone dormant because the PC is off.
     */
    private fun syncPowerLocks() {
        val state = _uiState.value
        val searchDormant = transportManager.isSearchDormant
        val needWakeLock = isRunning && (
            state.isDictating || state.isFinishing || pendingOfflineStop ||
                (prefs.runInBackground && !searchDormant)
        )
        val needWifiLock = isRunning && (
            state.status == ServiceConnectionStatus.CONNECTED_WIFI ||
                (state.status == ServiceConnectionStatus.SEARCHING && !searchDormant)
        )

        if (needWakeLock) {
            try {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (wakeLock == null) {
                    wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneMicHandy::AudioStream")?.apply {
                        setReferenceCounted(false)
                    }
                }
                if (wakeLock?.isHeld == false) {
                    wakeLock?.acquire(WAKE_LOCK_MAX_MS)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to acquire WakeLock", e)
            }
        } else {
            try {
                if (wakeLock?.isHeld == true) wakeLock?.release()
            } catch (_: Exception) {
            }
        }

        if (needWifiLock) {
            try {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                if (wifiLock == null) {
                    @Suppress("DEPRECATION")
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wm?.createWifiLock(mode, "PhoneMicHandy::WifiStream")?.apply {
                        setReferenceCounted(false)
                    }
                }
                if (wifiLock?.isHeld == false) {
                    wifiLock?.acquire()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to acquire WifiLock", e)
            }
        } else {
            try {
                if (wifiLock?.isHeld == true) wifiLock?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun registerUsbReceiver() {
        if (usbReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(ACTION_USB_STATE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbAttachReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbAttachReceiver, filter)
        }
        usbReceiverRegistered = true
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        isRunning = false
        pendingOfflineStop = false
        stopWhenTakeFinishes = false
        backgroundStopRunnable?.let { mainHandler.removeCallbacks(it) }
        backgroundStopRunnable = null
        cancelBackgroundTakeLimit()
        cancelPendingStop()
        cancelOfflineRecoveryTimeout()
        audioEngine.stop()
        transportManager.stop()
        releaseLocks()
        if (usbReceiverRegistered) {
            try {
                unregisterReceiver(usbAttachReceiver)
            } catch (_: Exception) {
            }
            usbReceiverRegistered = false
        }
        _audioMeter.value = AudioMeterFrame.SILENT
        _whisperTelemetry.value = WhisperTelemetry.IDLE
        _uiState.update {
            it.copy(
                status = ServiceConnectionStatus.DISCONNECTED,
                hostName = "",
                isMuted = false,
                isDictating = false,
                isFinishing = false,
                finishingEndsElapsedMs = 0L,
                isBufferingOffline = false,
                bufferedAudioMs = 0,
                dictationStartedElapsedMs = 0L
            )
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "MicStreamService"
        private const val NOTIFICATION_ID = 1001
        private const val OFFLINE_RECOVERY_TIMEOUT_MS = 15_000L
        private const val BACKGROUND_GRACE_MS = 2_000L
        private const val BACKGROUND_TAKE_MAX_MS = 5 * 60 * 1000L
        private const val WAKE_LOCK_MAX_MS = 10 * 60 * 1000L
        private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"

        const val ACTION_CONNECT = "com.phonemic.handy.action.CONNECT"
        const val ACTION_DISCONNECT = "com.phonemic.handy.action.DISCONNECT"
        const val ACTION_TOGGLE_MUTE = "com.phonemic.handy.action.TOGGLE_MUTE"
        const val ACTION_TOGGLE_WHISPER = "com.phonemic.handy.action.TOGGLE_WHISPER"
        const val ACTION_SET_WHISPER = "com.phonemic.handy.action.SET_WHISPER"
        const val EXTRA_WHISPER_ENABLED = "extra_whisper_enabled"
        const val ACTION_TRIGGER_TOGGLE = "com.phonemic.handy.action.TRIGGER_TOGGLE"
        const val ACTION_TRIGGER_START = "com.phonemic.handy.action.TRIGGER_START"
        const val ACTION_TRIGGER_STOP = "com.phonemic.handy.action.TRIGGER_STOP"
        const val ACTION_SETTINGS_UPDATED = "com.phonemic.handy.action.SETTINGS_UPDATED"

        @Volatile
        private var activeInstance: MicStreamService? = null
        @Volatile
        private var labTelemetryRequested: Boolean = false

        private val _uiState = MutableStateFlow(ServiceUiState())
        val uiState: StateFlow<ServiceUiState> = _uiState.asStateFlow()

        private val _audioMeter = MutableStateFlow(AudioMeterFrame.SILENT)
        val audioMeter: StateFlow<AudioMeterFrame> = _audioMeter.asStateFlow()

        private val _whisperTelemetry = MutableStateFlow(WhisperTelemetry.IDLE)
        val whisperTelemetry: StateFlow<WhisperTelemetry> = _whisperTelemetry.asStateFlow()

        /** Hot-updates live Whisper DSP parameters with zero audio glitch or reconnect. */
        fun updateLiveWhisperConfig(config: WhisperConfig) {
            activeInstance?.applyLiveWhisperConfig(config)
        }

        /** Enables/disables continuous pre-vs-post DSP telemetry for the Whisper Lab test waveform. */
        fun setLabTelemetryActive(enabled: Boolean) {
            labTelemetryRequested = enabled
            activeInstance?.applyLabTelemetryFlag(enabled)
        }

        /** Cancels any pending auto-disconnect grace timer when the user returns to the app. */
        fun notifyAppForegrounded() {
            activeInstance?.onAppForegrounded()
        }

        /** Schedules clean auto-disconnect when leaving the app (unless Run in Background is enabled). */
        fun notifyAppBackgrounded() {
            activeInstance?.onAppBackgrounded()
        }

        /** Re-evaluates wake/Wi-Fi locks immediately when the background-mode setting changes. */
        fun refreshPowerPolicy() {
            activeInstance?.let { svc ->
                svc.syncPowerLocks()
                if (svc.prefs.runInBackground) {
                    svc.onAppForegrounded()
                }
            }
        }
    }
}
