package com.example.iptvplayer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class LineSwitchCoordinatorTest {
    @Test fun compatibleModeDoesNotProbeAndKnownBackupWins() = runBlocking {
        val calls = mutableListOf<String>()
        val coordinator = LineSwitchCoordinator(this, { calls += it; ProbeResult.REACHABLE }, 0)
        val options = listOf("not-hls", "backup", "last")
        coordinator.start("first")
        coordinator.probeBackup(false, options) { true }
        yield()
        assertTrue(calls.isEmpty())
        coordinator.probeBackup(true, options) { it != "not-hls" }
        coordinator.probeBackup(true, options) { true }
        yield()
        assertEquals(listOf("backup"), calls)
        assertEquals("backup", coordinator.choose(options) { true })
        assertEquals("not-hls", coordinator.choose(options) { false })
        assertTrue(coordinator.acceptFailure("first"))
        assertFalse(coordinator.acceptFailure("first"))
        coordinator.reset()
        assertEquals("not-hls", coordinator.choose(options) { true })
    }

    @Test fun changingAttemptsCancelsAnUnfinishedProbeWithoutWaitingForIt() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val coordinator = LineSwitchCoordinator(this, {
            started.complete(Unit)
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }, 0)
        coordinator.start("first")
        coordinator.probeBackup(true, listOf("slow")) { true }
        withTimeout(1_000) { started.await() }
        assertEquals("next", coordinator.choose(listOf("next", "slow")) { true })
        coordinator.start("second")
        withTimeout(1_000) { cancelled.await() }
        assertFalse(coordinator.acceptFailure("first"))
        coordinator.suspendWork()
        assertFalse(coordinator.acceptFailure("second"))
    }

    @Test fun rateLimitStopsFurtherProbesForThisSelection() = runBlocking {
        var calls = 0
        val coordinator = LineSwitchCoordinator(this, { calls++; ProbeResult.RATE_LIMITED }, 0)
        coordinator.start("first")
        coordinator.probeBackup(true, listOf("backup")) { true }
        yield()
        coordinator.start("second")
        coordinator.probeBackup(true, listOf("another")) { true }
        yield()
        assertEquals(1, calls)
        coordinator.reset()
    }

    @Test fun probeDistinguishesHlsHtmlAndHttpRateLimit() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("#EXTM3U\n#EXT-X-VERSION:3\n"))
            server.enqueue(MockResponse().setBody("<html>access denied</html>"))
            server.enqueue(MockResponse().setResponseCode(429))
            val url = server.url("/live.m3u8?token=fixture").toString()
            assertTrue(isHlsLineUrl(url))
            assertFalse(isHlsLineUrl(server.url("/live.ts?type=m3u8").toString()))
            assertEquals(ProbeResult.REACHABLE, probeHlsLine(url))
            assertEquals(ProbeResult.UNAVAILABLE, probeHlsLine(url))
            assertEquals(ProbeResult.RATE_LIMITED, probeHlsLine(url))
            assertEquals(3, server.requestCount)
        }
    }
}
