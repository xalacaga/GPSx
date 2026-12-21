// SPDX-License-Identifier: AGPL-3.0-only

package com.gpsx.tv.remoteplay.cloud

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.gpsx.tv.remoteplay.RemotePlayEngine
import com.metallic.chiaki.lib.Codec
import com.metallic.chiaki.lib.CloudProvisionCallbacks
import com.metallic.chiaki.lib.CloudProvisionRequest
import com.metallic.chiaki.lib.CloudProvisionResult
import com.metallic.chiaki.lib.ConnectInfo
import com.metallic.chiaki.lib.ConnectVideoProfile
import com.metallic.chiaki.lib.ErrorCode
import com.metallic.chiaki.lib.cloudCatalogFetchUnified
import com.metallic.chiaki.lib.cloudCatalogInvalidateCache
import com.metallic.chiaki.lib.cloudProvisionSession
import com.metallic.chiaki.lib.initNativeSsl
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class CloudResolution(val lines: Int, val width: Int, val label: String) {
    HD_720(720, 1280, "720p"),
    FULL_HD_1080(1080, 1920, "1080p"),
}

data class CloudSnapshot(
    val signedIn: Boolean = false,
    val savedAccount: Boolean = false,
    val checkingAccount: Boolean = false,
    val accountIssue: AccountIssue? = null,
    val loading: Boolean = false,
    val provisioning: Boolean = false,
    /** Game being provisioned, shown by the launch screen; empty when no launch is in progress. */
    val launchingTitle: String = "",
    /** Art of the last launched game, kept for the whole launch screen (also after provisioning). */
    val launchArtUrl: String = "",
    val detail: String = "Connectez votre compte PlayStation pour voir le catalogue cloud.",
    val warning: String = "",
    val games: List<CloudGame> = emptyList(),
    val resolution: CloudResolution = CloudResolution.HD_720,
    val bitrateKbps: Int = DEFAULT_BITRATE_KBPS,
)

internal const val DEFAULT_BITRATE_KBPS = 20_000

/**
 * PlayStation Plus cloud gaming: PSN sign-in state, unified catalog and server
 * provisioning through the pinned Pylux engine. The NPSSO token stays in
 * [PsnTokenStore] and is only handed to native code; it is never logged.
 */
class CloudPlayController(context: Context, private val engine: RemotePlayEngine) : AutoCloseable {
    private val appContext = context.applicationContext
    private val tokenStore = PsnTokenStore(appContext)
    private val regionPreferences = appContext.getSharedPreferences(REGION_PREFERENCES, Context.MODE_PRIVATE)
    private val catalogDir = File(appContext.cacheDir, "cloud-catalog")
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "gpsx-cloud").apply { isDaemon = true }
    }
    private val lock = Any()
    private val cancelProvisioning = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private var sslReady = false
    private var listener: ((CloudSnapshot) -> Unit)? = null
    private var snapshot = CloudSnapshot(checkingAccount = true)

    init {
        worker.execute {
            if (tokenStore.load() != null) {
                update { copy(savedAccount = true, detail = "Ouverture du catalogue enregistré…") }
                refreshCatalogOnWorker(forceRefresh = false)
            } else {
                update { copy(checkingAccount = false) }
            }
        }
    }

    fun snapshot(): CloudSnapshot = synchronized(lock) { snapshot }

    fun setListener(value: ((CloudSnapshot) -> Unit)?) {
        val current = synchronized(lock) {
            listener = value
            snapshot
        }
        value?.invoke(current)
    }

    /** Stores a token captured from Sony's sign-in page or typed by the user. */
    fun signIn(rawToken: String): Boolean {
        val npsso = normalizeNpsso(rawToken)
        if (npsso == null) {
            update { copy(detail = "Jeton NPSSO invalide : il doit contenir 64 caractères environ.") }
            return false
        }
        if (closed.get() || snapshot().checkingAccount) return false
        update { copy(checkingAccount = true, accountIssue = null, detail = "Vérification du compte PlayStation…") }
        worker.execute { refreshCatalogOnWorker(forceRefresh = true, candidate = npsso) }
        return true
    }

    fun signOut() {
        if (closed.get() || snapshot().checkingAccount || snapshot().loading) return
        cancelProvisioning.set(true)
        update { copy(checkingAccount = true, signedIn = false, games = emptyList(), detail = "Déconnexion…") }
        worker.execute {
            tokenStore.clear()
            regionPreferences.edit().clear().commit()
            runCatching { cloudCatalogInvalidateCache(catalogDir.absolutePath) }
            update { CloudSnapshot(resolution = resolution, bitrateKbps = bitrateKbps) }
        }
    }

    fun refreshCatalog() {
        val current = snapshot()
        if (closed.get() || current.loading || current.checkingAccount || current.provisioning) return
        update { copy(loading = true, checkingAccount = !signedIn, detail = "Nouvelle vérification…") }
        worker.execute { refreshCatalogOnWorker(forceRefresh = true) }
    }

    fun cycleResolution() {
        update {
            copy(resolution = if (resolution == CloudResolution.HD_720) CloudResolution.FULL_HD_1080 else CloudResolution.HD_720)
        }
    }

    fun play(game: CloudGame) {
        if (!game.playable || !snapshot().signedIn || snapshot().loading || snapshot().provisioning) return
        cancelProvisioning.set(false)
        update { copy(provisioning = true, launchingTitle = game.name, launchArtUrl = game.artUrl, detail = "Réservation d’un serveur pour ${game.name}…") }
        worker.execute {
            val npsso = tokenStore.load()
            if (npsso == null) {
                update {
                    copy(provisioning = false, launchingTitle = "", signedIn = false, savedAccount = false,
                        games = emptyList(), launchArtUrl = "", detail = "Reconnectez votre compte PlayStation.")
                }
                return@execute
            }
            ensureSsl()
            val current = snapshot()
            val bitrateKbps = current.bitrateKbps
            val region =
                storeRegionFor(
                    regionPreferences.getString(KEY_LOCALE, null) ?: defaultLocale(),
                    regionPreferences.getString(KEY_FALLBACK_REGION, "").orEmpty(),
                    regionPreferences.getString(KEY_STORE_LANG, "").orEmpty(),
                    regionPreferences.getBoolean(KEY_NATIVE_MODE, true),
                )
            fun provision() =
                runCatching {
                    cloudProvisionSession(
                        CloudProvisionRequest(
                            serviceType = game.streamServiceType,
                            gameIdentifier = game.streamIdentifier,
                            gameName = game.name,
                            npsso = npsso,
                            storeCountry = region.country,
                            storeLang = region.language,
                            gameLanguage = region.language,
                            ownedEntitlementId = if (game.usesOwnedFastPath) game.entitlementId else "",
                            ownedPlatform = if (game.usesOwnedFastPath) game.platform else "",
                            priorDatacentersJson = regionPreferences.getString(datacenterKey(game), "").orEmpty(),
                            catalogIsForeign = region.catalogIsForeign,
                            resolution = current.resolution.lines,
                            bitrateKbps = bitrateKbps,
                        ),
                        object : CloudProvisionCallbacks {
                            override fun onProgress(stage: String) {
                                update { copy(detail = "${game.name} : ${stage.take(120)}") }
                            }

                            override fun isCancelled(): Boolean = cancelProvisioning.get() || closed.get()
                        },
                    )
                }.getOrNull()
            var result = provision()
            // FACT (GP520 live log, 0.2.11): launches 14 s and 39 s after leaving a game failed with
            // "step10 lock http 401" while Sony was still releasing the previous allocation; a launch a
            // minute later worked. Failures without a known reason are retried a few times after a pause.
            fun failedWithoutKnownReason(attempt: CloudProvisionResult?): Boolean {
                if (attempt == null) return true
                if (attempt.err == 0) return false
                val message = attempt.errorMessage.orEmpty()
                return !requiresNewLogin(message) && provisioningFailureLabel(message) == message.take(200)
            }
            var retry = 0
            while (retry < PROVISION_RETRIES && failedWithoutKnownReason(result) && !cancelProvisioning.get() && !closed.get()) {
                retry++
                update { copy(detail = "${game.name} : Sony libère encore la partie précédente, nouvel essai $retry/$PROVISION_RETRIES dans 15 s…") }
                Thread.sleep(PROVISION_RETRY_DELAY_MILLIS)
                if (!cancelProvisioning.get() && !closed.get()) result = provision()
            }
            if (result == null || result.err != 0 || result.serverIp.isEmpty()) {
                // A plain allocation 401 is also seen while a previous game is being released.
                // Only an explicit account rejection should reopen the sign-in screen here.
                if (requiresNewLogin(result?.errorMessage.orEmpty()) && !cancelProvisioning.get()) {
                    update {
                        copy(signedIn = false, savedAccount = true, provisioning = false, games = emptyList(),
                            launchingTitle = "", launchArtUrl = "", accountIssue = AccountIssue.EXPIRED,
                            detail = AccountIssue.EXPIRED.label)
                    }
                    return@execute
                }
                val reason =
                    result?.errorMessage?.takeIf(String::isNotBlank)?.let { text ->
                        provisioningFailureLabel(text).takeUnless { it == text.take(200) }
                    }
                        ?: result?.let { ErrorCode(it.err).toString() }
                        ?: "le moteur natif a échoué"
                update { copy(provisioning = false, launchingTitle = "", detail = "Échec de la réservation : $reason") }
                return@execute
            }
            // The native flow checks cancellation only between steps, so the final allocation can
            // still succeed after Cancel; never start a stream the user abandoned.
            if (cancelProvisioning.get() || closed.get()) {
                update { copy(provisioning = false, launchingTitle = "", detail = "Réservation annulée.") }
                return@execute
            }
            if (result.datacenterPings.isNotEmpty()) {
                regionPreferences.edit().putString(datacenterKey(game), result.datacenterPings.take(MAX_PREFERENCE_LENGTH)).apply()
            }
            // The engine enters CONNECTING before provisioning ends, so the launch screen stays up between the two.
            engine.startCloud(
                ConnectInfo(
                    ps5 = result.platform == "ps5",
                    host = result.serverIp,
                    registKey = ByteArray(0x10),
                    morning = ByteArray(0x10),
                    videoProfile =
                        ConnectVideoProfile(
                            current.resolution.width,
                            current.resolution.lines,
                            60,
                            bitrateKbps,
                            if (game.streamServiceType == "pscloud") Codec.H265 else Codec.H264,
                        ),
                    serviceType = game.streamServiceType,
                    cloudLaunchSpec = result.launchSpec,
                    cloudHandshakeKey = result.handshakeKey,
                    cloudSessionId = result.sessionId,
                    cloudPort = result.serverPort,
                    cloudPsnWrapperType = result.psnWrapperType,
                    cloudMtuIn = result.mtuIn,
                    cloudMtuOut = result.mtuOut,
                    cloudRttUs = result.rttMs.toLong() * 1000L,
                ),
                game.name,
            )
            update { copy(provisioning = false, launchingTitle = "", detail = "Serveur réservé (${result.rttMs} ms). Démarrage du stream…") }
        }
    }

    fun cancelProvisioning() {
        if (!snapshot().provisioning) return
        cancelProvisioning.set(true)
        update { copy(detail = "Annulation… le moteur s’arrête à la fin de l’étape en cours.") }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        cancelProvisioning.set(true)
        synchronized(lock) { listener = null }
        worker.shutdown()
    }

    private fun refreshCatalogOnWorker(forceRefresh: Boolean, candidate: String? = null) {
        val npsso = candidate ?: tokenStore.load()
        if (npsso == null) {
            update { copy(signedIn = false, loading = false, checkingAccount = false, savedAccount = false,
                games = emptyList(), detail = "Reconnectez votre compte PlayStation.") }
            return
        }
        update { copy(loading = true, accountIssue = null, detail = "Vérification du catalogue PlayStation Plus…") }
        // Never consult another account's cached catalog during replacement.
        val directory = if (candidate == null) catalogDir else File(appContext.cacheDir, "cloud-account-check")
        if (candidate != null) runCatching { cloudCatalogInvalidateCache(directory.absolutePath) }
        ensureSsl()
        directory.mkdirs()
        val error = arrayOfNulls<String>(1)
        val json =
            runCatching {
                cloudCatalogFetchUnified(
                    npsso,
                    if (candidate != null) defaultLocale() else regionPreferences.getString(KEY_LOCALE, null) ?: defaultLocale(),
                    directory.absolutePath,
                    forceRefresh,
                    error,
                )
            }.getOrNull()
        if (candidate != null) runCatching { cloudCatalogInvalidateCache(directory.absolutePath) }
        if (closed.get()) return
        val catalog = json?.let { parseCloudCatalog(it, requireGames = true) }
        if (catalog == null) {
            val issue = accountIssue(error[0])
            update {
                copy(loading = false, checkingAccount = false, accountIssue = issue, detail = issue.label,
                    signedIn = signedIn && issue != AccountIssue.EXPIRED,
                    games = if (issue == AccountIssue.EXPIRED) emptyList() else games)
            }
            return
        }
        if (candidate != null) {
            if (!tokenStore.save(candidate)) {
                update { copy(loading = false, checkingAccount = false, detail = "Stockage chiffré indisponible. Réessayez.") }
                return
            }
            regionPreferences.edit().clear().commit()
            runCatching { cloudCatalogInvalidateCache(catalogDir.absolutePath) }
        }
        regionPreferences.edit()
            .apply { if (catalog.settledLocale.isNotEmpty()) putString(KEY_LOCALE, catalog.settledLocale) }
            .putString(KEY_FALLBACK_REGION, catalog.fallbackRegion)
            .putString(KEY_STORE_LANG, catalog.resolvedStoreLang)
            .putBoolean(KEY_NATIVE_MODE, catalog.nativeMode)
            .apply()
        val playable = catalog.games.count(CloudGame::playable)
        update {
            copy(
                loading = false,
                checkingAccount = false,
                savedAccount = true,
                signedIn = true,
                accountIssue = null,
                games = catalog.games,
                warning = if (catalog.warning.isBlank()) "" else "Catalogue partiel. Actualisez pour réessayer.",
                detail = "$playable jeux jouables dans le catalogue cloud.",
            )
        }
    }

    private fun ensureSsl() {
        if (sslReady) return
        sslReady = runCatching { initNativeSsl(appContext.cacheDir.absolutePath) }.isSuccess
    }

    private fun update(transform: CloudSnapshot.() -> CloudSnapshot) {
        val (next, callback) = synchronized(lock) {
            snapshot = snapshot.transform()
            snapshot to listener
        }
        if (callback != null) main.post { callback(next) }
    }

    private fun datacenterKey(game: CloudGame) = "$KEY_DATACENTERS_PREFIX${game.streamServiceType}"

    private fun defaultLocale(): String = Locale.getDefault().toLanguageTag().ifBlank { "en-US" }

    private companion object {
        const val REGION_PREFERENCES = "gpsx_cloud_region"
        const val KEY_LOCALE = "settled_locale"
        const val KEY_FALLBACK_REGION = "fallback_region"
        const val KEY_STORE_LANG = "resolved_store_lang"
        const val KEY_NATIVE_MODE = "native_mode"
        const val KEY_DATACENTERS_PREFIX = "datacenters_"
        const val MAX_PREFERENCE_LENGTH = 64 * 1024
        const val PROVISION_RETRY_DELAY_MILLIS = 15_000L
        const val PROVISION_RETRIES = 3
    }
}

enum class AccountIssue(val label: String) {
    EXPIRED("Session PlayStation refusée ou expirée. Reconnectez-vous."),
    NETWORK("Service inaccessible. Vérifiez le réseau puis réessayez."),
    LIMITED("Trop de tentatives. Patientez avant de réessayer."),
    UNAVAILABLE("Catalogue indisponible. Réessayez sans supprimer votre compte."),
}

/** Native error details may contain private data. Only fixed labels reach the UI. */
internal fun accountIssue(error: String?): AccountIssue {
    val text = error.orEmpty().lowercase(Locale.ROOT)
    return when {
        "429" in text || "rate limit" in text -> AccountIssue.LIMITED
        "401" in text || requiresNewLogin(text) || "unauthorized" in text -> AccountIssue.EXPIRED
        listOf("timeout", "timed out", "resolve host", "network", "connect to", "offline").any { it in text } -> AccountIssue.NETWORK
        else -> AccountIssue.UNAVAILABLE
    }
}

internal fun requiresNewLogin(message: String): Boolean =
    message.contains("AUTHORIZATION_FAILED", ignoreCase = true) || message.contains("invalid_grant", ignoreCase = true)
