package com.phonemic.handy.prefs

import android.content.Context
import android.media.MediaRecorder
import com.phonemic.handy.audio.WhisperConfig
import com.phonemic.handy.audio.WhisperPreset
import com.phonemic.handy.ui.ThemePalettes

enum class AudioSourceOption(val key: String, val androidSource: Int) {
    VOICE_RECOGNITION("voice_recognition", MediaRecorder.AudioSource.VOICE_RECOGNITION),
    VOICE_COMMUNICATION("voice_communication", MediaRecorder.AudioSource.VOICE_COMMUNICATION),
    UNPROCESSED("unprocessed", MediaRecorder.AudioSource.UNPROCESSED);

    companion object {
        fun fromKey(key: String?): AudioSourceOption {
            return entries.firstOrNull { it.key == key } ?: VOICE_RECOGNITION
        }
    }
}

enum class DictationMode(val key: String) {
    TAP_TO_TOGGLE("tap"),
    HOLD_TO_TALK("hold");

    companion object {
        fun fromKey(key: String?): DictationMode {
            return entries.firstOrNull { it.key == key } ?: TAP_TO_TOGGLE
        }
    }
}

class AppPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var audioSource: AudioSourceOption
        get() = AudioSourceOption.fromKey(prefs.getString(KEY_AUDIO_SOURCE, null))
        set(value) = prefs.edit().putString(KEY_AUDIO_SOURCE, value.key).apply()

    var pin: String
        get() = prefs.getString(KEY_PIN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PIN, value.trim()).apply()

    var manualHostIp: String
        get() = prefs.getString(KEY_MANUAL_IP, "") ?: ""
        set(value) = prefs.edit().putString(KEY_MANUAL_IP, value.trim()).apply()

    var keepScreenAwake: Boolean
        get() = prefs.getBoolean(KEY_KEEP_SCREEN_AWAKE, false)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_SCREEN_AWAKE, value).apply()

    var dictationMode: DictationMode
        get() = DictationMode.fromKey(prefs.getString(KEY_DICTATION_MODE, null))
        set(value) = prefs.edit().putString(KEY_DICTATION_MODE, value.key).apply()

    /** Extra tail recording time (ms) after releasing Hold-to-Talk or tapping Stop (0..3000 ms). */
    var stopDelayMs: Int
        get() = prefs.getInt(KEY_STOP_DELAY_MS, DEFAULT_STOP_DELAY_MS).coerceIn(0, MAX_STOP_DELAY_MS)
        set(value) = prefs.edit().putInt(KEY_STOP_DELAY_MS, value.coerceIn(0, MAX_STOP_DELAY_MS)).apply()

    var dismissedAdbTimeoutTip: Boolean
        get() = prefs.getBoolean(KEY_DISMISSED_ADB_TIMEOUT_TIP, false)
        set(value) = prefs.edit().putBoolean(KEY_DISMISSED_ADB_TIMEOUT_TIP, value).apply()

    var hasCompletedSetup: Boolean
        get() = prefs.getBoolean(KEY_HAS_COMPLETED_SETUP, false)
        set(value) = prefs.edit().putBoolean(KEY_HAS_COMPLETED_SETUP, value).apply()

    var autoConnect: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CONNECT, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CONNECT, value).apply()

    /** Default false: disconnects & stops foreground service when leaving the app for 0% background drain. */
    var runInBackground: Boolean
        get() = prefs.getBoolean(KEY_RUN_IN_BACKGROUND, false)
        set(value) = prefs.edit().putBoolean(KEY_RUN_IN_BACKGROUND, value).apply()

    /** Cached last-connected LAN PC IP for instant (~30 ms) Wi-Fi reconnect on app return. */
    var lastKnownPcIp: String
        get() = prefs.getString(KEY_LAST_PC_IP, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_PC_IP, value.trim()).apply()

    var lastKnownPcPort: Int
        get() = prefs.getInt(KEY_LAST_PC_PORT, com.phonemic.handy.protocol.Protocol.DEFAULT_TCP_PORT)
        set(value) = prefs.edit().putInt(KEY_LAST_PC_PORT, value).apply()

    var themeId: String
        get() = prefs.getString(KEY_THEME_ID, ThemePalettes.AURORA.id) ?: ThemePalettes.AURORA.id
        set(value) = prefs.edit().putString(KEY_THEME_ID, value).apply()

    var whisperMode: Boolean
        get() = prefs.getBoolean(KEY_WHISPER_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_WHISPER_MODE, value).apply()

    var whisperConfig: WhisperConfig
        get() {
            val defaults = WhisperPreset.BALANCED.config
            return WhisperConfig(
                presetId = prefs.getString(KEY_WHISPER_PRESET, defaults.presetId) ?: defaults.presetId,
                gainDb = prefs.getFloat(KEY_WHISPER_GAIN_DB, defaults.gainDb).coerceIn(6f, 26f),
                upwardCompression = prefs.getFloat(KEY_WHISPER_UPWARD_COMP, defaults.upwardCompression).coerceIn(0f, 1f),
                formantBoostDb = prefs.getFloat(KEY_WHISPER_FORMANT_DB, defaults.formantBoostDb).coerceIn(0f, 9f),
                clarityAirDb = prefs.getFloat(KEY_WHISPER_CLARITY_DB, defaults.clarityAirDb).coerceIn(0f, 8f),
                highPassHz = prefs.getFloat(KEY_WHISPER_HPF_HZ, defaults.highPassHz).coerceIn(80f, 300f),
                noiseGateDb = prefs.getFloat(KEY_WHISPER_GATE_DB, defaults.noiseGateDb).coerceIn(-65f, -30f),
                softLimiter = prefs.getBoolean(KEY_WHISPER_LIMITER, defaults.softLimiter),
                bypassAndroidNs = prefs.getBoolean(KEY_WHISPER_BYPASS_NS, defaults.bypassAndroidNs)
            )
        }
        set(value) {
            prefs.edit()
                .putString(KEY_WHISPER_PRESET, value.presetId)
                .putFloat(KEY_WHISPER_GAIN_DB, value.gainDb)
                .putFloat(KEY_WHISPER_UPWARD_COMP, value.upwardCompression)
                .putFloat(KEY_WHISPER_FORMANT_DB, value.formantBoostDb)
                .putFloat(KEY_WHISPER_CLARITY_DB, value.clarityAirDb)
                .putFloat(KEY_WHISPER_HPF_HZ, value.highPassHz)
                .putFloat(KEY_WHISPER_GATE_DB, value.noiseGateDb)
                .putBoolean(KEY_WHISPER_LIMITER, value.softLimiter)
                .putBoolean(KEY_WHISPER_BYPASS_NS, value.bypassAndroidNs)
                .apply()
        }

    companion object {
        const val DEFAULT_STOP_DELAY_MS = 1000
        const val MAX_STOP_DELAY_MS = 3000

        private const val PREFS_NAME = "phone_mic_prefs"
        private const val KEY_AUDIO_SOURCE = "audio_source"
        private const val KEY_PIN = "pin"
        private const val KEY_MANUAL_IP = "manual_ip"
        private const val KEY_KEEP_SCREEN_AWAKE = "keep_screen_awake"
        private const val KEY_DICTATION_MODE = "dictation_mode"
        private const val KEY_STOP_DELAY_MS = "stop_delay_ms"
        private const val KEY_DISMISSED_ADB_TIMEOUT_TIP = "dismissed_adb_timeout_tip"
        private const val KEY_HAS_COMPLETED_SETUP = "has_completed_setup"
        private const val KEY_AUTO_CONNECT = "auto_connect"
        private const val KEY_RUN_IN_BACKGROUND = "run_in_background"
        private const val KEY_LAST_PC_IP = "last_pc_ip"
        private const val KEY_LAST_PC_PORT = "last_pc_port"
        private const val KEY_THEME_ID = "theme_id"
        private const val KEY_WHISPER_MODE = "whisper_mode"
        private const val KEY_WHISPER_PRESET = "whisper_preset"
        private const val KEY_WHISPER_GAIN_DB = "whisper_gain_db"
        private const val KEY_WHISPER_UPWARD_COMP = "whisper_upward_comp"
        private const val KEY_WHISPER_FORMANT_DB = "whisper_formant_db"
        private const val KEY_WHISPER_CLARITY_DB = "whisper_clarity_db"
        private const val KEY_WHISPER_HPF_HZ = "whisper_hpf_hz"
        private const val KEY_WHISPER_GATE_DB = "whisper_gate_db"
        private const val KEY_WHISPER_LIMITER = "whisper_limiter"
        private const val KEY_WHISPER_BYPASS_NS = "whisper_bypass_ns"
    }
}
