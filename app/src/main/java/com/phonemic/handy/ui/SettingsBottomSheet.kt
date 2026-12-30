package com.phonemic.handy.ui

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.phonemic.handy.BuildConfig
import com.phonemic.handy.R
import com.phonemic.handy.audio.WhisperPreset
import com.phonemic.handy.databinding.BottomSheetSettingsBinding
import java.util.Locale
import kotlin.math.roundToInt
import com.phonemic.handy.net.TransportManager
import com.phonemic.handy.pairing.PairingStore
import com.phonemic.handy.prefs.AppPrefs
import com.phonemic.handy.prefs.AudioSourceOption
import com.phonemic.handy.prefs.DictationMode
import com.phonemic.handy.prefs.OrbPositionOption
import com.phonemic.handy.prefs.OrbSizeOption
import com.phonemic.handy.prefs.StudioLayoutOption
import com.phonemic.handy.service.MicStreamService
import com.phonemic.handy.service.ServiceConnectionStatus
import com.phonemic.handy.usb.UsbSetupBannerState
import com.phonemic.handy.usb.UsbSetupHelper
import kotlinx.coroutines.launch

class SettingsBottomSheet : BottomSheetDialogFragment() {

    interface Host {
        fun onThemePaletteChanged(palette: ThemePalette)
        fun onDictationModeChanged(mode: DictationMode)
        fun onOrbPositionChanged(option: OrbPositionOption)
        fun onOrbSizeChanged(option: OrbSizeOption)
        fun onStudioLayoutChanged(option: StudioLayoutOption)
        fun onWhisperModeToggledFromSettings(enabled: Boolean)
        fun onOpenWhisperLabRequested()
        fun onConnectToggleRequested()
        fun onUnpairRequested()
        fun onAudioSourceUpdated()
        fun onKeepScreenAwakeChanged(enabled: Boolean)
        fun onOpenSetupGuideRequested()
        fun onCheckUpdatesRequested()
    }

    private var _binding: BottomSheetSettingsBinding? = null
    private val binding get() = _binding!!
    private lateinit var prefs: AppPrefs
    private var currentUsbState: UsbSetupBannerState = UsbSetupBannerState.ALL_READY
    private val themeTileViews = mutableListOf<Pair<ThemePalette, ThemeTileHolder>>()

    private data class ThemeTileHolder(
        val card: MaterialCardView,
        val checkIcon: ImageView
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        prefs = AppPrefs(requireContext())
        val host = activity as? Host

        // 1. Color Theme visual swatch grid (2 rows x 3 palettes).
        buildThemeSwatchGrid(host)

        // 2. Dictation Mode selector (Tap to Toggle vs Hold to Talk).
        val initialModeBtn = when (prefs.dictationMode) {
            DictationMode.TAP_TO_TOGGLE -> R.id.btnSheetModeTap
            DictationMode.HOLD_TO_TALK -> R.id.btnSheetModeHold
        }
        binding.toggleSheetDictationMode.check(initialModeBtn)
        updateModeDesc(prefs.dictationMode)

        binding.toggleSheetDictationMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = if (checkedId == R.id.btnSheetModeHold) {
                DictationMode.HOLD_TO_TALK
            } else {
                DictationMode.TAP_TO_TOGGLE
            }
            prefs.dictationMode = mode
            updateModeDesc(mode)
            host?.onDictationModeChanged(mode)
        }

        // 2a-0. Studio Layout selector (Classic default / Full Wave / High Wave / Horizon).
        val initialLayoutBtn = when (prefs.studioLayout) {
            StudioLayoutOption.CLASSIC -> R.id.btnSheetLayoutClassic
            StudioLayoutOption.FULL_WAVE -> R.id.btnSheetLayoutFullWave
            StudioLayoutOption.HIGH_WAVE -> R.id.btnSheetLayoutHighWave
            StudioLayoutOption.HORIZON -> R.id.btnSheetLayoutHorizon
        }
        binding.toggleSheetStudioLayout.check(initialLayoutBtn)
        updateStudioLayoutDesc(prefs.studioLayout)

        binding.toggleSheetStudioLayout.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val layout = when (checkedId) {
                R.id.btnSheetLayoutFullWave -> StudioLayoutOption.FULL_WAVE
                R.id.btnSheetLayoutHighWave -> StudioLayoutOption.HIGH_WAVE
                R.id.btnSheetLayoutHorizon -> StudioLayoutOption.HORIZON
                else -> StudioLayoutOption.CLASSIC
            }
            prefs.studioLayout = layout
            updateStudioLayoutDesc(layout)
            host?.onStudioLayoutChanged(layout)
        }

        // 2a. Ergonomic Dictation Button Height selector (Low / Mid / Optimal / High).
        val initialOrbBtn = when (prefs.orbPosition) {
            OrbPositionOption.LOW -> R.id.btnSheetOrbLow
            OrbPositionOption.MID -> R.id.btnSheetOrbMid
            OrbPositionOption.OPTIMAL -> R.id.btnSheetOrbOptimal
            OrbPositionOption.HIGH -> R.id.btnSheetOrbHigh
        }
        binding.toggleSheetOrbPosition.check(initialOrbBtn)
        updateOrbPositionDesc(prefs.orbPosition)

        binding.toggleSheetOrbPosition.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val option = when (checkedId) {
                R.id.btnSheetOrbLow -> OrbPositionOption.LOW
                R.id.btnSheetOrbMid -> OrbPositionOption.MID
                R.id.btnSheetOrbHigh -> OrbPositionOption.HIGH
                else -> OrbPositionOption.OPTIMAL
            }
            prefs.orbPosition = option
            updateOrbPositionDesc(option)
            host?.onOrbPositionChanged(option)
        }

        // 2a-ii. Dictation Button Size selector (Compact / Large / XL / Jumbo [Default]).
        val initialSizeBtn = when (prefs.orbSize) {
            OrbSizeOption.COMPACT -> R.id.btnSheetOrbSizeCompact
            OrbSizeOption.LARGE -> R.id.btnSheetOrbSizeLarge
            OrbSizeOption.XL -> R.id.btnSheetOrbSizeXl
            OrbSizeOption.JUMBO -> R.id.btnSheetOrbSizeJumbo
        }
        binding.toggleSheetOrbSize.check(initialSizeBtn)
        updateOrbSizeDesc(prefs.orbSize)

        binding.toggleSheetOrbSize.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val sizeOption = when (checkedId) {
                R.id.btnSheetOrbSizeCompact -> OrbSizeOption.COMPACT
                R.id.btnSheetOrbSizeLarge -> OrbSizeOption.LARGE
                R.id.btnSheetOrbSizeXl -> OrbSizeOption.XL
                else -> OrbSizeOption.JUMBO
            }
            prefs.orbSize = sizeOption
            updateOrbSizeDesc(sizeOption)
            host?.onOrbSizeChanged(sizeOption)
        }

        // 2b. End-of-Recording Stop Delay slider (0.00 s .. 3.00 s in exact 0.25 s steps).
        val initialDelaySec = ((prefs.stopDelayMs / 250f).roundToInt() * 0.25f).coerceIn(0f, 3.0f)
        binding.sliderSheetStopDelay.value = initialDelaySec
        updateStopDelayLabel(initialDelaySec)
        binding.sliderSheetStopDelay.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            val ms = (value * 1000f).roundToInt().coerceIn(0, AppPrefs.MAX_STOP_DELAY_MS)
            prefs.stopDelayMs = ms
            updateStopDelayLabel(value)
        }

        // 2c. Whisper Mode subsection card + live switch + Lab button.
        val activeUi = MicStreamService.uiState.value
        val whisperEnabled = if (activeUi.isActive) activeUi.whisperMode else prefs.whisperMode
        binding.switchSheetWhisper.isChecked = whisperEnabled
        binding.switchSheetWhisper.setOnCheckedChangeListener { _, isChecked ->
            host?.onWhisperModeToggledFromSettings(isChecked)
        }
        refreshWhisperSummary()
        binding.btnSheetOpenWhisperLab.setOnClickListener {
            dismiss()
            host?.onOpenWhisperLabRequested()
        }

        // 3. Connection controls.
        val pairingStore = PairingStore(requireContext())
        binding.btnSheetConnectToggle.setOnClickListener {
            if (pairingStore.pc == null) dismiss() // Pairing gets its own sheet.
            host?.onConnectToggleRequested()
        }
        binding.btnSheetUnpair.setOnClickListener {
            val pc = pairingStore.pc ?: return@setOnClickListener
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(getString(R.string.unpair_title, pc.name))
                .setMessage(R.string.unpair_message)
                .setPositiveButton(R.string.action_unpair) { _, _ ->
                    host?.onUnpairRequested()
                    if (_binding != null) renderPairing(pairingStore)
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }

        binding.switchSheetAutoConnect.isChecked = prefs.autoConnect
        binding.switchSheetAutoConnect.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoConnect = isChecked
        }

        binding.switchSheetRunInBackground.isChecked = prefs.runInBackground
        binding.switchSheetRunInBackground.setOnCheckedChangeListener { _, isChecked ->
            prefs.runInBackground = isChecked
            MicStreamService.refreshPowerPolicy()
        }

        binding.switchSheetKeepAwake.isChecked = prefs.keepScreenAwake
        binding.switchSheetKeepAwake.setOnCheckedChangeListener { _, isChecked ->
            prefs.keepScreenAwake = isChecked
            host?.onKeepScreenAwakeChanged(isChecked)
        }

        // 4. USB setup helper shortcut.
        binding.btnSheetUsbAction.setOnClickListener {
            val ctx = requireContext()
            when (currentUsbState) {
                UsbSetupBannerState.NEED_DEV_OPTIONS -> {
                    Toast.makeText(ctx, R.string.usb_banner_dev_options_toast, Toast.LENGTH_LONG).show()
                    UsbSetupHelper.openAboutPhone(ctx)
                }
                UsbSetupBannerState.NEED_USB_DEBUGGING, UsbSetupBannerState.ALL_READY -> {
                    UsbSetupHelper.openDeveloperSettingHighlighted(ctx, UsbSetupHelper.PREF_KEY_ENABLE_ADB)
                }
                UsbSetupBannerState.TIP_ADB_TIMEOUT -> {
                    UsbSetupHelper.openDeveloperSettingHighlighted(ctx, UsbSetupHelper.PREF_KEY_ADB_AUTH_TIMEOUT)
                }
            }
        }

        // 5. Audio source dropdown + Manual IP.
        val sourceLabels = listOf(
            getString(R.string.audio_source_voice_recognition),
            getString(R.string.audio_source_voice_communication),
            getString(R.string.audio_source_unprocessed)
        )
        val sourceOptions = listOf(
            AudioSourceOption.VOICE_RECOGNITION,
            AudioSourceOption.VOICE_COMMUNICATION,
            AudioSourceOption.UNPROCESSED
        )
        val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_list_item_1, sourceLabels)
        binding.dropdownSheetAudioSource.setAdapter(adapter)
        val selectedIdx = sourceOptions.indexOf(prefs.audioSource).coerceAtLeast(0)
        binding.dropdownSheetAudioSource.setText(sourceLabels[selectedIdx], false)
        binding.dropdownSheetAudioSource.setOnItemClickListener { _, _, position, _ ->
            prefs.audioSource = sourceOptions[position]
            host?.onAudioSourceUpdated()
        }

        binding.etSheetManualIp.setText(prefs.manualHostIp)
        binding.etSheetManualIp.addTextChangedListener(simpleWatcher { prefs.manualHostIp = it })

        // 6. Updates, setup guide, version footer.
        binding.tvSheetVersion.text = getString(R.string.version_footer, BuildConfig.VERSION_NAME)
        binding.btnSheetCheckUpdates.setOnClickListener {
            dismiss()
            host?.onCheckUpdatesRequested()
        }
        binding.btnSheetOpenSetup.setOnClickListener {
            dismiss()
            host?.onOpenSetupGuideRequested()
        }

        val fallbackPhoneName = TransportManager.resolveFriendlyDeviceName(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                MicStreamService.uiState.collect { state ->
                    val statusText = when (state.status) {
                        ServiceConnectionStatus.CONNECTED_USB -> getString(R.string.status_connected_usb_full)
                        ServiceConnectionStatus.CONNECTED_WIFI -> getString(R.string.status_connected_wifi_full)
                        ServiceConnectionStatus.SEARCHING -> if (state.refusal != null) {
                            getString(state.refusal.titleRes)
                        } else getString(R.string.status_searching)
                        ServiceConnectionStatus.DISCONNECTED -> getString(R.string.status_disconnected)
                    }
                    binding.tvSheetConnStatus.text = statusText
                    binding.tvSheetConnSub.text = if (state.hostName.isNotBlank()) {
                        getString(R.string.connected_pc_label, state.hostName)
                    } else {
                        getString(R.string.device_label, state.deviceName.ifBlank { fallbackPhoneName })
                    }
                    renderPairing(pairingStore)
                    if (state.isActive && binding.switchSheetWhisper.isChecked != state.whisperMode) {
                        binding.switchSheetWhisper.isChecked = state.whisperMode
                    }
                }
            }
        }
    }

    private fun renderPairing(store: PairingStore) {
        val pc = store.pc
        binding.tvSheetPairedPc.text = if (pc != null) {
            getString(R.string.settings_paired_pc, pc.name)
        } else {
            getString(R.string.settings_not_paired)
        }
        binding.btnSheetUnpair.isVisible = pc != null
        binding.btnSheetConnectToggle.setText(
            when {
                MicStreamService.uiState.value.isActive -> R.string.action_disconnect
                pc == null -> R.string.setup_pair_button
                else -> R.string.action_connect
            }
        )
    }

    private fun updateStopDelayLabel(seconds: Float) {
        binding.tvSheetStopDelayVal.text = if (seconds <= 0.05f) {
            getString(R.string.stop_delay_off)
        } else {
            String.format(Locale.US, "%.2f s", seconds)
        }
    }

    private fun refreshWhisperSummary() {
        val cfg = prefs.whisperConfig
        val presetName = WhisperPreset.byId(cfg.presetId)?.label ?: getString(R.string.whisper_preset_custom)
        binding.tvSheetWhisperSummary.text = String.format(
            Locale.US,
            "%s · +%.0f dB · HPF %.0f Hz · Gate %.0f dB",
            presetName,
            cfg.gainDb,
            cfg.highPassHz,
            cfg.noiseGateDb
        )
    }

    private fun buildThemeSwatchGrid(host: Host?) {
        val ctx = requireContext()
        val dp = resources.displayMetrics.density
        binding.containerThemeRows.removeAllViews()
        themeTileViews.clear()

        val selectedId = prefs.themeId
        val rows = ThemePalettes.all.chunked(3)
        rows.forEachIndexed { rowIndex, rowPalettes ->
            val rowLayout = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (rowIndex > 0) topMargin = (10 * dp).toInt()
                }
            }

            rowPalettes.forEachIndexed { colIndex, palette ->
                val card = MaterialCardView(ctx).apply {
                    radius = 16f * dp
                    cardElevation = 0f
                    isClickable = true
                    isFocusable = true
                    setCardBackgroundColor(palette.bgMid)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (colIndex > 0) marginStart = (8 * dp).toInt()
                    }
                }

                val content = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding((8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt())
                }

                val swatchSize = (38 * dp).toInt()
                val swatchFrame = FrameLayout(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(swatchSize, swatchSize)
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(palette.swatchStart, palette.swatchEnd)
                    ).apply {
                        shape = GradientDrawable.OVAL
                        setStroke((1.5f * dp).toInt(), Color.parseColor("#55FFFFFF"))
                    }
                }

                val checkIcon = ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_check_circle)
                    setColorFilter(Color.WHITE)
                    val iconSize = (20 * dp).toInt()
                    layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
                    visibility = if (palette.id == selectedId) View.VISIBLE else View.GONE
                }
                swatchFrame.addView(checkIcon)

                val label = TextView(ctx).apply {
                    text = palette.displayName
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(palette.textPrimary)
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = (7 * dp).toInt()
                    }
                }

                content.addView(swatchFrame)
                content.addView(label)
                card.addView(content)

                val holder = ThemeTileHolder(card, checkIcon)
                themeTileViews.add(palette to holder)

                card.setOnClickListener {
                    prefs.themeId = palette.id
                    refreshThemeTileSelection(palette.id)
                    host?.onThemePaletteChanged(palette)
                }

                rowLayout.addView(card)
            }

            binding.containerThemeRows.addView(rowLayout)
        }
        refreshThemeTileSelection(selectedId)
    }

    private fun refreshThemeTileSelection(selectedId: String) {
        val dp = resources.displayMetrics.density
        val outlineColor = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOutlineVariant,
            Color.GRAY
        )
        for ((palette, holder) in themeTileViews) {
            val selected = palette.id == selectedId
            holder.checkIcon.visibility = if (selected) View.VISIBLE else View.GONE
            holder.card.strokeWidth = if (selected) (2.5f * dp).toInt() else (1f * dp).toInt()
            holder.card.strokeColor = if (selected) palette.swatchStart else outlineColor
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUsbCard()
        refreshWhisperSummary()
    }

    private fun refreshUsbCard() {
        val ctx = context ?: return
        currentUsbState = UsbSetupHelper.evaluateBannerState(ctx, timeoutTipDismissed = false)
        when (currentUsbState) {
            UsbSetupBannerState.NEED_DEV_OPTIONS -> {
                binding.ivSheetUsbIcon.setImageResource(R.drawable.ic_usb)
                binding.tvSheetUsbStatus.setText(R.string.usb_banner_need_dev_options)
                binding.btnSheetUsbAction.setText(R.string.usb_banner_btn_about_phone)
            }
            UsbSetupBannerState.NEED_USB_DEBUGGING -> {
                binding.ivSheetUsbIcon.setImageResource(R.drawable.ic_usb)
                binding.tvSheetUsbStatus.setText(R.string.usb_banner_need_usb_debug)
                binding.btnSheetUsbAction.setText(R.string.usb_banner_btn_enable_usb)
            }
            UsbSetupBannerState.TIP_ADB_TIMEOUT -> {
                binding.ivSheetUsbIcon.setImageResource(R.drawable.ic_usb)
                binding.tvSheetUsbStatus.setText(R.string.usb_banner_adb_timeout_tip)
                binding.btnSheetUsbAction.setText(R.string.usb_banner_btn_open_setting)
            }
            UsbSetupBannerState.ALL_READY -> {
                binding.ivSheetUsbIcon.setImageResource(R.drawable.ic_check_circle)
                binding.tvSheetUsbStatus.setText(R.string.usb_ready_summary)
                binding.btnSheetUsbAction.setText(R.string.settings_usb_debug_shortcut)
            }
        }
    }

    private fun updateModeDesc(mode: DictationMode) {
        binding.tvSheetModeDesc.setText(
            if (mode == DictationMode.HOLD_TO_TALK) R.string.mode_desc_hold else R.string.mode_desc_tap
        )
    }

    private fun updateOrbPositionDesc(option: OrbPositionOption) {
        binding.tvSheetOrbPosDesc.setText(
            when (option) {
                OrbPositionOption.LOW -> R.string.orb_pos_desc_low
                OrbPositionOption.MID -> R.string.orb_pos_desc_mid
                OrbPositionOption.OPTIMAL -> R.string.orb_pos_desc_optimal
                OrbPositionOption.HIGH -> R.string.orb_pos_desc_high
            }
        )
    }

    private fun updateOrbSizeDesc(option: OrbSizeOption) {
        binding.tvSheetOrbSizeDesc.setText(
            when (option) {
                OrbSizeOption.COMPACT -> R.string.orb_size_desc_compact
                OrbSizeOption.LARGE -> R.string.orb_size_desc_large
                OrbSizeOption.XL -> R.string.orb_size_desc_xl
                OrbSizeOption.JUMBO -> R.string.orb_size_desc_jumbo
            }
        )
    }

    private fun updateStudioLayoutDesc(option: StudioLayoutOption) {
        binding.tvSheetStudioLayoutDesc.setText(
            when (option) {
                StudioLayoutOption.CLASSIC -> R.string.layout_desc_classic
                StudioLayoutOption.FULL_WAVE -> R.string.layout_desc_full_wave
                StudioLayoutOption.HIGH_WAVE -> R.string.layout_desc_high_wave
                StudioLayoutOption.HORIZON -> R.string.layout_desc_horizon
            }
        )
    }

    private fun simpleWatcher(onChanged: (String) -> Unit): TextWatcher {
        return object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                onChanged(s?.toString().orEmpty())
            }
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "SettingsBottomSheet"
    }
}
