package com.example

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * Mobile shooter/horror touch overlay providing:
 * - Left screen (< 45% width): Dynamic floating analog stick (WASD / Left Stick XInput).
 * - Right screen (>= 45% width): Direct Touch-Look camera rotation emitting relative
 *   mouse delta X/Y multiplied by lookSensitivity over local UDP 127.0.0.1:7949.
 * - Dedicated Horror Action Buttons: E / USE, LIGHT (F), CROUCH (C), CLICK (LMB), PAUSE (ESC).
 */
class VirtualGamepadOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onStateChanged: ((XInputState) -> Unit)? = null
    var onLookDelta: ((dx: Float, dy: Float, keyFlags: Int) -> Unit)? = null

    var lookSensitivity: Float = DEFAULT_SENSITIVITY
        private set

    private var overlayAlpha: Float = DEFAULT_ALPHA

    private data class HorrorButton(
        val id: String,
        val label: String,
        val subLabel: String,
        val keyFlag: Int,
        val xinputMask: Int = 0,
        val isToggle: Boolean = false,
        var isToggledOn: Boolean = false,
        val cx: Float = 0f,
        val cy: Float = 0f,
        val radius: Float = 0f,
        val rect: RectF? = null
    )

    private val density = resources.displayMetrics.density

    // Dynamic floating stick state (left < 45% width)
    private var stickPointerId = MotionEvent.INVALID_POINTER_ID
    private var stickAnchor = PointF(0f, 0f)
    private var stickKnob = PointF(0f, 0f)
    private var stickRestingAnchor = PointF(0f, 0f)
    private var stickBaseRadius = 0f
    private var stickKnobRadius = 0f

    // Right-side Touch-Look camera drag state (>= 45% width)
    private var lookPointerId = MotionEvent.INVALID_POINTER_ID
    private var lastLookX = 0f
    private var lastLookY = 0f
    private var isLooking = false

    private var buttons: List<HorrorButton> = emptyList()
    private val pointerButtonMap = mutableMapOf<Int, HorrorButton>()
    private var activeXInputState = XInputState()
    private var activeKeyFlags = 0

    // Reusable Paints
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(35, 148, 163, 184)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val stickBasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 15, 23, 42)
        style = Paint.Style.FILL
    }
    private val stickRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(175, 255, 42, 95)
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val stickKnobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 255, 42, 95)
        style = Paint.Style.FILL
    }
    private val btnFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(115, 12, 17, 27)
        style = Paint.Style.FILL
    }
    private val btnActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 255, 42, 95)
        style = Paint.Style.FILL
    }
    private val btnTogglePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 245, 158, 11)
        style = Paint.Style.FILL
    }
    private val btnStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 226, 232, 240)
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(245, 248, 250, 252)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val subLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 203, 213, 225)
        textAlign = Paint.Align.CENTER
    }
    private val zoneHintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 148, 163, 184)
        textAlign = Paint.Align.CENTER
        textSize = 10f * density
    }

    init {
        isClickable = true
        isFocusable = false
        contentDescription = context.getString(R.string.game_virtual_pad_desc)
        applyAlphaToPaints()
    }

    /**
     * Adjusts right-side Touch-Look camera sensitivity in real-time (clamped 0.5f..5.0f).
     */
    fun setSensitivity(value: Float) {
        lookSensitivity = value.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY)
    }

    /**
     * Adjusts overlay button & stick visual opacity (clamped 0.2f..1.0f).
     */
    fun setOverlayAlpha(alpha: Float) {
        overlayAlpha = alpha.coerceIn(MIN_ALPHA, MAX_ALPHA)
        applyAlphaToPaints()
        invalidate()
    }

    private fun applyAlphaToPaints() {
        val factor = overlayAlpha
        dividerPaint.alpha = (35 * factor).toInt()
        stickBasePaint.alpha = (95 * factor).toInt()
        stickRingPaint.alpha = (180 * factor).toInt()
        stickKnobPaint.alpha = (215 * factor).toInt()
        btnFillPaint.alpha = (115 * factor).toInt()
        btnActivePaint.alpha = (215 * factor).toInt()
        btnTogglePaint.alpha = (195 * factor).toInt()
        btnStrokePaint.alpha = (175 * factor).toInt()
        labelPaint.alpha = (245 * factor).toInt()
        subLabelPaint.alpha = (205 * factor).toInt()
        zoneHintPaint.alpha = (115 * factor).toInt()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        val shortSide = min(w, h).toFloat()
        val pad = 18f * density

        stickBaseRadius = (shortSide * 0.19f).coerceIn(48f * density, 72f * density)
        stickKnobRadius = stickBaseRadius * 0.42f
        stickRestingAnchor = PointF(pad + stickBaseRadius + 14f * density, h - pad - stickBaseRadius - 12f * density)
        stickAnchor.set(stickRestingAnchor.x, stickRestingAnchor.y)
        stickKnob.set(stickAnchor.x, stickAnchor.y)

        val btnR = (shortSide * 0.088f).coerceIn(26f * density, 34f * density)
        val gap = btnR * 2.25f

        // Right-bottom ergonomic horror shooter cluster
        val clickCx = w - pad - btnR - 8f * density
        val clickCy = h - pad - btnR - 14f * density

        val useCx = clickCx - gap
        val useCy = clickCy + 4f * density

        val lightCx = clickCx - gap * 0.25f
        val lightCy = clickCy - gap

        val crouchCx = clickCx - gap * 1.2f
        val crouchCy = clickCy - gap * 0.85f

        // Pause (ESC) tucked cleanly in top-right safe area below floating mini HUD
        val pauseW = 72f * density
        val pauseH = 38f * density
        val pauseRect = RectF(
            w - pad - pauseW,
            pad + 108f * density,
            w - pad,
            pad + 108f * density + pauseH
        )

        buttons = listOf(
            HorrorButton(
                id = "click",
                label = "CLICK",
                subLabel = "LMB",
                keyFlag = XInputBridgeManager.KEY_LMB_CLICK,
                xinputMask = XInputBridgeManager.BTN_RIGHT_SHOULDER,
                cx = clickCx,
                cy = clickCy,
                radius = btnR * 1.08f
            ),
            HorrorButton(
                id = "use",
                label = "USE",
                subLabel = "E",
                keyFlag = XInputBridgeManager.KEY_E_USE,
                xinputMask = XInputBridgeManager.BTN_A,
                cx = useCx,
                cy = useCy,
                radius = btnR
            ),
            HorrorButton(
                id = "light",
                label = "LIGHT",
                subLabel = "F",
                keyFlag = XInputBridgeManager.KEY_F_LIGHT,
                xinputMask = XInputBridgeManager.BTN_Y,
                isToggle = true,
                cx = lightCx,
                cy = lightCy,
                radius = btnR * 0.94f
            ),
            HorrorButton(
                id = "crouch",
                label = "CROUCH",
                subLabel = "C",
                keyFlag = XInputBridgeManager.KEY_C_CROUCH,
                xinputMask = XInputBridgeManager.BTN_B,
                isToggle = true,
                cx = crouchCx,
                cy = crouchCy,
                radius = btnR * 0.92f
            ),
            HorrorButton(
                id = "pause",
                label = "PAUSE",
                subLabel = "ESC",
                keyFlag = XInputBridgeManager.KEY_ESC_PAUSE,
                xinputMask = XInputBridgeManager.BTN_START,
                rect = pauseRect
            )
        )

        labelPaint.textSize = (btnR * 0.34f).coerceIn(9.5f * density, 12f * density)
        subLabelPaint.textSize = (btnR * 0.27f).coerceIn(8f * density, 10f * density)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val splitX = width * SPLIT_RATIO

        // Subtle split hint between Move (left 45%) and Touch-Look (right 55%)
        canvas.drawLine(splitX, height * 0.22f, splitX, height * 0.90f, dividerPaint)

        // Subtle idle zone labels when not actively dragging
        if (stickPointerId == MotionEvent.INVALID_POINTER_ID) {
            canvas.drawText("MOVE", stickRestingAnchor.x, stickRestingAnchor.y + stickBaseRadius + 14f * density, zoneHintPaint)
        }
        if (lookPointerId == MotionEvent.INVALID_POINTER_ID) {
            canvas.drawText("TOUCH LOOK", splitX + (width - splitX) * 0.42f, height * 0.45f, zoneHintPaint)
        }

        // Dynamic floating left analog stick (more prominent while held)
        val ringAlphaBackup = stickRingPaint.alpha
        val baseAlphaBackup = stickBasePaint.alpha
        val knobAlphaBackup = stickKnobPaint.alpha
        if (stickPointerId == MotionEvent.INVALID_POINTER_ID) {
            stickRingPaint.alpha = (ringAlphaBackup * 0.55f).toInt()
            stickBasePaint.alpha = (baseAlphaBackup * 0.45f).toInt()
            stickKnobPaint.alpha = (knobAlphaBackup * 0.60f).toInt()
        }
        canvas.drawCircle(stickAnchor.x, stickAnchor.y, stickBaseRadius, stickBasePaint)
        canvas.drawCircle(stickAnchor.x, stickAnchor.y, stickBaseRadius, stickRingPaint)
        canvas.drawCircle(stickKnob.x, stickKnob.y, stickKnobRadius, stickKnobPaint)
        stickRingPaint.alpha = ringAlphaBackup
        stickBasePaint.alpha = baseAlphaBackup
        stickKnobPaint.alpha = knobAlphaBackup

        // Draw dedicated horror action buttons
        for (btn in buttons) {
            val isPressed = pointerButtonMap.values.any { it.id == btn.id }
            val fill = when {
                isPressed -> btnActivePaint
                btn.isToggle && btn.isToggledOn -> btnTogglePaint
                else -> btnFillPaint
            }

            val rect = btn.rect
            if (rect != null) {
                val corner = 10f * density
                canvas.drawRoundRect(rect, corner, corner, fill)
                canvas.drawRoundRect(rect, corner, corner, btnStrokePaint)
                canvas.drawText(btn.label, rect.centerX(), rect.centerY() - 1f * density, labelPaint)
                canvas.drawText(btn.subLabel, rect.centerX(), rect.centerY() + 10.5f * density, subLabelPaint)
            } else {
                canvas.drawCircle(btn.cx, btn.cy, btn.radius, fill)
                canvas.drawCircle(btn.cx, btn.cy, btn.radius, btnStrokePaint)
                canvas.drawText(btn.label, btn.cx, btn.cy + 1f * density, labelPaint)
                canvas.drawText(btn.subLabel, btn.cx, btn.cy + 12f * density, subLabelPaint)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val actionMasked = event.actionMasked
        val actionIndex = event.actionIndex
        val splitX = width * SPLIT_RATIO

        when (actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val pid = event.getPointerId(actionIndex)
                val x = event.getX(actionIndex)
                val y = event.getY(actionIndex)

                // 1. Dedicated horror action buttons always get priority
                val hitButton = findButtonAt(x, y)
                if (hitButton != null) {
                    pointerButtonMap[pid] = hitButton
                    if (hitButton.isToggle) {
                        hitButton.isToggledOn = !hitButton.isToggledOn
                    }
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    emitCombinedInput(dx = 0f, dy = 0f)
                    invalidate()
                    return true
                }

                // 2. Left side (< 45% width): spawn dynamic floating movement stick at touch point
                if (x < splitX && stickPointerId == MotionEvent.INVALID_POINTER_ID) {
                    stickPointerId = pid
                    stickAnchor.set(
                        x.coerceIn(stickBaseRadius, splitX - stickBaseRadius * 0.4f),
                        y.coerceIn(stickBaseRadius + 60f * density, height - stickBaseRadius)
                    )
                    stickKnob.set(stickAnchor.x, stickAnchor.y)
                    emitMovementState()
                    invalidate()
                    return true
                }

                // 3. Right side (>= 45% width): engage smooth Touch-Look camera rotation
                if (x >= splitX && lookPointerId == MotionEvent.INVALID_POINTER_ID) {
                    lookPointerId = pid
                    lastLookX = x
                    lastLookY = y
                    isLooking = true
                    invalidate()
                    return true
                }
            }

            MotionEvent.ACTION_MOVE -> {
                var movedStick = false
                var lookDx = 0f
                var lookDy = 0f

                for (i in 0 until event.pointerCount) {
                    val pid = event.getPointerId(i)
                    val px = event.getX(i)
                    val py = event.getY(i)
                    if (pid == stickPointerId) {
                        updateStickKnob(px, py)
                        movedStick = true
                    } else if (pid == lookPointerId) {
                        lookDx += (px - lastLookX) * lookSensitivity
                        lookDy += (py - lastLookY) * lookSensitivity
                        lastLookX = px
                        lastLookY = py
                    }
                }

                if (movedStick) {
                    emitMovementState()
                    invalidate()
                }
                if (lookDx != 0f || lookDy != 0f) {
                    emitCombinedInput(dx = lookDx, dy = lookDy)
                }
                if (movedStick || lookDx != 0f || lookDy != 0f) return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val pid = event.getPointerId(actionIndex)
                var changed = false

                if (pid == stickPointerId) {
                    stickPointerId = MotionEvent.INVALID_POINTER_ID
                    stickAnchor.set(stickRestingAnchor.x, stickRestingAnchor.y)
                    stickKnob.set(stickAnchor.x, stickAnchor.y)
                    emitMovementState()
                    changed = true
                }
                if (pid == lookPointerId) {
                    lookPointerId = MotionEvent.INVALID_POINTER_ID
                    isLooking = false
                    changed = true
                }
                if (pointerButtonMap.remove(pid) != null) {
                    emitCombinedInput(dx = 0f, dy = 0f)
                    changed = true
                }
                if (changed) {
                    invalidate()
                    return true
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                stickPointerId = MotionEvent.INVALID_POINTER_ID
                stickAnchor.set(stickRestingAnchor.x, stickRestingAnchor.y)
                stickKnob.set(stickAnchor.x, stickAnchor.y)
                lookPointerId = MotionEvent.INVALID_POINTER_ID
                isLooking = false
                pointerButtonMap.clear()
                emitCombinedInput(dx = 0f, dy = 0f)
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun findButtonAt(x: Float, y: Float): HorrorButton? {
        for (btn in buttons) {
            val rect = btn.rect
            if (rect != null) {
                if (rect.contains(x, y)) return btn
            } else if (hypot(x - btn.cx, y - btn.cy) <= btn.radius * 1.22f) {
                return btn
            }
        }
        return null
    }

    private fun updateStickKnob(x: Float, y: Float) {
        val dx = x - stickAnchor.x
        val dy = y - stickAnchor.y
        val dist = hypot(dx, dy)
        val maxDist = (stickBaseRadius - stickKnobRadius * 0.35f).coerceAtLeast(1f)
        if (dist <= maxDist) {
            stickKnob.set(x, y)
        } else {
            val scale = maxDist / dist
            stickKnob.set(stickAnchor.x + dx * scale, stickAnchor.y + dy * scale)
        }
    }

    private fun computeButtonMasks(): Pair<Int, Int> {
        var xinputMask = 0
        var keyFlags = 0
        for (btn in buttons) {
            val held = pointerButtonMap.values.any { it.id == btn.id }
            val active = held || (btn.isToggle && btn.isToggledOn)
            if (active) {
                keyFlags = keyFlags or btn.keyFlag
                xinputMask = xinputMask or btn.xinputMask
            }
        }
        return xinputMask to keyFlags
    }

    private fun emitMovementState() {
        val (xinputMask, _) = computeButtonMasks()
        val maxDist = (stickBaseRadius - stickKnobRadius * 0.35f).coerceAtLeast(1f)
        val lx = ((stickKnob.x - stickAnchor.x) / maxDist).coerceIn(-1f, 1f)
        val ly = -((stickKnob.y - stickAnchor.y) / maxDist).coerceIn(-1f, 1f)
        activeXInputState = activeXInputState.copy(
            buttons = xinputMask,
            leftX = lx,
            leftY = ly
        )
        onStateChanged?.invoke(activeXInputState)
    }

    private fun emitCombinedInput(dx: Float, dy: Float) {
        val (xinputMask, keyFlags) = computeButtonMasks()
        activeKeyFlags = keyFlags
        val maxDist = (stickBaseRadius - stickKnobRadius * 0.35f).coerceAtLeast(1f)
        val lx = ((stickKnob.x - stickAnchor.x) / maxDist).coerceIn(-1f, 1f)
        val ly = -((stickKnob.y - stickAnchor.y) / maxDist).coerceIn(-1f, 1f)

        activeXInputState = activeXInputState.copy(
            buttons = xinputMask,
            leftX = lx,
            leftY = ly
        )
        if (dx != 0f || dy != 0f || keyFlags != 0) {
            onLookDelta?.invoke(dx, dy, keyFlags)
        }
        onStateChanged?.invoke(activeXInputState)
    }

    companion object {
        const val SPLIT_RATIO = 0.45f
        const val MIN_SENSITIVITY = 0.5f
        const val MAX_SENSITIVITY = 5.0f
        const val DEFAULT_SENSITIVITY = 1.6f
        const val MIN_ALPHA = 0.2f
        const val MAX_ALPHA = 1.0f
        const val DEFAULT_ALPHA = 0.85f
    }
}
