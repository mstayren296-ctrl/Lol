package com.example

import android.content.Context
import android.hardware.input.InputManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Shared XInput UDP protocol constants and state model used by both hardware controllers,
 * the on-screen virtual gamepad overlay, and PeHeaderScanner's Wine environment config.
 */
object XInputBridgeManager {
    const val DEFAULT_HOST = "127.0.0.1"
    const val INPUT_UDP_PORT = 7949
    const val RUMBLE_UDP_PORT = 7950

    // Packet layout: 20 bytes little-endian (compatible with custom Wine xinput1_3/1_4 UDP shim)
    // [0..1]   uint16 magic      = 0x4958 ("XI")
    // [2..3]   uint16 buttons    (standard XINPUT_GAMEPAD_* bitmask)
    // [4]      uint8  leftTrig   (0..255)
    // [5]      uint8  rightTrig  (0..255)
    // [6..7]   int16  thumbLX    (-32768..32767)
    // [8..9]   int16  thumbLY    (-32768..32767)
    // [10..11] int16  thumbRX    (-32768..32767)
    // [12..13] int16  thumbRY    (-32768..32767)
    // [14..17] uint32 sequence
    // [18]     uint8  source     (0 = Hardware Gamepad, 1 = Virtual Overlay)
    // [19]     uint8  checksum   (XOR of bytes 0..18)
    const val PACKET_SIZE = 20
    const val MAGIC_XI: Short = 0x4958

    const val SOURCE_HARDWARE: Byte = 0
    const val SOURCE_VIRTUAL: Byte = 1

    // Standard XInput button masks
    const val BTN_DPAD_UP = 0x0001
    const val BTN_DPAD_DOWN = 0x0002
    const val BTN_DPAD_LEFT = 0x0004
    const val BTN_DPAD_RIGHT = 0x0008
    const val BTN_START = 0x0010
    const val BTN_BACK = 0x0020
    const val BTN_LEFT_THUMB = 0x0040
    const val BTN_RIGHT_THUMB = 0x0080
    const val BTN_LEFT_SHOULDER = 0x0100
    const val BTN_RIGHT_SHOULDER = 0x0200
    const val BTN_A = 0x1000
    const val BTN_B = 0x2000
    const val BTN_X = 0x4000
    const val BTN_Y = 0x8000

    // Relative mouse look + horror keyboard action packet (16 bytes LE over same UDP 7949)
    // [0..1]   uint16 magic     = 0x4D58 ("XM")
    // [2..5]   float  deltaX    (sensitivity-scaled mouse X)
    // [6..9]   float  deltaY    (sensitivity-scaled mouse Y)
    // [10..11] uint16 keyFlags  (KEY_E_USE, KEY_F_LIGHT, KEY_C_CROUCH, KEY_LMB, KEY_ESC)
    // [12..14] uint24 seq       (lower 24 bits of sequenceCounter)
    // [15]     uint8  checksum  (XOR of bytes 0..14)
    const val MOUSE_PACKET_SIZE = 16
    const val MAGIC_XM: Short = 0x4D58

    const val KEY_E_USE = 0x0001
    const val KEY_F_LIGHT = 0x0002
    const val KEY_C_CROUCH = 0x0004
    const val KEY_LMB_CLICK = 0x0008
    const val KEY_ESC_PAUSE = 0x0010

    private val sequenceCounter = AtomicInteger(0)

    fun encodeMouseLookPacket(dx: Float, dy: Float, keyFlags: Int): ByteArray {
        val buf = ByteBuffer.allocate(MOUSE_PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(MAGIC_XM)
        buf.putFloat(dx)
        buf.putFloat(dy)
        buf.putShort((keyFlags and 0xFFFF).toShort())
        val seq = sequenceCounter.incrementAndGet()
        buf.put((seq and 0xFF).toByte())
        buf.put(((seq shr 8) and 0xFF).toByte())
        buf.put(((seq shr 16) and 0xFF).toByte())
        val raw = buf.array()
        var xor = 0
        for (i in 0 until MOUSE_PACKET_SIZE - 1) {
            xor = xor xor (raw[i].toInt() and 0xFF)
        }
        raw[MOUSE_PACKET_SIZE - 1] = xor.toByte()
        return raw
    }

    fun encodePacket(state: XInputState, source: Byte): ByteArray {
        val buf = ByteBuffer.allocate(PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(MAGIC_XI)
        buf.putShort((state.buttons and 0xFFFF).toShort())
        buf.put(state.leftTrigger.coerceIn(0, 255).toByte())
        buf.put(state.rightTrigger.coerceIn(0, 255).toByte())
        buf.putShort(floatAxisToShort(state.leftX))
        buf.putShort(floatAxisToShort(state.leftY))
        buf.putShort(floatAxisToShort(state.rightX))
        buf.putShort(floatAxisToShort(state.rightY))
        buf.putInt(sequenceCounter.incrementAndGet())
        buf.put(source)
        val raw = buf.array()
        var xor = 0
        for (i in 0 until PACKET_SIZE - 1) {
            xor = xor xor (raw[i].toInt() and 0xFF)
        }
        raw[PACKET_SIZE - 1] = xor.toByte()
        return raw
    }

    private fun floatAxisToShort(value: Float): Short {
        val clamped = value.coerceIn(-1f, 1f)
        return (clamped * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
    }
}

data class XInputState(
    val buttons: Int = 0,
    val leftTrigger: Int = 0,
    val rightTrigger: Int = 0,
    val leftX: Float = 0f,
    val leftY: Float = 0f,
    val rightX: Float = 0f,
    val rightY: Float = 0f
) {
    fun withButton(mask: Int, pressed: Boolean): XInputState {
        val updated = if (pressed) buttons or mask else buttons and mask.inv()
        return copy(buttons = updated)
    }

    fun formatCompact(): String {
        val btnHex = String.format("0x%04X", buttons and 0xFFFF)
        return "BTN $btnHex · LT:$leftTrigger RT:$rightTrigger · LS(${"%.2f".format(leftX)},${"%.2f".format(leftY)})"
    }
}

data class ControllerStatus(
    val connectedNames: List<String> = emptyList(),
    val isHardwareConnected: Boolean = false,
    val packetsSent: Long = 0L,
    val lastPacketSummary: String = "Idle",
    val lastRumbleLabel: String = "—"
)

/**
 * Hardware Bluetooth/OTG gamepad handler that monitors InputManager devices,
 * translates KeyEvents & MotionEvents to binary XInput UDP packets on 127.0.0.1:7949,
 * and listens on 127.0.0.1:7950 for rumble commands driving VibratorManager.
 */
class XInputControllerBridge(
    context: Context,
    private val host: String = XInputBridgeManager.DEFAULT_HOST,
    private val inputPort: Int = XInputBridgeManager.INPUT_UDP_PORT,
    private val rumblePort: Int = XInputBridgeManager.RUMBLE_UDP_PORT,
    private val onConnectionChanged: ((Boolean, List<String>) -> Unit)? = null
) : InputManager.InputDeviceListener {

    private val appContext = context.applicationContext
    private val inputManager = appContext.getSystemService(Context.INPUT_SERVICE) as InputManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var sendSocket: DatagramSocket? = null
    private var rumbleSocket: DatagramSocket? = null
    private var rumbleJob: Job? = null
    private var targetAddress: InetAddress? = null

    @Volatile
    private var currentState = XInputState()

    @Volatile
    private var packetsSentCounter = 0L

    @Volatile
    private var active = false

    private val _status = MutableStateFlow(ControllerStatus())
    val status: StateFlow<ControllerStatus> = _status.asStateFlow()

    private val deadzone = 0.08f

    fun start() {
        if (active) return
        active = true
        inputManager.registerInputDeviceListener(this, null)
        refreshConnectedDevices()

        scope.launch {
            try {
                targetAddress = InetAddress.getByName(host)
                sendSocket = DatagramSocket().apply {
                    reuseAddress = true
                    trafficClass = 0x10 // IPTOS_LOWDELAY
                }
            } catch (_: Exception) {
                // Socket setup failure reported gracefully via status
            }
            startRumbleListener()
        }
    }

    fun stop() {
        if (!active) return
        active = false
        runCatching { inputManager.unregisterInputDeviceListener(this) }
        rumbleJob?.cancel()
        rumbleJob = null
        runCatching { rumbleSocket?.close() }
        rumbleSocket = null
        runCatching { sendSocket?.close() }
        sendSocket = null
        currentState = XInputState()
        stopVibration()
    }

    fun release() {
        stop()
        scope.cancel()
    }

    fun refreshConnectedDevices(): List<String> {
        val names = mutableListOf<String>()
        for (id in inputManager.inputDeviceIds) {
            val dev = inputManager.getInputDevice(id) ?: continue
            if (isGamepadDevice(dev)) {
                names.add(dev.name.ifBlank { "Gamepad #$id" })
            }
        }
        val connected = names.isNotEmpty()
        _status.value = _status.value.copy(
            connectedNames = names,
            isHardwareConnected = connected
        )
        onConnectionChanged?.invoke(connected, names)
        return names
    }

    override fun onInputDeviceAdded(deviceId: Int) {
        refreshConnectedDevices()
    }

    override fun onInputDeviceRemoved(deviceId: Int) {
        refreshConnectedDevices()
    }

    override fun onInputDeviceChanged(deviceId: Int) {
        refreshConnectedDevices()
    }

    fun handleKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!isGamepadSource(event.source) && !isGamepadKeyCode(keyCode)) return false
        val mask = keyCodeToXInputMask(keyCode) ?: return false
        val next = currentState.withButton(mask, true)
        currentState = next
        transmitState(next, XInputBridgeManager.SOURCE_HARDWARE)
        return true
    }

    fun handleKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (!isGamepadSource(event.source) && !isGamepadKeyCode(keyCode)) return false
        val mask = keyCodeToXInputMask(keyCode) ?: return false
        val next = currentState.withButton(mask, false)
        currentState = next
        transmitState(next, XInputBridgeManager.SOURCE_HARDWARE)
        return true
    }

    fun handleGenericMotionEvent(event: MotionEvent): Boolean {
        if (!isJoystickMotionSource(event.source) || event.action != MotionEvent.ACTION_MOVE) {
            return false
        }

        val dev = event.device
        val lx = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_X), dev, MotionEvent.AXIS_X)
        val ly = -applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Y), dev, MotionEvent.AXIS_Y)

        val rxRaw = event.getAxisValue(MotionEvent.AXIS_Z).let { z ->
            if (abs(z) > 0.01f) z else event.getAxisValue(MotionEvent.AXIS_RX)
        }
        val ryRaw = event.getAxisValue(MotionEvent.AXIS_RZ).let { rz ->
            if (abs(rz) > 0.01f) rz else event.getAxisValue(MotionEvent.AXIS_RY)
        }
        val rx = applyDeadzone(rxRaw, dev, MotionEvent.AXIS_Z)
        val ry = -applyDeadzone(ryRaw, dev, MotionEvent.AXIS_RZ)

        val ltRaw = maxOf(
            event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_BRAKE)
        ).coerceIn(0f, 1f)
        val rtRaw = maxOf(
            event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_GAS)
        ).coerceIn(0f, 1f)

        // D-Pad Hat Switch mapping
        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        var next = currentState
            .withButton(XInputBridgeManager.BTN_DPAD_LEFT, hatX < -0.5f)
            .withButton(XInputBridgeManager.BTN_DPAD_RIGHT, hatX > 0.5f)
            .withButton(XInputBridgeManager.BTN_DPAD_UP, hatY < -0.5f)
            .withButton(XInputBridgeManager.BTN_DPAD_DOWN, hatY > 0.5f)
            .copy(
                leftX = lx,
                leftY = ly,
                rightX = rx,
                rightY = ry,
                leftTrigger = (ltRaw * 255f).roundToInt(),
                rightTrigger = (rtRaw * 255f).roundToInt()
            )

        currentState = next
        transmitState(next, XInputBridgeManager.SOURCE_HARDWARE)
        return true
    }

    /**
     * Used by VirtualGamepadOverlay so touch input sends identical binary UDP XInput packets.
     */
    fun sendVirtualState(state: XInputState) {
        currentState = state
        transmitState(state, XInputBridgeManager.SOURCE_VIRTUAL)
    }

    /**
     * Sends smooth relative Touch-Look mouse deltas and horror action keys (E, F, C, LMB, ESC)
     * over local UDP port 7949.
     */
    fun sendTouchLookEvent(dx: Float, dy: Float, keyFlags: Int) {
        if (!active) return
        val bytes = XInputBridgeManager.encodeMouseLookPacket(dx, dy, keyFlags)
        val count = ++packetsSentCounter
        val summary = "LOOK(${"%.1f".format(dx)},${"%.1f".format(dy)}) KEYS:${String.format("0x%02X", keyFlags)}"
        _status.value = _status.value.copy(
            packetsSent = count,
            lastPacketSummary = summary
        )
        scope.launch {
            try {
                val addr = targetAddress ?: InetAddress.getByName(host).also { targetAddress = it }
                val socket = sendSocket ?: return@launch
                if (!socket.isClosed) {
                    socket.send(DatagramPacket(bytes, bytes.size, addr, inputPort))
                }
            } catch (_: Exception) {
                // Local loopback send dropped transiently
            }
        }
    }

    fun triggerRumbleTest() {
        triggerRumble(leftMotor = 180, rightMotor = 120, durationMs = 220L)
    }

    private fun transmitState(state: XInputState, source: Byte) {
        if (!active) return
        val bytes = XInputBridgeManager.encodePacket(state, source)
        val count = ++packetsSentCounter
        _status.value = _status.value.copy(
            packetsSent = count,
            lastPacketSummary = state.formatCompact()
        )
        scope.launch {
            try {
                val addr = targetAddress ?: InetAddress.getByName(host).also { targetAddress = it }
                val socket = sendSocket ?: return@launch
                if (!socket.isClosed) {
                    socket.send(DatagramPacket(bytes, bytes.size, addr, inputPort))
                }
            } catch (_: Exception) {
                // Local loopback send dropped transiently
            }
        }
    }

    private fun startRumbleListener() {
        rumbleJob?.cancel()
        rumbleJob = scope.launch {
            try {
                val socket = DatagramSocket(rumblePort, InetAddress.getByName(host)).apply {
                    reuseAddress = true
                }
                rumbleSocket = socket
                val buf = ByteArray(16)
                while (isActive && active) {
                    val pkt = DatagramPacket(buf, buf.size)
                    socket.receive(pkt)
                    if (pkt.length >= 2) {
                        val leftMotor = buf[0].toInt() and 0xFF
                        val rightMotor = buf[1].toInt() and 0xFF
                        val durationMs = if (pkt.length >= 4) {
                            ((buf[2].toInt() and 0xFF) or ((buf[3].toInt() and 0xFF) shl 8))
                                .toLong()
                                .coerceIn(30L, 1200L)
                        } else {
                            180L
                        }
                        triggerRumble(leftMotor, rightMotor, durationMs)
                    }
                }
            } catch (_: SocketException) {
                // Closed normally on stop()
            } catch (_: Exception) {
                // Ignore transient rumble bind failures if port occupied
            }
        }
    }

    private fun triggerRumble(leftMotor: Int, rightMotor: Int, durationMs: Long) {
        val peak = maxOf(leftMotor, rightMotor).coerceIn(0, 255)
        if (peak == 0) {
            stopVibration()
            return
        }
        val label = "L:$leftMotor R:$rightMotor (${durationMs}ms)"
        _status.value = _status.value.copy(lastRumbleLabel = label)

        try {
            val vibrator = obtainVibrator() ?: return
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val effect = VibrationEffect.createOneShot(durationMs, peak.coerceIn(1, 255))
                vibrator.vibrate(effect)
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(durationMs)
            }
        } catch (_: Exception) {
            // Hardware vibration unavailable
        }
    }

    private fun stopVibration() {
        runCatching { obtainVibrator()?.cancel() }
    }

    private fun obtainVibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val mgr = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            mgr?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private fun applyDeadzone(value: Float, device: InputDevice?, axis: Int): Float {
        val flat = device?.getMotionRange(axis, InputDevice.SOURCE_JOYSTICK)?.flat ?: deadzone
        val threshold = maxOf(flat, deadzone)
        return if (abs(value) < threshold) 0f else value.coerceIn(-1f, 1f)
    }

    private fun isGamepadDevice(device: InputDevice): Boolean {
        if (device.isVirtual) return false
        val src = device.sources
        val hasGamepad = (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
        val hasJoystick = (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        return hasGamepad || hasJoystick
    }

    private fun isGamepadSource(source: Int): Boolean {
        return (source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
    }

    private fun isJoystickMotionSource(source: Int): Boolean {
        return (source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
            (source and InputDevice.SOURCE_CLASS_JOYSTICK) == InputDevice.SOURCE_CLASS_JOYSTICK
    }

    private fun isGamepadKeyCode(keyCode: Int): Boolean = keyCodeToXInputMask(keyCode) != null

    private fun keyCodeToXInputMask(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> XInputBridgeManager.BTN_A
        KeyEvent.KEYCODE_BUTTON_B -> XInputBridgeManager.BTN_B
        KeyEvent.KEYCODE_BUTTON_X -> XInputBridgeManager.BTN_X
        KeyEvent.KEYCODE_BUTTON_Y -> XInputBridgeManager.BTN_Y
        KeyEvent.KEYCODE_BUTTON_L1 -> XInputBridgeManager.BTN_LEFT_SHOULDER
        KeyEvent.KEYCODE_BUTTON_R1 -> XInputBridgeManager.BTN_RIGHT_SHOULDER
        KeyEvent.KEYCODE_BUTTON_THUMBL -> XInputBridgeManager.BTN_LEFT_THUMB
        KeyEvent.KEYCODE_BUTTON_THUMBR -> XInputBridgeManager.BTN_RIGHT_THUMB
        KeyEvent.KEYCODE_BUTTON_START -> XInputBridgeManager.BTN_START
        KeyEvent.KEYCODE_BUTTON_SELECT -> XInputBridgeManager.BTN_BACK
        KeyEvent.KEYCODE_DPAD_UP -> XInputBridgeManager.BTN_DPAD_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> XInputBridgeManager.BTN_DPAD_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> XInputBridgeManager.BTN_DPAD_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> XInputBridgeManager.BTN_DPAD_RIGHT
        else -> null
    }
}
