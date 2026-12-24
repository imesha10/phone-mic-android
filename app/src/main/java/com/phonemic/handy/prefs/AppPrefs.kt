package com.phonemic.handy.prefs

import android.content.Context
import android.media.MediaRecorder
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

    var dismissedAdbTimeoutTip: Boolean
        get() = prefs.getBoolean(KEY_DISMISSED_ADB_TIMEOUT_TIP, false)
        set(value) = prefs.edit().putBoolean(KEY_DISMISSED_ADB_TIMEOUT_TIP, value).apply()

    var hasCompletedSetup: Boolean
        get() = prefs.getBoolean(KEY_HAS_COMPLETED_SETUP, false)
        set(value) = prefs.edit().putBoolean(KEY_HAS_COMPLETED_SETUP, value).apply()

    var autoConnect: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CONNECT, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CONNECT, value).apply()

    var themeId: String
        get() = prefs.getString(KEY_THEME_ID, ThemePalettes.AURORA.id) ?: ThemePalettes.AURORA.id
        set(value) = prefs.edit().putString(KEY_THEME_ID, value).apply()

    var whisperMode: Boolean
        get() = prefs.getBoolean(KEY_WHISPER_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_WHISPER_MODE, value).apply()

    companion object {
        private const val PREFS_NAME = "phone_mic_prefs"
        private const val KEY_AUDIO_SOURCE = "audio_source"
        private const val KEY_PIN = "pin"
        private const val KEY_MANUAL_IP = "manual_ip"
        private const val KEY_KEEP_SCREEN_AWAKE = "keep_screen_awake"
        private const val KEY_DICTATION_MODE = "dictation_mode"
        private const val KEY_DISMISSED_ADB_TIMEOUT_TIP = "dismissed_adb_timeout_tip"
        private const val KEY_HAS_COMPLETED_SETUP = "has_completed_setup"
        private const val KEY_AUTO_CONNECT = "auto_connect"
        private const val KEY_THEME_ID = "theme_id"
        private const val KEY_WHISPER_MODE = "whisper_mode"
    }
}
