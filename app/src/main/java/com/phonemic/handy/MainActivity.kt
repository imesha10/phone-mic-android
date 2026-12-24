package com.phonemic.handy

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.phonemic.handy.databinding.ActivityMainBinding
import com.phonemic.handy.net.TransportManager
import com.phonemic.handy.prefs.AppPrefs
import com.phonemic.handy.prefs.DictationMode
import com.phonemic.handy.service.MicStreamService
import com.phonemic.handy.service.ServiceConnectionStatus
import com.phonemic.handy.service.ServiceUiState
import com.phonemic.handy.ui.SettingsBottomSheet
import com.phonemic.handy.ui.WaveformMode
import com.phonemic.handy.update.UpdateChecker
import com.phonemic.handy.usb.UsbSetupBannerState
import com.phonemic.handy.usb.UsbSetupHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity(), SettingsBottomSheet.Host {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs

    private var forceSetupScreen = false
    private var wasConnected = false
    private var userDisconnectedThisSession = false
    private var holdingDictate = false
    private var currentSetupBannerState = UsbSetupBannerState.ALL_READY

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val micGranted = grants[Manifest.permission.RECORD_AUDIO] == true || hasMicPermission()
        if (micGranted) {
            userDisconnectedThisSession = false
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
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)
        applySystemBarInsets()
        setupStudioControls()
        setupOnboardingControls()
        observeServiceAndAudio()
        startDictationTimerLoop()

        // Existing connected session immediately unlocks Daily Studio mode.
        wasConnected = MicStreamService.uiState.value.isConnected
        if (wasConnected) {
            prefs.hasCompletedSetup = true
        }
        updateVisibleScreen(MicStreamService.uiState.value)

        // Seamless daily auto-connect once setup has been completed.
        if (prefs.hasCompletedSetup && prefs.autoConnect && !userDisconnectedThisSession) {
            if (hasMicPermission() && !MicStreamService.uiState.value.isActive) {
                sendServiceAction(MicStreamService.ACTION_CONNECT)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSetupUsbBanner()
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(
                left = bars.left,
                top = bars.top,
                right = bars.right,
                bottom = bars.bottom
            )
            insets
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupStudioControls() {
        binding.btnStudioSettings.setOnClickListener {
            openSettingsSheet()
        }

        binding.chipStudioStatus.setOnClickListener {
            val state = MicStreamService.uiState.value
            if (!state.isActive) {
                requestPermissionsAndConnect()
            } else {
                openSettingsSheet()
            }
        }

        binding.btnStudioMute.setOnClickListener {
            if (MicStreamService.uiState.value.isActive) {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                sendServiceAction(MicStreamService.ACTION_TOGGLE_MUTE)
            } else {
                requestPermissionsAndConnect()
            }
        }

        // Primary Hero Dictate Orb: Tap-to-Toggle or Hold-to-Talk (configured in Settings).
        binding.btnHeroDictate.setOnClickListener { view ->
            val state = MicStreamService.uiState.value
            if (!state.isActive) {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                requestPermissionsAndConnect()
                return@setOnClickListener
            }
            if (!state.isConnected) {
                return@setOnClickListener
            }
            if (state.isMuted) {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                sendServiceAction(MicStreamService.ACTION_TOGGLE_MUTE)
                return@setOnClickListener
            }
            if (prefs.dictationMode == DictationMode.TAP_TO_TOGGLE) {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                animateOrbBounce()
                sendServiceAction(MicStreamService.ACTION_TRIGGER_TOGGLE)
            }
        }

        binding.btnHeroDictate.setOnTouchListener { view, event ->
            val state = MicStreamService.uiState.value
            if (!state.isConnected || state.isMuted || prefs.dictationMode != DictationMode.HOLD_TO_TALK) {
                return@setOnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    holdingDictate = true
                    view.isPressed = true
                    view.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90).start()
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    sendServiceAction(MicStreamService.ACTION_TRIGGER_START)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (holdingDictate) {
                        holdingDictate = false
                        view.isPressed = false
                        view.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        sendServiceAction(MicStreamService.ACTION_TRIGGER_STOP)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun setupOnboardingControls() {
        binding.btnSetupSettings.setOnClickListener {
            openSettingsSheet()
        }

        binding.btnSetupConnect.setOnClickListener {
            val state = MicStreamService.uiState.value
            if (state.isActive) {
                userDisconnectedThisSession = true
                sendServiceAction(MicStreamService.ACTION_DISCONNECT)
            } else {
                requestPermissionsAndConnect()
            }
        }

        binding.btnSetupSkip.setOnClickListener {
            prefs.hasCompletedSetup = true
            forceSetupScreen = false
            updateVisibleScreen(MicStreamService.uiState.value)
        }

        binding.btnSetupUsbAction.setOnClickListener {
            when (currentSetupBannerState) {
                UsbSetupBannerState.NEED_DEV_OPTIONS -> {
                    Toast.makeText(this, R.string.usb_banner_dev_options_toast, Toast.LENGTH_LONG).show()
                    UsbSetupHelper.openAboutPhone(this)
                }
                UsbSetupBannerState.NEED_USB_DEBUGGING -> {
                    UsbSetupHelper.openDeveloperSettingHighlighted(this, UsbSetupHelper.PREF_KEY_ENABLE_ADB)
                }
                UsbSetupBannerState.TIP_ADB_TIMEOUT -> {
                    UsbSetupHelper.openDeveloperSettingHighlighted(this, UsbSetupHelper.PREF_KEY_ADB_AUTH_TIMEOUT)
                }
                UsbSetupBannerState.ALL_READY -> {}
            }
        }

        binding.btnSetupUsbDismiss.setOnClickListener {
            prefs.dismissedAdbTimeoutTip = true
            refreshSetupUsbBanner()
        }
    }

    private fun observeServiceAndAudio() {
        val fallbackDeviceName = TransportManager.resolveFriendlyDeviceName(this)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    MicStreamService.uiState.collect { state ->
                        if (!wasConnected && state.isConnected) {
                            forceSetupScreen = false
                        }
                        wasConnected = state.isConnected
                        updateVisibleScreen(state)
                        renderStudio(state)
                        renderSetup(state, fallbackDeviceName)
                        applyKeepScreenAwake(state.isConnected)
                    }
                }
                launch {
                    MicStreamService.audioMeter.collect { meter ->
                        binding.voiceWaveform.updateAudio(meter)
                        binding.orbHalo.setVoiceLevel(meter.level)
                    }
                }
            }
        }
    }

    private fun startDictationTimerLoop() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    val state = MicStreamService.uiState.value
                    if (state.isDictating && state.dictationStartedElapsedMs > 0L) {
                        val elapsedSec = ((SystemClock.elapsedRealtime() - state.dictationStartedElapsedMs) / 1000L)
                            .coerceAtLeast(0L)
                        val mins = elapsedSec / 60L
                        val secs = elapsedSec % 60L
                        binding.tvStudioTimer.text = String.format(java.util.Locale.US, "%d:%02d", mins, secs)
                        binding.tvStudioTimer.visibility = View.VISIBLE
                    } else {
                        binding.tvStudioTimer.visibility = View.GONE
                    }
                    delay(200L)
                }
            }
        }
    }

    private fun updateVisibleScreen(state: ServiceUiState) {
        val showStudio = (prefs.hasCompletedSetup || state.isConnected) && !forceSetupScreen
        binding.layoutStudio.visibility = if (showStudio) View.VISIBLE else View.GONE
        binding.layoutSetup.visibility = if (showStudio) View.GONE else View.VISIBLE
    }

    private fun renderStudio(state: ServiceUiState) {
        // 1. Top Status Pill
        when (state.status) {
            ServiceConnectionStatus.CONNECTED_USB -> {
                val label = if (state.hostName.isNotBlank()) {
                    getString(R.string.status_pill_connected, getString(R.string.status_connected_usb), state.hostName)
                } else {
                    getString(R.string.status_connected_usb_full)
                }
                styleStatusChip(binding.chipStudioStatus, label, R.drawable.ic_usb, R.color.status_usb_bg, R.color.status_usb_fg)
            }
            ServiceConnectionStatus.CONNECTED_WIFI -> {
                val label = if (state.hostName.isNotBlank()) {
                    getString(R.string.status_pill_connected, getString(R.string.status_connected_wifi), state.hostName)
                } else {
                    getString(R.string.status_connected_wifi_full)
                }
                styleStatusChip(binding.chipStudioStatus, label, R.drawable.ic_wifi, R.color.status_wifi_bg, R.color.status_wifi_fg)
            }
            ServiceConnectionStatus.SEARCHING -> {
                styleStatusChip(
                    binding.chipStudioStatus,
                    getString(R.string.status_searching),
                    R.drawable.ic_wifi,
                    R.color.status_searching_bg,
                    R.color.status_searching_fg
                )
            }
            ServiceConnectionStatus.DISCONNECTED -> {
                styleStatusChip(
                    binding.chipStudioStatus,
                    getString(R.string.status_disconnected),
                    R.drawable.ic_mic_off,
                    R.color.status_idle_bg,
                    R.color.status_idle_fg
                )
            }
        }

        // 2. Top Mute Toggle Button
        binding.btnStudioMute.isEnabled = state.isActive
        if (state.isMuted) {
            binding.btnStudioMute.setIconResource(R.drawable.ic_mic_off)
            binding.btnStudioMute.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.muted_tint_bg))
            binding.btnStudioMute.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.muted_tint_fg))
        } else {
            binding.btnStudioMute.setIconResource(R.drawable.ic_mic)
            val tonalBg = MaterialColors.getColor(binding.btnStudioMute, com.google.android.material.R.attr.colorSecondaryContainer)
            val tonalFg = MaterialColors.getColor(binding.btnStudioMute, com.google.android.material.R.attr.colorOnSecondaryContainer)
            binding.btnStudioMute.backgroundTintList = ColorStateList.valueOf(tonalBg)
            binding.btnStudioMute.iconTint = ColorStateList.valueOf(tonalFg)
        }

        // 3. Center Waveform & State Label
        val waveformMode = when {
            !state.isActive -> WaveformMode.DISCONNECTED
            !state.isConnected -> WaveformMode.SEARCHING
            state.isMuted -> WaveformMode.MUTED
            state.isDictating -> WaveformMode.ACTIVE
            else -> WaveformMode.READY
        }
        binding.voiceWaveform.setMode(waveformMode)
        binding.orbHalo.setOrbState(
            connected = state.isConnected && !state.isMuted,
            active = state.isConnected && !state.isMuted && state.isDictating
        )

        val transportText = when (state.status) {
            ServiceConnectionStatus.CONNECTED_USB -> getString(R.string.status_connected_usb)
            ServiceConnectionStatus.CONNECTED_WIFI -> getString(R.string.status_connected_wifi)
            else -> ""
        }

        when (waveformMode) {
            WaveformMode.ACTIVE -> {
                binding.viewRecordingDot.visibility = View.VISIBLE
                binding.tvStudioState.setText(R.string.studio_state_listening)
                binding.tvStudioSubtitle.text = getString(
                    R.string.studio_sub_connected,
                    state.hostName.ifBlank { "Handy PC" },
                    transportText
                )
            }
            WaveformMode.READY -> {
                binding.viewRecordingDot.visibility = View.GONE
                binding.tvStudioState.setText(R.string.studio_state_ready)
                binding.tvStudioSubtitle.text = getString(
                    R.string.studio_sub_connected,
                    state.hostName.ifBlank { "Handy PC" },
                    transportText
                )
            }
            WaveformMode.MUTED -> {
                binding.viewRecordingDot.visibility = View.GONE
                binding.tvStudioState.setText(R.string.studio_state_muted)
                binding.tvStudioSubtitle.setText(R.string.studio_sub_muted)
            }
            WaveformMode.SEARCHING -> {
                binding.viewRecordingDot.visibility = View.GONE
                binding.tvStudioState.setText(R.string.studio_state_searching)
                binding.tvStudioSubtitle.text = state.errorMessage ?: getString(R.string.studio_sub_searching)
            }
            WaveformMode.DISCONNECTED -> {
                binding.viewRecordingDot.visibility = View.GONE
                binding.tvStudioState.setText(R.string.studio_state_disconnected)
                binding.tvStudioSubtitle.text = state.errorMessage ?: getString(R.string.studio_sub_disconnected)
            }
        }

        // 4. Bottom Hero Dictate Orb Appearance + Hint
        renderHeroOrb(state)
    }

    private fun renderHeroOrb(state: ServiceUiState) {
        val primaryBg = MaterialColors.getColor(binding.btnHeroDictate, com.google.android.material.R.attr.colorPrimary)
        val primaryFg = MaterialColors.getColor(binding.btnHeroDictate, com.google.android.material.R.attr.colorOnPrimary)
        val tonalBg = MaterialColors.getColor(binding.btnHeroDictate, com.google.android.material.R.attr.colorSurfaceVariant)
        val tonalFg = MaterialColors.getColor(binding.btnHeroDictate, com.google.android.material.R.attr.colorOnSurfaceVariant)
        val activeBg = ContextCompat.getColor(this, R.color.dictate_active_bg)
        val activeFg = ContextCompat.getColor(this, R.color.dictate_active_fg)

        when {
            !state.isActive -> {
                binding.btnHeroDictate.isEnabled = true
                binding.btnHeroDictate.setIconResource(R.drawable.ic_mic)
                binding.btnHeroDictate.backgroundTintList = ColorStateList.valueOf(tonalBg)
                binding.btnHeroDictate.iconTint = ColorStateList.valueOf(tonalFg)
                binding.tvOrbHint.setText(R.string.orb_hint_connect)
            }
            !state.isConnected -> {
                binding.btnHeroDictate.isEnabled = false
                binding.btnHeroDictate.setIconResource(R.drawable.ic_wifi)
                binding.btnHeroDictate.backgroundTintList = ColorStateList.valueOf(tonalBg)
                binding.btnHeroDictate.iconTint = ColorStateList.valueOf(tonalFg)
                binding.tvOrbHint.setText(R.string.orb_hint_connecting)
            }
            state.isMuted -> {
                binding.btnHeroDictate.isEnabled = true
                binding.btnHeroDictate.setIconResource(R.drawable.ic_mic_off)
                binding.btnHeroDictate.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.muted_tint_bg))
                binding.btnHeroDictate.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.muted_tint_fg))
                binding.tvOrbHint.setText(R.string.orb_hint_unmute)
            }
            state.isDictating -> {
                binding.btnHeroDictate.isEnabled = true
                val iconRes = if (prefs.dictationMode == DictationMode.TAP_TO_TOGGLE) {
                    R.drawable.ic_stop
                } else {
                    R.drawable.ic_mic
                }
                binding.btnHeroDictate.setIconResource(iconRes)
                binding.btnHeroDictate.backgroundTintList = ColorStateList.valueOf(activeBg)
                binding.btnHeroDictate.iconTint = ColorStateList.valueOf(activeFg)
                binding.tvOrbHint.setText(
                    if (prefs.dictationMode == DictationMode.HOLD_TO_TALK) {
                        R.string.orb_hint_hold_active
                    } else {
                        R.string.orb_hint_tap_active
                    }
                )
            }
            else -> {
                binding.btnHeroDictate.isEnabled = true
                binding.btnHeroDictate.setIconResource(R.drawable.ic_mic)
                binding.btnHeroDictate.backgroundTintList = ColorStateList.valueOf(primaryBg)
                binding.btnHeroDictate.iconTint = ColorStateList.valueOf(primaryFg)
                binding.tvOrbHint.setText(
                    if (prefs.dictationMode == DictationMode.HOLD_TO_TALK) {
                        R.string.orb_hint_hold_ready
                    } else {
                        R.string.orb_hint_tap_ready
                    }
                )
            }
        }
    }

    private fun renderSetup(state: ServiceUiState, fallbackDeviceName: String) {
        val phoneName = state.deviceName.ifBlank { fallbackDeviceName }
        binding.tvSetupDeviceName.text = getString(R.string.device_label, phoneName)
        when (state.status) {
            ServiceConnectionStatus.CONNECTED_USB -> {
                styleStatusChip(binding.chipSetupStatus, getString(R.string.status_connected_usb_full), R.drawable.ic_usb, R.color.status_usb_bg, R.color.status_usb_fg)
            }
            ServiceConnectionStatus.CONNECTED_WIFI -> {
                styleStatusChip(binding.chipSetupStatus, getString(R.string.status_connected_wifi_full), R.drawable.ic_wifi, R.color.status_wifi_bg, R.color.status_wifi_fg)
            }
            ServiceConnectionStatus.SEARCHING -> {
                styleStatusChip(binding.chipSetupStatus, getString(R.string.status_searching), R.drawable.ic_wifi, R.color.status_searching_bg, R.color.status_searching_fg)
            }
            ServiceConnectionStatus.DISCONNECTED -> {
                styleStatusChip(binding.chipSetupStatus, getString(R.string.status_disconnected), R.drawable.ic_mic_off, R.color.status_idle_bg, R.color.status_idle_fg)
            }
        }
        binding.btnSetupConnect.text = if (state.isActive) {
            getString(R.string.action_disconnect)
        } else {
            getString(R.string.setup_connect_button)
        }
    }

    private fun styleStatusChip(
        chip: com.google.android.material.chip.Chip,
        text: String,
        iconRes: Int,
        bgColorRes: Int,
        fgColorRes: Int
    ) {
        chip.text = text
        chip.setChipIconResource(iconRes)
        chip.setChipBackgroundColorResource(bgColorRes)
        chip.setChipIconTintResource(fgColorRes)
        chip.setTextColor(ContextCompat.getColor(this, fgColorRes))
    }

    private fun animateOrbBounce() {
        binding.btnHeroDictate.animate()
            .scaleX(0.92f)
            .scaleY(0.92f)
            .setDuration(75)
            .withEndAction {
                binding.btnHeroDictate.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(140)
                    .start()
            }
            .start()
    }

    private fun refreshSetupUsbBanner() {
        val state = UsbSetupHelper.evaluateBannerState(this, prefs.dismissedAdbTimeoutTip)
        currentSetupBannerState = state
        when (state) {
            UsbSetupBannerState.NEED_DEV_OPTIONS -> {
                binding.cardSetupUsbBanner.visibility = View.VISIBLE
                binding.tvSetupUsbMessage.setText(R.string.usb_banner_need_dev_options)
                binding.btnSetupUsbAction.setText(R.string.usb_banner_btn_about_phone)
                binding.btnSetupUsbDismiss.visibility = View.GONE
            }
            UsbSetupBannerState.NEED_USB_DEBUGGING -> {
                binding.cardSetupUsbBanner.visibility = View.VISIBLE
                binding.tvSetupUsbMessage.setText(R.string.usb_banner_need_usb_debug)
                binding.btnSetupUsbAction.setText(R.string.usb_banner_btn_enable_usb)
                binding.btnSetupUsbDismiss.visibility = View.GONE
            }
            UsbSetupBannerState.TIP_ADB_TIMEOUT -> {
                binding.cardSetupUsbBanner.visibility = View.VISIBLE
                binding.tvSetupUsbMessage.setText(R.string.usb_banner_adb_timeout_tip)
                binding.btnSetupUsbAction.setText(R.string.usb_banner_btn_open_setting)
                binding.btnSetupUsbDismiss.visibility = View.VISIBLE
            }
            UsbSetupBannerState.ALL_READY -> {
                binding.cardSetupUsbBanner.visibility = View.GONE
            }
        }
    }

    private fun openSettingsSheet() {
        if (supportFragmentManager.findFragmentByTag(SettingsBottomSheet.TAG) != null) return
        SettingsBottomSheet().show(supportFragmentManager, SettingsBottomSheet.TAG)
    }

    // --- SettingsBottomSheet.Host ---

    override fun onDictationModeChanged(mode: DictationMode) {
        renderHeroOrb(MicStreamService.uiState.value)
    }

    override fun onConnectToggleRequested() {
        val state = MicStreamService.uiState.value
        if (state.isActive) {
            userDisconnectedThisSession = true
            sendServiceAction(MicStreamService.ACTION_DISCONNECT)
        } else {
            requestPermissionsAndConnect()
        }
    }

    override fun onAudioSourceUpdated() {
        if (MicStreamService.uiState.value.isActive) {
            sendServiceAction(MicStreamService.ACTION_SETTINGS_UPDATED)
        }
    }

    override fun onKeepScreenAwakeChanged(enabled: Boolean) {
        applyKeepScreenAwake(MicStreamService.uiState.value.isConnected)
    }

    override fun onOpenSetupGuideRequested() {
        forceSetupScreen = true
        refreshSetupUsbBanner()
        updateVisibleScreen(MicStreamService.uiState.value)
    }

    override fun onCheckUpdatesRequested() {
        checkForAppUpdates()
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
            userDisconnectedThisSession = false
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
        lifecycleScope.launch {
            val result = UpdateChecker.checkForUpdates()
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
}
