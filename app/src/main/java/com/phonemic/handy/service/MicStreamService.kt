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

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var usbReceiverRegistered = false
    @Volatile
    private var isMuted = false
    @Volatile
    private var isRunning = false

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
                    transportManager.sendAudioPcm(bytes, length)
                    _audioMeter.value = meter
                    if (telemetry.seq > 0L) {
                        _whisperTelemetry.value = telemetry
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
                if (isRunning && !isMuted && _uiState.value.isConnected) {
                    audioEngine.stop()
                    audioEngine.start(prefs.audioSource)
                }
            }
            ACTION_CONNECT, null -> {
                startStreaming()
            }
        }

        return START_STICKY
    }

    private fun setWhisperEnabled(enabled: Boolean) {
        prefs.whisperMode = enabled
        audioEngine.setWhisperConfig(prefs.whisperConfig)
        audioEngine.setWhisperMode(enabled)
        _uiState.update { it.copy(whisperMode = enabled) }
        // If user selected VOICE_COMMUNICATION, restart AudioRecord so Whisper Mode can bypass its noise gate.
        if (isRunning && !isMuted && _uiState.value.isConnected &&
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
        if (!isRunning || !_uiState.value.isConnected) return
        if (isMuted) {
            setMuted(false)
        }
        val state = _uiState.value
        when {
            !state.isDictating -> {
                // Start fresh dictation immediately.
                cancelPendingStop()
                _uiState.update {
                    it.copy(
                        isDictating = true,
                        isFinishing = false,
                        finishingEndsElapsedMs = 0L,
                        dictationStartedElapsedMs = SystemClock.elapsedRealtime()
                    )
                }
                sendControlAsync(Protocol.CMD_TRIGGER_TOGGLE)
                updateNotification()
            }
            state.isFinishing -> {
                // Second tap during tail countdown: finish immediately right now.
                cancelPendingStop()
                finishDictationNow(Protocol.CMD_TRIGGER_TOGGLE)
            }
            else -> {
                // First tap to stop: honor customizable end-of-recording delay so final syllables aren't clipped.
                scheduleStopWithDelay(Protocol.CMD_TRIGGER_TOGGLE)
            }
        }
    }

    private fun handleTriggerStart() {
        if (!isRunning || !_uiState.value.isConnected) return
        if (isMuted) {
            setMuted(false)
        }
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
        cancelPendingStop()
        _uiState.update {
            it.copy(
                isDictating = true,
                isFinishing = false,
                finishingEndsElapsedMs = 0L,
                dictationStartedElapsedMs = SystemClock.elapsedRealtime()
            )
        }
        sendControlAsync(Protocol.CMD_TRIGGER_START)
        updateNotification()
    }

    private fun handleTriggerStop() {
        if (!isRunning || !_uiState.value.isConnected) return
        if (!_uiState.value.isDictating) return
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
            if (stopGeneration.get() == gen && isRunning && _uiState.value.isConnected && _uiState.value.isDictating) {
                finishDictationNow(stopCmd)
            }
        }
        pendingStopRunnable = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun finishDictationNow(stopCmd: String) {
        _uiState.update {
            it.copy(
                isDictating = false,
                isFinishing = false,
                finishingEndsElapsedMs = 0L,
                dictationStartedElapsedMs = 0L
            )
        }
        sendControlAsync(stopCmd)
        updateNotification()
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
        isMuted = false
        cancelPendingStop()
        acquireLocks()
        _audioMeter.value = AudioMeterFrame.SILENT
        _whisperTelemetry.value = WhisperTelemetry.IDLE
        _uiState.update {
            it.copy(
                status = ServiceConnectionStatus.SEARCHING,
                hostName = "",
                isMuted = false,
                isDictating = false,
                isFinishing = false,
                finishingEndsElapsedMs = 0L,
                whisperMode = currentWhisper,
                dictationStartedElapsedMs = 0L,
                errorMessage = null
            )
        }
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
        } else {
            cancelPendingStop()
        }

        _uiState.update {
            it.copy(
                status = nextStatus,
                hostName = snapshot.hostName,
                isDictating = if (snapshot.connected) it.isDictating else false,
                isFinishing = if (snapshot.connected) it.isFinishing else false,
                finishingEndsElapsedMs = if (snapshot.connected) it.finishingEndsElapsedMs else 0L,
                dictationStartedElapsedMs = if (snapshot.connected) it.dictationStartedElapsedMs else 0L,
                errorMessage = snapshot.errorMessage
            )
        }

        if (snapshot.connected && !isMuted) {
            if (!audioEngine.isCapturing) {
                audioEngine.start(prefs.audioSource)
            }
        } else {
            _audioMeter.value = AudioMeterFrame.SILENT
            _whisperTelemetry.value = WhisperTelemetry.IDLE
            if (audioEngine.isCapturing) {
                audioEngine.stop()
            }
        }

        updateNotification()
    }

    private fun setMuted(muted: Boolean) {
        isMuted = muted
        if (muted) {
            cancelPendingStop()
            audioEngine.stop()
            _audioMeter.value = AudioMeterFrame.SILENT
            _whisperTelemetry.value = WhisperTelemetry.IDLE
            sendControlAsync(Protocol.CMD_MUTE)
        } else {
            sendControlAsync(Protocol.CMD_UNMUTE)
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
                dictationStartedElapsedMs = if (muted) 0L else it.dictationStartedElapsedMs
            )
        }
        updateNotification()
    }

    private fun sendControlAsync(cmd: String) {
        Thread({
            transportManager.sendControl(cmd)
        }, "phone-mic-ctrl").start()
    }

    private fun stopStreamingAndSelf() {
        isRunning = false
        isMuted = false
        cancelPendingStop()
        audioEngine.stop()
        transportManager.stop()
        releaseLocks()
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
            state.isFinishing && state.isConnected -> getString(R.string.notif_finishing)
            state.isDictating && state.isConnected -> getString(R.string.notif_dictating)
            state.status == ServiceConnectionStatus.CONNECTED_USB -> getString(R.string.notif_streaming_usb)
            state.status == ServiceConnectionStatus.CONNECTED_WIFI -> getString(R.string.notif_streaming_wifi)
            else -> getString(R.string.notif_searching)
        }
        val title = if (state.whisperMode && state.isConnected && !state.isMuted) {
            "$baseTitle · Whisper"
        } else {
            baseTitle
        }

        val subtitle = when {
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

    private fun updateNotification() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(_uiState.value))
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (wakeLock == null) {
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneMicHandy::AudioStream")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire WakeLock", e)
        }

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
        cancelPendingStop()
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
                dictationStartedElapsedMs = 0L
            )
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "MicStreamService"
        private const val NOTIFICATION_ID = 1001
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
    }
}
