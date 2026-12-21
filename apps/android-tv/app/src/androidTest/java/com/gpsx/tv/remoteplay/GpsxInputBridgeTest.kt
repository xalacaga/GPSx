// SPDX-License-Identifier: AGPL-3.0-only

package com.gpsx.tv.remoteplay

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.metallic.chiaki.lib.ControllerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GpsxInputBridgeTest {
    @Test
    fun invalidDiscoveryWindowFailsBeforeNetworkIo() {
        assertEquals(DiscoveryResult.Failed, GpsxDiscoveryBridge().discoverPs5(0))
    }

    @Test
    fun portableInputStateIsMergedAndMappedToChiakiOrder() {
        val bridge = GpsxInputBridge()
        val everyButton = (1 shl 16) - 1
        val normalized =
            bridge.normalize(
                deviceId = 7,
                buttons = everyButton,
                l2 = 255,
                r2 = 0,
                leftX = -12_345,
                leftY = 23_456,
                rightX = 1,
                rightY = -1,
                eventTimeNs = 42,
            )

        assertNotNull(normalized)
        requireNotNull(normalized)
        val expectedButtons =
            ControllerState.CROSS or ControllerState.CIRCLE or
                ControllerState.SQUARE or ControllerState.TRIANGLE or
                ControllerState.DPAD_UP or ControllerState.DPAD_DOWN or
                ControllerState.DPAD_LEFT or ControllerState.DPAD_RIGHT or
                ControllerState.L1 or ControllerState.R1 or
                ControllerState.L3 or ControllerState.R3 or
                ControllerState.SHARE or ControllerState.OPTIONS or
                ControllerState.PS or ControllerState.TOUCHPAD
        assertEquals(expectedButtons, normalized.buttons)
        assertEquals(255U.toUByte(), normalized.l2State)
        assertEquals((-12_345).toShort(), normalized.leftX)
        assertEquals(23_456.toShort(), normalized.leftY)
    }

    @Test
    fun batchedTriggerTapPreservesBothEdges() {
        val values = mutableListOf<Int>()
        val mapper = ControllerMapper(sink = { values.add(it.l2State.toInt()) })
        val pointer = android.view.MotionEvent.PointerProperties().apply { id = 0 }
        fun axes(value: Float) = arrayOf(android.view.MotionEvent.PointerCoords().apply {
            setAxisValue(android.view.MotionEvent.AXIS_LTRIGGER, value)
        })
        val event = android.view.MotionEvent.obtain(
            10L, 10L, android.view.MotionEvent.ACTION_MOVE, 1, arrayOf(pointer), axes(0f),
            0, 0, 1f, 1f, 8192, 0, android.view.InputDevice.SOURCE_JOYSTICK, 0,
        )
        try {
            event.addBatch(11L, axes(1f), 0)
            event.addBatch(12L, axes(0f), 0)
            mapper.motion(event)
            org.junit.Assert.assertEquals(listOf(255, 0), values.takeLast(2))
        } finally {
            event.recycle()
            mapper.reset()
        }
    }

    @Test fun inputReplay() {
        val bridge = GpsxInputBridge()
        val timings = List(35) {
            kotlin.system.measureNanoTime {
                repeat(1000) { i ->
                    check(bridge.normalize(1, i and 1, 0, 0, -i, i, 0, 0, i.toLong()) != null)
                }
            }
        }.drop(5).sorted()
        android.util.Log.i("GpsxCheck", "input ns/event P50=${timings[14]/1000} P95=${timings[28]/1000}")
        bridge.reset()
    }

    @Test fun disconnectAndReconnectDoNotConsumePlayerSlots() {
        val bridge = GpsxInputBridge()
        val first = bridge.normalize(1, Ps5ButtonMask.CROSS, 0, 0, 1, -2, 3, -4, 1)!!
        assertEquals(listOf(1, -2, 3, -4), listOf(first.leftX, first.leftY, first.rightX, first.rightY).map { it.toInt() })
        for (id in 2..40) {
            val both = bridge.normalize(id, Ps5ButtonMask.SQUARE, 0, 0, 0, 0, 0, 0, id * 2L)!!
            assertEquals(ControllerState.CROSS or ControllerState.SQUARE, both.buttons)
            assertEquals(ControllerState.CROSS, bridge.remove(id, id * 2L + 1)!!.buttons)
        }
        assertEquals(0U, bridge.remove(1, 100)!!.buttons)
    }
}
