package com.phonemic.handy.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.ColorUtils
import com.phonemic.handy.audio.AudioMeterFrame
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

enum class WaveformMode {
    DISCONNECTED,
    SEARCHING,
    MUTED,
    READY,
    ACTIVE
}

/**
 * 60 fps liquid-light voice visualizer combining:
 * 1. Wide voice-reactive nebula glow,
 * 2. Three filled translucent mirrored silk wave ribbons + glowing specular crests,
 * 3. 39 ultra-crisp center-weighted glassy spectrum needles with luminous peak-hold sparkles,
 * 4. Full live `ThemePalette` and Whisper Mode visual sensitivity support.
 */
class VoiceWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private var palette: ThemePalette = ThemePalettes.AURORA
    private var whisperMode: Boolean = false
    private var orbFocusSpread: Float = 0f

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ribbonFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ribbonStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val barHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val peakDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val barRect = RectF()
    private val ribbonFillPath = Path()
    private val ribbonTopPath = Path()
    private val ribbonBottomPath = Path()
    // Pre-allocated ribbon geometry buffers (zero per-frame heap allocations).
    private val topPointsX = FloatArray(RIBBON_STEPS + 1)
    private val topPointsY = FloatArray(RIBBON_STEPS + 1)
    private val botPointsY = FloatArray(RIBBON_STEPS + 1)

    // Shader caches to avoid recreating LinearGradient objects every frame.
    private var cachedRibbonW = 0f
    private var cachedRibbonC1 = 0
    private var cachedRibbonC2 = 0
    private var cachedRibbonC3 = 0
    private var cachedAxisW = 0f
    private var cachedAxisColor = 0
    private var cachedBarW = 0f
    private var cachedBarC1 = 0
    private var cachedBarC2 = 0
    private var cachedBarC3 = 0
    private var windowVisible = true

    private var mode: WaveformMode = WaveformMode.DISCONNECTED
    private var targetLevel: Float = 0f
    private val targetBands = FloatArray(AudioMeterFrame.BAND_COUNT)

    private var smoothLevel: Float = 0f
    private var activeBlend: Float = 0f
    private var connectedBlend: Float = 0f
    private var whisperBlend: Float = 0f
    private val barHeights = FloatArray(BAR_COUNT)
    private val peakHeights = FloatArray(BAR_COUNT)
    private var phase: Float = 0f
    private var lastFrameTimeMs: Long = 0L
    private var animating: Boolean = false

    private val frameRunnable = Runnable {
        if (animating) invalidate()
    }

    fun setThemePalette(newPalette: ThemePalette) {
        palette = newPalette
        invalidate()
    }

    fun setWhisperMode(enabled: Boolean) {
        whisperMode = enabled
        ensureAnimating()
    }

    /**
     * Widens the spectrum & silk-wave envelope outward when the waveform sits behind
     * the Hero Dictate Orb (e.g. Horizon / Full Wave layouts), reacting live to orb size.
     * 0f = classic center-weighted bell; 0.30..0.72f = flared twin side wings around the orb.
     */
    fun setOrbFocusSpread(spread: Float) {
        val clamped = spread.coerceIn(0f, 0.75f)
        if (abs(orbFocusSpread - clamped) > 0.005f) {
            orbFocusSpread = clamped
            invalidate()
        }
    }

    fun setMode(newMode: WaveformMode) {
        if (mode != newMode) {
            mode = newMode
            if (newMode == WaveformMode.DISCONNECTED || newMode == WaveformMode.MUTED) {
                targetLevel = 0f
                targetBands.fill(0f)
            }
            ensureAnimating()
        }
    }

    fun updateAudio(meter: AudioMeterFrame) {
        targetLevel = meter.level.coerceIn(0f, 1f)
        val count = minOf(targetBands.size, meter.bands.size)
        for (i in 0 until count) {
            targetBands[i] = meter.bands[i].coerceIn(0f, 1f)
        }
        ensureAnimating()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastFrameTimeMs = SystemClock.uptimeMillis()
        ensureAnimating()
    }

    override fun onDetachedFromWindow() {
        animating = false
        removeCallbacks(frameRunnable)
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && windowVisible) {
            lastFrameTimeMs = SystemClock.uptimeMillis()
            ensureAnimating()
        } else {
            animating = false
            removeCallbacks(frameRunnable)
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowVisible = (visibility == VISIBLE)
        if (windowVisible && this.visibility == VISIBLE) {
            lastFrameTimeMs = SystemClock.uptimeMillis()
            ensureAnimating()
        } else {
            animating = false
            removeCallbacks(frameRunnable)
        }
    }

    private fun ensureAnimating() {
        if (!animating && isAttachedToWindow && windowVisible && visibility == VISIBLE) {
            animating = true
            lastFrameTimeMs = SystemClock.uptimeMillis()
            postInvalidateOnAnimation()
        }
    }

    private fun isIdleSettled(): Boolean {
        if (mode != WaveformMode.DISCONNECTED && mode != WaveformMode.MUTED) return false
        return activeBlend < 0.004f && connectedBlend < 0.004f && smoothLevel < 0.004f
    }

    private fun targetFrameDelayMs(nowMs: Long): Long = when (mode) {
        WaveformMode.ACTIVE -> 16L     // Smooth 60 fps while dictating (halves 120 Hz GPU burn)
        WaveformMode.READY, WaveformMode.SEARCHING ->
            StandbyFrameTiming.delayMs(nowMs, maxOf(targetLevel, smoothLevel))
        WaveformMode.MUTED, WaveformMode.DISCONNECTED -> 33L // Brief fade-out, then no frames at all
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastFrameTimeMs).coerceIn(1L, 100L)) / 1000f
        lastFrameTimeMs = now

        stepPhysics(dt)

        val cx = w * 0.5f
        val cy = h * 0.5f

        drawAmbientAura(canvas, w, h, cx, cy)
        drawSilkWaveRibbons(canvas, w, h, cy)
        drawCenterAxis(canvas, w, cy)
        drawSpectrumNeedlesAndPeaks(canvas, w, h, cy)

        if (animating) {
            if (isIdleSettled()) {
                // Stop scheduling frames completely when idle & settled (0 fps GPU drain).
                animating = false
            } else {
                postDelayed(frameRunnable, targetFrameDelayMs(now))
            }
        }
    }

    private fun stepPhysics(dt: Float) {
        val targetActive = if (mode == WaveformMode.ACTIVE) 1f else 0f
        val targetConnected = when (mode) {
            WaveformMode.READY, WaveformMode.ACTIVE -> 1f
            WaveformMode.SEARCHING -> 0.40f
            WaveformMode.MUTED, WaveformMode.DISCONNECTED -> 0f
        }
        val targetWhisper = if (whisperMode) 1f else 0f

        val blendRate = (dt * 7.5f).coerceIn(0f, 1f)
        activeBlend += (targetActive - activeBlend) * blendRate
        connectedBlend += (targetConnected - connectedBlend) * blendRate
        whisperBlend += (targetWhisper - whisperBlend) * blendRate

        val levelAlpha = if (targetLevel > smoothLevel) (dt * 26f) else (dt * 8f)
        smoothLevel += (targetLevel - smoothLevel) * levelAlpha.coerceIn(0f, 1f)

        val speed = when (mode) {
            WaveformMode.ACTIVE -> 3.8f + smoothLevel * 5.8f
            WaveformMode.READY -> 1.6f + smoothLevel * 2.8f
            WaveformMode.SEARCHING -> 2.7f
            WaveformMode.MUTED, WaveformMode.DISCONNECTED -> 0.65f
        }
        phase += dt * speed
        if (phase > 10_000f) phase -= 10_000f

        val whisperSensitivity = 1f + whisperBlend * 0.30f
        val half = (BAR_COUNT - 1) / 2f

        for (i in 0 until BAR_COUNT) {
            val normDist = abs(i - half) / half
            val classicEnv = exp(-0.5 * (normDist / 0.49).pow(2.0)).toFloat()
            val envelope = if (orbFocusSpread > 0.01f) {
                // Broaden wave and flare luminous twin wings just outside the orb perimeter
                // while gently tapering near the screen edges.
                val wingPeak = (orbFocusSpread * 0.96f).coerceIn(0.28f, 0.78f)
                val wingBell = exp(-0.5 * ((normDist - wingPeak) / 0.24).pow(2.0)).toFloat()
                val edgeGuard = (1f - normDist.pow(4.5f)).coerceIn(0.18f, 1f)
                val blend = (orbFocusSpread / 0.55f).coerceIn(0f, 1f)
                val horizonEnv = (classicEnv * 0.55f + wingBell * 0.92f).coerceIn(0.1f, 1.05f) * edgeGuard
                classicEnv * (1f - blend) + horizonEnv * blend
            } else {
                classicEnv
            }

            val bandIdx = ((1f - normDist) * (AudioMeterFrame.BAND_COUNT - 1)).toInt()
                .coerceIn(0, AudioMeterFrame.BAND_COUNT - 1)
            val secondaryBandIdx = (i * 5 + 3) % AudioMeterFrame.BAND_COUNT
            val rawVoice = ((targetBands[bandIdx] * 0.68f + targetBands[secondaryBandIdx] * 0.32f) * whisperSensitivity)
                .coerceIn(0f, 1.15f)

            val targetBar = when (mode) {
                WaveformMode.ACTIVE -> {
                    val harmonic = 0.08f + 0.07f * sin(phase * 1.45f + i * 0.38f)
                    val voiceBoost = (rawVoice * 0.94f + smoothLevel * 0.36f).coerceIn(0f, 1.15f)
                    (harmonic + voiceBoost * 0.90f) * envelope
                }
                WaveformMode.READY -> {
                    val gentleBreath = 0.055f + 0.035f * sin(phase * 0.95f + i * 0.30f)
                    val softVoice = (rawVoice * 0.56f + smoothLevel * 0.25f)
                    (gentleBreath + softVoice) * envelope
                }
                WaveformMode.SEARCHING -> {
                    val traveling = (sin(phase * 1.85f - i * 0.32f) * 0.5f + 0.5f)
                    (0.035f + 0.16f * traveling.pow(2f)) * envelope
                }
                WaveformMode.MUTED, WaveformMode.DISCONNECTED -> {
                    0.02f * (0.4f + 0.6f * envelope)
                }
            }.coerceIn(0.018f, 1f)

            val alpha = if (targetBar > barHeights[i]) (dt * 28f) else (dt * 10.5f)
            barHeights[i] += (targetBar - barHeights[i]) * alpha.coerceIn(0f, 1f)

            // Peak-hold sparkles rise instantly with voice peaks and float smoothly down.
            if (barHeights[i] >= peakHeights[i]) {
                peakHeights[i] = barHeights[i]
            } else {
                peakHeights[i] = (peakHeights[i] - dt * 0.42f).coerceAtLeast(barHeights[i])
            }
        }
    }

    private fun currentStartColor(): Int {
        val ready = ColorUtils.blendARGB(palette.waveReadyStart, palette.whisperAccent, whisperBlend * 0.45f)
        return ColorUtils.blendARGB(ready, palette.waveActiveStart, activeBlend)
    }

    private fun currentMidColor(): Int {
        val ready = ColorUtils.blendARGB(palette.waveReadyMid, palette.whisperAccent, whisperBlend * 0.35f)
        return ColorUtils.blendARGB(ready, palette.waveActiveMid, activeBlend)
    }

    private fun currentEndColor(): Int {
        val ready = ColorUtils.blendARGB(palette.waveReadyEnd, palette.whisperAccent, whisperBlend * 0.35f)
        return ColorUtils.blendARGB(ready, palette.waveActiveEnd, activeBlend)
    }

    private fun drawAmbientAura(canvas: Canvas, w: Float, h: Float, cx: Float, cy: Float) {
        val auraIntensity = (connectedBlend * 0.20f + activeBlend * 0.28f + smoothLevel * 0.26f)
            .coerceIn(0f, if (palette.isLight) 0.28f else 0.55f)
        if (auraIntensity <= 0.01f) return

        val auraColor = currentMidColor()
        val radius = (minOf(w * 0.52f, h * 0.56f) * (0.72f + smoothLevel * 0.28f + activeBlend * 0.14f))
            .coerceAtLeast(1f)

        glowPaint.shader = RadialGradient(
            cx,
            cy,
            radius,
            intArrayOf(
                ColorUtils.setAlphaComponent(auraColor, (auraIntensity * 255).toInt()),
                ColorUtils.setAlphaComponent(auraColor, (auraIntensity * 95).toInt()),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius, glowPaint)
    }

    private fun drawSilkWaveRibbons(canvas: Canvas, w: Float, h: Float, cy: Float) {
        val horizMargin = 10f * density
        val endX = (w - horizMargin).coerceAtLeast(horizMargin + 1f)
        val usableW = (endX - horizMargin).coerceAtLeast(1f)
        val maxAmp = h * (0.16f + activeBlend * 0.22f) *
            (0.26f + smoothLevel * 1.05f) *
            (0.22f + connectedBlend * 0.78f)

        val cStart = currentStartColor()
        val cMid = currentMidColor()
        val cEnd = currentEndColor()

        if (cachedRibbonW != w || cachedRibbonC1 != cStart || cachedRibbonC2 != cMid || cachedRibbonC3 != cEnd) {
            cachedRibbonW = w
            cachedRibbonC1 = cStart
            cachedRibbonC2 = cMid
            cachedRibbonC3 = cEnd
            val shader = LinearGradient(
                horizMargin,
                cy,
                endX,
                cy,
                intArrayOf(
                    ColorUtils.setAlphaComponent(cStart, 0),
                    cStart,
                    cMid,
                    cEnd,
                    ColorUtils.setAlphaComponent(cEnd, 0)
                ),
                floatArrayOf(0f, 0.15f, 0.5f, 0.85f, 1f),
                Shader.TileMode.CLAMP
            )
            ribbonFillPaint.shader = shader
            ribbonStrokePaint.shader = shader
        }

        val steps = RIBBON_STEPS
        for (layer in 0 until 3) {
            ribbonFillPath.reset()
            ribbonTopPath.reset()
            ribbonBottomPath.reset()

            val layerScale = when (layer) {
                0 -> 1.0f
                1 -> 0.74f
                else -> 0.50f
            }
            val freq = 1.6f + layer * 0.85f
            val shift = layer * 2.05f

            for (s in 0..steps) {
                val t = s.toFloat() / steps
                val x = horizMargin + usableW * t
                val taperPower = (1.75f - orbFocusSpread * 0.85f).coerceIn(0.95f, 1.75f)
                val edgeTaper = sin(PI * t).toFloat().pow(taperPower)
                val carrier = sin(t * PI.toFloat() * 2f * freq + phase * (1.05f + layer * 0.24f) + shift)
                val harmonic = sin(t * PI.toFloat() * 2f * (freq * 1.55f) - phase * 0.75f + shift) * 0.42f
                val env = (0.35f + 0.65f * abs(carrier * 0.7f + harmonic * 0.5f)) * maxAmp * layerScale * edgeTaper
                val offsetWave = (carrier * 0.30f) * maxAmp * 0.45f * layerScale * edgeTaper

                topPointsX[s] = x
                topPointsY[s] = cy - env + offsetWave
                botPointsY[s] = cy + env + offsetWave
            }

            // Build symmetric translucent filled ribbon + luminous crests.
            ribbonFillPath.moveTo(topPointsX[0], topPointsY[0])
            ribbonTopPath.moveTo(topPointsX[0], topPointsY[0])
            ribbonBottomPath.moveTo(topPointsX[0], botPointsY[0])
            for (s in 1..steps) {
                ribbonFillPath.lineTo(topPointsX[s], topPointsY[s])
                ribbonTopPath.lineTo(topPointsX[s], topPointsY[s])
                ribbonBottomPath.lineTo(topPointsX[s], botPointsY[s])
            }
            for (s in steps downTo 0) {
                ribbonFillPath.lineTo(topPointsX[s], botPointsY[s])
            }
            ribbonFillPath.close()

            val fillAlpha = when (layer) {
                0 -> 0.16f + activeBlend * 0.10f
                1 -> 0.11f + activeBlend * 0.08f
                else -> 0.08f + activeBlend * 0.05f
            } * (0.30f + connectedBlend * 0.70f)
            ribbonFillPaint.alpha = (fillAlpha * 255f).toInt().coerceIn(0, 95)
            canvas.drawPath(ribbonFillPath, ribbonFillPaint)

            val strokeAlpha = when (layer) {
                0 -> 0.62f + activeBlend * 0.28f
                1 -> 0.38f + activeBlend * 0.20f
                else -> 0.22f + activeBlend * 0.14f
            } * (0.35f + connectedBlend * 0.65f)
            ribbonStrokePaint.alpha = (strokeAlpha * 255f).toInt().coerceIn(0, 235)
            ribbonStrokePaint.strokeWidth = (if (layer == 0) 2.0f else 1.25f) * density
            canvas.drawPath(ribbonTopPath, ribbonStrokePaint)
            canvas.drawPath(ribbonBottomPath, ribbonStrokePaint)
        }
    }

    private fun drawCenterAxis(canvas: Canvas, w: Float, cy: Float) {
        val margin = 20f * density
        val endX = (w - margin).coerceAtLeast(margin + 1f)
        val lineColor = ColorUtils.blendARGB(palette.textSecondary, currentMidColor(), 0.45f + activeBlend * 0.35f)
        if (cachedAxisW != w || cachedAxisColor != lineColor) {
            cachedAxisW = w
            cachedAxisColor = lineColor
            axisPaint.shader = LinearGradient(
                margin,
                cy,
                endX,
                cy,
                intArrayOf(
                    Color.TRANSPARENT,
                    ColorUtils.setAlphaComponent(lineColor, 95),
                    ColorUtils.setAlphaComponent(lineColor, 150),
                    ColorUtils.setAlphaComponent(lineColor, 95),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.2f, 0.5f, 0.8f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawLine(margin, cy, endX, cy, axisPaint)
    }

    private fun drawSpectrumNeedlesAndPeaks(canvas: Canvas, w: Float, h: Float, cy: Float) {
        val horizPad = 20f * density
        val endX = (w - horizPad).coerceAtLeast(horizPad + 1f)
        val usableW = (endX - horizPad).coerceAtLeast(1f)
        val slotW = usableW / BAR_COUNT
        val barW = (slotW * 0.46f).coerceIn(2.6f * density, 5.5f * density)
        val corner = barW * 0.5f
        val maxBarHalfH = h * (0.35f + activeBlend * 0.11f)
        val minBarHalfH = 2.2f * density

        val idleTint = ColorUtils.setAlphaComponent(palette.textSecondary, 140)
        val cLeft = ColorUtils.blendARGB(idleTint, currentStartColor(), connectedBlend)
        val cCenter = ColorUtils.blendARGB(idleTint, currentMidColor(), connectedBlend)
        val cRight = ColorUtils.blendARGB(idleTint, currentEndColor(), connectedBlend)

        if (cachedBarW != w || cachedBarC1 != cLeft || cachedBarC2 != cCenter || cachedBarC3 != cRight) {
            cachedBarW = w
            cachedBarC1 = cLeft
            cachedBarC2 = cCenter
            cachedBarC3 = cRight
            barPaint.shader = LinearGradient(
                horizPad,
                cy,
                endX,
                cy,
                intArrayOf(cLeft, cCenter, cRight),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        val haloAlpha = ((0.14f + activeBlend * 0.24f) * (0.35f + smoothLevel * 0.65f) * 255f)
            .toInt()
            .coerceIn(0, 110)
        barHaloPaint.color = ColorUtils.setAlphaComponent(cCenter, haloAlpha)

        val sparkleColor = if (palette.isLight) cCenter else ColorUtils.blendARGB(cCenter, Color.WHITE, 0.55f)

        for (i in 0 until BAR_COUNT) {
            val xCenter = horizPad + slotW * (i + 0.5f)
            val halfH = minBarHalfH + barHeights[i] * (maxBarHalfH - minBarHalfH)

            if (activeBlend > 0.06f && halfH > 10f * density) {
                val haloPad = 2.4f * density
                barRect.set(
                    xCenter - barW * 0.5f - haloPad,
                    cy - halfH - haloPad * 0.4f,
                    xCenter + barW * 0.5f + haloPad,
                    cy + halfH + haloPad * 0.4f
                )
                canvas.drawRoundRect(barRect, corner + haloPad, corner + haloPad, barHaloPaint)
            }

            barPaint.alpha = when (mode) {
                WaveformMode.MUTED, WaveformMode.DISCONNECTED -> 95
                WaveformMode.SEARCHING -> 185
                WaveformMode.READY -> 225
                WaveformMode.ACTIVE -> 255
            }
            barRect.set(
                xCenter - barW * 0.5f,
                cy - halfH,
                xCenter + barW * 0.5f,
                cy + halfH
            )
            canvas.drawRoundRect(barRect, corner, corner, barPaint)

            // Floating peak-hold sparkles above & below lively bars.
            if (connectedBlend > 0.5f && peakHeights[i] > 0.14f) {
                val peakH = minBarHalfH + peakHeights[i] * (maxBarHalfH - minBarHalfH) + 5.5f * density
                val dotAlpha = ((peakHeights[i] * (0.45f + activeBlend * 0.55f)) * 215f)
                    .toInt()
                    .coerceIn(0, 225)
                peakDotPaint.color = ColorUtils.setAlphaComponent(sparkleColor, dotAlpha)
                val dotR = barW * 0.45f
                canvas.drawCircle(xCenter, cy - peakH, dotR, peakDotPaint)
                canvas.drawCircle(xCenter, cy + peakH, dotR, peakDotPaint)
            }
        }
    }

    companion object {
        private const val BAR_COUNT = 39
        private const val RIBBON_STEPS = 72
    }
}
