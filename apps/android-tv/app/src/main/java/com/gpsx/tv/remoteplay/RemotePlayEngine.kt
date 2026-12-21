// SPDX-License-Identifier: AGPL-3.0-only

package com.gpsx.tv.remoteplay

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Surface
import com.gpsx.tv.ui.StreamQuality
import com.metallic.chiaki.lib.ChiakiLog
import com.metallic.chiaki.lib.Codec
import com.metallic.chiaki.lib.ConnectInfo
import com.metallic.chiaki.lib.ConnectVideoProfile
import com.metallic.chiaki.lib.ConnectedEvent
import com.metallic.chiaki.lib.ControllerState
import com.metallic.chiaki.lib.LoginPinRequestEvent
import com.metallic.chiaki.lib.QuitEvent
import com.metallic.chiaki.lib.Regist
import com.metallic.chiaki.lib.RegistEvent
import com.metallic.chiaki.lib.RegistEventCanceled
import com.metallic.chiaki.lib.RegistEventFailed
import com.metallic.chiaki.lib.RegistEventSuccess
import com.metallic.chiaki.lib.RegistInfo
import com.metallic.chiaki.lib.Session
import com.metallic.chiaki.lib.StreamMetrics
import com.metallic.chiaki.lib.Target
import com.metallic.chiaki.lib.discoveryWakeup
import com.metallic.chiaki.lib.setAudioCompatibilityMode
import com.metallic.chiaki.lib.setDecoderLowLatencyHints
import com.metallic.chiaki.lib.setPreferredAudioDevice
import java.net.InetSocketAddress
import java.net.Socket
import com.gpsx.tv.diagnostics.LogDigestEntry
import com.gpsx.tv.diagnostics.StreamTestRecorder
import com.gpsx.tv.diagnostics.digestSessionLog
import java.io.File
import com.gpsx.tv.diagnostics.StreamHealth
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class RemotePlayPhase {
    NEEDS_REGISTRATION,
    REGISTERING,
    READY,
    CONNECTING,
    STREAMING,
    LOGIN_PIN_REQUIRED,
    WAKING,
    STOPPING,
    STOPPED,
    FAILED,
}

data class RemotePlaySnapshot(
    val phase: RemotePlayPhase = RemotePlayPhase.NEEDS_REGISTRATION,
    val detail: String = "Enregistrez cette application sur la PS5.",
    val consoleName: String? = null,
    val discoveryRunning: Boolean = false,
    val discoveredHost: String? = null,
    val discoveryDetail: String = "Recherche LAN non lancée.",
    /** Title shown while a cloud game streams; null for console Remote Play. */
    val cloudTitle: String? = null,
)

/**
 * Coarse Android facade around the pinned chiaki-ng engine.
 *
 * Compressed video and PCM stay inside native code. Registration material is
 * encrypted with an Android Keystore key in app-private storage and is never logged.
 */
class RemotePlayEngine(context: Context? = null) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val applicationContext = context?.applicationContext
    private val consoleStore = applicationContext?.let(::RegisteredConsoleStore)
    private val discoveryBridge = GpsxDiscoveryBridge()
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "gpsx-remote-play").apply { isDaemon = true }
    }
    private val closed = AtomicBoolean(false)
    private val lock = Any()
    private var listener: ((RemotePlaySnapshot) -> Unit)? = null
    private var snapshot = RemotePlaySnapshot()
    private var registeredConsole: RegisteredConsole? = null
    private var registration: Regist? = null
    private var session: Session? = null
    private var surface: Surface? = null

    /** Native session log in app-private cache, summarised into the test report and then deleted. */
    private val sessionLogFile = applicationContext?.let { File(it.cacheDir, "session.log") }

    private val settings = applicationContext?.getSharedPreferences("gpsx_engine_settings", Context.MODE_PRIVATE)

    /** Forces OpenSL ES audio output (for TVs whose AAudio stays silent). Applies to the next session. */
    var audioCompatibility: Boolean
        get() = settings?.getBoolean("audio_compatibility", false) ?: false
        set(value) {
            settings?.edit()?.putBoolean("audio_compatibility", value)?.apply()
        }

    private val audioManager = applicationContext?.getSystemService(AudioManager::class.java)

    /**
     * HYPOTHESIS: on some TVs a running stream neither follows nor is disconnected by a newly
     * connected Bluetooth output, so GPSx reroutes AAudio itself and reopens the stream.
     * Android also calls onAudioDevicesAdded once at registration; no session exists then.
     */
    private val audioRouteCallback =
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) = onAudioRouteChanged(addedDevices)
            override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) = onAudioRouteChanged(removedDevices)
        }

    /** Low-latency MediaCodec hints (on by default). Applies to the next session. */
    /** Shows the stream statistics over the picture; off unless chosen in Settings (owner request). */
    private val overlay = androidx.compose.runtime.mutableStateOf(settings?.getBoolean("show_stream_stats", false) ?: false)
    var showStreamStats: Boolean
        get() = overlay.value
        set(value) {
            overlay.value = value
            settings?.edit()?.putBoolean("show_stream_stats", value)?.apply()
        }

    var decoderLowLatency: Boolean
        get() = settings?.getBoolean("decoder_low_latency", true) ?: true
        set(value) {
            settings?.edit()?.putBoolean("decoder_low_latency", value)?.apply()
        }

    /** Per-session test reports, uploaded on request from the Diagnostics screen. */
    val testRecorder: StreamTestRecorder? = applicationContext?.let(::StreamTestRecorder)
    // Android device IDs are valid for one connection. Keep no hardware identifier on disk.
    private val rumble = PadRumble(main)
    @Volatile private var motorsEnabled = settings?.getBoolean("pad_rumble", false) ?: false
    var vibrations: Boolean
        get() = motorsEnabled
        set(value) {
            motorsEnabled = value
            settings?.edit()?.putBoolean("pad_rumble", value)?.apply()
            if (!value) rumble.clear()
        }

    var xboxViewAsTouch: Boolean = settings?.getBoolean("xbox_view_touch", false) ?: false
        set(value) {
            field = value
            settings?.edit()?.putBoolean("xbox_view_touch", value)?.apply()
        }

    fun padRemoved(id: Int) {
        resetPad(id)
        if (tools.testing?.deviceId == id) tools.inspect(null)
        rumble.clear(id)
    }

    internal val tools = PlayTools()
    private val faceMaps = mutableMapOf<Int, IntArray>()
    fun remap(id: Int, mask: Int): Int {
        val map = faceMaps[id] ?: return mask
        val index = mask.countTrailingZeroBits()
        return if (index < 4) map[index] else mask
    }

    fun cycleFace(id: Int, index: Int) {
        require(index in 0..3)
        val map = faceMaps.getOrPut(id) { IntArray(4) { 1 shl it } }
        val other = map.indexOf(1 shl ((map[index].countTrailingZeroBits() + 1) % 4))
        val old = map[index]
        map[index] = map[other]
        map[other] = old
    }

    fun resetPad(id: Int) {
        faceMaps.remove(id)
        zones.remove(id)
    }

    internal fun calibratePad(id: Int, percent: Int) { zones[id] = percent.coerceIn(0, 25) }
    private val zones = mutableMapOf<Int, Int>()
    fun deadZone(id: Int) = zones[id] ?: 0
    fun keepConnectedPads(ids: Set<Int>) { zones.keys.retainAll(ids) }
    fun cycleDeadZone(id: Int): Int = ((deadZone(id) + 5) % 30).let { value ->
        zones[id] = value
        value
    }

    @Volatile var inputAgeMs: Long? = null
        private set

    fun recordSubmission(deviceId: Int, eventTimeMs: Long) {
        if (motorsEnabled) rumble.select(deviceId)
        inputAgeMs = (android.os.SystemClock.uptimeMillis() - eventTimeMs).coerceAtLeast(0)
    }

    var audioTargetMs: Int
        get() = settings?.getInt("ps5_audio_target", 40)?.takeIf { it in listOf(25, 40, 60, 80) } ?: 40
        set(value) { settings?.edit()?.putInt("ps5_audio_target", value)?.apply() }

    fun changeLiveAudio(ms: Int): Boolean {
        if (ms !in listOf(25, 40, 60, 80) || !isStreaming()) return false
        return runCatching { com.metallic.chiaki.lib.setAudioTargetMs(ms) }.isSuccess
    }

    fun calibrationReport(): String {
        val transport = testRecorder?.networkInfo()?.transport ?: return "Mesure indisponible"
        if (previousHealth() == StreamHealth.UNKNOWN) return "Lancez une partie PS5 pendant au moins 35 s sur ce réseau."
        return settings?.getString("summary_$transport", null) ?: "Nouvelle mesure nécessaire."
    }

    fun resetCalibration() {
        settings?.edit()?.apply {
            for (type in listOf("wifi", "ethernet")) {
                remove("summary_$type")
                remove("advice_$type")
                remove("advice_time_$type")
            }
        }?.apply()
    }

    var qualityPreference: StreamQuality
        get() = StreamQuality.entries.find { it.name == settings?.getString("ps5_quality", null) } ?: StreamQuality.AUTO
        set(value) { settings?.edit()?.putString("ps5_quality", value.name)?.apply() }

    var codecPreference: CodecPreference
        get() = CodecPreference.entries.find { it.name == settings?.getString("ps5_codec", null) } ?: CodecPreference.AUTO
        set(value) { settings?.edit()?.putString("ps5_codec", value.name)?.apply() }

    private val probeWorker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "gpsx-console-probe").apply { isDaemon = true }
    }
    private var probing: ScheduledFuture<*>? = null
    private val sampler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "gpsx-test-sampler").apply { isDaemon = true }
    }
    private var sampling: ScheduledFuture<*>? = null
    @Volatile private var endReason = "Arrêt demandé par l’utilisateur."

    // The emulator decode path is not representative, so AUTO keeps H.264 there.
    // Held only while a session exists: Wi-Fi power save otherwise adds tens of ms of jitter.
    private val streamWifiLock: WifiManager.WifiLock? by lazy {
        runCatching {
            val mode =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
            applicationContext?.getSystemService(WifiManager::class.java)
                ?.createWifiLock(mode, "gpsx-stream")
                ?.apply { setReferenceCounted(false) }
        }.getOrNull()
    }

    private val autoHevc by lazy {
        !shouldUseEmulatorHostBridge(Build.HARDWARE, Build.PRODUCT, Build.MODEL) && hasHardwareHevc1080p60()
    }

    init {
        audioManager?.let { manager ->
            runCatching { setPreferredAudioDevice(preferredAudioOutput(manager)) }
            manager.registerAudioDeviceCallback(audioRouteCallback, main)
        }
        consoleStore?.load()?.let { restored ->
            registeredConsole = restored
            snapshot =
                snapshot.copy(
                    phase = RemotePlayPhase.READY,
                    detail = "Association PS5 restaurée depuis le stockage privé.",
                    consoleName = restored.name,
                    discoveredHost = restored.host,
                )
        }
    }

    fun snapshot(): RemotePlaySnapshot = synchronized(lock) { snapshot }

    fun setListener(value: ((RemotePlaySnapshot) -> Unit)?) {
        val current = synchronized(lock) {
            listener = value
            snapshot
        }
        value?.invoke(current)
    }

    fun discoverPs5() {
        if (closed.get() || snapshot().discoveryRunning) return
        updateSnapshot {
            copy(
                discoveryRunning = true,
                discoveryDetail = "Recherche de la PS5 sur le réseau local…",
            )
        }
        worker.execute {
            val multicastLock =
                runCatching {
                    applicationContext
                        ?.getSystemService(WifiManager::class.java)
                        ?.createMulticastLock("gpsx-ps5-discovery")
                        ?.apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                }.getOrNull()
            try {
                when (val result = discoveryBridge.discoverPs5()) {
                    is DiscoveryResult.Found ->
                        updateSnapshot {
                            copy(
                                discoveryRunning = false,
                                discoveredHost = result.address,
                                discoveryDetail = "PS5 détectée sur le LAN : ${result.address}",
                            )
                        }
                    DiscoveryResult.NotFound ->
                        updateSnapshot {
                            copy(
                                discoveryRunning = false,
                                discoveredHost = null,
                                discoveryDetail = "Aucune PS5 détectée. Vérifiez le même réseau et Remote Play.",
                            )
                        }
                    DiscoveryResult.HostBridgeUnavailable ->
                        updateSnapshot {
                            copy(
                                discoveryRunning = false,
                                discoveredHost = null,
                                discoveryDetail = "Bridge AVD indisponible sur l’hôte Windows.",
                            )
                        }
                    DiscoveryResult.Failed ->
                        updateSnapshot {
                            copy(
                                discoveryRunning = false,
                                discoveredHost = null,
                                discoveryDetail = "Échec borné de la découverte LAN.",
                            )
                        }
                }
            } finally {
                runCatching { if (multicastLock?.isHeld == true) multicastLock.release() }
            }
        }
    }

    fun register(host: String, pinText: String, accountIdText: String) {
        if (closed.get()) return
        val normalizedHost = host.trim()
        val pin = pinText.trim().toIntOrNull()
        val accountId = decodeAccountId(accountIdText)
        if (normalizedHost.isEmpty() || pin == null || pinText.trim().length != 8 || accountId == null) {
            publish(RemotePlayPhase.FAILED, "Adresse, PIN PS5 à 8 chiffres ou Account ID invalide.")
            return
        }
        publish(RemotePlayPhase.REGISTERING, "Enregistrement local en cours…")
        worker.execute {
            try {
                registration?.close()
                val log = ChiakiLog(ChiakiLog.SAFE_LEVELS) { _, _ -> }
                registration =
                    Regist(
                        RegistInfo(Target.PS5_1, normalizedHost, false, null, accountId, pin),
                        log,
                    ) { event -> handleRegistrationEvent(normalizedHost, event) }
            } catch (_: Throwable) {
                publish(RemotePlayPhase.FAILED, "Le moteur natif n’a pas pu démarrer l’enregistrement.")
            }
        }
    }

    private fun previousHealth(): StreamHealth {
        val transport = testRecorder?.networkInfo()?.transport ?: return StreamHealth.UNKNOWN
        val age = System.currentTimeMillis() - (settings?.getLong("advice_time_$transport", 0) ?: 0)
        if (age !in 0L..86_400_000L) return StreamHealth.UNKNOWN
        return StreamHealth.entries.find { it.name == settings?.getString("advice_$transport", null) } ?: StreamHealth.UNKNOWN
    }

    fun start(quality: StreamQuality) {
        if (closed.get()) return
        val console = synchronized(lock) { registeredConsole }
        if (console == null) {
            publish(RemotePlayPhase.NEEDS_REGISTRATION, "Enregistrez d’abord GPSx sur la PS5.")
            return
        }
        updateSnapshot { copy(cloudTitle = null) }
        publish(RemotePlayPhase.CONNECTING, "Connexion à ${console.name}…")
        worker.execute {
            if (snapshot().phase != RemotePlayPhase.CONNECTING) return@execute
            if (!isSessionPortOpen(console.host, QUICK_PROBE_MILLIS) && !wakeAndWait(console)) return@execute
            if (closed.get() || snapshot().phase == RemotePlayPhase.STOPPING) return@execute
            publish(RemotePlayPhase.CONNECTING, "Connexion à ${console.name}…")
        }
        launchSession(
            ConnectInfo(
                ps5 = true,
                host = console.host,
                registKey = console.registKey,
                morning = console.morning,
                videoProfile =
                    videoProfileFor(quality, autoHevc, codecPreference, previousHealth()),
            ),
            "Stream PS5 actif.",
        )
    }

    /** Sends a WAKEUP to the registered PS5 and waits until it accepts session requests. */
    fun wakeConsole() {
        if (closed.get()) return
        val console = synchronized(lock) { registeredConsole }
        if (console == null) {
            publish(RemotePlayPhase.NEEDS_REGISTRATION, "Enregistrez d’abord GPSx sur la PS5.")
            return
        }
        worker.execute {
            if (isSessionPortOpen(console.host, QUICK_PROBE_MILLIS)) {
                publish(RemotePlayPhase.READY, "${console.name} est déjà allumée.")
            } else if (wakeAndWait(console)) {
                publish(RemotePlayPhase.READY, "${console.name} est prête.")
            }
        }
    }

    /** Runs on [worker]. Returns true once the console accepts TCP on the session port. */
    private fun wakeAndWait(console: RegisteredConsole): Boolean {
        val credential = wakeupCredential(console.registKey)
        if (credential == null) {
            publish(RemotePlayPhase.FAILED, "Clé d’enregistrement inutilisable pour le réveil ; réassociez la PS5.")
            return false
        }
        val sent = runCatching { discoveryWakeup(console.host, credential, ps5 = true) }.getOrNull()
        if (sent?.isSuccess != true) {
            publish(RemotePlayPhase.FAILED, "Échec de l’envoi du signal de réveil.")
            return false
        }
        publish(RemotePlayPhase.WAKING, "Réveil de ${console.name}…")
        val deadline = System.nanoTime() + WAKE_TIMEOUT_MILLIS * 1_000_000L
        while (!closed.get() && System.nanoTime() < deadline) {
            if (snapshot().phase == RemotePlayPhase.STOPPING) return false
            if (isSessionPortOpen(console.host, PROBE_MILLIS)) return true
            Thread.sleep(PROBE_INTERVAL_MILLIS)
        }
        publish(RemotePlayPhase.FAILED, "${console.name} ne s’est pas réveillée. Vérifiez le mode repos et l’option « Rester connecté à Internet ».")
        return false
    }

    /** Starts a stream from an already provisioned cloud allocation. Called from any thread. */
    fun startCloud(connectInfo: ConnectInfo, title: String) {
        if (closed.get()) return
        updateSnapshot { copy(cloudTitle = title) }
        publish(RemotePlayPhase.CONNECTING, "Connexion au serveur cloud pour $title…")
        launchSession(connectInfo, "Jeu cloud actif : $title.")
    }

    var recoverNetwork: Boolean
        get() = settings?.getBoolean("ps5_recover_network", false) ?: false
        set(value) { settings?.edit()?.putBoolean("ps5_recover_network", value)?.apply() }

    private fun launchSession(connectInfo: ConnectInfo, streamingDetail: String, allowRetry: Boolean = true) {
        worker.execute {
            if (closed.get() || snapshot().phase != RemotePlayPhase.CONNECTING) return@execute
            try {
                stopSession()
                runCatching { streamWifiLock?.acquire() }
                runCatching { applyAudioApiPreference() }
                runCatching { com.metallic.chiaki.lib.setAudioTargetMs(if (connectInfo.serviceType == null) audioTargetMs else 40) }
                runCatching { setDecoderLowLatencyHints(decoderLowLatency) }
                val recovery = if (allowRetry && recoverNetwork && connectInfo.serviceType == null) {
                    com.gpsx.tv.diagnostics.LinkRecovery(testRecorder?.networkInfo()?.transport.orEmpty())
                } else null
                val newSession = Session(connectInfo, sessionLogFile?.absolutePath)
                newSession.eventCallback = callback@{ event ->
                    if (closed.get() || synchronized(lock) { session !== newSession }) return@callback
                    when (event) {
                        ConnectedEvent -> {
                            publish(RemotePlayPhase.STREAMING, streamingDetail)
                            beginTestRecording(connectInfo, recovery, allowRetry)
                        }
                        is LoginPinRequestEvent -> publish(RemotePlayPhase.LOGIN_PIN_REQUIRED, "PIN utilisateur PS5 requis.")
                        is QuitEvent -> {
                            if (recovery != null && recovery.claim(android.os.SystemClock.elapsedRealtime(),
                                    event.reason.value, isStreaming(), connectInfo.serviceType == null)) {
                                worker.execute { recoverLink(newSession, connectInfo, recovery) }
                                return@callback
                            }
                            val label = event.reasonString?.takeIf(String::isNotBlank) ?: "Session terminée."
                            endReason = label
                            publish(if (event.reason.isError) RemotePlayPhase.FAILED else RemotePlayPhase.STOPPED, label)
                            // Join and free off the native callback thread; also releases the Wi-Fi lock.
                            if (!closed.get()) worker.execute { if (synchronized(lock) { session } === newSession) stopSession() }
                        }
                        is com.metallic.chiaki.lib.RumbleEvent ->
                            if (motorsEnabled) rumble.offer(maxOf(event.left.toInt(), event.right.toInt()))
                    }
                }
                // The decoder is created with the Surface. The stream header (SPS/PPS) arrives only once,
                // at the start of the stream, so a decoder created later never shows a picture
                // (HYPOTHESIS for the black cloud screen). Wait briefly for the session screen's Surface.
                val surfaceDeadline = System.nanoTime() + SURFACE_WAIT_NANOS
                while (synchronized(lock) { surface } == null && System.nanoTime() < surfaceDeadline &&
                    !closed.get() && snapshot().phase == RemotePlayPhase.CONNECTING
                ) {
                    Thread.sleep(SURFACE_POLL_MILLIS)
                }
                synchronized(lock) {
                    session = newSession
                    surface?.let(newSession::setSurface)
                }
                if (closed.get() || snapshot().phase != RemotePlayPhase.CONNECTING) {
                    stopSession()
                    return@execute
                }
                val result = newSession.start()
                if (!result.isSuccess) {
                    stopSession()
                    publish(RemotePlayPhase.FAILED, "Échec du démarrage de la session ($result).")
                }
            } catch (_: Throwable) {
                stopSession()
                publish(RemotePlayPhase.FAILED, "Le moteur natif n’a pas pu créer la session.")
            }
        }
    }

    fun stop() {
        if (closed.get()) return
        publish(RemotePlayPhase.STOPPING, "Arrêt ordonné de la session…")
        worker.execute {
            stopSession()
            publish(RemotePlayPhase.STOPPED, "Session arrêtée.")
        }
    }

    fun submitLoginPin(pin: String) {
        synchronized(lock) { session?.setLoginPin(pin.filter(Char::isDigit)) }
    }

    fun setSurface(value: Surface?) {
        synchronized(lock) {
            // A resize (window to full screen) reports the same Surface again. Re-attaching it makes the
            // native decoder call setOutputSurface on its own output, which some TV decoders may answer
            // with a black picture (HYPOTHESIS for the GP520 PS4 cloud black screen), so only real changes pass.
            if (value === surface) return
            surface = value
            session?.setSurface(value)
        }
    }

    fun submitControllerState(state: ControllerState) {
        if (snapshot().phase == RemotePlayPhase.STREAMING) {
            synchronized(lock) { session?.setControllerState(state.detachedCopy()) }
        }
    }

    /** Latest native measurements, or null when no session is streaming. Cheap; safe to poll once per second. */
    fun metrics(): StreamMetrics? =
        // Read under the lock: stopSession() detaches the session under the same lock before freeing it.
        if (isStreaming()) synchronized(lock) { session?.let { runCatching(it::metrics).getOrNull() } } else null

    fun isStreaming(): Boolean = snapshot().phase == RemotePlayPhase.STREAMING

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        main.removeCallbacks(reopenAudio)
        audioManager?.unregisterAudioDeviceCallback(audioRouteCallback)
        worker.execute {
            registration?.stop()
            registration?.close()
            registration = null
            stopSession()
            synchronized(lock) {
                registeredConsole = null
                listener = null
                surface = null
            }
        }
        worker.shutdown()
        sampler.shutdown()
        probeWorker.shutdown()
    }

    private fun handleRegistrationEvent(host: String, event: RegistEvent) {
        when (event) {
            is RegistEventSuccess -> {
                val console =
                    RegisteredConsole(
                        host = host,
                        name = event.host.serverNickname.ifBlank { "PS5" },
                        registKey = event.host.rpRegistKey.copyOf(),
                        morning = event.host.rpKey.copyOf(),
                    )
                val persisted = consoleStore?.save(console) == true
                synchronized(lock) {
                    registeredConsole = console
                }
                publish(
                    RemotePlayPhase.READY,
                    if (persisted) {
                        "Console enregistrée dans le stockage privé chiffré."
                    } else {
                        "Console enregistrée pour cette session ; stockage persistant indisponible."
                    },
                    console.name,
                )
            }
            RegistEventCanceled -> publish(RemotePlayPhase.STOPPED, "Enregistrement annulé.")
            RegistEventFailed -> publish(RemotePlayPhase.FAILED, "La PS5 a refusé l’enregistrement.")
        }
        worker.execute {
            registration?.close()
            registration = null
        }
    }

    private fun onAudioRouteChanged(devices: Array<AudioDeviceInfo>) {
        if (closed.get() || devices.none { it.isSink }) return
        main.removeCallbacks(reopenAudio)
        main.postDelayed(reopenAudio, 250L)
    }

    private val reopenAudio = Runnable {
        if (closed.get()) return@Runnable
        val manager = audioManager ?: return@Runnable
        runCatching { setPreferredAudioDevice(preferredAudioOutput(manager)) }
        runCatching { applyAudioApiPreference() }
        worker.execute {
            // Under the lock: stopSession() detaches the session under the same lock before freeing it.
            synchronized(lock) { session?.let { runCatching(it::restartAudio) } }
        }
    }

    /**
     * OpenSL ES when the user forced it or a Bluetooth output is active. FACT (GP520 report, 0.2.4):
     * an AAudio stream routed to a Bluetooth soundbar ran without being heard, while video apps were.
     * Low latency gains nothing over A2DP, whose own delay is far larger.
     */
    private fun applyAudioApiPreference() {
        val bluetooth = audioManager?.let(::bluetoothOutputActive) ?: false
        setAudioCompatibilityMode(audioCompatibility || bluetooth)
    }

    /** Label of the output the native stream reports, for the overlay and test reports. */
    fun audioRouteLabel(deviceId: Int): String {
        if (deviceId <= 0) return "système"
        val device = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.firstOrNull { it.id == deviceId }
        return device?.let { audioOutputTypeLabel(it.type) } ?: "appareil $deviceId"
    }

    private fun stopSession() {
        val owned = synchronized(lock) {
            val current = session
            session = null
            current
        }
        if (owned != null) {
            main.post { rumble.clear() }
            runCatching { owned.stop() }
            runCatching { owned.close() }
        }
        runCatching { if (streamWifiLock?.isHeld == true) streamWifiLock?.release() }
        // The native log is closed by close(); summarise it into the report, then delete it.
        val digest =
            if (owned == null) {
                emptyList()
            } else {
                runCatching { sessionLogFile?.takeIf(File::exists)?.useLines(Charsets.UTF_8, ::digestSessionLog) }.getOrNull().orEmpty()
            }
        runCatching { sessionLogFile?.delete() }
        finishTestRecording(digest)
    }

    private fun recoverLink(owner: Session, info: ConnectInfo, recovery: com.gpsx.tv.diagnostics.LinkRecovery) {
        synchronized(lock) {
            if (closed.get() || session !== owner || !isStreaming()) return
            endReason = "Liaison locale perdue."
            publish(RemotePlayPhase.CONNECTING, "Retour du réseau attendu · Retour pour annuler")
        }
        stopSession()
        val deadline = android.os.SystemClock.elapsedRealtime() + 20_000
        while (!closed.get() && snapshot().phase == RemotePlayPhase.CONNECTING) {
            if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                publish(RemotePlayPhase.FAILED, "Réseau indisponible. Relancez la session PS5.")
                return
            }
            if (recovery.restored(testRecorder?.networkInfo()?.transport.orEmpty()) &&
                synchronized(lock) { surface?.isValid == true } && isSessionPortOpen(info.host, QUICK_PROBE_MILLIS)
            ) {
                if (!closed.get() && snapshot().phase == RemotePlayPhase.CONNECTING) {
                    launchSession(info, "Session PS5 rétablie.", allowRetry = false)
                }
                return
            }
            Thread.sleep(500)
        }
    }

    private fun beginTestRecording(
        connectInfo: ConnectInfo,
        recovery: com.gpsx.tv.diagnostics.LinkRecovery?,
        allowRetry: Boolean,
    ) {
        inputAgeMs = null
        val recorder = testRecorder ?: return
        endReason = "Arrêt demandé par l’utilisateur."
        recorder.begin(if (connectInfo.serviceType != null) "cloud" else "console", connectInfo.videoProfile, autoHevc)
        val probeHost = connectInfo.host.takeIf { connectInfo.serviceType == null }
        synchronized(lock) {
            sampling?.cancel(false)
            probing?.cancel(false)
            val latest = AtomicReference<Double?>(null)
            probing = probeHost?.let { host ->
                probeWorker.scheduleWithFixedDelay({ latest.set(probeConnectMillis(host)) }, 2, 10, TimeUnit.SECONDS)
            }
            val owner = session
            val watchdog = if (allowRetry && probeHost != null && connectInfo.videoProfile.codec == Codec.H265 && codecPreference == CodecPreference.AUTO) {
                com.gpsx.tv.diagnostics.DecoderWatchdog()
            } else null
            sampling =
                sampler.scheduleWithFixedDelay(
                    {
                        recovery?.observe(recorder.networkInfo().transport, android.os.SystemClock.elapsedRealtime())
                        metrics()?.let {
                            val route = audioRouteLabel(it.audioDeviceId)
                            synchronized(lock) {
                                if (owner != null && session === owner) {
                                    recorder.sample(it, route, latest.getAndSet(null))
                                    if (!closed.get() && watchdog?.check(
                                            surface?.isValid == true, it.videoSamplesQueued, it.videoFramesRendered, it.videoDecodedCodec,
                                        ) == true
                                    ) {
                                        worker.execute { retryAvc(owner, connectInfo) }
                                    }
                                }
                            }
                        }
                    },
                    1,
                    1,
                    TimeUnit.SECONDS,
                )
        }
    }

    private fun retryAvc(owner: Session, info: ConnectInfo) {
        synchronized(lock) {
            if (closed.get() || session !== owner || !isStreaming() || surface?.isValid != true) return
            if (metrics()?.videoFramesRendered != 0L) return
            endReason = "Aucune image HEVC, nouvelle tentative H.264."
            publish(RemotePlayPhase.CONNECTING, endReason)
        }
        stopSession()
        if (!closed.get() && snapshot().phase == RemotePlayPhase.CONNECTING) {
            launchSession(info.copy(videoProfile = info.videoProfile.copy(codec = Codec.H264)), "Stream PS5 actif (repli H.264).", allowRetry = false)
        }
    }

    private fun finishTestRecording(logDigest: List<LogDigestEntry> = emptyList()) {
        synchronized(lock) {
            sampling?.cancel(false)
            sampling = null
            probing?.cancel(false)
            probing = null
        }
        runCatching {
            testRecorder?.consoleAdvice()?.let { (transport, hint) ->
                if (transport == "wifi" || transport == "ethernet") {
                    val report = testRecorder.advice()
                    settings?.edit()?.putString("advice_$transport", hint.name)
                        ?.putString("summary_$transport", report.recommendation + " · " + report.summary)
                        ?.putLong("advice_time_$transport", System.currentTimeMillis())?.apply()
                }
            }
        }
        testRecorder?.finish(endReason, logDigest)
    }

    private fun publish(phase: RemotePlayPhase, detail: String, consoleName: String? = snapshot().consoleName) {
        val next = synchronized(lock) {
            snapshot.copy(
                phase = phase,
                detail = detail,
                consoleName = consoleName?.ifBlank { "PS5" },
            )
        }
        publishSnapshot(next)
    }

    private fun updateSnapshot(transform: RemotePlaySnapshot.() -> RemotePlaySnapshot) {
        val next = synchronized(lock) { snapshot.transform() }
        publishSnapshot(next)
    }

    private fun publishSnapshot(next: RemotePlaySnapshot) {
        val callback = synchronized(lock) {
            snapshot = next
            listener
        }
        if (callback != null) main.post { callback(next) }
    }

    private fun decodeAccountId(text: String): ByteArray? {
        val compact = text.trim().replace(" ", "")
        val bytes =
            runCatching {
                if (compact.matches(Regex("[0-9a-fA-F]{16}"))) {
                    compact.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                } else {
                    Base64.decode(compact, Base64.DEFAULT)
                }
            }.getOrNull()
        return bytes?.takeIf { it.size == 8 }
    }

}

private const val SESSION_PORT = 9295
private const val QUICK_PROBE_MILLIS = 800
private const val SURFACE_WAIT_NANOS = 3_000_000_000L
private const val SURFACE_POLL_MILLIS = 20L
private const val LATENCY_PROBE_TIMEOUT_MILLIS = 1_000
private const val PROBE_MILLIS = 1_000
private const val PROBE_INTERVAL_MILLIS = 1_500L
private const val WAKE_TIMEOUT_MILLIS = 60_000L

/**
 * TCP handshake time to the console's session port: one network round trip measured by GPSx
 * itself, to compare with the RTT the console reports. Null when the probe fails.
 */
private fun probeConnectMillis(host: String): Double? =
    runCatching {
        Socket().use {
            val start = System.nanoTime()
            it.connect(InetSocketAddress(host, SESSION_PORT), LATENCY_PROBE_TIMEOUT_MILLIS)
            (System.nanoTime() - start) / 1_000_000.0
        }
    }.getOrNull()

private fun isSessionPortOpen(host: String, timeoutMillis: Int): Boolean =
    runCatching { Socket().use { it.connect(InetSocketAddress(host, SESSION_PORT), timeoutMillis) } }.isSuccess

/**
 * The WAKEUP user credential is the registration key's ASCII hex text (up to
 * the first NUL, at most 8 characters) read as an unsigned 64-bit number.
 */
internal fun wakeupCredential(registKey: ByteArray): Long? {
    val end = registKey.indexOf(0.toByte()).let { if (it >= 0) it else registKey.size }
    if (end == 0 || end > 8) return null
    val text = String(registKey, 0, end, Charsets.US_ASCII)
    return text.toULongOrNull(16)?.toLong()
}

enum class CodecPreference(val label: String) {
    AUTO("Auto"), AVC("H.264"), HEVC("H.265 matériel"),
}

internal fun videoProfileFor(
    quality: StreamQuality,
    hevc: Boolean,
    preference: CodecPreference = CodecPreference.AUTO,
    history: StreamHealth = StreamHealth.UNKNOWN,
): ConnectVideoProfile {
    val profile = if (quality == StreamQuality.AUTO && history == StreamHealth.NETWORK) StreamQuality.HD_720 else quality
    val bitrate = when (profile) {
        StreamQuality.HD_720 -> 10_000
        StreamQuality.ECO -> 6_000
        StreamQuality.BALANCED -> 12_000
        StreamQuality.HIGH -> 20_000
        StreamQuality.ULTRA -> 25_000
        StreamQuality.MAXIMUM -> 30_000
        else -> 15_000
    }
    val hd = profile == StreamQuality.HD_720 || profile == StreamQuality.ECO
    val useHevc = hevc && when (preference) {
        CodecPreference.AUTO -> profile == StreamQuality.AUTO && history != StreamHealth.VIDEO
        CodecPreference.AVC -> false
        CodecPreference.HEVC -> true
    }
    return ConnectVideoProfile(if (hd) 1280 else 1920, if (hd) 720 else 1080, 60, bitrate, if (useHevc) Codec.H265 else Codec.H264)
}

private val PERSONAL_AUDIO_OUTPUTS =
    listOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET,
    )

internal fun bluetoothOutputActive(manager: AudioManager): Boolean =
    manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
    }

/** Output device ID AAudio should target: a connected personal output first, otherwise 0 (system routing). */
internal fun preferredAudioOutput(manager: AudioManager): Int {
    val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
    return PERSONAL_AUDIO_OUTPUTS.firstNotNullOfOrNull { type -> outputs.firstOrNull { it.type == type } }?.id ?: 0
}

internal fun audioOutputTypeLabel(type: Int): String =
    when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth (appel)"
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "haut-parleur"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "casque filaire"
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
        AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_LINE_ANALOG -> "sortie ligne"
        else -> "type $type"
    }
