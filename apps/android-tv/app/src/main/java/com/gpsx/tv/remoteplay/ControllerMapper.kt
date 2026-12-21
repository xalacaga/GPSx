// SPDX-License-Identifier: AGPL-3.0-only

package com.gpsx.tv.remoteplay

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.metallic.chiaki.lib.ControllerState
import kotlin.math.roundToInt

internal object Ps5ButtonMask {
    const val CROSS = 1 shl 0
    const val CIRCLE = 1 shl 1
    const val SQUARE = 1 shl 2
    const val TRIANGLE = 1 shl 3
    const val DPAD_UP = 1 shl 4
    const val DPAD_DOWN = 1 shl 5
    const val DPAD_LEFT = 1 shl 6
    const val DPAD_RIGHT = 1 shl 7
    const val L1 = 1 shl 8
    const val R1 = 1 shl 9
    const val L3 = 1 shl 10
    const val R3 = 1 shl 11
    const val CREATE = 1 shl 12
    const val OPTIONS = 1 shl 13
    const val PLAYSTATION = 1 shl 14
    const val TOUCHPAD = 1 shl 15
}

/** Maps Android's standard gamepad layout to the PS5 controller model used by the core. */
internal fun androidKeyToPs5Button(vendorId: Int, keyCode: Int, swapView: Boolean = false): Int? =
    when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> Ps5ButtonMask.CROSS
        KeyEvent.KEYCODE_BUTTON_B -> Ps5ButtonMask.CIRCLE
        KeyEvent.KEYCODE_BUTTON_X -> Ps5ButtonMask.SQUARE
        KeyEvent.KEYCODE_BUTTON_Y -> Ps5ButtonMask.TRIANGLE
        KeyEvent.KEYCODE_DPAD_UP -> Ps5ButtonMask.DPAD_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> Ps5ButtonMask.DPAD_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> Ps5ButtonMask.DPAD_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> Ps5ButtonMask.DPAD_RIGHT
        KeyEvent.KEYCODE_BUTTON_L1 -> Ps5ButtonMask.L1
        KeyEvent.KEYCODE_BUTTON_R1 -> Ps5ButtonMask.R1
        KeyEvent.KEYCODE_BUTTON_THUMBL -> Ps5ButtonMask.L3
        KeyEvent.KEYCODE_BUTTON_THUMBR -> Ps5ButtonMask.R3
        KeyEvent.KEYCODE_BUTTON_SELECT -> if (vendorId == 0x045e && swapView) Ps5ButtonMask.TOUCHPAD else Ps5ButtonMask.CREATE
        KeyEvent.KEYCODE_BUTTON_START -> Ps5ButtonMask.OPTIONS
        KeyEvent.KEYCODE_BUTTON_MODE -> Ps5ButtonMask.PLAYSTATION
        KeyEvent.KEYCODE_MEDIA_RECORD ->
            if (vendorId != 0x045e) null else if (swapView) Ps5ButtonMask.CREATE else Ps5ButtonMask.TOUCHPAD
        // AOSP's DualSense fallback key layout exposes the touchpad click as BUTTON_1.
        KeyEvent.KEYCODE_BUTTON_1 -> if (vendorId == SONY_VENDOR_ID) Ps5ButtonMask.TOUCHPAD else null
        else -> null
    }

private const val SONY_VENDOR_ID = 0x054c

/** Trigger buttons in the raw HID layout; the analog trigger axes own L2/R2, so these are consumed only. */
internal const val SONY_HID_TRIGGER_KEY = 0

/**
 * Raw HID button order of DualSense and DualShock 4 when no Sony kernel driver is bound
 * (hid-generic on Android 11 kernels): HID button n arrives as Linux scan code BTN_GAMEPAD + n - 1,
 * so Generic.kl turns Square into BUTTON_A and Cross into BUTTON_B. Mapping the scan code restores
 * the physical PS5 layout whatever key layout file the TV ships.
 */
internal fun sonyHidScanCodeToPs5Button(scanCode: Int): Int? =
    when (scanCode) {
        0x130 -> Ps5ButtonMask.SQUARE
        0x131 -> Ps5ButtonMask.CROSS
        0x132 -> Ps5ButtonMask.CIRCLE
        0x133 -> Ps5ButtonMask.TRIANGLE
        0x134 -> Ps5ButtonMask.L1
        0x135 -> Ps5ButtonMask.R1
        0x136, 0x137 -> SONY_HID_TRIGGER_KEY
        0x138 -> Ps5ButtonMask.CREATE
        0x139 -> Ps5ButtonMask.OPTIONS
        0x13a -> Ps5ButtonMask.L3
        0x13b -> Ps5ButtonMask.R3
        0x13c -> Ps5ButtonMask.PLAYSTATION
        0x13d -> Ps5ButtonMask.TOUCHPAD
        else -> null
    }

/**
 * INFERENCE: a Sony pad whose key layout yields BUTTON_C and BUTTON_Z is the raw HID layout read
 * through Generic.kl; Sony kernel drivers never report those two buttons, and the AOSP DualSense
 * fallback layout maps them to face buttons instead.
 */
internal fun InputDevice.usesSonyRawHidLayout(): Boolean =
    vendorId == SONY_VENDOR_ID &&
        hasKeys(KeyEvent.KEYCODE_BUTTON_C, KeyEvent.KEYCODE_BUTTON_Z).all { it }

private const val PAD_LOG_TAG = "GPSxPad"

private val BUTTON_NAMES =
    listOf(
        Ps5ButtonMask.CROSS to "CROSS", Ps5ButtonMask.CIRCLE to "CIRCLE", Ps5ButtonMask.SQUARE to "SQUARE", Ps5ButtonMask.TRIANGLE to "TRIANGLE",
        Ps5ButtonMask.DPAD_UP to "UP", Ps5ButtonMask.DPAD_DOWN to "DOWN", Ps5ButtonMask.DPAD_LEFT to "LEFT", Ps5ButtonMask.DPAD_RIGHT to "RIGHT",
        Ps5ButtonMask.L1 to "L1", Ps5ButtonMask.R1 to "R1", Ps5ButtonMask.L3 to "L3", Ps5ButtonMask.R3 to "R3",
        Ps5ButtonMask.CREATE to "CREATE", Ps5ButtonMask.OPTIONS to "OPTIONS", Ps5ButtonMask.PLAYSTATION to "PS", Ps5ButtonMask.TOUCHPAD to "TOUCHPAD",
    )

/** Held PlayStation buttons as "CROSS+L1", or "none". */
internal fun buttonNames(buttons: Int): String =
    BUTTON_NAMES.filter { buttons and it.first != 0 }.joinToString("+") { it.second }.ifEmpty { "none" }

/** L1 + R1 + Options held together (owner's choice of three buttons), reserved to leave the stream. */
internal const val QUIT_CHORD = Ps5ButtonMask.L1 or Ps5ButtonMask.R1 or Ps5ButtonMask.OPTIONS
internal const val QUIT_CHORD_HOLD_MILLIS = 1_000L

/**
 * Tracks the quit chord across pads. [update] returns true when the chord has just been completed
 * on some pad (the caller starts the hold timer) and false otherwise; [held] tells whether the chord
 * is still complete when the timer fires.
 */
internal class QuitChord {
    private val complete = mutableSetOf<Int>()

    fun update(deviceId: Int, buttons: Int): Boolean {
        val isComplete = buttons and QUIT_CHORD == QUIT_CHORD
        return if (isComplete) complete.add(deviceId) else { complete.remove(deviceId); false }
    }

    fun held(): Boolean = complete.isNotEmpty()

    fun isHeld(deviceId: Int): Boolean = deviceId in complete

    fun reset() = complete.clear()
}

private data class PlatformControllerState(
    var buttons: Int = 0,
    var xboxTouch: Boolean = false,
    var hat: Int = 0,
    var digitalL2: Boolean = false,
    var digitalR2: Boolean = false,
    var l2: Int = 0,
    var r2: Int = 0,
    var leftX: Int = 0,
    var leftY: Int = 0,
    var rightX: Int = 0,
    var rightY: Int = 0,
)

/**
 * Android capture feeding the portable Rust `gpsx-input` merge/edge state machine. Holding
 * [QUIT_CHORD] for [QUIT_CHORD_HOLD_MILLIS] calls [onQuitChord] on the main thread, so a stream can
 * be left with the pad alone; while the chord is complete its buttons are released towards the game.
 */
class ControllerMapper(
    private val sink: (ControllerState) -> Unit,
    private val onQuitChord: () -> Unit = {},
    private val deadZone: (Int) -> Int = { 0 },
    private val onSubmitted: (Int, Long) -> Unit = { _, _ -> },
    private val viewAsTouch: () -> Boolean = { false },
    private val remap: (Int, Int) -> Int = { _, mask -> mask },
    private val openMenu: () -> Unit = {},
) {
    private val touch = PadContacts()
    private val controllers = mutableMapOf<Int, PlatformControllerState>()
    private val rawHidLayout = mutableMapOf<Int, Boolean>()
    private val bridge = GpsxInputBridge()
    private val quitChord = QuitChord()
    private val main = Handler(Looper.getMainLooper())
    private val quitIfStillHeld = Runnable {
        if (quitChord.held()) {
            quitChord.reset()
            onQuitChord()
        }
    }

    /**
     * Forgets every held button and stick. Called when a stream starts or ends: buttons released
     * outside a stream (the L1+R1+Options chord that ended the previous one) never reach this
     * mapper, and would otherwise still count as held. FACT (GP520 live log, 0.2.22): a stale
     * L1+R1+OPTIONS made the next stream quit one second after the first pad movement.
     */
    fun reset() {
        touch.clear()
        controllers.clear()
        rawHidLayout.clear()
        quitChord.reset()
        main.removeCallbacks(quitIfStillHeld)
        bridge.reset()
    }

    fun key(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
        val state = controllers.getOrPut(event.deviceId, ::PlatformControllerState)
        val pressed = event.action == KeyEvent.ACTION_DOWN
        val rawHid = isRawHid(event.device)
        if (rawHid) {
            val mask = sonyHidScanCodeToPs5Button(event.scanCode)
            if (mask == null) {
                if (pressed && !isDpadKey(event.keyCode)) logPad("unmapped raw HID button code ${event.keyCode} scan 0x${event.scanCode.toString(16)}")
                return isDpadKey(event.keyCode)
            }
            if (mask == SONY_HID_TRIGGER_KEY) return true
            state.buttons = updateButton(state.buttons, remap(event.deviceId, mask), pressed)
            logButtons(event, rawHid, state)
            emit(event.deviceId, event.eventTime * 1_000_000L, state)
            return true
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_L2 -> state.digitalL2 = pressed
            KeyEvent.KEYCODE_BUTTON_R2 -> state.digitalR2 = pressed
            else -> {
                val vendor = event.device?.vendorId ?: 0
                val mask = androidKeyToPs5Button(vendor, event.keyCode, viewAsTouch())
                if (vendor == 0x045e && mask == Ps5ButtonMask.TOUCHPAD) state.xboxTouch = pressed
                if (mask == null) {
                    if (pressed && KeyEvent.isGamepadButton(event.keyCode)) logPad("unmapped button code ${event.keyCode} scan 0x${event.scanCode.toString(16)}")
                    return false
                }
                state.buttons = updateButton(state.buttons, remap(event.deviceId, mask), pressed)
            }
        }
        logButtons(event, rawHid, state)
        emit(event.deviceId, event.eventTime * 1_000_000L, state)
        return true
    }

    /** One line per button change for on-device checks through the live log; stick motion is not logged. */
    private fun logButtons(event: KeyEvent, rawHid: Boolean, state: PlatformControllerState) {
        if (event.repeatCount > 0) return
        val action = if (event.action == KeyEvent.ACTION_DOWN) "down" else "up"
        logPad(
            // Worded without "key": the live log drops any line containing it (secret filter).
            "code ${event.keyCode} scan 0x${event.scanCode.toString(16)} $action " +
                "(${if (rawHid) "raw HID" else "Android layout"}) -> ${buttonNames(state.buttons)} l2=${state.l2} r2=${state.r2}",
        )
    }

    private fun logPad(message: String) {
        runCatching { Log.i(PAD_LOG_TAG, message) }
    }

    fun touchpad(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_TOUCHPAD) || event.device?.vendorId != SONY_VENDOR_ID) return false
        val device = event.device ?: return false
        val x = device.getMotionRange(MotionEvent.AXIS_X, event.source) ?: return false
        val y = device.getMotionRange(MotionEvent.AXIS_Y, event.source) ?: return false
        if (x.range <= 0f || y.range <= 0f) return false
        val action = event.actionMasked
        if (action !in TOUCH_ACTIONS) return false
        touch.clear(event.deviceId)
        if (action != MotionEvent.ACTION_CANCEL && action != MotionEvent.ACTION_UP) {
            for (i in 0 until event.pointerCount) {
                if (action == MotionEvent.ACTION_POINTER_UP && i == event.actionIndex) continue
                touch.add(event.deviceId, event.getPointerId(i), (event.getX(i) - x.min) / x.range, (event.getY(i) - y.min) / y.range)
            }
        }
        emit(event.deviceId, event.eventTime * 1_000_000L, controllers.getOrPut(event.deviceId, ::PlatformControllerState))
        return true
    }

    fun motion(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_MOVE || event.source and InputDevice.SOURCE_JOYSTICK == 0) return false
        val state = controllers.getOrPut(event.deviceId, ::PlatformControllerState)
        val zone = deadZone(event.deviceId)
        val raw = isRawHid(event.device)
        event.forEachPadSample(raw, zone) { time, x, y, rx, ry, l2, r2, hat ->
            if (time != event.eventTime && state.hat == hat &&
                (state.l2 == 0) == (l2 == 0) && (state.r2 == 0) == (r2 == 0)
            ) return@forEachPadSample
            state.leftX = x
            state.leftY = y
            state.rightX = rx
            state.rightY = ry
            state.l2 = l2
            state.r2 = r2
            state.hat = hat
            emit(event.deviceId, time * 1_000_000L, state)
        }
        return true
    }

    private fun updateButton(buttons: Int, mask: Int, down: Boolean) = if (down) buttons or mask else buttons and mask.inv()

    private fun emit(deviceId: Int, eventTimeNs: Long, state: PlatformControllerState) {
        val menuChord = Ps5ButtonMask.CREATE or Ps5ButtonMask.OPTIONS
        if (state.buttons and menuChord == menuChord) {
            openMenu()
            return
        }
        if (quitChord.update(deviceId, state.buttons)) {
            main.removeCallbacks(quitIfStillHeld)
            main.postDelayed(quitIfStillHeld, QUIT_CHORD_HOLD_MILLIS)
        }
        val buttons = if (quitChord.isHeld(deviceId)) state.buttons and QUIT_CHORD.inv() else state.buttons
        bridge.normalize(
            deviceId,
            buttons or state.hat,
            triggerValue(state.l2, state.digitalL2),
            triggerValue(state.r2, state.digitalR2),
            state.leftX,
            state.leftY,
            if (state.xboxTouch) 0 else state.rightX,
            if (state.xboxTouch) 0 else state.rightY,
            eventTimeNs,
        )?.let {
            if (state.xboxTouch) touch.virtual(deviceId, state.rightX, state.rightY) else touch.clearVirtual(deviceId)
            touch.applyTo(it)
            sink(it)
            onSubmitted(deviceId, eventTimeNs / 1_000_000L)
        }
    }

    // Android assigns a new device ID when a pad reconnects, so the cached layout never goes stale.
    private fun isRawHid(device: InputDevice?): Boolean =
        device != null && rawHidLayout.getOrPut(device.id) { device.usesSonyRawHidLayout() }

    // D-pad keys of a raw HID pad are synthesised from the HAT axis; consume them so focus never moves.
    private fun isDpadKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT

    fun disconnect(deviceId: Int) {
        touch.clear(deviceId)
        rawHidLayout.remove(deviceId)
        if (controllers.remove(deviceId) != null) {
            quitChord.update(deviceId, 0)
            bridge.remove(deviceId, android.os.SystemClock.uptimeMillis() * 1_000_000L)?.let { touch.applyTo(it); sink(it) }
        }
    }
}

internal fun triggerValue(analog: Int, digital: Boolean): Int =
    if (analog == 0 && digital) 255 else analog

/** Z/RZ are the standard right stick. Some Android drivers expose RX/RY instead. */
internal fun useRotationAxes(rawSony: Boolean, hasZPair: Boolean, hasRotationPair: Boolean) =
    !rawSony && !hasZPair && hasRotationPair

private fun MotionEvent.padAxis(id: Int, pos: Int): Float =
    (if (pos == historySize) getAxisValue(id) else getHistoricalAxisValue(id, pos)).coerceIn(-1f, 1f)

private fun MotionEvent.pressure(id: Int, pos: Int): Float {
    val value = if (pos == historySize) getAxisValue(id) else getHistoricalAxisValue(id, pos)
    val range = device?.getMotionRange(id, source)
    return if (range == null || range.range <= 0f) value else (value - range.min) / range.range
}

private fun Float.asStick(zone: Int) = (calibratedAxis(this, zone) * Short.MAX_VALUE).roundToInt()
private fun Float.asTrigger() = (coerceIn(0f, 1f) * 255).roundToInt()

/** Shared Android capture for the streaming and retro adapters. Replay oldest first. */
internal inline fun MotionEvent.forEachPadSample(
    raw: Boolean,
    zone: Int,
    emit: (Long, Int, Int, Int, Int, Int, Int, Int) -> Unit,
) {
    val pad = device
    val rotate = useRotationAxes(
        raw,
        pad?.getMotionRange(MotionEvent.AXIS_Z, source) != null && pad.getMotionRange(MotionEvent.AXIS_RZ, source) != null,
        pad?.getMotionRange(MotionEvent.AXIS_RX, source) != null && pad.getMotionRange(MotionEvent.AXIS_RY, source) != null,
    )
    for (pos in 0..historySize) {
        val x = padAxis(MotionEvent.AXIS_HAT_X, pos)
        val y = padAxis(MotionEvent.AXIS_HAT_Y, pos)
        var hat = 0
        if (x < -0.5f) hat = hat or Ps5ButtonMask.DPAD_LEFT
        if (x > 0.5f) hat = hat or Ps5ButtonMask.DPAD_RIGHT
        if (y < -0.5f) hat = hat or Ps5ButtonMask.DPAD_UP
        if (y > 0.5f) hat = hat or Ps5ButtonMask.DPAD_DOWN
        val left = if (raw) pressure(MotionEvent.AXIS_RX, pos) else
            maxOf(pressure(MotionEvent.AXIS_LTRIGGER, pos), pressure(MotionEvent.AXIS_BRAKE, pos))
        val right = if (raw) pressure(MotionEvent.AXIS_RY, pos) else
            maxOf(pressure(MotionEvent.AXIS_RTRIGGER, pos), pressure(MotionEvent.AXIS_GAS, pos))
        emit(
            if (pos == historySize) eventTime else getHistoricalEventTime(pos),
            padAxis(MotionEvent.AXIS_X, pos).asStick(zone), padAxis(MotionEvent.AXIS_Y, pos).asStick(zone),
            padAxis(if (rotate) MotionEvent.AXIS_RX else MotionEvent.AXIS_Z, pos).asStick(zone),
            padAxis(if (rotate) MotionEvent.AXIS_RY else MotionEvent.AXIS_RZ, pos).asStick(zone),
            left.asTrigger(), right.asTrigger(), hat,
        )
    }
}

internal fun calibratedAxis(value: Float, percent: Int): Float {
    val threshold = percent.coerceIn(0, 25) * 0.01f
    val magnitude = kotlin.math.abs(value).coerceAtMost(1f)
    if (magnitude <= threshold) return 0f
    return kotlin.math.sign(value) * ((magnitude - threshold) / (1f - threshold))
}

private val TOUCH_ACTIONS = setOf(
    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE,
    MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL,
)

/** One physical touch surface at a time, two contacts, in PS5 coordinates. */
internal class PadContacts {
    private var owner: Int? = null
    private var virtualOwner: Int? = null
    private var nextId = 32
    private var virtualId = 32

    fun clearVirtual(id: Int) {
        if (virtualOwner == id) clear(id)
    }

    fun virtual(device: Int, x: Int, y: Int) {
        if (owner != null && owner != device) return
        if (virtualOwner != device) {
            virtualId = nextId
            nextId = if (nextId == 126) 32 else nextId + 1
        }
        virtualOwner = device
        contacts.clear()
        add(device, virtualId, (1f + x / 32767f) / 2f, (1f + y / 32767f) / 2f)
    }
    private val contacts = ArrayList<com.metallic.chiaki.lib.ControllerTouch>(2)

    fun clear(id: Int? = null) {
        if (id == null || id == owner) {
            contacts.clear()
            owner = null
            virtualOwner = null
        }
    }

    fun add(device: Int, pointer: Int, x: Float, y: Float) {
        if ((owner != null && owner != device) || contacts.size == 2) return
        owner = device
        contacts += com.metallic.chiaki.lib.ControllerTouch(
            (x.coerceIn(0f, 1f) * 1919).roundToInt().toUShort(),
            (y.coerceIn(0f, 1f) * 1079).roundToInt().toUShort(),
            pointer.toByte(),
        )
    }

    fun applyTo(state: ControllerState) {
        contacts.forEachIndexed { index, contact -> state.touches[index] = contact.copy() }
    }
}
