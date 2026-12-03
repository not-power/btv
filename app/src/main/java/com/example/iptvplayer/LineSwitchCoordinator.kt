package com.example.iptvplayer

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

internal enum class ProbeResult { REACHABLE, UNAVAILABLE, RATE_LIMITED }

internal class LineSwitchCoordinator(
    private val scope: CoroutineScope,
    private val probe: suspend (String) -> ProbeResult,
    private val probeDelayMs: Long = 500
) {
    private var attemptId: String? = null
    private var timeout: Job? = null
    private var probeJob: Job? = null
    private var probed = true
    private var rateLimited = false
    private val reachable = mutableSetOf<String>()

    fun reset() {
        suspendWork()
        reachable.clear()
        rateLimited = false
    }

    fun start(id: String) {
        suspendWork()
        attemptId = id
        probed = false
    }

    fun armTimeout(waitMs: Long, onTimeout: (String) -> Unit) {
        cancelTimeout()
        val id = attemptId ?: return
        timeout = scope.launch {
            delay(waitMs.coerceAtLeast(1))
            if (attemptId == id) onTimeout(id)
        }
    }

    fun cancelTimeout() {
        timeout?.cancel()
        timeout = null
    }

    fun probeBackup(enabled: Boolean, candidates: List<String>, canProbe: (String) -> Boolean) {
        val id = attemptId ?: return
        if (!enabled || probed || rateLimited) return
        val url = candidates.firstOrNull { it !in reachable && canProbe(it) } ?: return
        probed = true
        probeJob = scope.launch {
            delay(probeDelayMs)
            val result = probe(url)
            if (attemptId != id) return@launch
            when (result) {
                ProbeResult.REACHABLE -> reachable.add(url)
                ProbeResult.RATE_LIMITED -> rateLimited = true
                ProbeResult.UNAVAILABLE -> Unit
            }
        }
    }

    fun endStartup() {
        probeJob?.cancel()
        probeJob = null
        probed = true
    }

    fun suspendWork() {
        endStartup()
        cancelTimeout()
        attemptId = null
    }

    fun acceptFailure(id: String): Boolean {
        if (attemptId != id) return false
        suspendWork()
        return true
    }

    fun choose(candidates: List<String>, compatible: (String) -> Boolean): String? =
        candidates.firstOrNull { it in reachable && compatible(it) } ?: candidates.firstOrNull()

    fun wasProbed(url: String): Boolean = url in reachable
}

private val probeClient by lazy {
    sharedHttpClient.newBuilder().callTimeout(1_200, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false).build()
}

internal fun isHlsLineUrl(url: String): Boolean =
    url.toHttpUrlOrNull()?.encodedPath?.endsWith(".m3u8", ignoreCase = true) == true

internal suspend fun probeHlsLine(url: String): ProbeResult {
    val parsed = url.toHttpUrlOrNull() ?: return ProbeResult.UNAVAILABLE
    val request = Request.Builder().url(parsed).header("User-Agent", APP_USER_AGENT).build()
    return try {
        probeClient.newCall(request).readCancellable { response ->
            when {
                response.code == 429 -> ProbeResult.RATE_LIMITED
                !response.isSuccessful -> ProbeResult.UNAVAILABLE
                else -> {
                    val source = response.body?.source() ?: return@readCancellable ProbeResult.UNAVAILABLE
                    val buffer = okio.Buffer()
                    while (buffer.size < 8_192L) {
                        if (source.read(buffer, 8_192L - buffer.size) == -1L) break
                    }
                    val prefix = buffer.readUtf8().trimStart('\uFEFF', ' ', '\r', '\n')
                    if (prefix.startsWith("#EXTM3U") && prefix.lineSequence().any { it.startsWith("#EXT-X-") })
                        ProbeResult.REACHABLE else ProbeResult.UNAVAILABLE
                }
            }
        }
    } catch (_: IOException) {
        ProbeResult.UNAVAILABLE
    }
}

@UnstableApi
internal fun terminalStartupHttpCode(error: Throwable): Int? =
    generateSequence(error) { it.cause }.filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
        .firstOrNull()?.responseCode?.takeIf { it == 401 || it == 403 || it == 404 || it == 410 }

@UnstableApi
internal class LiveStartupLoadPolicy : DefaultLoadErrorHandlingPolicy(PlaybackTuning.LOAD_RETRY_COUNT) {
    @Volatile var startingLive: Boolean = false

    override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        if (startingLive && terminalStartupHttpCode(info.exception) != null) C.TIME_UNSET
        else super.getRetryDelayMsFor(info)

    override fun getFallbackSelectionFor(
        options: LoadErrorHandlingPolicy.FallbackOptions,
        info: LoadErrorHandlingPolicy.LoadErrorInfo
    ): LoadErrorHandlingPolicy.FallbackSelection? =
        if (startingLive && terminalStartupHttpCode(info.exception) != null) null
        else super.getFallbackSelectionFor(options, info)
}
