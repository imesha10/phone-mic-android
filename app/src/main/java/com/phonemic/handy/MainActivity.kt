package com.phonemic.handy

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.phonemic.handy.databinding.ActivityMainBinding
import com.phonemic.handy.net.TransportManager
import com.phonemic.handy.prefs.AppPrefs
import com.phonemic.handy.prefs.AudioSourceOption
import com.phonemic.handy.prefs.DictationMode
import com.phonemic.handy.service.MicStreamService
import com.phonemic.handy.service.ServiceConnectionStatus
import com.phonemic.handy.service.ServiceUiState
import com.phonemic.handy.update.UpdateChecker
import com.phonemic.handy.usb.UsbSetupBannerState
import com.phonemic.handy.usb.UsbSetupHelper
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private var settingsExpanded = false
    private var currentBannerState: UsbSetupBannerState = UsbSetupBannerState.ALL_READY
    private var holdingDictate = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val micGranted = grants[Manifest.permission.RECORD_AUDIO] == true || hasMicPermission()
        if (micGranted) {
            sendServiceAction(MicStreamService.ACTION_CONNECT)
        } else {
            Snackbar.make(
                binding.root,
                R.string.error_mic_permission_required,
                Snackbar.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)

        setupControls()
        setupSettingsDrawer()
        observeServiceState()
    }

    override fun onResume() {
        super.onResume()
        refreshUsbSetupBanner()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        binding.btnConnect.setOnClickListener {
            val state = MicStreamService.uiState.value
            if (state.isActive) {
                sendServiceAction(MicStreamService.ACTION_DISCONNECT)
            } else {
                requestPermissionsAndConnect()
            }
        }

        binding.btnMute.setOnClickListener {
            if (MicStreamService.uiState.value.isActive) {
                sendServiceAction(MicStreamService.ACTION_TOGGLE_MUTE)
            }
        }

        // Dictation mode segmented selector: Tap-to-Toggle vs Hold-to-Talk.
        val initialModeId = when (prefs.dictationMode) {
            DictationMode.TAP_TO_TOGGLE -> R.id.btnModeTap
            DictationMode.HOLD_TO_TALK -> R.id.btnModeHold
        }
        binding.toggleDictationMode.check(initialModeId)
        updateDictateButtonLabel()

        binding.toggleDictationMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.dictationMode = if (checkedId == R.id.btnModeHold) {
                DictationMode.HOLD_TO_TALK
            } else {
                DictationMode.TAP_TO_TOGGLE
            }
            updateDictateButtonLabel()
        }

        binding.btnDictate.setOnClickListener { view ->
            if (prefs.dictationMode == DictationMode.TAP_TO_TOGGLE && MicStreamService.uiState.value.isConnected) {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                sendServiceAction(MicStreamService.ACTION_TRIGGER_TOGGLE)
            }
        }

        binding.btnDictate.setOnTouchListener { view, event ->
            if (prefs.dictationMode != DictationMode.HOLD_TO_TALK || !MicStreamService.uiState.value.isConnected) {
                return@setOnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    holdingDictate = true
                    view.isPressed = true
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    sendServiceAction(MicStreamService.ACTION_TRIGGER_START)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (holdingDictate) {
                        holdingDictate = false
                        view.isPressed = false
                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        sendServiceAction(MicStreamService.ACTION_TRIGGER_STOP)
                    }
                    true
                }
                else -> false
            }
        }

        // USB Setup Banner buttons.
        binding.btnUsbBannerAction.setOnClickListener {
            when (currentBannerState) {
                UsbSetupBannerState.NEED_DEV_OPTIONS -> {
                    Toast.makeText(
                        this,
                        R.string.usb_banner_dev_options_toast,
                        Toast.LENGTH_LONG
                    ).show()
                    UsbSetupHelper.openAboutPhone(this)
                }
                UsbSetupBannerState.NEED_USB_DEBUGGING -> {
                    UsbSetupHelper.openDeveloperSettingHighlighted(
                        this,
                        UsbSetupHelper.PREF_KEY_ENABLE_ADB
                    )
                }
                UsbSetupBannerState.TIP_ADB_TIMEOUT -> {
                    UsbSetupHelper.openDeveloperSettingHighlighted(
                        this,
                        UsbSetupHelper.PREF_KEY_ADB_AUTH_TIMEOUT
                    )
                }
                UsbSetupBannerState.ALL_READY -> {}
            }
        }

        binding.btnUsbBannerDismiss.setOnClickListener {
            prefs.dismissedAdbTimeoutTip = true
            refreshUsbSetupBanner()
        }
    }

    private fun setupSettingsDrawer() {
        binding.rowSettingsHeader.setOnClickListener {
            settingsExpanded = !settingsExpanded
            binding.layoutSettingsContent.visibility = if (settingsExpanded) View.VISIBLE else View.GONE
            binding.ivSettingsChevron.animate()
                .rotation(if (settingsExpanded) 180f else 0f)
                .setDuration(180)
                .start()
        }

        // Audio source exposed dropdown.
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
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, sourceLabels)
        binding.dropdownAudioSource.setAdapter(adapter)
        val selectedIndex = sourceOptions.indexOf(prefs.audioSource).coerceAtLeast(0)
        binding.dropdownAudioSource.setText(sourceLabels[selectedIndex], false)
        binding.dropdownAudioSource.setOnItemClickListener { _, _, position, _ ->
            prefs.audioSource = sourceOptions[position]
            if (MicStreamService.uiState.value.isActive) {
                sendServiceAction(MicStreamService.ACTION_SETTINGS_UPDATED)
            }
        }

        // Optional PIN & Manual PC IP fields.
        binding.etPin.setText(prefs.pin)
        binding.etPin.addTextChangedListener(simpleTextWatcher { prefs.pin = it })

        binding.etManualIp.setText(prefs.manualHostIp)
        binding.etManualIp.addTextChangedListener(simpleTextWatcher { prefs.manualHostIp = it })

        // Keep Screen Awake switch.
        binding.switchKeepAwake.isChecked = prefs.keepScreenAwake
        binding.switchKeepAwake.setOnCheckedChangeListener { _, isChecked ->
            prefs.keepScreenAwake = isChecked
            applyKeepScreenAwake(MicStreamService.uiState.value.isConnected)
        }

        // USB Debugging Settings shortcut inside Settings drawer.
        binding.btnUsbDebugSettings.setOnClickListener {
            UsbSetupHelper.openDeveloperSettingHighlighted(
                this,
                UsbSetupHelper.PREF_KEY_ENABLE_ADB
            )
        }

        // In-app GitHub Release Update Checker.
        binding.tvVersionFooter.text = getString(R.string.version_footer, BuildConfig.VERSION_NAME)
        binding.btnCheckUpdates.setOnClickListener {
            checkForAppUpdates()
        }
    }

    private fun observeServiceState() {
        val fallbackDeviceName = TransportManager.resolveFriendlyDeviceName(this)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                MicStreamService.uiState.collect { state ->
                    renderServiceState(state, fallbackDeviceName)
                }
            }
        }
    }

    private fun renderServiceState(state: ServiceUiState, fallbackDeviceName: String) {
        val deviceName = state.deviceName.ifBlank { fallbackDeviceName }
        binding.tvDeviceName.text = getString(R.string.device_label, deviceName)

        when (state.status) {
            ServiceConnectionStatus.CONNECTED_USB -> {
                binding.chipStatus.text = getString(R.string.status_connected_usb)
                binding.chipStatus.setChipIconResource(R.drawable.ic_usb)
                binding.chipStatus.setChipBackgroundColorResource(R.color.status_usb_bg)
                binding.chipStatus.setChipIconTintResource(R.color.status_usb_fg)
                binding.chipStatus.setTextColor(ContextCompat.getColor(this, R.color.status_usb_fg))
                binding.tvHostName.text = getString(R.string.connected_pc_label, state.hostName)
            }
            ServiceConnectionStatus.CONNECTED_WIFI -> {
                binding.chipStatus.text = getString(R.string.status_connected_wifi)
                binding.chipStatus.setChipIconResource(R.drawable.ic_wifi)
                binding.chipStatus.setChipBackgroundColorResource(R.color.status_wifi_bg)
                binding.chipStatus.setChipIconTintResource(R.color.status_wifi_fg)
                binding.chipStatus.setTextColor(ContextCompat.getColor(this, R.color.status_wifi_fg))
                binding.tvHostName.text = getString(R.string.connected_pc_label, state.hostName)
            }
            ServiceConnectionStatus.SEARCHING -> {
                binding.chipStatus.text = getString(R.string.status_searching)
                binding.chipStatus.setChipIconResource(R.drawable.ic_wifi)
                binding.chipStatus.setChipBackgroundColorResource(R.color.status_searching_bg)
                binding.chipStatus.setChipIconTintResource(R.color.status_searching_fg)
                binding.chipStatus.setTextColor(ContextCompat.getColor(this, R.color.status_searching_fg))
                binding.tvHostName.text = state.errorMessage ?: getString(R.string.searching_pc_hint)
            }
            ServiceConnectionStatus.DISCONNECTED -> {
                binding.chipStatus.text = getString(R.string.status_disconnected)
                binding.chipStatus.setChipIconResource(R.drawable.ic_mic_off)
                binding.chipStatus.setChipBackgroundColorResource(R.color.status_idle_bg)
                binding.chipStatus.setChipIconTintResource(R.color.status_idle_fg)
                binding.chipStatus.setTextColor(ContextCompat.getColor(this, R.color.status_idle_fg))
                binding.tvHostName.text = state.errorMessage ?: getString(R.string.disconnected_pc_hint)
            }
        }

        // Smooth live mic level bar (0..100).
        val targetProgress = if (state.isConnected && !state.isMuted) {
            (state.micLevel * 100f).toInt().coerceIn(0, 100)
        } else {
            0
        }
        binding.progressMicLevel.setProgressCompat(targetProgress, true)

        // Primary Connect/Disconnect button.
        binding.btnConnect.text = if (state.isActive) {
            getString(R.string.action_disconnect)
        } else {
            getString(R.string.action_connect)
        }

        // Mute / Resume button.
        binding.btnMute.isEnabled = state.isActive
        binding.btnMute.text = if (state.isMuted) {
            getString(R.string.action_resume_mic)
        } else {
            getString(R.string.action_mute_mic)
        }
        binding.btnMute.setIconResource(if (state.isMuted) R.drawable.ic_mic else R.drawable.ic_mic_off)

        // Dictate button enabled whenever connected.
        binding.btnDictate.isEnabled = state.isConnected

        applyKeepScreenAwake(state.isConnected)
    }

    private fun updateDictateButtonLabel() {
        binding.btnDictate.text = when (prefs.dictationMode) {
            DictationMode.TAP_TO_TOGGLE -> getString(R.string.action_dictate_tap)
            DictationMode.HOLD_TO_TALK -> getString(R.string.action_dictate_hold)
        }
    }

    private fun refreshUsbSetupBanner() {
        val state = UsbSetupHelper.evaluateBannerState(this, prefs.dismissedAdbTimeoutTip)
        currentBannerState = state
        when (state) {
            UsbSetupBannerState.NEED_DEV_OPTIONS -> {
                binding.cardUsbBanner.visibility = View.VISIBLE
                binding.tvUsbBannerMessage.setText(R.string.usb_banner_need_dev_options)
                binding.btnUsbBannerAction.setText(R.string.usb_banner_btn_about_phone)
                binding.btnUsbBannerDismiss.visibility = View.GONE
            }
            UsbSetupBannerState.NEED_USB_DEBUGGING -> {
                binding.cardUsbBanner.visibility = View.VISIBLE
                binding.tvUsbBannerMessage.setText(R.string.usb_banner_need_usb_debug)
                binding.btnUsbBannerAction.setText(R.string.usb_banner_btn_enable_usb)
                binding.btnUsbBannerDismiss.visibility = View.GONE
            }
            UsbSetupBannerState.TIP_ADB_TIMEOUT -> {
                binding.cardUsbBanner.visibility = View.VISIBLE
                binding.tvUsbBannerMessage.setText(R.string.usb_banner_adb_timeout_tip)
                binding.btnUsbBannerAction.setText(R.string.usb_banner_btn_open_setting)
                binding.btnUsbBannerDismiss.visibility = View.VISIBLE
            }
            UsbSetupBannerState.ALL_READY -> {
                binding.cardUsbBanner.visibility = View.GONE
            }
        }
    }

    private fun applyKeepScreenAwake(connected: Boolean) {
        if (prefs.keepScreenAwake && connected) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun requestPermissionsAndConnect() {
        val needed = mutableListOf<String>()
        if (!hasMicPermission()) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isEmpty()) {
            sendServiceAction(MicStreamService.ACTION_CONNECT)
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun sendServiceAction(action: String) {
        val intent = Intent(this, MicStreamService::class.java).setAction(action)
        if (action == MicStreamService.ACTION_CONNECT) {
            ContextCompat.startForegroundService(this, intent)
        } else {
            startService(intent)
        }
    }

    private fun checkForAppUpdates() {
        binding.btnCheckUpdates.isEnabled = false
        lifecycleScope.launch {
            val result = UpdateChecker.checkForUpdates()
            binding.btnCheckUpdates.isEnabled = true
            result.onSuccess { info ->
                if (info.isUpdateAvailable) {
                    val message = buildString {
                        append(getString(R.string.update_dialog_body, info.latestVersion, BuildConfig.VERSION_NAME))
                        if (info.releaseNotes.isNotBlank()) {
                            append("\n\n")
                            append(info.releaseNotes)
                        }
                    }
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle(R.string.update_dialog_title)
                        .setMessage(message)
                        .setPositiveButton(R.string.action_download_apk) { _, _ ->
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.downloadUrl)))
                            } catch (_: Exception) {
                                Snackbar.make(binding.root, R.string.error_open_browser, Snackbar.LENGTH_SHORT).show()
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                } else {
                    Snackbar.make(
                        binding.root,
                        getString(R.string.update_up_to_date, BuildConfig.VERSION_NAME),
                        Snackbar.LENGTH_SHORT
                    ).show()
                }
            }.onFailure { err ->
                Snackbar.make(
                    binding.root,
                    getString(R.string.update_check_failed, err.message ?: "Network error"),
                    Snackbar.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun simpleTextWatcher(onChanged: (String) -> Unit): TextWatcher {
        return object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                onChanged(s?.toString().orEmpty())
            }
        }
    }
}
