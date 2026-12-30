package com.phonemic.handy.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.ColorUtils

/**
 * Draws luminous voice-reactive bloom, 3 concentric pulsing halo rings, and a subtle
 * rotating orbital highlight arc behind the 114 dp Hero Dictate Orb.
 */
class OrbHaloView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private var palette: ThemePalette = ThemePalettes.AURORA
    private var whisperMode = false
    private var orbDiameterDp = 114f

    private val bloomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val orbitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val orbitRect = RectF()

    private var isActive = false
    private var isConnected = false
    private var isSearching = false
    private var targetLevel = 0f
    private var smoothLevel = 0f
    private var activeBlend = 0f
    private var pulsePhase = 0f
    private var orbitAngle = 0f
    private var lastFrameMs = 0L
    private var running = false
    private var windowVisible = true
    private var cachedOrbitCx = 0f
    private var cachedOrbitCy = 0f
    private var cachedOrbitC1 = 0
    private var cachedOrbitC2 = 0
    private var cachedOrbitAlpha = -1

    private val tickRunnable = Runnable {
        if (running) invalidate()
    }

    fun setThemePalette(newPalette: ThemePalette) {
        palette = newPalette
        invalidate()
    }

    fun setWhisperMode(enabled: Boolean) {
        whisperMode = enabled
        startIfNeeded()
    }

    fun setOrbDiameterDp(diameterDp: Float) {
        val clamped = diameterDp.coerceIn(72f, 240f)
        if (orbDiameterDp != clamped) {
            orbDiameterDp = clamped
            invalidate()
        }
    }

    fun setOrbState(connected: Boolean, active: Boolean, searching: Boolean = false) {
        isConnected = connected
        isActive = active
        isSearching = searching
        startIfNeeded()
    }

    fun setVoiceLevel(level: Float) {
        targetLevel = level.coerceIn(0f, 1f)
        startIfNeeded()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastFrameMs = SystemClock.uptimeMillis()
        startIfNeeded()
    }

    override fun onDetachedFromWindow() {
        running = false
        removeCallbacks(tickRunnable)
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && windowVisible) {
            lastFrameMs = SystemClock.uptimeMillis()
            startIfNeeded()
        } else {
            running = false
            removeCallbacks(tickRunnable)
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowVisible = (visibility == VISIBLE)
        if (windowVisible && this.visibility == VISIBLE) {
            lastFrameMs = SystemClock.uptimeMillis()
            startIfNeeded()
        } else {
            running = false
            removeCallbacks(tickRunnable)
        }
    }

    private fun startIfNeeded() {
        if (!running && isAttachedToWindow && windowVisible && visibility == VISIBLE) {
            running = true
            lastFrameMs = SystemClock.uptimeMillis()
            postInvalidateOnAnimation()
        }
    }

    private fun isIdleSettled(): Boolean {
        return !isConnected && !isSearching && !isActive && activeBlend < 0.004f && smoothLevel < 0.004f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastFrameMs).coerceIn(1L, 100L)) / 1000f
        lastFrameMs = now

        val targetActive = if (isActive) 1f else 0f
        activeBlend += (targetActive - activeBlend) * (dt * 8f).coerceIn(0f, 1f)
        val lvlAlpha = if (targetLevel > smoothLevel) dt * 22f else dt * 7.5f
        smoothLevel += (targetLevel - smoothLevel) * lvlAlpha.coerceIn(0f, 1f)
        pulsePhase = (pulsePhase + dt * (0.42f + activeBlend * 0.58f)) % 1f
        orbitAngle = (orbitAngle + dt * (45f + activeBlend * 115f + if (isSearching) 95f else 0f)) % 360f

        val cx = w * 0.5f
        val cy = h * 0.5f
        val maxR = (minOf(w, h) * 0.5f).coerceAtLeast(2f)
        // Match the live orb radius (default 114 dp -> 57 dp, up to 204 dp -> 102 dp).
        val baseOrbR = minOf((orbDiameterDp * 0.5f) * density, maxR * 0.80f)

        val readyAccent = if (whisperMode) {
            ColorUtils.blendARGB(palette.orbReadyStart, palette.whisperAccent, 0.55f)
        } else {
            palette.orbReadyStart
        }
        val tint = ColorUtils.blendARGB(readyAccent, palette.orbActiveStart, activeBlend)
        val tintEnd = ColorUtils.blendARGB(palette.orbReadyEnd, palette.orbActiveEnd, activeBlend)

        // 1. Rich soft ambient glow bloom behind the orb.
        val maxBloomAlpha = if (palette.isLight) 0.34f else 0.58f
        val glowAlpha = when {
            activeBlend > 0.05f -> 0.22f + activeBlend * 0.24f + smoothLevel * 0.20f
            isConnected -> 0.14f + smoothLevel * 0.12f
            isSearching -> 0.12f
            else -> 0.05f
        }.coerceIn(0f, maxBloomAlpha)

        val glowR = (baseOrbR + (maxR - baseOrbR) * (0.50f + activeBlend * 0.30f + smoothLevel * 0.20f))
            .coerceIn(1f, maxR)

        bloomPaint.shader = RadialGradient(
            cx,
            cy,
            glowR,
            intArrayOf(
                ColorUtils.setAlphaComponent(tint, (glowAlpha * 255).toInt()),
                ColorUtils.setAlphaComponent(tintEnd, (glowAlpha * 110).toInt()),
                Color.TRANSPARENT
            ),
            floatArrayOf(0.32f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, glowR, bloomPaint)

        // 2. Subtle rotating luminous orbital ring hugging the orb when active, ready, or searching.
        if (isConnected || isSearching || activeBlend > 0.05f) {
            val orbitR = baseOrbR + 6f * density + smoothLevel * 3.5f * density
            orbitRect.set(cx - orbitR, cy - orbitR, cx + orbitR, cy + orbitR)
            val arcAlpha = when {
                activeBlend > 0.05f -> (165 + activeBlend * 75).toInt().coerceIn(0, 240)
                isSearching -> 170
                else -> 115
            }
            canvas.save()
            canvas.rotate(orbitAngle, cx, cy)
            if (cachedOrbitCx != cx || cachedOrbitCy != cy || cachedOrbitC1 != tint ||
                cachedOrbitC2 != tintEnd || cachedOrbitAlpha != arcAlpha
            ) {
                cachedOrbitCx = cx
                cachedOrbitCy = cy
                cachedOrbitC1 = tint
                cachedOrbitC2 = tintEnd
                cachedOrbitAlpha = arcAlpha
                orbitPaint.shader = SweepGradient(
                    cx,
                    cy,
                    intArrayOf(
                        Color.TRANSPARENT,
                        ColorUtils.setAlphaComponent(tint, arcAlpha / 2),
                        ColorUtils.setAlphaComponent(tintEnd, arcAlpha),
                        Color.TRANSPARENT
                    ),
                    floatArrayOf(0f, 0.35f, 0.65f, 1f)
                )
            }
            canvas.drawArc(orbitRect, 0f, 360f, false, orbitPaint)
            canvas.restore()
        }

        // 3. Three expanding voice-reactive concentric halo ripples while actively dictating.
        if (activeBlend > 0.04f) {
            for (ring in 0 until 3) {
                val p = (pulsePhase + ring / 3f) % 1f
                val r = baseOrbR + (maxR - baseOrbR) * (0.10f + p * (0.76f + smoothLevel * 0.14f))
                val alpha = ((1f - p) * (1f - p) * activeBlend * (0.58f + smoothLevel * 0.32f) * 255f)
                    .toInt()
                    .coerceIn(0, 195)
                ringPaint.color = ColorUtils.setAlphaComponent(tint, alpha)
                canvas.drawCircle(cx, cy, r, ringPaint)
            }
        }

        if (running) {
            if (isIdleSettled()) {
                running = false
            } else {
                val frameDelayMs = if (isActive || activeBlend > 0.05f) {
                    16L
                } else {
                    StandbyFrameTiming.delayMs(now, maxOf(targetLevel, smoothLevel))
                }
                postDelayed(tickRunnable, frameDelayMs)
            }
        }
    }
}
