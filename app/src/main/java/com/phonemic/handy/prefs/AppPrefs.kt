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

/**
 * Ergonomic vertical placement presets for the Hero Dictate Orb, defined as the
 * target center height of the orb from the physical bottom edge of the display.
 *
 * Calibrated for Samsung Galaxy S23 (6.1", 146.3 mm tall, 19.5:9) and modern
 * one-handed Android phones:
 * - LOW (~20.5%): Classic v1.5.0 bottom-edge placement.
 * - MID (~27.5%): Mild lift just above the ultrasonic fingerprint zone.
 * - OPTIMAL (~34.5%): Default — natural zero-curl one-handed thumb resting arc.
 * - HIGH (~41.5%): Lower-center screen (Hoober center-accuracy zone) for larger hands / higher grip.
 */
enum class OrbPositionOption(val key: String, val centerHeightFraction: Float) {
    LOW("low", 0.205f),
    MID("mid", 0.275f),
    OPTIMAL("optimal", 0.345f),
    HIGH("high", 0.415f);

    companion object {
        fun fromKey(key: String?): OrbPositionOption {
            return entries.firstOrNull { it.key == key } ?: OPTIMAL
        }
    }
}

/**
 * Selectable sizes for the Hero Dictate Orb.
 * JUMBO (204 dp) is the default — wide forgiving thumb target calibrated for Galaxy S23.
 * All four sizes remain selectable in Settings.
 */
enum class OrbSizeOption(
    val key: String,
    val orbDiameterDp: Float,
    val iconSizeDp: Float,
    val haloSizeDp: Float,
    val whisperBottomMarginDp: Float,
    val hintTopMarginDp: Float
) {
    COMPACT("default", 114f, 46f, 224f, -8f, -20f),
    LARGE("large", 142f, 56f, 248f, -8f, -18f),
    XL("xl", 172f, 66f, 268f, -6f, -16f),
    JUMBO("jumbo", 204f, 76f, 288f, -4f, -14f);

    /** Intrinsic height of the Classic stacked bottom zone (Whisper pill 40dp + margin + halo). */
    val bottomStageIntrinsicHeightDp: Float
        get() = 40f + whisperBottomMarginDp + haloSizeDp

    /** Intrinsic height of the orb + overlapping hint group alone (when Whisper pill is docked separately). */
    val orbGroupHeightDp: Float
        get() = haloSizeDp

    /** Distance from bottom of the orb group's inner content to the center of the orb. */
    val orbCenterFromBottomStageEndDp: Float
        get() = haloSizeDp * 0.5f

    companion object {
        fun fromKey(key: String?): OrbSizeOption {
            return when (key) {
                "default", "compact" -> COMPACT
                "large" -> LARGE
                "xl" -> XL
                "jumbo" -> JUMBO
                else -> JUMBO
            }
        }
    }
}

/**
 * Studio screen layout modes.
 * CLASSIC stays the default so users can opt in and compare the new unshrinking-waveform
 * layouts manually from Settings.
 */
enum class StudioLayoutOption(val key: String) {
    CLASSIC("classic"),
    FULL_WAVE("full_wave"),
    HIGH_WAVE("high_wave"),
    HORIZON("horizon");

    companion object {
        fun fromKey(key: String?): StudioLayoutOption {
            return entries.firstOrNull { it.key == key } ?: CLASSIC
        }
    }
}

enum class WhisperDockMode {
    ABOVE_ORB,
    BOTTOM_DOCK,
    BELOW_HEADER
}

data class OrbPlacementMetrics(
    val bottomPaddingPx: Int,
    val waveformHeightPx: Int,
    val orbDiameterPx: Int,
    val iconSizePx: Int,
    val haloSizePx: Int,
    val whisperBottomMarginPx: Int,
    val hintTopMarginPx: Int,
    val whisperDockMode: WhisperDockMode,
    val waveOrbSpread: Float
)

object OrbPlacementCalculator {
    private const val MIN_BOTTOM_PADDING_DP = 16f
    private const val CLASSIC_LOW_PADDING_DP = 24f
    private const val CENTER_STAGE_CHROME_DP = 76f // Title + subtitle + margins around waveform
    private const val MIN_WAVEFORM_HEIGHT_DP = 96f
    private const val MAX_WAVEFORM_HEIGHT_DP = 244f
    private const val FULL_WAVE_MIN_HEIGHT_DP = 250f
    private const val FULL_WAVE_MAX_HEIGHT_DP = 356f
    private const val HIGH_WAVE_TARGET_HEIGHT_DP = 244f
    private const val HORIZON_WAVE_TARGET_HEIGHT_DP = 280f
    private const val WHISPER_BOTTOM_DOCK_THRESHOLD_DP = 70f

    fun compute(
        option: OrbPositionOption,
        sizeOption: OrbSizeOption = OrbSizeOption.JUMBO,
        layoutOption: StudioLayoutOption = StudioLayoutOption.CLASSIC,
        contentHeightPx: Int,
        contentWidthPx: Int = 0,
        topInsetPx: Int,
        bottomInsetPx: Int,
        topBarHeightPx: Int,
        density: Float
    ): OrbPlacementMetrics {
        val safeDensity = density.coerceAtLeast(0.5f)
        val minPadPx = (MIN_BOTTOM_PADDING_DP * safeDensity).toInt()
        val classicPadPx = (CLASSIC_LOW_PADDING_DP * safeDensity).toInt()
        val orbOffsetPx = sizeOption.orbCenterFromBottomStageEndDp * safeDensity
        val centerChromePx = (CENTER_STAGE_CHROME_DP * safeDensity).toInt()
        val minWavePx = (MIN_WAVEFORM_HEIGHT_DP * safeDensity).toInt()
        val maxWavePx = (MAX_WAVEFORM_HEIGHT_DP * safeDensity).toInt()
        val orbDiameterPx = (sizeOption.orbDiameterDp * safeDensity).toInt()

        val totalScreenHeightPx = (contentHeightPx + topInsetPx + bottomInsetPx).coerceAtLeast(contentHeightPx)
        val availableBelowTopBarPx = (contentHeightPx - topBarHeightPx).coerceAtLeast(0)

        val desiredPadPx = if (option == OrbPositionOption.LOW) {
            classicPadPx
        } else {
            val targetOrbCenterFromPhysicalBottomPx = totalScreenHeightPx * option.centerHeightFraction
            (targetOrbCenterFromPhysicalBottomPx - bottomInsetPx - orbOffsetPx).toInt()
        }

        val maxSafePadPx = when (layoutOption) {
            StudioLayoutOption.CLASSIC -> {
                val bottomIntrinsicPx = (sizeOption.bottomStageIntrinsicHeightDp * safeDensity).toInt()
                (availableBelowTopBarPx - bottomIntrinsicPx - centerChromePx - minWavePx)
                    .coerceAtLeast(minPadPx)
            }
            StudioLayoutOption.FULL_WAVE,
            StudioLayoutOption.HIGH_WAVE,
            StudioLayoutOption.HORIZON -> {
                // Non-stacked z-layered layouts only need clean room below the top status header.
                val orbGroupPx = (sizeOption.orbGroupHeightDp * safeDensity).toInt()
                (availableBelowTopBarPx - orbGroupPx - centerChromePx)
                    .coerceAtLeast(minPadPx)
            }
        }

        val bottomPaddingPx = desiredPadPx.coerceIn(minPadPx, maxSafePadPx)

        val waveformHeightPx = when (layoutOption) {
            StudioLayoutOption.CLASSIC -> {
                val bottomIntrinsicPx = (sizeOption.bottomStageIntrinsicHeightDp * safeDensity).toInt()
                val remainingForCenterStagePx = (availableBelowTopBarPx - bottomIntrinsicPx - bottomPaddingPx)
                    .coerceAtLeast(0)
                (remainingForCenterStagePx - centerChromePx).coerceIn(minWavePx, maxWavePx)
            }
            StudioLayoutOption.FULL_WAVE -> {
                // Huge unshrinking waveform spanning ~44% of usable height, completely independent of orb height!
                val target = (availableBelowTopBarPx * 0.48f).toInt()
                val upperCap = (availableBelowTopBarPx - centerChromePx).coerceAtLeast(minWavePx)
                target.coerceIn(
                    (FULL_WAVE_MIN_HEIGHT_DP * safeDensity).toInt().coerceAtMost(upperCap),
                    (FULL_WAVE_MAX_HEIGHT_DP * safeDensity).toInt().coerceAtMost(upperCap)
                )
            }
            StudioLayoutOption.HIGH_WAVE -> {
                // Locked generous full-size upper waveform (244 dp) — never shrinks when orb moves up!
                val upperCap = (availableBelowTopBarPx - centerChromePx).coerceAtLeast(minWavePx)
                (HIGH_WAVE_TARGET_HEIGHT_DP * safeDensity).toInt().coerceAtMost(upperCap)
            }
            StudioLayoutOption.HORIZON -> {
                // Full-size 280 dp horizontal wave vertically locked behind the orb's centerline!
                val upperCap = (availableBelowTopBarPx * 0.55f).toInt().coerceAtLeast(minWavePx)
                (HORIZON_WAVE_TARGET_HEIGHT_DP * safeDensity).toInt().coerceAtMost(upperCap)
            }
        }

        val whisperDockMode = when (layoutOption) {
            StudioLayoutOption.CLASSIC -> WhisperDockMode.ABOVE_ORB
            StudioLayoutOption.FULL_WAVE,
            StudioLayoutOption.HIGH_WAVE,
            StudioLayoutOption.HORIZON -> {
                if (bottomPaddingPx >= (WHISPER_BOTTOM_DOCK_THRESHOLD_DP * safeDensity).toInt()) {
                    WhisperDockMode.BOTTOM_DOCK
                } else {
                    WhisperDockMode.BELOW_HEADER
                }
            }
        }

        val safeWidthPx = if (contentWidthPx > 0) contentWidthPx else (360f * safeDensity).toInt()
        val orbWidthRatio = (orbDiameterPx.toFloat() / safeWidthPx.toFloat()).coerceIn(0.25f, 0.72f)
        val waveOrbSpread = when (layoutOption) {
            StudioLayoutOption.HORIZON -> orbWidthRatio
            StudioLayoutOption.FULL_WAVE -> (orbWidthRatio * 0.45f).coerceIn(0f, 0.35f)
            StudioLayoutOption.CLASSIC, StudioLayoutOption.HIGH_WAVE -> 0f
        }

        return OrbPlacementMetrics(
            bottomPaddingPx = bottomPaddingPx,
            waveformHeightPx = waveformHeightPx,
            orbDiameterPx = orbDiameterPx,
            iconSizePx = (sizeOption.iconSizeDp * safeDensity).toInt(),
            haloSizePx = (sizeOption.haloSizeDp * safeDensity).toInt(),
            whisperBottomMarginPx = (sizeOption.whisperBottomMarginDp * safeDensity).toInt(),
            hintTopMarginPx = (sizeOption.hintTopMarginDp * safeDensity).toInt(),
            whisperDockMode = whisperDockMode,
            waveOrbSpread = waveOrbSpread
        )
    }
}

class AppPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Kept in its own file so `data_extraction_rules.xml` can leave it out of cloud backups. */
    private val secretPrefs =
        context.applicationContext.getSharedPreferences(SECRET_PREFS_NAME, Context.MODE_PRIVATE)

    init {
        // Move a PIN saved by v1.8.0 or earlier out of the backed-up settings file.
        prefs.getString(KEY_PIN, null)?.let { legacyPin ->
            secretPrefs.edit().putString(KEY_PIN, legacyPin).apply()
            prefs.edit().remove(KEY_PIN).apply()
        }
    }

    var audioSource: AudioSourceOption
        get() = AudioSourceOption.fromKey(prefs.getString(KEY_AUDIO_SOURCE, null))
        set(value) = prefs.edit().putString(KEY_AUDIO_SOURCE, value.key).apply()

    var pin: String
        get() = secretPrefs.getString(KEY_PIN, "") ?: ""
        set(value) = secretPrefs.edit().putString(KEY_PIN, value.trim()).apply()

    var manualHostIp: String
        get() = prefs.getString(KEY_MANUAL_IP, "") ?: ""
        set(value) = prefs.edit().putString(KEY_MANUAL_IP, value.trim()).apply()

    var keepScreenAwake: Boolean
        get() = prefs.getBoolean(KEY_KEEP_SCREEN_AWAKE, false)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_SCREEN_AWAKE, value).apply()

    var dictationMode: DictationMode
        get() = DictationMode.fromKey(prefs.getString(KEY_DICTATION_MODE, null))
        set(value) = prefs.edit().putString(KEY_DICTATION_MODE, value.key).apply()

    var orbPosition: OrbPositionOption
        get() = OrbPositionOption.fromKey(prefs.getString(KEY_ORB_POSITION, null))
        set(value) = prefs.edit().putString(KEY_ORB_POSITION, value.key).apply()

    var orbSize: OrbSizeOption
        get() = OrbSizeOption.fromKey(prefs.getString(KEY_ORB_SIZE, null))
        set(value) = prefs.edit().putString(KEY_ORB_SIZE, value.key).apply()

    var studioLayout: StudioLayoutOption
        get() = StudioLayoutOption.fromKey(prefs.getString(KEY_STUDIO_LAYOUT, null))
        set(value) = prefs.edit().putString(KEY_STUDIO_LAYOUT, value.key).apply()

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

    /** Remembered so leaving the app and coming back never silently turns the mic on again. */
    var micMuted: Boolean
        get() = prefs.getBoolean(KEY_MIC_MUTED, false)
        set(value) = prefs.edit().putBoolean(KEY_MIC_MUTED, value).apply()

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
        private const val SECRET_PREFS_NAME = "phone_mic_secrets"
        private const val KEY_AUDIO_SOURCE = "audio_source"
        private const val KEY_PIN = "pin"
        private const val KEY_MANUAL_IP = "manual_ip"
        private const val KEY_KEEP_SCREEN_AWAKE = "keep_screen_awake"
        private const val KEY_DICTATION_MODE = "dictation_mode"
        private const val KEY_ORB_POSITION = "orb_position"
        private const val KEY_ORB_SIZE = "orb_size"
        private const val KEY_STUDIO_LAYOUT = "studio_layout"
        private const val KEY_STOP_DELAY_MS = "stop_delay_ms"
        private const val KEY_DISMISSED_ADB_TIMEOUT_TIP = "dismissed_adb_timeout_tip"
        private const val KEY_HAS_COMPLETED_SETUP = "has_completed_setup"
        private const val KEY_AUTO_CONNECT = "auto_connect"
        private const val KEY_RUN_IN_BACKGROUND = "run_in_background"
        private const val KEY_LAST_PC_IP = "last_pc_ip"
        private const val KEY_LAST_PC_PORT = "last_pc_port"
        private const val KEY_MIC_MUTED = "mic_muted"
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
