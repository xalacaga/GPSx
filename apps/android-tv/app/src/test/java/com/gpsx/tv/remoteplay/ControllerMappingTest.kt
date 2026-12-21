// SPDX-License-Identifier: AGPL-3.0-only

package com.gpsx.tv.remoteplay

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Locks the pad mapping shared by PS5 Remote Play and cloud streams (both send the same
 * controller state). The mask bit order must stay the gpsx-input `Button` order
 * (crates/gpsx-input/src/lib.rs), which GpsxInputBridge maps name by name to the engine's bits.
 */
class ControllerMappingTest {
    private val sony = 0x054c

    @Test
    fun `mask bits follow the gpsx-input button order`() {
        val order =
            listOf(
                Ps5ButtonMask.CROSS, Ps5ButtonMask.CIRCLE, Ps5ButtonMask.SQUARE, Ps5ButtonMask.TRIANGLE,
                Ps5ButtonMask.DPAD_UP, Ps5ButtonMask.DPAD_DOWN, Ps5ButtonMask.DPAD_LEFT, Ps5ButtonMask.DPAD_RIGHT,
                Ps5ButtonMask.L1, Ps5ButtonMask.R1, Ps5ButtonMask.L3, Ps5ButtonMask.R3,
                Ps5ButtonMask.CREATE, Ps5ButtonMask.OPTIONS, Ps5ButtonMask.PLAYSTATION, Ps5ButtonMask.TOUCHPAD,
            )
        order.forEachIndexed { bit, mask -> assertEquals("bit $bit", 1 shl bit, mask) }
    }

    @Test
    fun `android standard gamepad keys land on the matching PlayStation buttons`() {
        val expected =
            mapOf(
                KeyEvent.KEYCODE_BUTTON_A to Ps5ButtonMask.CROSS,
                KeyEvent.KEYCODE_BUTTON_B to Ps5ButtonMask.CIRCLE,
                KeyEvent.KEYCODE_BUTTON_X to Ps5ButtonMask.SQUARE,
                KeyEvent.KEYCODE_BUTTON_Y to Ps5ButtonMask.TRIANGLE,
                KeyEvent.KEYCODE_DPAD_UP to Ps5ButtonMask.DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN to Ps5ButtonMask.DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT to Ps5ButtonMask.DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT to Ps5ButtonMask.DPAD_RIGHT,
                KeyEvent.KEYCODE_BUTTON_L1 to Ps5ButtonMask.L1,
                KeyEvent.KEYCODE_BUTTON_R1 to Ps5ButtonMask.R1,
                KeyEvent.KEYCODE_BUTTON_THUMBL to Ps5ButtonMask.L3,
                KeyEvent.KEYCODE_BUTTON_THUMBR to Ps5ButtonMask.R3,
                KeyEvent.KEYCODE_BUTTON_SELECT to Ps5ButtonMask.CREATE,
                KeyEvent.KEYCODE_BUTTON_START to Ps5ButtonMask.OPTIONS,
                KeyEvent.KEYCODE_BUTTON_MODE to Ps5ButtonMask.PLAYSTATION,
            )
        expected.forEach { (key, mask) -> assertEquals("keycode $key", mask, androidKeyToPs5Button(sony, key)) }
        assertEquals(Ps5ButtonMask.TOUCHPAD, androidKeyToPs5Button(sony, KeyEvent.KEYCODE_BUTTON_1))
        assertNull(androidKeyToPs5Button(0x045e, KeyEvent.KEYCODE_BUTTON_1))
    }

    @Test
    fun `logged button names read in PlayStation terms`() {
        assertEquals("none", buttonNames(0))
        assertEquals("CROSS+L1", buttonNames(Ps5ButtonMask.CROSS or Ps5ButtonMask.L1))
        assertEquals("CREATE+OPTIONS+PS+TOUCHPAD", buttonNames(Ps5ButtonMask.CREATE or Ps5ButtonMask.OPTIONS or Ps5ButtonMask.PLAYSTATION or Ps5ButtonMask.TOUCHPAD))
    }

    @Test
    fun `raw HID DualSense buttons follow the physical layout`() {
        val expected =
            mapOf(
                0x130 to Ps5ButtonMask.SQUARE, 0x131 to Ps5ButtonMask.CROSS, 0x132 to Ps5ButtonMask.CIRCLE, 0x133 to Ps5ButtonMask.TRIANGLE,
                0x134 to Ps5ButtonMask.L1, 0x135 to Ps5ButtonMask.R1, 0x136 to SONY_HID_TRIGGER_KEY, 0x137 to SONY_HID_TRIGGER_KEY,
                0x138 to Ps5ButtonMask.CREATE, 0x139 to Ps5ButtonMask.OPTIONS, 0x13a to Ps5ButtonMask.L3, 0x13b to Ps5ButtonMask.R3,
                0x13c to Ps5ButtonMask.PLAYSTATION, 0x13d to Ps5ButtonMask.TOUCHPAD,
            )
        expected.forEach { (scan, mask) -> assertEquals("scan ${scan.toString(16)}", mask, sonyHidScanCodeToPs5Button(scan)) }
        assertNull(sonyHidScanCodeToPs5Button(0x13e))
    }

    @Test fun xboxAndSonyStandardLayouts() {
        val xbox = 0x045e
        val keys = listOf(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_X,
            KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_START,
            KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1,
            KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBR)
        keys.forEach { assertEquals(androidKeyToPs5Button(sony, it), androidKeyToPs5Button(xbox, it)) }
        assertEquals(Ps5ButtonMask.TOUCHPAD, androidKeyToPs5Button(xbox, KeyEvent.KEYCODE_MEDIA_RECORD))
        assertEquals(Ps5ButtonMask.TOUCHPAD, androidKeyToPs5Button(xbox, KeyEvent.KEYCODE_BUTTON_SELECT, true))
        assertEquals(Ps5ButtonMask.CREATE, androidKeyToPs5Button(xbox, KeyEvent.KEYCODE_MEDIA_RECORD, true))
        assertEquals(Ps5ButtonMask.CREATE, androidKeyToPs5Button(sony, KeyEvent.KEYCODE_BUTTON_SELECT, true))
        assertEquals(true, useRotationAxes(false, false, true))
        assertEquals(false, useRotationAxes(true, false, true))
        assertEquals(false, useRotationAxes(false, true, true))
        assertEquals(255, triggerValue(0, true))
        assertEquals(71, triggerValue(71, true))
        assertEquals(0, triggerValue(0, false))
    }

    @Test fun dualSenseContactsStayBoundedAndIndependent() {
        val surface = PadContacts()
        surface.add(10, 3, -1f, 2f)
        surface.add(12, 4, 0f, 0f)
        surface.add(10, 5, 1f, 0f)
        surface.add(10, 6, 0f, 0f)
        surface.clear(12)
        val state = com.metallic.chiaki.lib.ControllerState()
        surface.applyTo(state)
        assertEquals(listOf(3, 5), state.touches.map { it.id.toInt() })
        assertEquals(1079, state.touches[0].y.toInt())
        assertEquals(1919, state.touches[1].x.toInt())
        surface.clear(10)
        val released = com.metallic.chiaki.lib.ControllerState()
        surface.applyTo(released)
        assertEquals(listOf(-1, -1), released.touches.map { it.id.toInt() })
    }

    @Test fun driftCalibrationRejectsMovementAndInsufficientHistory() {
        val window = DriftWindow()
        assertNull(window.suggestion())
        repeat(8) { window.observe(it * 100L, -1200, 0, 40, 0) }
        assertEquals(5, window.suggestion())
        window.observe(900, 0, 10000, 0, 0)
        assertNull(window.suggestion())
    }

    @Test fun xboxVirtualSwipeHasAStableContactUntilRelease() {
        val surface = PadContacts()
        fun contact() = com.metallic.chiaki.lib.ControllerState().also { surface.applyTo(it) }.touches.first()
        surface.virtual(1, -32767, 0)
        val start = contact()
        surface.virtual(1, 32767, 0)
        assertEquals(start.id, contact().id)
        assertEquals(1919, contact().x.toInt())
        surface.clearVirtual(1)
        assertEquals(-1, contact().id.toInt())
        surface.virtual(1, 0, 0)
        assertEquals(false, start.id == contact().id)
    }
}
