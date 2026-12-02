package com.example.iptvplayer

/** 面向直播的稳态参数，集中维护以避免播放器各处出现互相冲突的超时值。 */
internal object PlaybackTuning {
    const val MIN_BUFFER_MS = 10_000
    const val MAX_BUFFER_MS = 40_000
    const val START_BUFFER_MS = 750
    const val REBUFFER_MS = 3_000
    const val BACK_BUFFER_MS = 5_000
    const val LIVE_TARGET_OFFSET_MS = 10_000L
    const val INITIAL_TIMEOUT_MS = 18_000L
    const val ALTERNATE_LINE_TIMEOUT_MS = 7_000L
    const val STALL_TIMEOUT_MS = 30_000L
    const val STABLE_PLAYBACK_MS = 15_000L
    const val LOAD_RETRY_COUNT = 5

    fun timeoutMs(
        playbackStarted: Boolean,
        hasAlternate: Boolean = false,
        recentFirstFrameMs: Long? = null
    ): Long = when {
        playbackStarted -> STALL_TIMEOUT_MS
        hasAlternate -> recentFirstFrameMs?.let {
            (it * 2L).coerceIn(3_000L, ALTERNATE_LINE_TIMEOUT_MS)
        } ?: ALTERNATE_LINE_TIMEOUT_MS
        else -> INITIAL_TIMEOUT_MS
    }
}

/** 首帧耗时与失败惩罚同单位，同分时保留测速后的原始顺序。 */
internal fun prioritizePlaybackUrls(
    urls: List<String>,
    firstFrameMs: (String) -> Long? = { null },
    decodeFit: (String) -> DecodeFit = { DecodeFit.UNKNOWN },
    failureCount: (String) -> Int
): List<String> = urls.map { url ->
    val failures = failureCount(url).coerceIn(0, 8)
    val fit = decodeFit(url)
    val bonus = if (fit == DecodeFit.HARDWARE_4K && failures == 0) 500L else 0L
    val score = (firstFrameMs(url) ?: 2_500L) + failures * 5_000L - bonus
    Triple(url, fit == DecodeFit.INCOMPATIBLE, score)
}.sortedWith(compareBy({ it.second }, { it.third })).map { it.first }

internal fun smoothFirstFrameMs(previous: Long?, latest: Long): Long {
    val sample = latest.coerceIn(100L, PlaybackTuning.INITIAL_TIMEOUT_MS)
    return previous?.let { (it * 2 + sample) / 3 } ?: sample
}
