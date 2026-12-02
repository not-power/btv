package com.example.iptvplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackTuningTest {
    @Test
    fun hardware4kWinsCloseCallsButSpeedAndFailuresStillMatter() {
        val urls = listOf("HD", "UHD", "unsupported")
        val fit = mapOf("UHD" to DecodeFit.HARDWARE_4K, "unsupported" to DecodeFit.INCOMPATIBLE)
        fun order(uhdMs: Long, failures: Int = 0) = prioritizePlaybackUrls(
            urls,
            firstFrameMs = { if (it == "UHD") uhdMs else 1_000L },
            decodeFit = { fit[it] ?: DecodeFit.UNKNOWN }
        ) { if (it == "UHD") failures else 0 }

        assertEquals(listOf("UHD", "HD", "unsupported"), order(1_400L))
        assertEquals(listOf("HD", "UHD", "unsupported"), order(1_700L))
        assertEquals(listOf("HD", "UHD", "unsupported"), order(1_400L, 1))
    }

    @Test
    fun hlsVariantsDoNotTurnAnAdaptiveLineIntoSingleTrackEvidence() {
        val variants = hlsVideoVariants("""
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=16000000,RESOLUTION=3840x2160,CODECS="hvc1.2.4.L153,mp4a.40.2",FRAME-RATE=50
            uhd.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2",FRAME-RATE=25
            hd.m3u8
        """.trimIndent())
        assertEquals(listOf(
            VideoSignal("video/hevc", 3840, 2160, 50f),
            VideoSignal("video/avc", 1920, 1080, 25f)
        ), variants)
        assertEquals(DecodeFit.UNKNOWN, lineDecodeFit(variants, variants.first()) { DecodeFit.INCOMPATIBLE })
        assertEquals(DecodeFit.UNKNOWN, lineDecodeFit(emptyList(), variants.first()) { DecodeFit.INCOMPATIBLE })
        assertEquals(DecodeFit.UNKNOWN, lineDecodeFit(variants.take(1), null) { DecodeFit.UNKNOWN })
        assertEquals(DecodeFit.UNKNOWN, lineDecodeFit(emptyList(), variants.first().copy(mime = "")) { error("Unknown codec") })
        assertEquals(DecodeFit.INCOMPATIBLE, lineDecodeFit(variants.take(1), null) { DecodeFit.INCOMPATIBLE })
    }

    @Test
    fun oldAttemptEventsCannotPopulateTheNewAttempt() {
        val current = PlaybackDiagnostics(attemptId = "attempt-2", line = 2)
        assertEquals(current, current.update("attempt-1") { it.copy(droppedFrames = 12) })
        assertEquals(current, current.update(null) { it.copy(firstFrameMs = 100) })
        assertEquals(3, current.update("attempt-2") { it.copy(droppedFrames = 3) }.droppedFrames)
    }

    @Test
    fun bufferProfile_prioritizesStablePlayback() {
        assertTrue(PlaybackTuning.MIN_BUFFER_MS >= PlaybackTuning.REBUFFER_MS)
        assertTrue(PlaybackTuning.MAX_BUFFER_MS > PlaybackTuning.MIN_BUFFER_MS)
        assertTrue(PlaybackTuning.REBUFFER_MS > PlaybackTuning.START_BUFFER_MS)
        assertTrue(PlaybackTuning.STALL_TIMEOUT_MS > PlaybackTuning.INITIAL_TIMEOUT_MS)
    }

    @Test
    fun timeout_usesLongerRecoveryWindowAfterPlaybackStarts() {
        assertEquals(PlaybackTuning.INITIAL_TIMEOUT_MS, PlaybackTuning.timeoutMs(false))
        assertEquals(PlaybackTuning.STALL_TIMEOUT_MS, PlaybackTuning.timeoutMs(true))
        assertEquals(PlaybackTuning.ALTERNATE_LINE_TIMEOUT_MS, PlaybackTuning.timeoutMs(false, true))
        assertEquals(PlaybackTuning.STALL_TIMEOUT_MS, PlaybackTuning.timeoutMs(true, true))
        assertEquals(3_000L, PlaybackTuning.timeoutMs(false, true, 700L))
        assertEquals(6_000L, PlaybackTuning.timeoutMs(false, true, 3_000L))
        assertEquals(18_000L, PlaybackTuning.timeoutMs(false, false, 700L))
    }

    @Test
    fun linePriority_prefersLowerFailureCountAndKeepsStableOrder() {
        val urls = listOf("first", "second", "third")
        val failures = mapOf("first" to 2, "second" to 0, "third" to 0)

        assertEquals(
            listOf("second", "third", "first"),
            prioritizePlaybackUrls(urls) { failures[it] ?: 0 }
        )
    }

    @Test
    fun smartPriorityUsesFirstFrameAndPenalizesFailedLines() {
        val times = mapOf("slow" to 5_500L, "fast" to 800L, "unreliable" to 200L)
        val urls = listOf("slow", "unreliable", "unknown", "fast")
        assertEquals(listOf("fast", "unknown", "unreliable", "slow"),
            prioritizePlaybackUrls(urls, times::get) { if (it == "unreliable") 1 else 0 })
        assertEquals(1_500L, smoothFirstFrameMs(1_200L, 2_100L))
    }
}
