// SPDX-License-Identifier: AGPL-3.0-only
package com.gpsx.tv.diagnostics

import kotlin.math.abs

internal enum class StreamHealth(val label: String) {
    UNKNOWN("Mesure en cours"), STABLE("Stable"), NETWORK("Réseau instable"),
    VIDEO("Décodage lent"), AUDIO("Coupures audio"), CADENCE("Cadence faible"),
}

// Changes in sampled RTT, not packet arrival jitter.
internal fun rttChanges(samples: List<StreamSample>): List<Double> =
    samples.zipWithNext { a, b ->
        if (a.rttMs > 0 && b.rttMs > 0 && b.tSeconds - a.tSeconds in 0.5..2.5) abs(b.rttMs - a.rttMs) else null
    }.filterNotNull()

internal fun health(samples: List<StreamSample>): StreamHealth {
    if (samples.size < 5) return StreamHealth.UNKNOWN
    val first = samples.first()
    val last = samples.last()
    val slowNetwork = samples.count { it.packetLoss >= 0.01 || it.rttMs >= 50 }
    val slowVideo = samples.count { it.videoDecodeLatencyMs >= 16.67 || it.videoQueueDepth >= 4 }
    val late = last.videoFramesDroppedLate - first.videoFramesDroppedLate
    val rendered = last.videoFramesRendered - first.videoFramesRendered
    return when {
        slowNetwork * 5 >= samples.size || rttChanges(samples).count { it >= 15 } * 5 >= samples.size -> StreamHealth.NETWORK
        slowVideo * 5 >= samples.size || (late >= 3 && late > rendered / 50) -> StreamHealth.VIDEO
        last.audioUnderflows > first.audioUnderflows -> StreamHealth.AUDIO
        samples.count { it.fps in 1.0..54.0 } * 5 >= samples.size -> StreamHealth.CADENCE
        rendered <= 0 -> StreamHealth.UNKNOWN
        else -> StreamHealth.STABLE
    }
}

/** A single retry is possible only for a local Auto HEVC session that never displayed video. */
internal class DecoderWatchdog {
    private var consecutive = 0
    private var requested = false

    fun check(hasSurface: Boolean, queued: Long, rendered: Long, codec: Int): Boolean {
        if (requested) return false
        consecutive = if (hasSurface && queued > 0 && rendered == 0L && codec == 2) consecutive + 1 else 0
        if (consecutive < 10) return false
        requested = true
        return true
    }
}

internal data class SessionAdvice(
    val samples: Int,
    val issue: StreamHealth,
    val networkP95: Int?,
    val decoderP95: Int?,
    val queueP95: Int?,
    val suggestedAudio: Int?,
) {
    val ready get() = samples >= 30 && issue != StreamHealth.UNKNOWN
    val recommendation get() = when {
        !ready -> "Mesure en cours · ${samples.coerceAtMost(30)}/30 s utiles"
        issue == StreamHealth.NETWORK -> "Réseau irrégulier · essayer 720p60 ou Ethernet"
        issue == StreamHealth.VIDEO -> "Décodage en retard · essayer H.264 ou 720p60"
        issue == StreamHealth.AUDIO && suggestedAudio != null -> "Coupures · essayer un tampon de $suggestedAudio ms"
        issue == StreamHealth.AUDIO -> "Coupures · vérifier la sortie audio"
        issue == StreamHealth.CADENCE -> "Cadence irrégulière · vérifier le mode 60 Hz"
        else -> "Flux stable · conserver les réglages"
    }
    val summary get() = "P95 · RTT ${networkP95 ?: "—"} ms · décodage ${decoderP95 ?: "—"} ms · file ${queueP95 ?: "—"}"
}

internal fun sessionAdvice(samples: List<StreamSample>): SessionAdvice {
    val recent = samples.takeLast(120).filter { it.tSeconds >= 5 }
    val state = if (recent.size >= 30 && recent.last().videoFramesRendered > recent.first().videoFramesRendered)
        health(recent) else StreamHealth.UNKNOWN
    fun p95(values: List<Double>) = percentile(values, 95.0)?.let { kotlin.math.ceil(it).toInt() }
    val target = recent.lastOrNull()?.audioTargetMs ?: -1
    val increase = if (state == StreamHealth.AUDIO && target > 0) listOf(40, 60, 80).firstOrNull { it > target } else null
    return SessionAdvice(
        recent.size, state,
        p95(recent.map { it.rttMs }.filter { it.isFinite() && it > 0 }),
        p95(recent.map { it.videoDecodeLatencyMs }.filter { it.isFinite() && it > 0 }),
        p95(recent.map { it.videoQueueDepth.toDouble() }.filter { it >= 0 }), increase,
    )
}

/** One reconnect per manual start. Only a lost local link permits an automatic retry. */
internal class LinkRecovery(private val original: String) {
    private var used = false
    private var lost: Long? = null

    @Synchronized fun observe(transport: String, now: Long) {
        if (transport == "none") lost = now
    }

    @Synchronized fun claim(now: Long, reason: Int, streaming: Boolean, local: Boolean): Boolean {
        val loss = lost ?: return false
        // Pylux ca87a49 STREAM_CONNECTION_UNKNOWN. Excludes remote disconnect, shutdown and auth.
        if (used || !streaming || !local || reason != 10 || now - loss !in 0L..15_000L ||
            (original != "wifi" && original != "ethernet")) return false
        used = true
        return true
    }

    fun restored(transport: String) = transport == original
}
