package com.example

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * Hardware-accelerated real-time eSports latency waveform graph.
 * Renders a glowing neon ping curve, gridlines, average baseline, and loss-spike highlights.
 */
class JitterWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var samples: List<Float> = emptyList()
    private var avgMs: Float? = null

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#182334")
        strokeWidth = 1f * resources.displayMetrics.density
        style = Paint.Style.STROKE
    }

    private val baselinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#475569")
        strokeWidth = 1f * resources.displayMetrics.density
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(8f, 8f), 0f)
    }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5500F0FF")
        strokeWidth = 6f * resources.displayMetrics.density
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00F0FF")
        strokeWidth = 2.2f * resources.displayMetrics.density
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#475569")
        textSize = 9.5f * resources.displayMetrics.scaledDensity
    }

    private val curvePath = Path()
    private val fillPath = Path()

    fun setSamples(newSamples: List<Float>, averageMs: Double?) {
        samples = newSamples
        avgMs = averageMs?.toFloat()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padLeft = 8f * resources.displayMetrics.density
        val padRight = 10f * resources.displayMetrics.density
        val padTop = 10f * resources.displayMetrics.density
        val padBottom = 14f * resources.displayMetrics.density
        val plotW = (w - padLeft - padRight).coerceAtLeast(1f)
        val plotH = (h - padTop - padBottom).coerceAtLeast(1f)

        // Draw subtle cyber gridlines
        for (i in 0..3) {
            val y = padTop + (plotH * i / 3f)
            canvas.drawLine(padLeft, y, w - padRight, y, gridPaint)
        }
        for (i in 0..5) {
            val x = padLeft + (plotW * i / 5f)
            canvas.drawLine(x, padTop, x, padTop + plotH, gridPaint)
        }

        if (samples.isEmpty()) {
            val emptyPaint = Paint(labelPaint).apply {
                textAlign = Paint.Align.CENTER
                color = Color.parseColor("#64748B")
            }
            canvas.drawText("AWAITING 500ms RADAR TELEMETRY…", w / 2f, h / 2f + 4f, emptyPaint)
            return
        }

        val validSamples = samples.filter { it >= 0f }
        val maxObserved = (validSamples.maxOrNull() ?: 60f).coerceAtLeast(40f)
        val maxScale = (maxObserved * 1.25f).coerceAtLeast(60f)

        // Pick dynamic neon color based on latest valid sample
        val latest = samples.last()
        val accentColor = when {
            latest < 0f -> Color.parseColor("#FF2E54")      // packet loss
            latest <= 35f -> Color.parseColor("#39FF14")    // eSports pro green
            latest <= 70f -> Color.parseColor("#00F0FF")    // crisp cyan
            latest <= 120f -> Color.parseColor("#FFB800")   // elevated amber
            else -> Color.parseColor("#FF2E54")             // high lag red
        }
        val glowColor = Color.argb(72, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        val fillTopColor = Color.argb(66, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        val fillBottomColor = Color.argb(4, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))

        linePaint.color = accentColor
        glowPaint.color = glowColor
        dotPaint.color = accentColor
        dotHaloPaint.color = glowColor
        fillPaint.shader = LinearGradient(
            0f, padTop, 0f, padTop + plotH,
            fillTopColor, fillBottomColor,
            Shader.TileMode.CLAMP
        )

        // Draw average dashed baseline
        avgMs?.let { avg ->
            val ratio = (avg / maxScale).coerceIn(0f, 1f)
            val baseY = padTop + plotH * (1f - ratio)
            canvas.drawLine(padLeft, baseY, w - padRight, baseY, baselinePaint)
        }

        // Draw peak scale label
        canvas.drawText("${maxScale.toInt()}ms", padLeft + 2f, padTop + 10f * resources.displayMetrics.density, labelPaint)

        // Build smooth waveform path
        curvePath.reset()
        fillPath.reset()
        val maxSlots = 40
        val count = samples.size
        val stepX = if (maxSlots > 1) plotW / (maxSlots - 1) else plotW
        val startSlot = (maxSlots - count).coerceAtLeast(0)

        var lastX = padLeft
        var lastY = padTop + plotH
        for (i in samples.indices) {
            val valMs = if (samples[i] < 0f) maxScale else samples[i].coerceIn(0f, maxScale)
            val x = padLeft + (startSlot + i) * stepX
            val y = padTop + plotH * (1f - (valMs / maxScale))
            if (i == 0) {
                curvePath.moveTo(x, y)
                fillPath.moveTo(x, padTop + plotH)
                fillPath.lineTo(x, y)
            } else {
                val midX = (lastX + x) / 2f
                curvePath.cubicTo(midX, lastY, midX, y, x, y)
                fillPath.cubicTo(midX, lastY, midX, y, x, y)
            }
            lastX = x
            lastY = y
        }
        fillPath.lineTo(lastX, padTop + plotH)
        fillPath.close()

        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(curvePath, glowPaint)
        canvas.drawPath(curvePath, linePaint)

        // Pulsing neon tip marker
        canvas.drawCircle(lastX, lastY, 7f * resources.displayMetrics.density, dotHaloPaint)
        canvas.drawCircle(lastX, lastY, 3.2f * resources.displayMetrics.density, dotPaint)
    }
}
