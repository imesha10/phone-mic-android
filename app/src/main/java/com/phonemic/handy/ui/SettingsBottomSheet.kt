package com.phonemic.handy.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.phonemic.handy.BuildConfig
import com.phonemic.handy.R
import com.phonemic.handy.databinding.BottomSheetSettingsBinding
import com.phonemic.handy.net.TransportManager
import com.phonemic.handy.prefs.AppPrefs
import com.phonemic.handy.prefs.AudioSourceOption
import com.phonemic.handy.prefs.DictationMode
import com.phonemic.handy.service.MicStreamService
import com.phonemic.handy.service.ServiceConnectionStatus
import com.phonemic.handy.usb.UsbSetupBannerState
import com.phonemic.handy.usb.UsbSetupHelper
import kotlinx.coroutines.launch

class SettingsBottomSheet : BottomSheetDialogFragment() {

    interface Host {
        fun onDictationModeChanged(mode: DictationMode)
        fun onConnectToggleRequested()
        fun onAudioSourceUpdated()
        fun onKeepScreenAwakeChanged(enabled: Boolean)
        fun onOpenSetupGuideRequested()
        fun onCheckUpdatesRequested()
    }

    private var _binding: BottomSheetSettingsBinding? = null
    private val binding get() = _binding!!
    private lateinit var prefs: AppPrefs
    private var currentUsbState: UsbSetupBannerState = UsbSetupBannerState.ALL_READY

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

        // 1. Dictation Mode selector (Tap to Toggle vs Hold to Talk).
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

        // 2. Connection controls.
        binding.btnSheetConnectToggle.setOnClickListener {
            host?.onConnectToggleRequested()
        }

        binding.switchSheetAutoConnect.isChecked = prefs.autoConnect
        binding.switchSheetAutoConnect.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoConnect = isChecked
        }

        binding.switchSheetKeepAwake.isChecked = prefs.keepScreenAwake
        binding.switchSheetKeepAwake.setOnCheckedChangeListener { _, isChecked ->
            prefs.keepScreenAwake = isChecked
            host?.onKeepScreenAwakeChanged(isChecked)
        }

        // 3. USB setup helper shortcut.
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

        // 4. Audio source dropdown + PIN + Manual IP.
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

        binding.etSheetPin.setText(prefs.pin)
        binding.etSheetPin.addTextChangedListener(simpleWatcher { prefs.pin = it })

        binding.etSheetManualIp.setText(prefs.manualHostIp)
        binding.etSheetManualIp.addTextChangedListener(simpleWatcher { prefs.manualHostIp = it })

        // 5. Updates, setup guide, version footer.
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
                        ServiceConnectionStatus.SEARCHING -> getString(R.string.status_searching)
                        ServiceConnectionStatus.DISCONNECTED -> getString(R.string.status_disconnected)
                    }
                    binding.tvSheetConnStatus.text = statusText
                    binding.tvSheetConnSub.text = if (state.hostName.isNotBlank()) {
                        getString(R.string.connected_pc_label, state.hostName)
                    } else {
                        getString(R.string.device_label, state.deviceName.ifBlank { fallbackPhoneName })
                    }
                    binding.btnSheetConnectToggle.text = if (state.isActive) {
                        getString(R.string.action_disconnect)
                    } else {
                        getString(R.string.action_connect)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUsbCard()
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
