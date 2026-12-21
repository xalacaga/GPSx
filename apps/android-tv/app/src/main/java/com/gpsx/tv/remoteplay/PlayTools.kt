// SPDX-License-Identifier: AGPL-3.0-only
package com.gpsx.tv.remoteplay

import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs
import kotlin.math.max

internal data class PadReading(
    val buttons: Int = 0, val hat: Int = 0,
    val lx: Int = 0, val ly: Int = 0, val rx: Int = 0, val ry: Int = 0,
    val left: Int = 0, val right: Int = 0,
    val digitalLeft: Boolean = false, val digitalRight: Boolean = false,
)

internal class DriftWindow {
    private var peak = 0
    private var first = -1L
    private var last = -1L
    private var count = 0
    fun observe(time: Long, x: Int, y: Int, rx: Int, ry: Int) {
        if (time <= last) return
        if (first < 0) first = time
        last = time
        count++
        peak = max(peak, maxOf(abs(x), abs(y), abs(rx), abs(ry)))
    }

    // Reject deliberate stick movement. One percentage point of margin.
    fun suggestion(): Int? =
        if (count < 5 || last - first < 500 || peak > 6553) null else (peak * 100 + 32766) / 32767 + 1
}

/** Main-thread state. Testing a pad never sends input to a session. */
internal class PlayTools {
    var menu by mutableStateOf(false)
    var testing by mutableStateOf<ConnectedGameController?>(null)
        private set
    var reading by mutableStateOf(PadReading())
        private set
    var drift: DriftWindow? = null
    var onOpen: () -> Unit = {}

    fun toggleMenu() {
        if (!menu) onOpen()
        menu = !menu
    }

    fun inspect(pad: ConnectedGameController?) {
        testing = pad
        reading = PadReading()
        drift = null
    }

    fun inspectKey(event: KeyEvent): Boolean {
        if (testing?.deviceId != event.deviceId || event.keyCode == KeyEvent.KEYCODE_BACK) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        val raw = event.device?.usesSonyRawHidLayout() == true
        val mask = if (raw) sonyHidScanCodeToPs5Button(event.scanCode)
            else androidKeyToPs5Button(testing?.vendorId ?: 0, event.keyCode)
        reading = when {
            !raw && event.keyCode == KeyEvent.KEYCODE_BUTTON_L2 -> reading.copy(digitalLeft = down)
            !raw && event.keyCode == KeyEvent.KEYCODE_BUTTON_R2 -> reading.copy(digitalRight = down)
            mask != null -> reading.copy(buttons = if (down) reading.buttons or mask else reading.buttons and mask.inv())
            else -> reading
        }
        return true
    }

    fun inspectMotion(event: MotionEvent): Boolean {
        if (testing?.deviceId != event.deviceId || event.action != MotionEvent.ACTION_MOVE) return false
        event.forEachPadSample(event.device?.usesSonyRawHidLayout() == true, 0) { time, x, y, rx, ry, l, r, hat ->
            drift?.observe(time, x, y, rx, ry)
            if (time == event.eventTime) reading = reading.copy(hat = hat, lx = x, ly = y, rx = rx, ry = ry, left = l, right = r)
        }
        return true
    }
}
