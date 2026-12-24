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
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.MaterialColors
import com.phonemic.handy.R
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
 * Hardware-accelerated 60 fps organic voice waveform combining:
 * 1. A voice-reactive ambient radial aura glow,
 * 2. Three layered luminous flowing harmonic ribbons, and
 * 3. Center-weighted symmetric rounded capsule spectrum bars driven by live 48 kHz PCM frames.
 */
class VoiceWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    private val primaryColor: Int = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorPrimary,
        ContextCompat.getColor(context, R.color.wave_ready_start)
    )
    private val tertiaryColor: Int = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorTertiary,
        ContextCompat.getColor(context, R.color.wave_ready_end)
    )
    private val idleColor: Int = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorOutline,
        ContextCompat.getColor(context, R.color.status_idle_fg)
    )
    private val activeStartColor: Int = ContextCompat.getColor(context, R.color.wave_active_start)
    private val activeMidColor: Int = ContextCompat.getColor(context, R.color.wave_active_mid)
    private val activeEndColor: Int = ContextCompat.getColor(context, R.color.wave_active_end)

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val ribbonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barRect = RectF()
    private val ribbonPath = Path()

    private var mode: WaveformMode = WaveformMode.DISCONNECTED
    private var targetLevel: Float = 0f
    private val targetBands = FloatArray(AudioMeterFrame.BAND_COUNT)

    // Smoothly interpolated animation state (updated every display frame).
    private var smoothLevel: Float = 0f
    private var activeBlend: Float = 0f // 0 = calm Ready, 1 = vibrant Activated
    private var connectedBlend: Float = 0f // 0 = disconnected/muted, 1 = live mic
    private val barHeights = FloatArray(BAR_COUNT)
    private var phase: Float = 0f
    private var lastFrameTimeMs: Long = 0L
    private var animating: Boolean = false

    private val frameRunnable = Runnable {
        if (animating) {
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
        if (visibility == VISIBLE) {
            lastFrameTimeMs = SystemClock.uptimeMillis()
            ensureAnimating()
        } else {
            animating = false
            removeCallbacks(frameRunnable)
        }
    }

    private fun ensureAnimating() {
        if (!animating && isAttachedToWindow && visibility == VISIBLE) {
            animating = true
            lastFrameTimeMs = SystemClock.uptimeMillis()
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastFrameTimeMs).coerceIn(1L, 50L)) / 1000f
        lastFrameTimeMs = now

        stepPhysics(dt)

        val cx = w * 0.5f
        val cy = h * 0.5f

        drawAmbientAura(canvas, w, h, cx, cy)
        drawFlowingRibbons(canvas, w, h, cy)
        drawSpectrumBars(canvas, w, h, cy)

        if (animating) {
            postOnAnimation(frameRunnable)
        }
    }

    private fun stepPhysics(dt: Float) {
        val targetActive = if (mode == WaveformMode.ACTIVE) 1f else 0f
        val targetConnected = when (mode) {
            WaveformMode.READY, WaveformMode.ACTIVE -> 1f
            WaveformMode.SEARCHING -> 0.35f
            WaveformMode.MUTED, WaveformMode.DISCONNECTED -> 0f
        }

        val blendRate = (dt * 7.5f).coerceIn(0f, 1f)
        activeBlend += (targetActive - activeBlend) * blendRate
        connectedBlend += (targetConnected - connectedBlend) * blendRate

        // Fast attack, smooth musical release for overall loudness.
        val levelAlpha = if (targetLevel > smoothLevel) {
            (dt * 24f).coerceIn(0f, 1f)
        } else {
            (dt * 7.5f).coerceIn(0f, 1f)
        }
        smoothLevel += (targetLevel - smoothLevel) * levelAlpha

        // Phase advances faster when actively dictating and speaking.
        val speed = when (mode) {
            WaveformMode.ACTIVE -> 3.6f + smoothLevel * 5.2f
            WaveformMode.READY -> 1.5f + smoothLevel * 2.4f
            WaveformMode.SEARCHING -> 2.4f
            WaveformMode.MUTED, WaveformMode.DISCONNECTED -> 0.7f
        }
        phase += dt * speed
        if (phase > 10_000f) phase -= 10_000f

        val half = (BAR_COUNT - 1) / 2f
        for (i in 0 until BAR_COUNT) {
            val normDist = abs(i - half) / half // 0 at center, 1 at edges
            // Bell-shaped envelope so center bars tower naturally while edges stay delicate.
            val envelope = exp(-0.5 * (normDist / 0.50).pow(2.0)).toFloat()

            val bandIdx = ((1f - normDist) * (AudioMeterFrame.BAND_COUNT - 1)).toInt()
                .coerceIn(0, AudioMeterFrame.BAND_COUNT - 1)
            val secondaryBandIdx = (i * 3 + 2) % AudioMeterFrame.BAND_COUNT
            val rawVoice = targetBands[bandIdx] * 0.70f + targetBands[secondaryBandIdx] * 0.30f

            val targetBar = when (mode) {
                WaveformMode.ACTIVE -> {
                    val harmonic = 0.08f + 0.07f * sin(phase * 1.4f + i * 0.42f)
                    val voiceBoost = (rawVoice * 0.92f + smoothLevel * 0.35f).coerceIn(0f, 1.15f)
                    (harmonic + voiceBoost * 0.88f) * envelope
                }
                WaveformMode.READY -> {
                    val gentleBreath = 0.05f + 0.03f * sin(phase * 0.9f + i * 0.32f)
                    val softVoice = (rawVoice * 0.45f + smoothLevel * 0.22f)
                    (gentleBreath + softVoice) * envelope
                }
                WaveformMode.SEARCHING -> {
                    val traveling = (sin(phase * 1.8f - i * 0.38f) * 0.5f + 0.5f)
                    (0.04f + 0.14f * traveling.pow(2f)) * envelope
                }
                WaveformMode.MUTED, WaveformMode.DISCONNECTED -> {
                    0.025f * (0.4f + 0.6f * envelope)
                }
            }.coerceIn(0.02f, 1f)

            val alpha = if (targetBar > barHeights[i]) {
                (dt * 26f).coerceIn(0f, 1f)
            } else {
                (dt * 9.5f).coerceIn(0f, 1f)
            }
            barHeights[i] += (targetBar - barHeights[i]) * alpha
        }
    }

    private fun drawAmbientAura(canvas: Canvas, w: Float, h: Float, cx: Float, cy: Float) {
        val auraIntensity = (connectedBlend * 0.22f + activeBlend * 0.28f + smoothLevel * 0.24f)
            .coerceIn(0f, 0.55f)
        if (auraIntensity <= 0.01f) return

        val auraColor = ColorUtils.blendARGB(primaryColor, activeMidColor, activeBlend)
        val radius = (minOf(w * 0.48f, h * 0.52f) * (0.72f + smoothLevel * 0.28f + activeBlend * 0.14f))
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
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius, glowPaint)
    }

    private fun drawFlowingRibbons(canvas: Canvas, w: Float, h: Float, cy: Float) {
        val horizMargin = 16f * density
        val endX = (w - horizMargin).coerceAtLeast(horizMargin + 1f)
        val usableW = (endX - horizMargin).coerceAtLeast(1f)
        val maxAmp = h * (0.14f + activeBlend * 0.20f) * (0.30f + smoothLevel * 0.95f) * (0.25f + connectedBlend * 0.75f)

        val cStart = ColorUtils.blendARGB(primaryColor, activeStartColor, activeBlend)
        val cMid = ColorUtils.blendARGB(tertiaryColor, activeMidColor, activeBlend)
        val cEnd = ColorUtils.blendARGB(primaryColor, activeEndColor, activeBlend)

        val baseShader = LinearGradient(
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
            floatArrayOf(0f, 0.16f, 0.5f, 0.84f, 1f),
            Shader.TileMode.CLAMP
        )
        ribbonPaint.shader = baseShader

        val layers = 3
        val steps = 64
        for (layer in 0 until layers) {
            ribbonPath.reset()
            val layerScale = when (layer) {
                0 -> 1.0f
                1 -> 0.72f
                else -> 0.46f
            }
            val freq = 2.0f + layer * 0.95f
            val phaseShift = layer * 1.85f
            val alphaFrac = when (layer) {
                0 -> 0.52f
                1 -> 0.34f
                else -> 0.22f
            } * (0.35f + connectedBlend * 0.65f)

            ribbonPaint.alpha = (alphaFrac * 255f).toInt().coerceIn(0, 255)
            ribbonPaint.strokeWidth = (if (layer == 0) 2.4f else 1.6f) * density

            for (s in 0..steps) {
                val t = s.toFloat() / steps
                val x = horizMargin + usableW * t
                // Taper gracefully to zero at both left and right edges.
                val edgeTaper = sin(PI * t).toFloat().pow(1.8f)
                val wave = sin(t * PI.toFloat() * 2f * freq + phase * (1.1f + layer * 0.28f) + phaseShift)
                val harmonic = sin(t * PI.toFloat() * 2f * (freq * 1.6f) - phase * 0.7f) * 0.35f
                val y = cy + (wave + harmonic) * maxAmp * layerScale * edgeTaper
                if (s == 0) {
                    ribbonPath.moveTo(x, y)
                } else {
                    ribbonPath.lineTo(x, y)
                }
            }
            canvas.drawPath(ribbonPath, ribbonPaint)
        }
    }

    private fun drawSpectrumBars(canvas: Canvas, w: Float, h: Float, cy: Float) {
        val horizPad = 24f * density
        val endX = (w - horizPad).coerceAtLeast(horizPad + 1f)
        val usableW = (endX - horizPad).coerceAtLeast(1f)
        val slotW = usableW / BAR_COUNT
        val barW = (slotW * 0.50f).coerceIn(3f * density, 7.5f * density)
        val corner = barW * 0.5f
        val maxBarHalfH = h * (0.33f + activeBlend * 0.11f)
        val minBarHalfH = 2.5f * density

        val readyStart = ColorUtils.blendARGB(idleColor, primaryColor, connectedBlend)
        val readyEnd = ColorUtils.blendARGB(idleColor, tertiaryColor, connectedBlend)
        val cLeft = ColorUtils.blendARGB(readyStart, activeStartColor, activeBlend)
        val cCenter = ColorUtils.blendARGB(readyEnd, activeMidColor, activeBlend)
        val cRight = ColorUtils.blendARGB(readyStart, activeEndColor, activeBlend)

        barPaint.shader = LinearGradient(
            horizPad,
            cy,
            endX,
            cy,
            intArrayOf(cLeft, cCenter, cRight),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )

        val haloAlpha = ((0.12f + activeBlend * 0.22f) * (0.3f + smoothLevel * 0.7f) * 255f)
            .toInt()
            .coerceIn(0, 95)
        barHaloPaint.color = ColorUtils.setAlphaComponent(cCenter, haloAlpha)

        for (i in 0 until BAR_COUNT) {
            val xCenter = horizPad + slotW * (i + 0.5f)
            val halfH = (minBarHalfH + barHeights[i] * (maxBarHalfH - minBarHalfH))

            // Soft luminous halo behind active taller bars.
            if (activeBlend > 0.08f && halfH > 10f * density) {
                val haloPad = 2.6f * density
                barRect.set(
                    xCenter - barW * 0.5f - haloPad,
                    cy - halfH - haloPad * 0.5f,
                    xCenter + barW * 0.5f + haloPad,
                    cy + halfH + haloPad * 0.5f
                )
                canvas.drawRoundRect(barRect, corner + haloPad, corner + haloPad, barHaloPaint)
            }

            // Crisp foreground capsule bar.
            barPaint.alpha = when (mode) {
                WaveformMode.MUTED, WaveformMode.DISCONNECTED -> 110
                WaveformMode.SEARCHING -> 175
                WaveformMode.READY -> 220
                WaveformMode.ACTIVE -> 255
            }
            barRect.set(
                xCenter - barW * 0.5f,
                cy - halfH,
                xCenter + barW * 0.5f,
                cy + halfH
            )
            canvas.drawRoundRect(barRect, corner, corner, barPaint)
        }
    }

    companion object {
        private const val BAR_COUNT = 31
    }
}
