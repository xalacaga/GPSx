// SPDX-License-Identifier: AGPL-3.0-only
package com.gpsx.tv.remoteplay

import android.os.Build
import android.os.Handler
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.InputDevice

/** One pending amplitude per session, latest wins. Never vibrate the TV or its remote. */
internal class PadRumble(private val main: Handler) {
    private var amplitude = 0
    private var pending = false
    private var target: Vibrator? = null
    private var activeId: Int? = null

    @Suppress("DEPRECATION")
    fun select(id: Int) {
        if (activeId == id) return
        val pad = InputDevice.getDevice(id) ?: return
        if (!pad.supportsSource(InputDevice.SOURCE_GAMEPAD) && !pad.supportsSource(InputDevice.SOURCE_JOYSTICK)) return
        clear()
        activeId = id
        target = runCatching { pad.vibrator.takeIf { it.hasVibrator() } }.getOrNull()
    }

    private val play = Runnable {
        val strength = synchronized(this) {
            pending = false
            amplitude
        }
        val motor = target ?: return@Runnable
        runCatching {
            when {
                strength == 0 -> motor.cancel()
                Build.VERSION.SDK_INT >= 26 -> motor.vibrate(VibrationEffect.createOneShot(100L, strength))
                else -> {
                    @Suppress("DEPRECATION")
                    motor.vibrate(100L)
                }
            }
        }
    }

    @Synchronized fun offer(value: Int) {
        amplitude = value.coerceIn(0, 255)
        if (!pending) pending = main.postDelayed(play, 16L)
    }

    @Synchronized fun clear(id: Int? = null) {
        if (id != null && id != activeId) return
        main.removeCallbacks(play)
        pending = false
        runCatching { target?.cancel() }
        target = null
        activeId = null
    }
}
