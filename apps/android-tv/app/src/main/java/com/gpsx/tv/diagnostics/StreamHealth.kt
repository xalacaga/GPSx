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
