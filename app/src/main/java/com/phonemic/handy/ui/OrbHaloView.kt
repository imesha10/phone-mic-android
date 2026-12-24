package com.phonemic.handy.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.MaterialColors
import com.phonemic.handy.R

/**
 * Draws soft voice-reactive concentric pulsing ripples and glow behind the hero Dictate button.
 */
class OrbHaloView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val readyColor: Int = MaterialColors.getColor(
        this,
        com.google.android.material.R.attr.colorPrimary,
        ContextCompat.getColor(context, R.color.wave_ready_start)
    )
    private val activeColor: Int = ContextCompat.getColor(context, R.color.dictate_active_bg)

    private val bloomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private var isActive = false
    private var isConnected = false
    private var targetLevel = 0f
    private var smoothLevel = 0f
    private var activeBlend = 0f
    private var pulsePhase = 0f
    private var lastFrameMs = 0L
    private var running = false

    private val tickRunnable = Runnable {
        if (running) invalidate()
    }

    fun setOrbState(connected: Boolean, active: Boolean) {
        isConnected = connected
        isActive = active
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
        if (visibility == VISIBLE) {
            lastFrameMs = SystemClock.uptimeMillis()
            startIfNeeded()
        } else {
            running = false
            removeCallbacks(tickRunnable)
        }
    }

    private fun startIfNeeded() {
        if (!running && isAttachedToWindow && visibility == VISIBLE) {
            running = true
            lastFrameMs = SystemClock.uptimeMillis()
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastFrameMs).coerceIn(1L, 50L)) / 1000f
        lastFrameMs = now

        val targetActive = if (isActive) 1f else 0f
        activeBlend += (targetActive - activeBlend) * (dt * 8f).coerceIn(0f, 1f)
        val lvlAlpha = if (targetLevel > smoothLevel) dt * 20f else dt * 7f
        smoothLevel += (targetLevel - smoothLevel) * lvlAlpha.coerceIn(0f, 1f)
        pulsePhase = (pulsePhase + dt * (0.45f + activeBlend * 0.55f)) % 1f

        val cx = w * 0.5f
        val cy = h * 0.5f
        val maxR = (minOf(w, h) * 0.5f).coerceAtLeast(2f)
        val baseOrbR = minOf(46f * density, maxR * 0.55f)
        val tint = ColorUtils.blendARGB(readyColor, activeColor, activeBlend)

        // Soft ambient glow behind the button.
        val glowAlpha = when {
            activeBlend > 0.05f -> 0.16f + activeBlend * 0.24f + smoothLevel * 0.18f
            isConnected -> 0.10f + smoothLevel * 0.08f
            else -> 0.04f
        }.coerceIn(0f, 0.52f)
        val glowR = (baseOrbR + (maxR - baseOrbR) * (0.45f + activeBlend * 0.35f + smoothLevel * 0.20f))
            .coerceIn(1f, maxR)

        bloomPaint.shader = RadialGradient(
            cx,
            cy,
            glowR,
            intArrayOf(
                ColorUtils.setAlphaComponent(tint, (glowAlpha * 255).toInt()),
                Color.TRANSPARENT
            ),
            floatArrayOf(0.35f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, glowR, bloomPaint)

        // Expanding concentric ripples while actively dictating.
        if (activeBlend > 0.04f) {
            for (ring in 0 until 2) {
                val p = (pulsePhase + ring * 0.5f) % 1f
                val r = baseOrbR + (maxR - baseOrbR) * (0.12f + p * (0.72f + smoothLevel * 0.16f))
                val alpha = ((1f - p) * (1f - p) * activeBlend * (0.55f + smoothLevel * 0.35f) * 255f)
                    .toInt()
                    .coerceIn(0, 180)
                ringPaint.color = ColorUtils.setAlphaComponent(tint, alpha)
                canvas.drawCircle(cx, cy, r, ringPaint)
            }
        }

        if (running) {
            postOnAnimation(tickRunnable)
        }
    }
}
