package com.phonemic.handy

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.transition.ChangeBounds
import android.transition.TransitionManager
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.phonemic.handy.audio.WhisperConfig
import com.phonemic.handy.databinding.ActivityMainBinding
import com.phonemic.handy.net.Refusal
import com.phonemic.handy.net.TransportManager
import com.phonemic.handy.pairing.Pairing
import com.phonemic.handy.pairing.PairingState
import com.phonemic.handy.pairing.PairingStore
import com.phonemic.handy.prefs.AppPrefs
import com.phonemic.handy.prefs.DictationMode
import com.phonemic.handy.prefs.OrbPlacementCalculator
import com.phonemic.handy.prefs.OrbPositionOption
import com.phonemic.handy.prefs.OrbSizeOption
import com.phonemic.handy.prefs.StudioLayoutOption
import com.phonemic.handy.prefs.WhisperDockMode
import com.phonemic.handy.service.MicStreamService
import com.phonemic.handy.service.ServiceConnectionStatus
import com.phonemic.handy.service.ServiceUiState
import com.phonemic.handy.ui.PairingBottomSheet
import com.phonemic.handy.ui.SettingsBottomSheet
import com.phonemic.handy.ui.ThemePalette
import com.phonemic.handy.ui.ThemePalettes
import com.phonemic.handy.ui.WaveformMode
import com.phonemic.handy.ui.WhisperSettingsBottomSheet
import com.phonemic.handy.ui.detailRes
import com.phonemic.handy.ui.titleRes
import com.phonemic.handy.update.UpdateChecker
import com.phonemic.handy.usb.UsbSetupBannerState
import com.phonemic.handy.usb.UsbSetupHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity(), SettingsBottomSheet.Host, WhisperSettingsBottomSheet.Host {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private lateinit var pairingStore: PairingStore
    private val isPaired: Boolean
        get() = pairingStore.pc != null
    private var currentPalette: ThemePalette = ThemePalettes.AURORA

    private var forceSetupScreen = false
    private var wasConnected = false
    private var userDisconnectedThisSession = false
    private var holdingDictate = false
    private var currentSetupBannerState = UsbSetupBannerState.ALL_READY
    private var lastTopInsetPx = 0
    private var lastBottomInsetPx = 0
    private var lastAppliedLayoutSig = ""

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
        pairingStore = PairingStore(this)
        currentPalette = ThemePalettes.byId(prefs.themeId)

        applySystemBarInsets()
        setupStudioControls()
        setupOnboardingControls()
        setupOrbPlacementLayout()
        applyOrbPlacement(animate = false)
        applyThemePalette(currentPalette)
        observeServiceAndAudio()
        startDictationTimerLoop()

        wasConnected = MicStreamService.uiState.value.isConnected
        if (wasConnected) {
            prefs.hasCompletedSetup = true
        }
        updateVisibleScreen(MicStreamService.uiState.value)
    }

    override fun onStart() {
        super.onStart()
        MicStreamService.notifyAppForegrounded()
        // Auto-reconnect seamlessly on app launch or when returning from background.
        if (prefs.hasCompletedSetup && prefs.autoConnect && !userDisconnectedThisSession) {
            if (isPaired && hasMicPermission() && !MicStreamService.uiState.value.isActive) {
                sendServiceAction(MicStreamService.ACTION_CONNECT)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSetupUsbBanner()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            MicStreamService.notifyAppBackgrounded()
        }
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.contentInsetsHost) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            lastTopInsetPx = bars.top
            lastBottomInsetPx = bars.bottom
            view.updatePadding(
                left = bars.left,
                top = bars.top,
                right = bars.right,
                bottom = bars.bottom
            )
            applyOrbPlacement(animate = false)
            insets
        }
    }

    private fun setupOrbPlacementLayout() {
        binding.layoutStudio.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if ((bottom - top) != (oldBottom - oldTop) || (right - left) != (oldRight - oldLeft)) {
                binding.layoutStudio.post { applyOrbPlacement(animate = false) }
            }
        }
        binding.studioTopBar.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if ((bottom - top) != (oldBottom - oldTop)) {
                binding.layoutStudio.post { applyOrbPlacement(animate = false) }
            }
        }
    }

    private fun applyOrbPlacement(animate: Boolean) {
        val density = resources.displayMetrics.density
        val contentHeightPx = binding.layoutStudio.height.takeIf { it > 0 }
            ?: (resources.displayMetrics.heightPixels - lastTopInsetPx - lastBottomInsetPx).coerceAtLeast(1)
        val contentWidthPx = binding.layoutStudio.width.takeIf { it > 0 }
            ?: resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val topBarHeightPx = binding.studioTopBar.height.takeIf { it > 0 }
            ?: (68f * density).toInt()
        val positionOption = prefs.orbPosition
        val sizeOption = prefs.orbSize
        val layoutOption = prefs.studioLayout

        val metrics = OrbPlacementCalculator.compute(
            option = positionOption,
            sizeOption = sizeOption,
            layoutOption = layoutOption,
            contentHeightPx = contentHeightPx,
            contentWidthPx = contentWidthPx,
            topInsetPx = lastTopInsetPx,
            bottomInsetPx = lastBottomInsetPx,
            topBarHeightPx = topBarHeightPx,
            density = density
        )

        val sig = "${layoutOption.key}:${positionOption.key}:${sizeOption.key}:${metrics.bottomPaddingPx}:${metrics.waveformHeightPx}:${metrics.whisperDockMode}:${metrics.orbDiameterPx}"
        if (sig == lastAppliedLayoutSig) return
        lastAppliedLayoutSig = sig

        if (animate && binding.layoutStudio.isLaidOut) {
            TransitionManager.beginDelayedTransition(
                binding.layoutStudio,
                ChangeBounds().apply { duration = 240L }
            )
        }

        // 1. Update inner orb/halo/icon/hint sizing cleanly.
        val haloLp = binding.orbHaloContainer.layoutParams
        if (haloLp.width != metrics.haloSizePx || haloLp.height != metrics.haloSizePx) {
            haloLp.width = metrics.haloSizePx
            haloLp.height = metrics.haloSizePx
            binding.orbHaloContainer.layoutParams = haloLp
        }
        val orbLp = binding.btnHeroDictate.layoutParams
        if (orbLp.width != metrics.orbDiameterPx || orbLp.height != metrics.orbDiameterPx) {
            orbLp.width = metrics.orbDiameterPx
            orbLp.height = metrics.orbDiameterPx
            binding.btnHeroDictate.layoutParams = orbLp
            binding.btnHeroDictate.radius = metrics.orbDiameterPx * 0.5f
        }
        val iconLp = binding.ivHeroIcon.layoutParams
        if (iconLp.width != metrics.iconSizePx || iconLp.height != metrics.iconSizePx) {
            iconLp.width = metrics.iconSizePx
            iconLp.height = metrics.iconSizePx
            binding.ivHeroIcon.layoutParams = iconLp
        }
        val hintLp = binding.tvOrbHint.layoutParams as ViewGroup.MarginLayoutParams
        if (hintLp.topMargin != metrics.hintTopMarginPx) {
            hintLp.topMargin = metrics.hintTopMarginPx
            binding.tvOrbHint.layoutParams = hintLp
        }
        binding.orbHalo.setOrbDiameterDp(sizeOption.orbDiameterDp)
        binding.voiceWaveform.setOrbFocusSpread(metrics.waveOrbSpread)

        // 2. Apply ConstraintSet for the selected Studio Layout Mode.
        val cs = ConstraintSet()
        cs.clone(binding.layoutStudio)

        // Clear dynamic vertical links on the 4 movable groups before re-binding.
        cs.clear(R.id.studioStatusHeader, ConstraintSet.TOP)
        cs.clear(R.id.studioStatusHeader, ConstraintSet.BOTTOM)
        cs.clear(R.id.voiceWaveform, ConstraintSet.TOP)
        cs.clear(R.id.voiceWaveform, ConstraintSet.BOTTOM)
        cs.clear(R.id.btnWhisperToggle, ConstraintSet.TOP)
        cs.clear(R.id.btnWhisperToggle, ConstraintSet.BOTTOM)
        cs.clear(R.id.studioOrbGroup, ConstraintSet.TOP)
        cs.clear(R.id.studioOrbGroup, ConstraintSet.BOTTOM)

        val dp = { v: Float -> (v * density).toInt() }

        // Orb group always sits at exact target ergonomic bottom margin.
        cs.connect(R.id.studioOrbGroup, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM, metrics.bottomPaddingPx)
        cs.constrainHeight(R.id.voiceWaveform, metrics.waveformHeightPx)
        cs.setVerticalBias(R.id.studioStatusHeader, 0.5f)
        cs.setVerticalBias(R.id.voiceWaveform, 0.5f)

        // Use translationY for Classic's slight -4..-8 dp halo tuck (ConstraintLayout clamps negative margins).
        binding.btnWhisperToggle.translationY = if (layoutOption == StudioLayoutOption.CLASSIC) {
            metrics.whisperBottomMarginPx.toFloat()
        } else {
            0f
        }

        when (layoutOption) {
            StudioLayoutOption.CLASSIC -> {
                // Classic stacked layout (unchanged default baseline).
                cs.connect(R.id.btnWhisperToggle, ConstraintSet.BOTTOM, R.id.studioOrbGroup, ConstraintSet.TOP, 0)
                cs.connect(R.id.studioStatusHeader, ConstraintSet.TOP, R.id.studioTopBar, ConstraintSet.BOTTOM, 0)
                cs.connect(R.id.studioStatusHeader, ConstraintSet.BOTTOM, R.id.voiceWaveform, ConstraintSet.TOP, 0)
                cs.connect(R.id.voiceWaveform, ConstraintSet.TOP, R.id.studioStatusHeader, ConstraintSet.BOTTOM, dp(14f))
                cs.connect(R.id.voiceWaveform, ConstraintSet.BOTTOM, R.id.btnWhisperToggle, ConstraintSet.TOP, 0)
                cs.setVerticalChainStyle(R.id.studioStatusHeader, ConstraintSet.CHAIN_PACKED)
                cs.setVerticalBias(R.id.studioStatusHeader, 0.45f)
            }
            StudioLayoutOption.FULL_WAVE -> {
                // Giant unshrinking ambient waveform flowing seamlessly behind the orb.
                cs.connect(R.id.studioStatusHeader, ConstraintSet.TOP, R.id.studioTopBar, ConstraintSet.BOTTOM, dp(6f))
                if (metrics.whisperDockMode == WhisperDockMode.BOTTOM_DOCK) {
                    cs.connect(R.id.btnWhisperToggle, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM, dp(16f))
                    cs.connect(R.id.voiceWaveform, ConstraintSet.TOP, R.id.studioStatusHeader, ConstraintSet.BOTTOM, dp(4f))
                } else {
                    cs.connect(R.id.btnWhisperToggle, ConstraintSet.TOP, R.id.studioStatusHeader, ConstraintSet.BOTTOM, dp(10f))
                    cs.connect(R.id.voiceWaveform, ConstraintSet.TOP, R.id.btnWhisperToggle, ConstraintSet.BOTTOM, dp(2f))
                }
            }
            StudioLayoutOption.HIGH_WAVE -> {
                // Dedicated full-size 244 dp upper waveform stage that never shrinks when orb rises.
                cs.connect(R.id.studioStatusHeader, ConstraintSet.TOP, R.id.studioTopBar, ConstraintSet.BOTTOM, dp(4f))
                if (metrics.whisperDockMode == WhisperDockMode.BOTTOM_DOCK) {
                    cs.connect(R.id.btnWhisperToggle, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM, dp(16f))
                    cs.connect(R.id.voiceWaveform, ConstraintSet.TOP, R.id.studioStatusHeader, ConstraintSet.BOTTOM, dp(4f))
                } else {
                    cs.connect(R.id.btnWhisperToggle, ConstraintSet.TOP, R.id.studioStatusHeader, ConstraintSet.BOTTOM, dp(8f))
                    cs.connect(R.id.voiceWaveform, ConstraintSet.TOP, R.id.btnWhisperToggle, ConstraintSet.BOTTOM, dp(4f))
                }
            }
            StudioLayoutOption.HORIZON -> {
                // 280 dp orb-tracked horizontal wave radiating out from behind the orb centerline.
                cs.connect(R.id.studioStatusHeader, ConstraintSet.TOP, R.id.studioTopBar, ConstraintSet.BOTTOM, dp(4f))
                cs.connect(R.id.studioStatusHeader, ConstraintSet.BOTTOM, R.id.studioOrbGroup, ConstraintSet.TOP, 0)
                cs.setVerticalBias(R.id.studioStatusHeader, 0.42f)

                cs.connect(R.id.voiceWaveform, ConstraintSet.TOP, R.id.studioOrbGroup, ConstraintSet.TOP, 0)
                cs.connect(R.id.voiceWaveform, ConstraintSet.BOTTOM, R.id.studioOrbGroup, ConstraintSet.BOTTOM, 0)
                cs.setVerticalBias(R.id.voiceWaveform, 0.48f)

                if (metrics.whisperDockMode == WhisperDockMode.BOTTOM_DOCK) {
                    cs.connect(R.id.btnWhisperToggle, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM, dp(16f))
                } else {
                    cs.connect(R.id.btnWhisperToggle, ConstraintSet.TOP, R.id.studioStatusHeader, ConstraintSet.BOTTOM, dp(10f))
                }
            }
        }

        cs.applyTo(binding.layoutStudio)
    }

    private fun applyThemePalette(palette: ThemePalette) {
        currentPalette = palette

        // Match status/navigation bar icon brightness to theme luminance.
        val insetsController = WindowInsetsControllerCompat(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = palette.isLight
        insetsController.isAppearanceLightNavigationBars = palette.isLight

        // Update animated studio views.
        binding.studioBackdrop.setThemePalette(palette)
        binding.voiceWaveform.setThemePalette(palette)
        binding.orbHalo.setThemePalette(palette)

        // Studio typography & glass buttons.
        binding.tvStudioState.setTextColor(palette.textPrimary)
        binding.tvStudioSubtitle.setTextColor(palette.textSecondary)
        binding.tvOrbHint.setTextColor(palette.textSecondary)
        binding.tvStudioTimer.setTextColor(palette.orbActiveStart)

        binding.btnStudioSettings.setCardBackgroundColor(palette.glassSurface)
        binding.btnStudioSettings.strokeColor = palette.glassBorder
        binding.ivStudioSettings.setColorFilter(palette.textPrimary)

        binding.btnSetupSettings.setCardBackgroundColor(palette.glassSurface)
        binding.btnSetupSettings.strokeColor = palette.glassBorder
        binding.ivSetupSettings.setColorFilter(palette.textPrimary)

        // Setup screen glass cards & hero orb.
        binding.cardSetupHero.setCardBackgroundColor(palette.glassSurface)
        binding.cardSetupHero.strokeColor = palette.glassBorder
        binding.tvSetupTitle.setTextColor(palette.textPrimary)
        binding.tvSetupSubtitle.setTextColor(palette.textSecondary)
        binding.tvSetupDeviceName.setTextColor(palette.textSecondary)

        binding.setupIconOrbFill.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(palette.orbReadyStart, palette.orbReadyEnd)
        ).apply {
            shape = GradientDrawable.OVAL
        }

        binding.cardSetupUsbBanner.setCardBackgroundColor(palette.glassSurface)
        binding.cardSetupUsbBanner.strokeColor = palette.glassBorder
        binding.ivSetupUsbIcon.setColorFilter(palette.waveReadyStart)
        binding.tvSetupUsbTitle.setTextColor(palette.textPrimary)
        binding.tvSetupUsbMessage.setTextColor(palette.textSecondary)

        binding.btnSetupConnect.backgroundTintList = ColorStateList.valueOf(palette.orbReadyStart)
        binding.btnSetupConnect.setTextColor(palette.orbIconColor)
        binding.btnSetupConnect.iconTint = ColorStateList.valueOf(palette.orbIconColor)
        binding.btnSetupSkip.setTextColor(palette.textSecondary)

        // Refresh state-dependent colors (mute, whisper pill, hero orb, status pills).
        renderStudio(MicStreamService.uiState.value)
        renderSetup(MicStreamService.uiState.value, TransportManager.resolveFriendlyDeviceName(this))
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupStudioControls() {
        binding.btnStudioSettings.setOnClickListener {
            openSettingsSheet()
        }

        binding.cardStudioStatus.setOnClickListener {
            val state = MicStreamService.uiState.value
            if (!state.isActive) {
                connectOrPair()
            } else {
                openSettingsSheet()
            }
        }

        binding.btnStudioMute.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            if (MicStreamService.uiState.value.isActive) {
                sendServiceAction(MicStreamService.ACTION_TOGGLE_MUTE)
            } else {
                connectOrPair()
            }
        }

        // Main-screen Whisper Mode toggle button (tap toggles DSP; long-press opens Whisper Lab).
        binding.btnWhisperToggle.setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            if (MicStreamService.uiState.value.isActive) {
                sendServiceAction(MicStreamService.ACTION_TOGGLE_WHISPER)
            } else {
                prefs.whisperMode = !prefs.whisperMode
                renderStudio(MicStreamService.uiState.value)
            }
        }
        binding.btnWhisperToggle.setOnLongClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            openWhisperLabSheet()
            true
        }

        // Bigger 114 dp Hero Dictate Orb: Tap-to-Toggle or Hold-to-Talk.
        binding.btnHeroDictate.setOnClickListener { view ->
            val state = MicStreamService.uiState.value
            if (!state.isActive) {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                connectOrPair()
                return@setOnClickListener
            }
            if (!state.isConnected && !state.isDictating) return@setOnClickListener
            if (state.isMuted) {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                sendServiceAction(MicStreamService.ACTION_TOGGLE_MUTE)
                return@setOnClickListener
            }
            if (finishesOnTap(state)) {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                animateOrbBounce()
                sendServiceAction(MicStreamService.ACTION_TRIGGER_TOGGLE)
            }
        }

        binding.btnHeroDictate.setOnTouchListener { view, event ->
            val state = MicStreamService.uiState.value
            val canInteract = (state.isConnected || state.isDictating || holdingDictate) &&
                !state.isMuted &&
                (holdingDictate || !finishesOnTap(state))
            if (!canInteract) {
                return@setOnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!state.isConnected && !state.isDictating) {
                        return@setOnTouchListener false
                    }
                    holdingDictate = true
                    view.isPressed = true
                    view.animate().scaleX(0.93f).scaleY(0.93f).setDuration(85).start()
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    sendServiceAction(MicStreamService.ACTION_TRIGGER_START)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (holdingDictate) {
                        holdingDictate = false
                        view.isPressed = false
                        view.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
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
                connectOrPair()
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
                    Pairing.state.collect { state ->
                        if (state is PairingState.Paired) onPaired(state.pcName)
                    }
                }
                launch {
                    MicStreamService.audioMeter.collect { meter ->
                        binding.voiceWaveform.updateAudio(meter)
                        binding.orbHalo.setVoiceLevel(meter.level)
                        binding.studioBackdrop.setVoiceLevel(meter.level)
                    }
                }
            }
        }
    }

    private fun startDictationTimerLoop() {
        // Event-driven: 0 wakeups/sec while idle; ticks at 10 Hz only while actively dictating/finishing.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                MicStreamService.uiState.collectLatest { state ->
                    if (!state.isFinishing && !state.isDictating) {
                        binding.tvStudioTimer.visibility = View.GONE
                        return@collectLatest
                    }
                    binding.tvStudioTimer.visibility = View.VISIBLE
                    while (isActive) {
                        val current = MicStreamService.uiState.value
                        when {
                            current.isFinishing && current.finishingEndsElapsedMs > 0L -> {
                                val remainMs = (current.finishingEndsElapsedMs - SystemClock.elapsedRealtime())
                                    .coerceAtLeast(0L)
                                binding.tvStudioTimer.text = String.format(Locale.US, "%.1fs", remainMs / 1000f)
                            }
                            current.isDictating && current.dictationStartedElapsedMs > 0L -> {
                                val elapsedSec = ((SystemClock.elapsedRealtime() - current.dictationStartedElapsedMs) / 1000L)
                                    .coerceAtLeast(0L)
                                val mins = elapsedSec / 60L
                                val secs = elapsedSec % 60L
                                binding.tvStudioTimer.text = String.format(Locale.US, "%d:%02d", mins, secs)
                            }
                            else -> {
                                binding.tvStudioTimer.visibility = View.GONE
                                return@collectLatest
                            }
                        }
                        delay(100L)
                    }
                }
            }
        }
    }

    private fun updateVisibleScreen(state: ServiceUiState) {
        val showStudio = (prefs.hasCompletedSetup || state.isConnected) && !forceSetupScreen
        binding.layoutStudio.visibility = if (showStudio) View.VISIBLE else View.GONE
        binding.layoutSetup.visibility = if (showStudio) View.GONE else View.VISIBLE
    }

    /** A dictation started on the PC isn't tied to holding the button, so there a tap ends it. */
    private fun finishesOnTap(state: ServiceUiState): Boolean =
        prefs.dictationMode == DictationMode.TAP_TO_TOGGLE || (state.isDictating && state.dictationFromPc)

    private fun effectiveWhisperMode(state: ServiceUiState): Boolean {
        return if (state.isActive) state.whisperMode else prefs.whisperMode
    }

    private fun renderStudio(state: ServiceUiState) {
        val palette = currentPalette
        val whisperOn = effectiveWhisperMode(state)

        // 1. Top Status Pill (explicitly contrast-matched to the selected ThemePalette)
        val usbFg = if (palette.isLight) Color.parseColor("#0B5D36") else Color.parseColor("#6EE7B7")
        val usbBg = if (palette.isLight) Color.parseColor("#D7F4E3") else ColorUtils.setAlphaComponent(usbFg, 38)
        val wifiFg = if (palette.isLight) Color.parseColor("#0C4A8A") else Color.parseColor("#7DD3FC")
        val wifiBg = if (palette.isLight) Color.parseColor("#D8EAFF") else ColorUtils.setAlphaComponent(wifiFg, 38)
        val searchFg = if (palette.isLight) Color.parseColor("#7A4F01") else Color.parseColor("#FCD34D")
        val searchBg = if (palette.isLight) Color.parseColor("#FFF0CC") else ColorUtils.setAlphaComponent(searchFg, 38)
        val mutedFg = if (palette.isLight) Color.parseColor("#B3261E") else Color.parseColor("#FCA5A5")
        val mutedBg = if (palette.isLight) Color.parseColor("#FCE4E6") else ColorUtils.setAlphaComponent(mutedFg, 42)

        when (state.status) {
            ServiceConnectionStatus.CONNECTED_USB -> {
                val label = if (state.hostName.isNotBlank()) {
                    getString(R.string.status_pill_connected, getString(R.string.status_connected_usb), state.hostName)
                } else {
                    getString(R.string.status_connected_usb_full)
                }
                styleGlassStatusPill(
                    binding.cardStudioStatus,
                    binding.ivStudioStatusIcon,
                    binding.tvStudioStatusPill,
                    label,
                    R.drawable.ic_usb,
                    usbFg,
                    usbBg
                )
            }
            ServiceConnectionStatus.CONNECTED_WIFI -> {
                val label = if (state.hostName.isNotBlank()) {
                    getString(R.string.status_pill_connected, getString(R.string.status_connected_wifi), state.hostName)
                } else {
                    getString(R.string.status_connected_wifi_full)
                }
                styleGlassStatusPill(
                    binding.cardStudioStatus,
                    binding.ivStudioStatusIcon,
                    binding.tvStudioStatusPill,
                    label,
                    R.drawable.ic_wifi,
                    wifiFg,
                    wifiBg
                )
            }
            ServiceConnectionStatus.SEARCHING -> {
                styleGlassStatusPill(
                    binding.cardStudioStatus,
                    binding.ivStudioStatusIcon,
                    binding.tvStudioStatusPill,
                    getString(if (state.refusal != null) R.string.status_disconnected else R.string.status_searching),
                    R.drawable.ic_wifi,
                    searchFg,
                    searchBg
                )
            }
            ServiceConnectionStatus.DISCONNECTED -> {
                binding.cardStudioStatus.setCardBackgroundColor(palette.glassSurface)
                binding.cardStudioStatus.strokeColor = palette.glassBorder
                binding.ivStudioStatusIcon.setImageResource(R.drawable.ic_mic_off)
                binding.ivStudioStatusIcon.setColorFilter(palette.textSecondary)
                binding.tvStudioStatusPill.text = getString(R.string.status_disconnected)
                binding.tvStudioStatusPill.setTextColor(palette.textSecondary)
            }
        }

        // 2. Top Pixel-Centered Mute Toggle Button
        binding.btnStudioMute.alpha = if (state.isActive) 1f else 0.55f
        if (state.isMuted) {
            binding.ivStudioMute.setImageResource(R.drawable.ic_mic_off)
            binding.btnStudioMute.setCardBackgroundColor(mutedBg)
            binding.btnStudioMute.strokeColor = ColorUtils.setAlphaComponent(mutedFg, 115)
            binding.ivStudioMute.setColorFilter(mutedFg)
        } else {
            binding.ivStudioMute.setImageResource(R.drawable.ic_mic)
            binding.btnStudioMute.setCardBackgroundColor(palette.glassSurface)
            binding.btnStudioMute.strokeColor = palette.glassBorder
            binding.ivStudioMute.setColorFilter(palette.textPrimary)
        }

        // 3. Main-Screen Whisper Mode Pill
        if (whisperOn) {
            binding.btnWhisperToggle.setCardBackgroundColor(palette.whisperBg)
            binding.btnWhisperToggle.strokeColor = palette.whisperAccent
            binding.ivWhisperIcon.setColorFilter(palette.whisperAccent)
            binding.tvWhisperLabel.setText(R.string.whisper_mode_on)
            binding.tvWhisperLabel.setTextColor(palette.whisperAccent)
        } else {
            binding.btnWhisperToggle.setCardBackgroundColor(palette.glassSurface)
            binding.btnWhisperToggle.strokeColor = palette.glassBorder
            binding.ivWhisperIcon.setColorFilter(palette.textSecondary)
            binding.tvWhisperLabel.setText(R.string.whisper_mode_off)
            binding.tvWhisperLabel.setTextColor(palette.textSecondary)
        }

        // 4. Center Waveform, Backdrop & State Header
        val waveformMode = when {
            !state.isActive -> WaveformMode.DISCONNECTED
            state.isMuted -> WaveformMode.MUTED
            state.isDictating -> WaveformMode.ACTIVE
            !state.isConnected -> WaveformMode.SEARCHING
            else -> WaveformMode.READY
        }
        binding.voiceWaveform.setWhisperMode(whisperOn)
        binding.voiceWaveform.setMode(waveformMode)
        binding.orbHalo.setWhisperMode(whisperOn)
        binding.orbHalo.setOrbState(
            connected = (state.isConnected || state.isDictating) && !state.isMuted,
            active = !state.isMuted && state.isDictating,
            searching = state.isActive && !state.isConnected && !state.isDictating
        )
        binding.studioBackdrop.setVisualState(
            isDictating = waveformMode == WaveformMode.ACTIVE,
            whisperMode = whisperOn
        )

        val transportText = when (state.status) {
            ServiceConnectionStatus.CONNECTED_USB -> getString(R.string.status_connected_usb)
            ServiceConnectionStatus.CONNECTED_WIFI -> getString(R.string.status_connected_wifi)
            else -> ""
        }
        val pcName = state.hostName.ifBlank { "Handy PC" }
        val gainDbInt = prefs.whisperConfig.gainDb.toInt()
        val bufferedSecStr = String.format(Locale.US, "%.1f", state.bufferedAudioMs / 1000f)

        // The reasons for not being connected are whole sentences, unlike the other titles.
        val isSentence = state.refusal != null || (waveformMode == WaveformMode.SEARCHING && state.noAnswer)
        binding.tvStudioState.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isSentence) 20f else 28f)

        when (waveformMode) {
            WaveformMode.ACTIVE -> {
                binding.viewRecordingDot.visibility = View.VISIBLE
                binding.tvStudioState.setText(
                    when {
                        state.isBufferingOffline && !state.isConnected -> R.string.studio_state_buffering
                        state.isFinishing -> R.string.studio_state_finishing
                        whisperOn -> R.string.studio_state_whispering
                        else -> R.string.studio_state_listening
                    }
                )
                binding.tvStudioSubtitle.text = when {
                    state.isBufferingOffline && !state.isConnected ->
                        getString(R.string.studio_sub_buffering, bufferedSecStr)
                    whisperOn -> getString(R.string.studio_sub_connected_whisper, pcName, gainDbInt)
                    else -> getString(R.string.studio_sub_connected, pcName, transportText)
                }
            }
            WaveformMode.READY -> {
                binding.viewRecordingDot.visibility = View.GONE
                binding.tvStudioState.setText(
                    if (state.isBufferingOffline) R.string.studio_state_syncing else R.string.studio_state_ready
                )
                binding.tvStudioSubtitle.text = if (whisperOn) {
                    getString(R.string.studio_sub_connected_whisper, pcName, gainDbInt)
                } else {
                    getString(R.string.studio_sub_connected, pcName, transportText)
                }
            }
            WaveformMode.MUTED -> {
                binding.viewRecordingDot.visibility = View.GONE
                if (state.refusal != null) {
                    showRefusal(state.refusal) // Unmuting wouldn't help. The button still shows mute.
                } else {
                    binding.tvStudioState.setText(R.string.studio_state_muted)
                    binding.tvStudioSubtitle.setText(R.string.studio_sub_muted)
                }
            }
            WaveformMode.SEARCHING -> {
                binding.viewRecordingDot.visibility = View.GONE
                if (state.isBufferingOffline && state.bufferedAudioMs > 0) {
                    binding.tvStudioState.setText(R.string.studio_state_syncing)
                    binding.tvStudioSubtitle.text = getString(R.string.studio_sub_syncing, bufferedSecStr)
                } else if (state.refusal != null) {
                    showRefusal(state.refusal)
                } else if (state.noAnswer) {
                    binding.tvStudioState.setText(R.string.no_answer)
                    binding.tvStudioSubtitle.setText(R.string.no_answer_detail)
                } else {
                    binding.tvStudioState.setText(R.string.studio_state_searching)
                    binding.tvStudioSubtitle.text = state.errorMessage ?: getString(R.string.studio_sub_searching)
                }
            }
            WaveformMode.DISCONNECTED -> {
                binding.viewRecordingDot.visibility = View.GONE
                if (state.refusal != null) {
                    showRefusal(state.refusal)
                } else if (!isPaired) {
                    binding.tvStudioState.setText(R.string.studio_state_not_paired)
                    binding.tvStudioSubtitle.setText(R.string.studio_sub_not_paired)
                } else {
                    binding.tvStudioState.setText(R.string.studio_state_disconnected)
                    binding.tvStudioSubtitle.text = state.errorMessage ?: getString(R.string.studio_sub_disconnected)
                }
            }
        }

        // 5. Bigger 114 dp Gradient Hero Dictate Orb
        renderHeroOrb(state, whisperOn)
    }

    private fun showRefusal(refusal: Refusal) {
        binding.tvStudioState.setText(refusal.titleRes)
        binding.tvStudioSubtitle.setText(refusal.detailRes)
    }

    private fun renderHeroOrb(state: ServiceUiState, whisperOn: Boolean) {
        val palette = currentPalette

        fun applyOrbGradient(startColor: Int, endColor: Int, rimColor: Int) {
            binding.heroOrbFill.background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(startColor, endColor)
            ).apply {
                shape = GradientDrawable.OVAL
            }
            binding.btnHeroDictate.strokeColor = rimColor
        }

        when {
            !state.isActive -> {
                binding.btnHeroDictate.isEnabled = true
                applyOrbGradient(palette.glassSurface, palette.glassSurface, palette.glassBorder)
                binding.ivHeroIcon.setImageResource(R.drawable.ic_mic)
                binding.ivHeroIcon.setColorFilter(palette.textPrimary)
                binding.tvOrbHint.setText(if (isPaired) R.string.orb_hint_connect else R.string.orb_hint_pair)
            }
            !state.isConnected && !state.isDictating -> {
                binding.btnHeroDictate.isEnabled = false
                applyOrbGradient(palette.glassSurface, palette.glassSurface, palette.glassBorder)
                binding.ivHeroIcon.setImageResource(R.drawable.ic_wifi)
                binding.ivHeroIcon.setColorFilter(palette.textSecondary)
                binding.tvOrbHint.setText(
                    when {
                        state.isBufferingOffline -> R.string.orb_hint_syncing
                        state.refusal != null -> R.string.orb_hint_retrying
                        else -> R.string.orb_hint_connecting
                    }
                )
            }
            state.isMuted -> {
                binding.btnHeroDictate.isEnabled = true
                val fg = if (palette.isLight) Color.parseColor("#B3261E") else Color.parseColor("#FCA5A5")
                val bg = if (palette.isLight) Color.parseColor("#FCE4E6") else ColorUtils.setAlphaComponent(fg, 44)
                applyOrbGradient(bg, bg, ColorUtils.setAlphaComponent(fg, 120))
                binding.ivHeroIcon.setImageResource(R.drawable.ic_mic_off)
                binding.ivHeroIcon.setColorFilter(fg)
                binding.tvOrbHint.setText(R.string.orb_hint_unmute)
            }
            state.isDictating -> {
                binding.btnHeroDictate.isEnabled = true
                applyOrbGradient(
                    palette.orbActiveStart,
                    palette.orbActiveEnd,
                    ColorUtils.setAlphaComponent(palette.orbIconColor, 145)
                )
                val finishesOnTap = finishesOnTap(state)
                val iconRes = if (finishesOnTap) {
                    R.drawable.ic_stop
                } else {
                    R.drawable.ic_mic
                }
                binding.ivHeroIcon.setImageResource(iconRes)
                binding.ivHeroIcon.setColorFilter(palette.orbIconColor)
                binding.tvOrbHint.setText(
                    when {
                        state.isFinishing && finishesOnTap -> R.string.orb_hint_finishing_tap
                        state.isFinishing -> R.string.orb_hint_finishing_hold
                        finishesOnTap -> R.string.orb_hint_tap_active
                        else -> R.string.orb_hint_hold_active
                    }
                )
            }
            else -> {
                binding.btnHeroDictate.isEnabled = true
                val startColor = if (whisperOn) {
                    ColorUtils.blendARGB(palette.orbReadyStart, palette.whisperAccent, 0.45f)
                } else {
                    palette.orbReadyStart
                }
                applyOrbGradient(
                    startColor,
                    palette.orbReadyEnd,
                    ColorUtils.setAlphaComponent(palette.orbIconColor, 115)
                )
                binding.ivHeroIcon.setImageResource(R.drawable.ic_mic)
                binding.ivHeroIcon.setColorFilter(palette.orbIconColor)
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
        val palette = currentPalette
        val usbFg = if (palette.isLight) Color.parseColor("#0B5D36") else Color.parseColor("#6EE7B7")
        val usbBg = if (palette.isLight) Color.parseColor("#D7F4E3") else ColorUtils.setAlphaComponent(usbFg, 38)
        val wifiFg = if (palette.isLight) Color.parseColor("#0C4A8A") else Color.parseColor("#7DD3FC")
        val wifiBg = if (palette.isLight) Color.parseColor("#D8EAFF") else ColorUtils.setAlphaComponent(wifiFg, 38)
        val searchFg = if (palette.isLight) Color.parseColor("#7A4F01") else Color.parseColor("#FCD34D")
        val searchBg = if (palette.isLight) Color.parseColor("#FFF0CC") else ColorUtils.setAlphaComponent(searchFg, 38)

        val phoneName = state.deviceName.ifBlank { fallbackDeviceName }
        binding.tvSetupDeviceName.text = getString(R.string.device_label, phoneName)
        when (state.status) {
            ServiceConnectionStatus.CONNECTED_USB -> {
                styleGlassStatusPill(
                    binding.cardSetupStatus,
                    binding.ivSetupStatusIcon,
                    binding.tvSetupStatusText,
                    getString(R.string.status_connected_usb_full),
                    R.drawable.ic_usb,
                    usbFg,
                    usbBg
                )
            }
            ServiceConnectionStatus.CONNECTED_WIFI -> {
                styleGlassStatusPill(
                    binding.cardSetupStatus,
                    binding.ivSetupStatusIcon,
                    binding.tvSetupStatusText,
                    getString(R.string.status_connected_wifi_full),
                    R.drawable.ic_wifi,
                    wifiFg,
                    wifiBg
                )
            }
            ServiceConnectionStatus.SEARCHING -> {
                styleGlassStatusPill(
                    binding.cardSetupStatus,
                    binding.ivSetupStatusIcon,
                    binding.tvSetupStatusText,
                    getString(state.refusal?.titleRes ?: R.string.status_searching),
                    R.drawable.ic_wifi,
                    searchFg,
                    searchBg
                )
            }
            ServiceConnectionStatus.DISCONNECTED -> {
                binding.cardSetupStatus.setCardBackgroundColor(palette.glassSurface)
                binding.cardSetupStatus.strokeColor = palette.glassBorder
                binding.ivSetupStatusIcon.setImageResource(R.drawable.ic_mic_off)
                binding.ivSetupStatusIcon.setColorFilter(palette.textSecondary)
                binding.tvSetupStatusText.text = getString(
                    state.refusal?.titleRes
                        ?: if (isPaired) R.string.status_disconnected else R.string.studio_state_not_paired
                )
                binding.tvSetupStatusText.setTextColor(palette.textSecondary)
            }
        }
        binding.btnSetupConnect.setText(
            when {
                state.isActive -> R.string.action_disconnect
                isPaired -> R.string.setup_connect_button
                else -> R.string.setup_pair_button
            }
        )
    }

    private fun styleGlassStatusPill(
        card: com.google.android.material.card.MaterialCardView,
        icon: android.widget.ImageView,
        label: android.widget.TextView,
        text: String,
        iconRes: Int,
        fgColor: Int,
        bgColor: Int
    ) {
        val border = ColorUtils.setAlphaComponent(fgColor, 95)
        card.setCardBackgroundColor(bgColor)
        card.strokeColor = border
        icon.setImageResource(iconRes)
        icon.setColorFilter(fgColor)
        label.text = text
        label.setTextColor(fgColor)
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
                    .setDuration(150)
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

    private fun openWhisperLabSheet() {
        if (supportFragmentManager.findFragmentByTag(WhisperSettingsBottomSheet.TAG) != null) return
        WhisperSettingsBottomSheet().show(supportFragmentManager, WhisperSettingsBottomSheet.TAG)
    }

    /** Connects to the paired PC, or pairs with one first. */
    private fun connectOrPair() {
        if (isPaired) {
            requestPermissionsAndConnect()
            return
        }
        MicStreamService.clearRefusal()
        Pairing.start(this)
        if (supportFragmentManager.findFragmentByTag(PairingBottomSheet.TAG) == null) {
            PairingBottomSheet().show(supportFragmentManager, PairingBottomSheet.TAG)
        }
    }

    private fun onPaired(pcName: String) {
        Pairing.close()
        prefs.hasCompletedSetup = true
        forceSetupScreen = false
        renderAll()
        Snackbar.make(binding.root, getString(R.string.pairing_done, pcName), Snackbar.LENGTH_LONG).show()
        requestPermissionsAndConnect()
    }

    // --- SettingsBottomSheet.Host & WhisperSettingsBottomSheet.Host ---

    override fun onUnpairRequested() {
        pairingStore.forget() // Not its address, which helps to find it again.
        val state = MicStreamService.uiState.value
        if (state.isActive) {
            sendServiceAction(MicStreamService.ACTION_DISCONNECT)
        } else {
            MicStreamService.clearRefusal()
            renderAll()
        }
    }

    /** For changes that [MicStreamService] doesn't know about. */
    private fun renderAll() {
        val state = MicStreamService.uiState.value
        updateVisibleScreen(state)
        renderStudio(state)
        renderSetup(state, TransportManager.resolveFriendlyDeviceName(this))
    }

    override fun onThemePaletteChanged(palette: ThemePalette) {
        applyThemePalette(palette)
    }

    override fun onDictationModeChanged(mode: DictationMode) {
        val state = MicStreamService.uiState.value
        renderHeroOrb(state, effectiveWhisperMode(state))
    }

    override fun onOrbPositionChanged(option: OrbPositionOption) {
        applyOrbPlacement(animate = true)
    }

    override fun onOrbSizeChanged(option: OrbSizeOption) {
        applyOrbPlacement(animate = true)
    }

    override fun onStudioLayoutChanged(option: StudioLayoutOption) {
        applyOrbPlacement(animate = true)
    }

    override fun onWhisperModeToggledFromSettings(enabled: Boolean) {
        applyWhisperModeToggle(enabled)
    }

    override fun onOpenWhisperLabRequested() {
        openWhisperLabSheet()
    }

    override fun onWhisperModeToggledFromLab(enabled: Boolean) {
        applyWhisperModeToggle(enabled)
    }

    override fun onWhisperConfigUpdatedFromLab(config: WhisperConfig) {
        renderStudio(MicStreamService.uiState.value)
    }

    private fun applyWhisperModeToggle(enabled: Boolean) {
        if (MicStreamService.uiState.value.isActive) {
            val intent = Intent(this, MicStreamService::class.java)
                .setAction(MicStreamService.ACTION_SET_WHISPER)
                .putExtra(MicStreamService.EXTRA_WHISPER_ENABLED, enabled)
            startService(intent)
        } else {
            prefs.whisperMode = enabled
            renderStudio(MicStreamService.uiState.value)
        }
    }

    override fun onConnectToggleRequested() {
        val state = MicStreamService.uiState.value
        if (state.isActive) {
            userDisconnectedThisSession = true
            sendServiceAction(MicStreamService.ACTION_DISCONNECT)
        } else {
            connectOrPair()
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
