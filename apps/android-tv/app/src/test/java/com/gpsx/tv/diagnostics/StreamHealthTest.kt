package com.gpsx.tv.diagnostics

import com.gpsx.tv.remoteplay.CodecPreference
import com.gpsx.tv.remoteplay.videoProfileFor
import com.gpsx.tv.ui.StreamQuality
import com.metallic.chiaki.lib.Codec
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamHealthTest {
    private val good = List(30) {
        StreamSample(it.toDouble(), 60.0, 14.0, 5.0, 0.0, 0, 1920, 1080, videoFramesRendered = it * 60L)
    }

    @Test fun diagnoses() {
        assertEquals(StreamHealth.UNKNOWN, health(good.take(4)))
        assertEquals(StreamHealth.STABLE, health(good))
        assertEquals(StreamHealth.NETWORK, health(good.map { it.copy(packetLoss = 0.02) }))
        assertEquals(StreamHealth.VIDEO, health(good.map { it.copy(videoDecodeLatencyMs = 20.0) }))
        assertEquals(StreamHealth.AUDIO, health(good + good.last().copy(audioUnderflows = 1)))
        assertEquals(StreamHealth.CADENCE, health(good.map { it.copy(fps = 45.0) }))
        assertEquals(listOf(3.0), rttChanges(listOf(good[0], good[1].copy(rttMs = 8.0), good[15])))
    }

    @Test fun profilesAndOverrides() {
        assertEquals(listOf(15, 10, 15, 6, 12, 20, 25, 30), StreamQuality.entries.map { videoProfileFor(it, true).bitrate / 1000 })
        assertEquals(720, videoProfileFor(StreamQuality.AUTO, true, history = StreamHealth.NETWORK).height)
        assertEquals(Codec.H264, videoProfileFor(StreamQuality.AUTO, true, history = StreamHealth.VIDEO).codec)
        assertEquals(Codec.H264, videoProfileFor(StreamQuality.AUTO, false, CodecPreference.HEVC).codec)
        assertEquals(Codec.H264, videoProfileFor(StreamQuality.AUTO, true, CodecPreference.AVC).codec)
        assertEquals(Codec.H265, videoProfileFor(StreamQuality.HIGH, true, CodecPreference.HEVC, StreamHealth.NETWORK).codec)
    }

    @Test fun oneRetryOnlyForContinuousBlackHevc() {
        val watch = DecoderWatchdog()
        repeat(15) { assertEquals(false, watch.check(true, 10, 0, 1)) }
        repeat(9) { assertEquals(false, watch.check(true, 10, 0, 2)) }
        assertEquals(false, watch.check(false, 10, 0, 2))
        repeat(9) { assertEquals(false, watch.check(true, 10, 0, 2)) }
        assertEquals(true, watch.check(true, 10, 0, 2))
        repeat(15) { assertEquals(false, watch.check(true, 10, 0, 2)) }
        val visible = DecoderWatchdog()
        repeat(15) { assertEquals(false, visible.check(true, 10, 1, 2)) }
    }
}
