package com.example.iptvplayer

import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

class SwitchBenchmarkTest {
    @Test fun localHttp404ToBackupFirstFrame() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("switchBenchmark") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val clip = instrumentation.context.assets.open("switch-test.mp4").use { it.readBytes() }
        val selectionToFrame = mutableListOf<Long>()
        val failureToRequest = mutableListOf<Long>()
        val failureToFirstFrame = mutableListOf<Long>()
        val failedRequests = mutableListOf<Int>()
        repeat(10) { sample ->
            val failedAt = AtomicLong(0)
            val backupAt = AtomicLong(0)
            val requests = AtomicInteger()
            MockWebServer().use { server ->
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        if (request.path?.endsWith(".ts") == true) {
                            failedAt.compareAndSet(0, SystemClock.elapsedRealtime())
                            requests.incrementAndGet()
                            MockResponse().setResponseCode(404)
                        } else {
                            backupAt.compareAndSet(0, SystemClock.elapsedRealtime())
                            MockResponse().setHeader("Content-Type", "video/mp4").setBody(Buffer().write(clip))
                        }
                }
                val channel = Channel("benchmark-$sample", "benchmark", listOf(
                    server.url("/missing-$sample.ts").toString(), server.url("/backup-$sample.mp4").toString()
                ))
                val previous = AppLog.all()
                val start = SystemClock.elapsedRealtime()
                ActivityScenario.launch<PlayerActivity>(PlayerActivity.createIntent(instrumentation.targetContext, channel)).use {
                    val deadline = start + 16_000
                    while (SystemClock.elapsedRealtime() < deadline &&
                        AppLog.all().none { it !in previous && it.contains("线路 2 首帧") }) {
                        SystemClock.sleep(10)
                    }
                    val frame = SystemClock.elapsedRealtime()
                    assertTrue("Missing first frame in sample $sample", frame < deadline)
                    assertTrue(failedAt.get() in start..backupAt.get())
                    selectionToFrame += frame - start
                    failureToRequest += backupAt.get() - failedAt.get()
                    failureToFirstFrame += frame - failedAt.get()
                    failedRequests += requests.get()
                }
            }
        }
        fun percentiles(values: List<Long>): String {
            val sorted = values.sorted()
            return listOf(0.50, 0.95).joinToString("/") { sorted[ceil(sorted.size * it).toInt() - 1].toString() }
        }
        Log.i("BtvSwitchBenchmark", "${BuildConfig.VERSION_NAME} samples=10 " +
            "selectionToFrameMs=${percentiles(selectionToFrame)} " +
            "failureToRequestMs=${percentiles(failureToRequest)} " +
            "failureToFrameMs=${percentiles(failureToFirstFrame)} failingRequests=${failedRequests.sum()}")
    }
}
