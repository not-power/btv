package com.example.iptvplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackTuningTest {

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
