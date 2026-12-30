package com.phonemic.handy.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Full-screen atmospheric studio backdrop with a deep theme gradient and two slowly
 * drifting aurora light pools that subtly bloom with voice energy, dictation, and Whisper Mode.
 *
 * It only moves while dictating. Redrawing the whole screen is the most expensive animation in the
 * app, so in every other state it eases to a still frame and stops scheduling frames.
 */
class StudioBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var palette: ThemePalette = ThemePalettes.AURORA
    private var activeTarget = 0f
    private var whisperTarget = 0f
    private var voiceTarget = 0f

    private var activeBlend = 0f
    private var whisperBlend = 0f
    private var smoothVoice = 0f
    private var driftPhase = 0f
    private var lastFrameMs = 0L
    private var animating = false
    private var windowVisible = true

    private val bgPaint = Paint()
    private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var cachedBgW = 0
    private var cachedBgH = 0
    private var cachedPaletteId = ""

    private val tick = Runnable {
        if (animating) invalidate()
    }

    fun setThemePalette(newPalette: ThemePalette) {
        palette = newPalette
        cachedPaletteId = ""
        invalidate()
    }

    fun setVisualState(isDictating: Boolean, whisperMode: Boolean) {
        val newActiveTarget = if (isDictating) 1f else 0f
        val newWhisperTarget = if (whisperMode) 1f else 0f
        if (newActiveTarget == activeTarget && newWhisperTarget == whisperTarget) return
        activeTarget = newActiveTarget
        whisperTarget = newWhisperTarget
        ensureAnimating()
    }

    fun setVoiceLevel(level: Float) {
        voiceTarget = level.coerceIn(0f, 1f)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastFrameMs = SystemClock.uptimeMillis()
        ensureAnimating()
    }

    override fun onDetachedFromWindow() {
        animating = false
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && windowVisible) {
            lastFrameMs = SystemClock.uptimeMillis()
            ensureAnimating()
        } else {
            animating = false
            removeCallbacks(tick)
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowVisible = (visibility == VISIBLE)
        if (windowVisible && this.visibility == VISIBLE) {
            lastFrameMs = SystemClock.uptimeMillis()
            ensureAnimating()
        } else {
            animating = false
            removeCallbacks(tick)
        }
    }

    private fun ensureAnimating() {
        if (!animating && isAttachedToWindow && windowVisible && visibility == VISIBLE) {
            animating = true
            lastFrameMs = SystemClock.uptimeMillis()
            postInvalidateOnAnimation()
        }
    }

    private fun isSettled(): Boolean {
        return activeTarget == 0f && activeBlend < 0.004f && smoothVoice < 0.004f &&
            abs(whisperBlend - whisperTarget) < 0.004f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastFrameMs).coerceIn(1L, 120L)) / 1000f
        lastFrameMs = now

        val blend = (dt * 5.5f).coerceIn(0f, 1f)
        activeBlend += (activeTarget - activeBlend) * blend
        whisperBlend += (whisperTarget - whisperBlend) * blend
        val audibleVoice = if (activeTarget > 0f) voiceTarget else 0f
        smoothVoice += (audibleVoice - smoothVoice) * (dt * 9f).coerceIn(0f, 1f)
        driftPhase += dt * (0.32f + activeBlend * 0.45f)
        if (driftPhase > 10_000f) driftPhase -= 10_000f

        if (cachedBgW != width || cachedBgH != height || cachedPaletteId != palette.id) {
            cachedBgW = width
            cachedBgH = height
            cachedPaletteId = palette.id
            bgPaint.shader = LinearGradient(
                0f,
                0f,
                w * 0.25f,
                h,
                intArrayOf(palette.bgTop, palette.bgMid, palette.bgBottom),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val alphaScale = if (palette.isLight) 0.20f else 0.34f

        // Upper-left / center drifting nebula orb
        val base1 = ColorUtils.blendARGB(palette.nebulaPrimary, palette.whisperAccent, whisperBlend * 0.55f)
        val color1 = ColorUtils.blendARGB(base1, palette.waveActiveStart, activeBlend * 0.78f)
        val cx1 = w * (0.28f + 0.14f * sin(driftPhase * 0.7f))
        val cy1 = h * (0.28f + 0.08f * cos(driftPhase * 0.55f))
        val r1 = (w * (0.68f + smoothVoice * 0.16f + activeBlend * 0.12f)).coerceAtLeast(1f)
        val a1 = ((alphaScale + activeBlend * 0.14f + smoothVoice * 0.12f) * 255f).toInt().coerceIn(0, 145)
        orbPaint.shader = RadialGradient(
            cx1,
            cy1,
            r1,
            intArrayOf(
                ColorUtils.setAlphaComponent(color1, a1),
                ColorUtils.setAlphaComponent(color1, a1 / 3),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx1, cy1, r1, orbPaint)

        // Lower-right / bottom drifting nebula orb
        val base2 = ColorUtils.blendARGB(palette.nebulaSecondary, palette.whisperAccent, whisperBlend * 0.45f)
        val color2 = ColorUtils.blendARGB(base2, palette.waveActiveEnd, activeBlend * 0.75f)
        val cx2 = w * (0.76f + 0.12f * cos(driftPhase * 0.62f))
        val cy2 = h * (0.72f + 0.09f * sin(driftPhase * 0.48f))
        val r2 = (w * (0.74f + smoothVoice * 0.14f + activeBlend * 0.14f)).coerceAtLeast(1f)
        val a2 = ((alphaScale * 0.9f + activeBlend * 0.16f + smoothVoice * 0.10f) * 255f).toInt().coerceIn(0, 145)
        orbPaint.shader = RadialGradient(
            cx2,
            cy2,
            r2,
            intArrayOf(
                ColorUtils.setAlphaComponent(color2, a2),
                ColorUtils.setAlphaComponent(color2, a2 / 3),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx2, cy2, r2, orbPaint)

        if (animating) {
            if (isSettled()) {
                animating = false
            } else {
                // Full-screen blurred nebula pools drift very slowly, so 20 fps looks smooth.
                postDelayed(tick, 50L)
            }
        }
    }
}
