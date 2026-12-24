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
import android.os.IBinder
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
        prefs = AppPrefs(this)
        val deviceName = TransportManager.resolveFriendlyDeviceName(this)
        val initialWhisper = prefs.whisperMode
        _uiState.update { it.copy(deviceName = deviceName, whisperMode = initialWhisper) }

        audioEngine = AudioCaptureEngine(
            onAudioFrame = { bytes, length, meter ->
                if (!isMuted) {
                    transportManager.sendAudioPcm(bytes, length)
                    _audioMeter.value = meter
                }
            },
            onError = { message ->
                Log.e(TAG, "Audio capture error: $message")
                _audioMeter.value = AudioMeterFrame.SILENT
                _uiState.update { it.copy(errorMessage = message) }
            }
        ).apply {
            setWhisperMode(initialWhisper)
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
                val nextWhisper = !prefs.whisperMode
                prefs.whisperMode = nextWhisper
                audioEngine.setWhisperMode(nextWhisper)
                _uiState.update { it.copy(whisperMode = nextWhisper) }
                // If user selected VOICE_COMMUNICATION, restart AudioRecord so Whisper Mode bypasses its noise gate.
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
            ACTION_TRIGGER_TOGGLE -> {
                if (isRunning && _uiState.value.isConnected) {
                    if (isMuted) {
                        setMuted(false)
                    }
                    val nowDictating = !_uiState.value.isDictating
                    _uiState.update {
                        it.copy(
                            isDictating = nowDictating,
                            dictationStartedElapsedMs = if (nowDictating) SystemClock.elapsedRealtime() else 0L
                        )
                    }
                    sendControlAsync(Protocol.CMD_TRIGGER_TOGGLE)
                    updateNotification()
                }
            }
            ACTION_TRIGGER_START -> {
                if (isRunning && _uiState.value.isConnected) {
                    if (isMuted) {
                        setMuted(false)
                    }
                    _uiState.update {
                        it.copy(
                            isDictating = true,
                            dictationStartedElapsedMs = SystemClock.elapsedRealtime()
                        )
                    }
                    sendControlAsync(Protocol.CMD_TRIGGER_START)
                    updateNotification()
                }
            }
            ACTION_TRIGGER_STOP -> {
                if (isRunning && _uiState.value.isConnected) {
                    _uiState.update {
                        it.copy(isDictating = false, dictationStartedElapsedMs = 0L)
                    }
                    sendControlAsync(Protocol.CMD_TRIGGER_STOP)
                    updateNotification()
                }
            }
            ACTION_SETTINGS_UPDATED -> {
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
        audioEngine.setWhisperMode(currentWhisper)
        if (isRunning) {
            _uiState.update { it.copy(whisperMode = currentWhisper) }
            updateNotification()
            return
        }
        isRunning = true
        isMuted = false
        acquireLocks()
        _audioMeter.value = AudioMeterFrame.SILENT
        _uiState.update {
            it.copy(
                status = ServiceConnectionStatus.SEARCHING,
                hostName = "",
                isMuted = false,
                isDictating = false,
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
        }

        _uiState.update {
            it.copy(
                status = nextStatus,
                hostName = snapshot.hostName,
                isDictating = if (snapshot.connected) it.isDictating else false,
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
            if (audioEngine.isCapturing) {
                audioEngine.stop()
            }
        }

        updateNotification()
    }

    private fun setMuted(muted: Boolean) {
        isMuted = muted
        if (muted) {
            audioEngine.stop()
            _audioMeter.value = AudioMeterFrame.SILENT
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
        audioEngine.stop()
        transportManager.stop()
        releaseLocks()
        _audioMeter.value = AudioMeterFrame.SILENT
        _uiState.update {
            it.copy(
                status = ServiceConnectionStatus.DISCONNECTED,
                hostName = "",
                isMuted = false,
                isDictating = false,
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
        isRunning = false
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
        _uiState.update {
            it.copy(
                status = ServiceConnectionStatus.DISCONNECTED,
                hostName = "",
                isMuted = false,
                isDictating = false,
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
        const val ACTION_TRIGGER_TOGGLE = "com.phonemic.handy.action.TRIGGER_TOGGLE"
        const val ACTION_TRIGGER_START = "com.phonemic.handy.action.TRIGGER_START"
        const val ACTION_TRIGGER_STOP = "com.phonemic.handy.action.TRIGGER_STOP"
        const val ACTION_SETTINGS_UPDATED = "com.phonemic.handy.action.SETTINGS_UPDATED"

        private val _uiState = MutableStateFlow(ServiceUiState())
        val uiState: StateFlow<ServiceUiState> = _uiState.asStateFlow()

        private val _audioMeter = MutableStateFlow(AudioMeterFrame.SILENT)
        val audioMeter: StateFlow<AudioMeterFrame> = _audioMeter.asStateFlow()
    }
}
