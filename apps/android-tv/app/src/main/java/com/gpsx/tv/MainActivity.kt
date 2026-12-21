package com.gpsx.tv

import android.os.Bundle
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.gpsx.tv.remoteplay.ControllerMapper
import com.gpsx.tv.remoteplay.RemotePlayEngine
import com.gpsx.tv.retro.RetroSession
import com.gpsx.tv.ui.GpsxApp
import com.gpsx.tv.ui.GpsxTheme

class MainActivity : ComponentActivity(), android.hardware.input.InputManager.InputDeviceListener {
    override fun onInputDeviceAdded(deviceId: Int) = Unit
    override fun onInputDeviceChanged(deviceId: Int) = Unit
    override fun onInputDeviceRemoved(deviceId: Int) {
        remotePlayEngine.padRemoved(deviceId)
        controllerMapper.disconnect(deviceId)
        retroSession.padMapper.disconnect(deviceId)
    }

    private lateinit var remotePlayEngine: RemotePlayEngine
    private lateinit var controllerMapper: ControllerMapper
    private lateinit var retroSession: RetroSession
    private var mapperSawStream = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        remotePlayEngine = RemotePlayEngine(applicationContext)
        controllerMapper = ControllerMapper(
            remotePlayEngine::submitControllerState,
            onQuitChord = remotePlayEngine::stop,
            deadZone = remotePlayEngine::deadZone,
            onSubmitted = remotePlayEngine::recordSubmission,
            viewAsTouch = { remotePlayEngine.xboxViewAsTouch },
            remap = remotePlayEngine::remap,
            openMenu = { remotePlayEngine.tools.toggleMenu() },
        )
        retroSession = RetroSession(applicationContext)
        retroSession.padMapper.deadZone = remotePlayEngine::deadZone
        retroSession.padMapper.remap = remotePlayEngine::remap
        remotePlayEngine.tools.onOpen = {
            controllerMapper.reset()
            remotePlayEngine.submitControllerState(com.metallic.chiaki.lib.ControllerState())
        }
        getSystemService(android.hardware.input.InputManager::class.java).registerInputDeviceListener(this, null)
        setContent {
            GpsxTheme {
                GpsxApp(remotePlayEngine, retroSession)
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val gameController =
            event.source and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
                event.source and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK
        // A retro game owns every pad; the remote's Back still leaves it.
        if (retroSession.isActive && gameController) {
            if (retroSession.isPlaying) retroSession.padMapper.key(event)
            return true
        }
        val streaming = streamingWithFreshPads()
        val tools = remotePlayEngine.tools
        if (!streaming && tools.inspectKey(event)) return true
        if (streaming && event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) tools.toggleMenu()
            return true
        }
        if (streaming && tools.menu) return super.dispatchKeyEvent(event)
        if (gameController && event.keyCode == KeyEvent.KEYCODE_BUTTON_MODE) {
            return if (streaming) controllerMapper.key(event) else true
        }
        if (streaming && controllerMapper.key(event)) return true
        // A pad button that reaches the UI during a session can act as Back and end the stream:
        // log it (no "key" wording, which the live log filters) to see why it was not consumed.
        if (gameController && remotePlayEngine.isStreaming()) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                Log.w("GPSxPad", "pad code ${event.keyCode} scan 0x${event.scanCode.toString(16)} not sent to the game; ignored")
            }
            // Never let a pad button reach the UI during a stream, where it could act as Back and end it.
            // The remote's Back and the L1+R1+Options chord still leave.
            return true
        }
        if (gameController && event.action == KeyEvent.ACTION_DOWN && remotePlayEngine.snapshot().cloudTitle != null) {
            Log.w("GPSxPad", "pad code ${event.keyCode} scan 0x${event.scanCode.toString(16)} reached the UI (phase ${remotePlayEngine.snapshot().phase})")
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        if (streamingWithFreshPads() && !remotePlayEngine.tools.menu && controllerMapper.touchpad(event)) true else super.dispatchTouchEvent(event)

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        when {
            retroSession.isPlaying && retroSession.padMapper.motion(event) -> true
            remotePlayEngine.tools.inspectMotion(event) -> true
            streamingWithFreshPads() && !remotePlayEngine.tools.menu && (controllerMapper.touchpad(event) || controllerMapper.motion(event)) -> true
            else -> super.dispatchGenericMotionEvent(event)
        }

    /** Whether a stream runs; the pad state is cleared each time a stream starts or ends. */
    private fun streamingWithFreshPads(): Boolean {
        val streaming = remotePlayEngine.isStreaming()
        if (streaming != mapperSawStream) {
            controllerMapper.reset()
            remotePlayEngine.tools.menu = false
            mapperSawStream = streaming
        }
        return streaming
    }

    override fun onDestroy() {
        getSystemService(android.hardware.input.InputManager::class.java).unregisterInputDeviceListener(this)
        if (::retroSession.isInitialized) retroSession.close()
        if (::remotePlayEngine.isInitialized) remotePlayEngine.close()
        super.onDestroy()
    }
}

