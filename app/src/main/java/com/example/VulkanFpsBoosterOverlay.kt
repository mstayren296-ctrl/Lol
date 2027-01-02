package com.example

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import java.io.RandomAccessFile
import java.util.Locale

/**
 * Lightweight, toggleable real-time HUD rendered over the X11 game surface.
 * Displays live FPS (via Choreographer), RAM usage/available (via ActivityManager.MemoryInfo),
 * CPU load %, active RAM tier, and Vulkan WSI present mode (mailbox / immediate).
 */
class VulkanFpsBoosterOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), Choreographer.FrameCallback {

    private val density = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())

    private var running = false
    private var frameCount = 0
    private var lastFpsTimestampNs = 0L
    private var currentFps = 0f

    private var memSnapshot = DynamicPerformanceOptimizer.snapshotMemory(context)
    private var cpuLoadPercent = 0
    private var activeTierLabel = "AUTO"
    private var activePresentMode = VulkanPresentMode.MAILBOX

    private var prevCpuTotal = 0L
    private var prevCpuIdle = 0L

    private val bgRect = RectF()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 8, 12, 18)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(160, 56, 189, 248)
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val fpsPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(52, 211, 153)
        textSize = 14f * density
        isFakeBoldText = true
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(226, 232, 240)
        textSize = 10.5f * density
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(251, 191, 36)
        textSize = 10f * density
        isFakeBoldText = true
    }

    private val telemetryTicker = object : Runnable {
        override fun run() {
            if (!running) return
            memSnapshot = DynamicPerformanceOptimizer.snapshotMemory(context)
            cpuLoadPercent = sampleCpuLoadPercent()
            invalidate()
            mainHandler.postDelayed(this, TELEMETRY_INTERVAL_MS)
        }
    }

    init {
        contentDescription = context.getString(R.string.game_hud_desc)
        isClickable = false
        isFocusable = false
    }

    fun updateProfile(profile: OptimizationProfile) {
        activeTierLabel = profile.effectiveTier.name.replace("_", "-")
        activePresentMode = profile.presentMode
        memSnapshot = profile.memory
        invalidate()
    }

    fun setPresentMode(mode: VulkanPresentMode) {
        activePresentMode = mode
        invalidate()
    }

    fun start() {
        if (running) return
        running = true
        frameCount = 0
        lastFpsTimestampNs = 0L
        Choreographer.getInstance().postFrameCallback(this)
        mainHandler.removeCallbacks(telemetryTicker)
        mainHandler.post(telemetryTicker)
    }

    fun stop() {
        if (!running) return
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
        mainHandler.removeCallbacks(telemetryTicker)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (visibility == VISIBLE) start()
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    override fun setVisibility(visibility: Int) {
        super.setVisibility(visibility)
        if (visibility == VISIBLE && isAttachedToWindow) {
            start()
        } else {
            stop()
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        if (lastFpsTimestampNs == 0L) {
            lastFpsTimestampNs = frameTimeNanos
        }
        frameCount++
        val elapsedNs = frameTimeNanos - lastFpsTimestampNs
        if (elapsedNs >= FPS_WINDOW_NS) {
            currentFps = (frameCount * 1_000_000_000f) / elapsedNs.toFloat()
            frameCount = 0
            lastFpsTimestampNs = frameTimeNanos
            invalidate()
        }
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredW = (182f * density).toInt()
        val desiredH = (68f * density).toInt()
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pad = 1f * density
        bgRect.set(pad, pad, width - pad, height - pad)
        val corner = 12f * density
        canvas.drawRoundRect(bgRect, corner, corner, bgPaint)
        canvas.drawRoundRect(bgRect, corner, corner, borderPaint)

        val x = 10f * density
        fpsPaint.color = when {
            currentFps >= 50f -> Color.rgb(52, 211, 153)
            currentFps >= 30f -> Color.rgb(251, 191, 36)
            else -> Color.rgb(255, 107, 142)
        }

        val fpsText = String.format(Locale.ROOT, "%.0f FPS", currentFps)
        canvas.drawText(fpsText, x, 20f * density, fpsPaint)

        val modeText = activePresentMode.mesaValue.uppercase(Locale.ROOT)
        canvas.drawText(modeText, 82f * density, 19f * density, accentPaint)

        val usedGb = memSnapshot.usedRamMb / 1024f
        val availGb = memSnapshot.availableRamMb / 1024f
        val ramLine = String.format(Locale.ROOT, "RAM %.1fG used · %.1fG free", usedGb, availGb)
        canvas.drawText(ramLine, x, 38f * density, labelPaint)

        val cpuLine = if (cpuLoadPercent >= 0) {
            "CPU ${cpuLoadPercent}% · $activeTierLabel"
        } else {
            "MEM ${memSnapshot.usedPercent}% · $activeTierLabel"
        }
        canvas.drawText(cpuLine, x, 55f * density, labelPaint)
    }

    private fun sampleCpuLoadPercent(): Int {
        // Primary: Linux /proc/stat delta (accurate across cores when readable)
        try {
            RandomAccessFile("/proc/stat", "r").use { raf ->
                val line = raf.readLine() ?: return -1
                if (line.startsWith("cpu ")) {
                    val tokens = line.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
                    if (tokens.size >= 4) {
                        val idle = tokens[3] + (tokens.getOrNull(4) ?: 0L)
                        val total = tokens.sum()
                        val hadPrev = prevCpuTotal > 0L
                        val dTotal = total - prevCpuTotal
                        val dIdle = idle - prevCpuIdle
                        prevCpuTotal = total
                        prevCpuIdle = idle
                        if (hadPrev && dTotal > 0L) {
                            return (((dTotal - dIdle) * 100L) / dTotal).toInt().coerceIn(0, 100)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Android 8+ SELinux restricts /proc/stat on non-root devices
        }

        // Fallback: approximate CPU activity using process CPU time vs wall time
        val wallMs = SystemClock.uptimeMillis()
        val cpuMs = android.os.Process.getElapsedCpuTime()
        if (wallMs <= 0L) return -1
        return ((cpuMs * 100L) / (wallMs * Runtime.getRuntime().availableProcessors().coerceAtLeast(1)))
            .toInt()
            .coerceIn(1, 100)
    }

    companion object {
        private const val FPS_WINDOW_NS = 500_000_000L // 0.5s update window
        private const val TELEMETRY_INTERVAL_MS = 1000L
    }
}
