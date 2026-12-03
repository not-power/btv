package com.example.iptvplayer

enum class PictureMode(val label: String) {
    FIT("适应画面"), ZOOM("裁切铺满"), FILL("拉伸铺满");

    companion object {
        fun fromStored(value: String?): PictureMode = entries.firstOrNull { it.name == value } ?: FIT
    }
}

internal fun untriedPlaybackLines(urls: List<String>, current: Int, failed: Set<String>): List<String> =
    (1 until urls.size).map { urls[(current + it).mod(urls.size)] }
        .filter { it != urls.getOrNull(current) && it !in failed }.distinct()

internal class SleepTimer {
    var deadline: Long? = null
        private set
    var durationMinutes: Int = 0
        private set

    fun set(minutes: Int, now: Long) {
        require(minutes in listOf(0, 15, 30, 60, 90, 120))
        durationMinutes = minutes
        deadline = if (minutes == 0) null else now + minutes * 60_000L
    }

    fun remainingMinutes(now: Long): Int? = deadline?.let {
        ((it - now).coerceAtLeast(0) + 59_999L).div(60_000L).toInt()
    }

    fun isExpired(now: Long): Boolean = deadline?.let { now >= it } ?: false
}
