package com.phonemic.handy.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.phonemic.handy.R
import com.phonemic.handy.audio.AudioCaptureEngine
import com.phonemic.handy.audio.WhisperConfig
import com.phonemic.handy.audio.WhisperPreset
import com.phonemic.handy.audio.WhisperTelemetry
import com.phonemic.handy.databinding.BottomSheetWhisperBinding
import com.phonemic.handy.prefs.AppPrefs
import com.phonemic.handy.service.MicStreamService
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Dedicated Whisper Mode Tuning Lab with a live Raw-vs-Enhanced scrolling test waveform.
 *
 * When connected to Handy, taps directly into live `MicStreamService` telemetry so every
 * slider tweak takes effect immediately on the active stream. When disconnected, spins up
 * a local preview `AudioCaptureEngine` (released cleanly on dismiss) so users can whisper
 * and tune settings anytime.
 */
class WhisperSettingsBottomSheet : BottomSheetDialogFragment() {

    interface Host {
        fun onWhisperModeToggledFromLab(enabled: Boolean)
        fun onWhisperConfigUpdatedFromLab(config: WhisperConfig)
    }

    private var _binding: BottomSheetWhisperBinding? = null
    private val binding get() = _binding!!
    private lateinit var prefs: AppPrefs

    private var currentConfig: WhisperConfig = WhisperPreset.BALANCED.config
    private var suppressSliderCallbacks = false
    private var liveTestEnabled = true
    private var localPreviewEngine: AudioCaptureEngine? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetWhisperBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onStart() {
        super.onStart()
        val sheet = (dialog as? BottomSheetDialog)
            ?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
        if (sheet != null) {
            BottomSheetBehavior.from(sheet).apply {
                state = BottomSheetBehavior.STATE_EXPANDED
                skipCollapsed = true
            }
        }
        // Request continuous pre/post telemetry from MicStreamService while this sheet is visible.
        MicStreamService.setLabTelemetryActive(true)
    }

    override fun onStop() {
        // Leaving the app doesn't destroy this sheet, so release the test mic here. Collecting
        // uiState again in STARTED brings it back when the user returns.
        stopLocalPreview()
        MicStreamService.setLabTelemetryActive(false)
        super.onStop()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        prefs = AppPrefs(requireContext())
        currentConfig = prefs.whisperConfig
        val palette = ThemePalettes.byId(prefs.themeId)
        val host = activity as? Host

        binding.whisperCompareWaveform.setAccentColors(palette.whisperAccent, palette.waveReadyStart)

        // Master Whisper switch
        val activeState = MicStreamService.uiState.value
        val initialWhisperOn = if (activeState.isActive) activeState.whisperMode else prefs.whisperMode
        binding.switchLabWhisperMaster.isChecked = initialWhisperOn
        binding.switchLabWhisperMaster.setOnCheckedChangeListener { _, isChecked ->
            host?.onWhisperModeToggledFromLab(isChecked)
        }

        // Live Test Mic toggle button
        binding.btnLabTestMic.setOnClickListener {
            liveTestEnabled = !liveTestEnabled
            syncLiveMonitorSource()
            updateTestButtonLabel()
        }
        updateTestButtonLabel()

        // Presets
        binding.chipPresetBalanced.setOnClickListener { applyPreset(WhisperPreset.BALANCED, host) }
        binding.chipPresetUltraQuiet.setOnClickListener { applyPreset(WhisperPreset.ULTRA_QUIET, host) }
        binding.chipPresetCloseMic.setOnClickListener { applyPreset(WhisperPreset.CLOSE_MIC, host) }
        binding.chipPresetNatural.setOnClickListener { applyPreset(WhisperPreset.NATURAL, host) }

        // Sliders
        binding.sliderGainDb.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || suppressSliderCallbacks) return@addOnChangeListener
            updateConfig(currentConfig.copy(presetId = WhisperPreset.CUSTOM_ID, gainDb = value), host)
        }
        binding.sliderUpwardComp.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || suppressSliderCallbacks) return@addOnChangeListener
            updateConfig(currentConfig.copy(presetId = WhisperPreset.CUSTOM_ID, upwardCompression = value / 100f), host)
        }
        binding.sliderNoiseGate.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || suppressSliderCallbacks) return@addOnChangeListener
            updateConfig(currentConfig.copy(presetId = WhisperPreset.CUSTOM_ID, noiseGateDb = value), host)
        }
        binding.sliderFormantDb.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || suppressSliderCallbacks) return@addOnChangeListener
            updateConfig(currentConfig.copy(presetId = WhisperPreset.CUSTOM_ID, formantBoostDb = value), host)
        }
        binding.sliderClarityDb.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || suppressSliderCallbacks) return@addOnChangeListener
            updateConfig(currentConfig.copy(presetId = WhisperPreset.CUSTOM_ID, clarityAirDb = value), host)
        }
        binding.sliderHighPassHz.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || suppressSliderCallbacks) return@addOnChangeListener
            updateConfig(currentConfig.copy(presetId = WhisperPreset.CUSTOM_ID, highPassHz = value), host)
        }

        // Protection switches
        binding.switchSoftLimiter.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSliderCallbacks) return@setOnCheckedChangeListener
            updateConfig(currentConfig.copy(presetId = WhisperPreset.CUSTOM_ID, softLimiter = isChecked), host)
        }
        binding.switchBypassAndroidNs.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSliderCallbacks) return@setOnCheckedChangeListener
            updateConfig(currentConfig.copy(presetId = WhisperPreset.CUSTOM_ID, bypassAndroidNs = isChecked), host)
        }

        binding.btnWhisperReset.setOnClickListener {
            applyPreset(WhisperPreset.BALANCED, host)
        }

        bindConfigToUi(currentConfig)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    MicStreamService.uiState.collect { state ->
                        if (state.isActive && binding.switchLabWhisperMaster.isChecked != state.whisperMode) {
                            binding.switchLabWhisperMaster.isChecked = state.whisperMode
                        }
                        syncLiveMonitorSource()
                    }
                }
                launch {
                    MicStreamService.whisperTelemetry.collect { telemetry ->
                        val serviceCapturing = MicStreamService.uiState.value.let { it.isConnected && !it.isMuted }
                        if (liveTestEnabled && serviceCapturing && telemetry.seq > 0L) {
                            renderTelemetry(telemetry)
                        }
                    }
                }
            }
        }
    }

    private fun applyPreset(preset: WhisperPreset, host: Host?) {
        currentConfig = preset.config
        bindConfigToUi(currentConfig)
        persistAndPush(currentConfig, host)
    }

    private fun updateConfig(newConfig: WhisperConfig, host: Host?) {
        currentConfig = newConfig
        updateLabelsAndGateGuide(newConfig)
        updatePresetChips(newConfig.presetId)
        persistAndPush(newConfig, host)
    }

    private fun persistAndPush(config: WhisperConfig, host: Host?) {
        prefs.whisperConfig = config
        MicStreamService.updateLiveWhisperConfig(config)
        localPreviewEngine?.setWhisperConfig(config)
        host?.onWhisperConfigUpdatedFromLab(config)
    }

    private fun bindConfigToUi(config: WhisperConfig) {
        suppressSliderCallbacks = true
        binding.sliderGainDb.value = config.gainDb.roundToInt().toFloat().coerceIn(6f, 26f)
        binding.sliderUpwardComp.value = (((config.upwardCompression * 100f) / 5f).roundToInt() * 5f).coerceIn(0f, 100f)
        binding.sliderNoiseGate.value = config.noiseGateDb.roundToInt().toFloat().coerceIn(-65f, -30f)
        binding.sliderFormantDb.value = ((config.formantBoostDb * 2f).roundToInt() / 2f).coerceIn(0f, 9f)
        binding.sliderClarityDb.value = ((config.clarityAirDb * 2f).roundToInt() / 2f).coerceIn(0f, 8f)
        binding.sliderHighPassHz.value = ((config.highPassHz / 10f).roundToInt() * 10f).coerceIn(80f, 300f)
        binding.switchSoftLimiter.isChecked = config.softLimiter
        binding.switchBypassAndroidNs.isChecked = config.bypassAndroidNs
        suppressSliderCallbacks = false

        updateLabelsAndGateGuide(config)
        updatePresetChips(config.presetId)
    }

    private fun updateLabelsAndGateGuide(config: WhisperConfig) {
        binding.tvGainVal.text = String.format(Locale.US, "+%.0f dB", config.gainDb)
        binding.tvUpwardVal.text = String.format(Locale.US, "%d%%", (config.upwardCompression * 100f).roundToInt())
        binding.tvGateVal.text = String.format(Locale.US, "%.0f dBFS", config.noiseGateDb)
        binding.tvFormantVal.text = String.format(Locale.US, "+%.1f dB", config.formantBoostDb)
        binding.tvClarityVal.text = String.format(Locale.US, "+%.1f dB", config.clarityAirDb)
        binding.tvHpfVal.text = String.format(Locale.US, "%.0f Hz", config.highPassHz)
        binding.whisperCompareWaveform.setGateThresholdDb(config.noiseGateDb)
    }

    private fun updatePresetChips(presetId: String) {
        val chipId = when (presetId) {
            WhisperPreset.BALANCED.id -> R.id.chipPresetBalanced
            WhisperPreset.ULTRA_QUIET.id -> R.id.chipPresetUltraQuiet
            WhisperPreset.CLOSE_MIC.id -> R.id.chipPresetCloseMic
            WhisperPreset.NATURAL.id -> R.id.chipPresetNatural
            else -> View.NO_ID
        }
        if (chipId != View.NO_ID) {
            binding.chipGroupWhisperPresets.check(chipId)
            binding.tvLabPresetStatus.text = WhisperPreset.byId(presetId)?.summary.orEmpty()
        } else {
            binding.chipGroupWhisperPresets.clearCheck()
            binding.tvLabPresetStatus.text = getString(R.string.whisper_preset_custom_summary)
        }
    }

    private fun updateTestButtonLabel() {
        binding.btnLabTestMic.text = if (liveTestEnabled) {
            getString(R.string.whisper_lab_test_active)
        } else {
            getString(R.string.whisper_lab_test_paused)
        }
    }

    private fun syncLiveMonitorSource() {
        val ctx = context ?: return
        val serviceCapturing = MicStreamService.uiState.value.let { it.isConnected && !it.isMuted }
        val hasMicPerm = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

        if (!liveTestEnabled || serviceCapturing || !hasMicPerm) {
            stopLocalPreview()
            return
        }

        // Disconnected or muted: spin up a local preview AudioRecord so the user can still
        // whisper and see live Before/After waveform changes right inside this sheet.
        if (localPreviewEngine == null) {
            val engine = AudioCaptureEngine(
                onAudioFrame = { _, _, _, telemetry ->
                    if (liveTestEnabled && isAdded) {
                        activity?.runOnUiThread {
                            if (_binding != null) {
                                renderTelemetry(telemetry)
                            }
                        }
                    }
                },
                onError = { _ -> }
            ).apply {
                setWhisperConfig(currentConfig)
                setWhisperMode(true)
                setTelemetryAlwaysEnabled(true)
            }
            localPreviewEngine = engine
            engine.start(prefs.audioSource)
        }
    }

    private fun stopLocalPreview() {
        localPreviewEngine?.stop()
        localPreviewEngine = null
    }

    private fun renderTelemetry(t: WhisperTelemetry) {
        binding.whisperCompareWaveform.pushSample(t)
        val liftSign = if (t.appliedGainDb >= 0f) "+" else ""
        binding.tvLabTelemetryDb.text = String.format(
            Locale.US,
            "Raw %.0f dB  →  Out %.0f dB  (%s%.0f dB)",
            t.rawDb,
            t.enhancedDb,
            liftSign,
            t.appliedGainDb
        )
        when {
            t.limiterActive -> {
                binding.tvLabGateBadge.setText(R.string.whisper_lab_gate_limiter)
                binding.tvLabGateBadge.setTextColor(Color.parseColor("#F59E0B"))
            }
            t.gateOpen -> {
                binding.tvLabGateBadge.setText(R.string.whisper_lab_gate_open)
                binding.tvLabGateBadge.setTextColor(Color.parseColor("#10B981"))
            }
            else -> {
                binding.tvLabGateBadge.setText(R.string.whisper_lab_gate_quiet)
                binding.tvLabGateBadge.setTextColor(Color.parseColor("#94A3B8"))
            }
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "WhisperSettingsBottomSheet"
    }
}
