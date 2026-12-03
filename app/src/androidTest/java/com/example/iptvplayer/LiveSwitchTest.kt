package com.example.iptvplayer

import android.view.KeyEvent
import androidx.test.core.app.ActivityScenario
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit

class LiveSwitchTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun rejectedLiveLineSwitchesOnceAndGroupPickerReturnsOneLayerAtATime() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val clip = instrumentation.context.assets.open("switch-test.mp4").use { it.readBytes() }
        val failed = AtomicInteger()
        val backup = AtomicInteger()
        val oldChannels = ChannelCache.channels
        val oldProbe = parallelLineProbeEnabled(context)
        setParallelLineProbe(context, false)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/missing.ts" -> {
                        failed.incrementAndGet()
                        MockResponse().setResponseCode(404)
                    }
                    "/backup.mp4" -> {
                        backup.incrementAndGet()
                        MockResponse().setHeader("Content-Type", "video/mp4").setBody(Buffer().write(clip))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val urls = listOf(server.url("/missing.ts").toString(), server.url("/backup.mp4").toString())
            val channel = Channel("切线测试", "测试一组", urls)
            val others = listOf(Channel("另一个频道", "测试二组", listOf(urls.last())))
            try {
                ChannelCache.replaceChannels(listOf(channel) + others)
                val logBefore = AppLog.all()
                ActivityScenario.launch<PlayerActivity>(PlayerActivity.createIntent(context, channel)).use { scenario ->
                    compose.waitUntil(12_000) { AppLog.all().any { it !in logBefore && it.contains("线路 2 首帧") } }
                    assertEquals(1, failed.get())
                    assertEquals(1, backup.get())
                    fun key(code: Int) = scenario.onActivity {
                        it.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                        it.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                    }
                    key(KeyEvent.KEYCODE_DPAD_LEFT)
                    compose.onNodeWithText("全部频道").assertIsDisplayed()
                    key(KeyEvent.KEYCODE_DPAD_RIGHT)
                    compose.onNodeWithText("选择分组").assertIsDisplayed()
                    scenario.onActivity {
                        assertFalse(it.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP)))
                    }
                    key(KeyEvent.KEYCODE_BACK)
                    compose.onNodeWithText("全部频道").assertIsDisplayed()
                    key(KeyEvent.KEYCODE_DPAD_RIGHT)
                    key(KeyEvent.KEYCODE_DPAD_DOWN)
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                    compose.onNodeWithText("测试一组").assertIsDisplayed()
                    key(KeyEvent.KEYCODE_BACK)
                    key(KeyEvent.KEYCODE_DPAD_LEFT)
                    compose.onNodeWithText("测试一组").assertIsDisplayed()
                }
            } finally {
                ChannelCache.replaceChannels(oldChannels)
                setParallelLineProbe(context, oldProbe)
            }
        }
    }

    @Test fun optedInProbePromotesReachableHlsWhileSlowPrimaryIsOpening() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val segment = instrumentation.context.assets.open("switch-test.ts").use { it.readBytes() }
        val hlsRequests = AtomicInteger()
        val regularBackup = AtomicInteger()
        val previous = parallelLineProbeEnabled(context)
        setParallelLineProbe(context, true)
        try {
            MockWebServer().use { server ->
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                        "/slow.ts" -> MockResponse().setResponseCode(404).setHeadersDelay(1_800, TimeUnit.MILLISECONDS)
                        "/regular.ts" -> {
                            regularBackup.incrementAndGet()
                            MockResponse().setResponseCode(404)
                        }
                        "/known.m3u8" -> {
                            hlsRequests.incrementAndGet()
                            MockResponse().setHeader("Content-Type", "application/vnd.apple.mpegurl")
                                .setBody("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXTINF:2.0,\nswitch.ts\n#EXT-X-ENDLIST\n")
                        }
                        "/switch.ts" -> MockResponse().setHeader("Content-Type", "video/mp2t")
                            .setBody(Buffer().write(segment))
                        else -> MockResponse().setResponseCode(404)
                    }
                }
                val channel = Channel("备用探测", "测试", listOf("/slow.ts", "/regular.ts", "/known.m3u8")
                    .map { server.url(it).toString() })
                val original = AppLog.all()
                ActivityScenario.launch<PlayerActivity>(PlayerActivity.createIntent(context, channel)).use {
                    compose.waitUntil(12_000) { AppLog.all().any { it !in original && it.contains("线路 3 首帧") } }
                    assertEquals(2, hlsRequests.get())
                    assertEquals(0, regularBackup.get())
                }
            }
        } finally {
            setParallelLineProbe(context, previous)
        }
    }
}
