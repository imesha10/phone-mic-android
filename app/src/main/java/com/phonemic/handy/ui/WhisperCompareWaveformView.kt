package com.phonemic.handy.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.ColorUtils
import com.phonemic.handy.audio.WhisperDspProcessor
import com.phonemic.handy.audio.WhisperTelemetry

/**
 * Real-time scrolling dual-trace Before/After waveform for the Whisper Mode Lab:
 * - Shaded "ASR Sweet Spot" target region (-26 dBFS to -10 dBFS)
 * - Live movable horizontal Noise Gate threshold line
 * - Dim ghost ribbon for Raw Mic Input vs luminous glowing ribbon for Enhanced Whisper Output
 * - Warm limiter crest highlights whenever soft-clipping catches a loud breath or plosive
 */
class WhisperCompareWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private var accentColor: Int = Color.parseColor("#2DD4BF")
    private var accentEndColor: Int = Color.parseColor("#38BDF8")
    private var rawColor: Int = Color.parseColor("#94A3B8")
    private var limiterColor: Int = Color.parseColor("#F59E0B")
    private var gateThresholdDb: Float = -52f

    private val rawHistory = FloatArray(HISTORY_LEN)
    private val enhancedHistory = FloatArray(HISTORY_LEN)
    private val limiterHistory = BooleanArray(HISTORY_LEN)
    private var headIdx = 0

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sweetSpotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val gateLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
        pathEffect = DashPathEffect(floatArrayOf(7f * density, 5f * density), 0f)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 9.5f * density
        isFakeBoldText = true
    }
    private val rawFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rawStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val enhFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val enhStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val limiterDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val bgRect = RectF()
    private val rawPath = Path()
    private val enhFillPath = Path()
    private val enhTopPath = Path()
    private val enhBotPath = Path()

    fun setAccentColors(start: Int, end: Int) {
        accentColor = start
        accentEndColor = end
        invalidate()
    }

    fun setGateThresholdDb(db: Float) {
        gateThresholdDb = db.coerceIn(-65f, -30f)
        invalidate()
    }

    fun pushSample(telemetry: WhisperTelemetry) {
        rawHistory[headIdx] = telemetry.rawLevel.coerceIn(0f, 1f)
        enhancedHistory[headIdx] = telemetry.enhancedLevel.coerceIn(0f, 1f)
        limiterHistory[headIdx] = telemetry.limiterActive
        headIdx = (headIdx + 1) % HISTORY_LEN
        postInvalidateOnAnimation()
    }

    fun clearHistory() {
        rawHistory.fill(0f)
        enhancedHistory.fill(0f)
        limiterHistory.fill(false)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padV = 10f * density
        val usableH = (h - padV * 2f).coerceAtLeast(2f)
        val cy = h * 0.5f
        val halfH = usableH * 0.48f

        // 1. Deep obsidian monitor canvas
        bgRect.set(0f, 0f, w, h)
        bgPaint.color = Color.parseColor("#0B1120")
        canvas.drawRoundRect(bgRect, 16f * density, 16f * density, bgPaint)

        // 2. Shaded "ASR Sweet Spot" target bands (top & bottom symmetric for -26 dB..-10 dB)
        val sweetLow = WhisperDspProcessor.dbToVisualLevel(-26f)
        val sweetHigh = WhisperDspProcessor.dbToVisualLevel(-10f)
        sweetSpotPaint.color = ColorUtils.setAlphaComponent(accentColor, 26)
        canvas.drawRect(0f, cy - sweetHigh * halfH, w, cy - sweetLow * halfH, sweetSpotPaint)
        canvas.drawRect(0f, cy + sweetLow * halfH, w, cy + sweetHigh * halfH, sweetSpotPaint)

        // Center axis line
        gridPaint.color = Color.parseColor("#24FFFFFF")
        canvas.drawLine(0f, cy, w, cy, gridPaint)

        // 3. Movable Noise Gate dashed threshold lines (upper & lower symmetric)
        val gateLevel = WhisperDspProcessor.dbToVisualLevel(gateThresholdDb)
        val gateOffset = gateLevel * halfH
        gateLinePaint.color = ColorUtils.setAlphaComponent(Color.parseColor("#FBBF24"), 150)
        canvas.drawLine(0f, cy - gateOffset, w, cy - gateOffset, gateLinePaint)
        canvas.drawLine(0f, cy + gateOffset, w, cy + gateOffset, gateLinePaint)

        // Small monitor labels
        labelPaint.color = ColorUtils.setAlphaComponent(accentColor, 185)
        canvas.drawText("ASR SWEET SPOT", 10f * density, (cy - sweetHigh * halfH - 3f * density).coerceAtLeast(12f * density), labelPaint)
        labelPaint.color = ColorUtils.setAlphaComponent(Color.parseColor("#FBBF24"), 185)
        canvas.drawText(
            "GATE ${gateThresholdDb.toInt()} dB",
            w - 68f * density,
            (cy - gateOffset - 3f * density).coerceAtLeast(12f * density),
            labelPaint
        )

        val stepX = w / (HISTORY_LEN - 1).coerceAtLeast(1)

        // 4. Enhanced Whisper Output (filled luminous ribbon + glowing crest)
        enhFillPath.reset()
        enhTopPath.reset()
        enhBotPath.reset()
        rawPath.reset()

        for (i in 0 until HISTORY_LEN) {
            val idx = (headIdx + i) % HISTORY_LEN
            val x = i * stepX
            val enhY = (enhancedHistory[idx] * halfH).coerceAtLeast(1.2f * density)
            val rawY = (rawHistory[idx] * halfH).coerceAtLeast(1.0f * density)

            if (i == 0) {
                enhFillPath.moveTo(x, cy - enhY)
                enhTopPath.moveTo(x, cy - enhY)
                enhBotPath.moveTo(x, cy + enhY)
                rawPath.moveTo(x, cy - rawY)
            } else {
                enhFillPath.lineTo(x, cy - enhY)
                enhTopPath.lineTo(x, cy - enhY)
                enhBotPath.lineTo(x, cy + enhY)
                rawPath.lineTo(x, cy - rawY)
            }
        }
        for (i in HISTORY_LEN - 1 downTo 0) {
            val idx = (headIdx + i) % HISTORY_LEN
            val x = i * stepX
            val enhY = (enhancedHistory[idx] * halfH).coerceAtLeast(1.2f * density)
            val rawY = (rawHistory[idx] * halfH).coerceAtLeast(1.0f * density)
            enhFillPath.lineTo(x, cy + enhY)
            rawPath.lineTo(x, cy + rawY)
        }
        enhFillPath.close()
        rawPath.close()

        enhFillPaint.shader = LinearGradient(
            0f,
            cy,
            w.coerceAtLeast(1f),
            cy,
            intArrayOf(
                ColorUtils.setAlphaComponent(accentColor, 40),
                ColorUtils.setAlphaComponent(accentEndColor, 95)
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(enhFillPath, enhFillPaint)

        enhStrokePaint.shader = LinearGradient(
            0f,
            cy,
            w.coerceAtLeast(1f),
            cy,
            intArrayOf(
                ColorUtils.setAlphaComponent(accentColor, 140),
                accentEndColor
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(enhTopPath, enhStrokePaint)
        canvas.drawPath(enhBotPath, enhStrokePaint)

        // 5. Raw Mic Input Ghost Overlay (drawn on top in crisp muted slate so user clearly sees the gain delta!)
        rawFillPaint.color = ColorUtils.setAlphaComponent(rawColor, 65)
        rawStrokePaint.color = ColorUtils.setAlphaComponent(rawColor, 165)
        canvas.drawPath(rawPath, rawFillPaint)
        canvas.drawPath(rawPath, rawStrokePaint)

        // 6. Soft-Limiter peak indicators
        limiterDotPaint.color = limiterColor
        for (i in 0 until HISTORY_LEN) {
            val idx = (headIdx + i) % HISTORY_LEN
            if (limiterHistory[idx]) {
                val x = i * stepX
                val enhY = (enhancedHistory[idx] * halfH).coerceAtLeast(2f * density)
                canvas.drawCircle(x, cy - enhY, 2.2f * density, limiterDotPaint)
            }
        }
    }

    companion object {
        private const val HISTORY_LEN = 88
    }
}
