package com.example.iptvplayer

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class VideoSignal(val mime: String, val width: Int, val height: Int, val fps: Float) {
    val complete get() = mime.isNotBlank() && width > 0 && height > 0 && fps.isFinite() && fps > 0
}

internal enum class DecodeFit { UNKNOWN, HARDWARE, HARDWARE_4K, INCOMPATIBLE }

internal fun lineDecodeFit(
    variants: List<VideoSignal>,
    observed: VideoSignal?,
    classify: (VideoSignal) -> DecodeFit
): DecodeFit {
    val declared = variants.singleOrNull()
    if (variants.size > 1) return DecodeFit.UNKNOWN
    val signal = observed?.takeIf { it.complete } ?: declared ?: return DecodeFit.UNKNOWN
    val fit = if (signal.complete) classify(signal) else DecodeFit.UNKNOWN
    // A previously selected track alone cannot establish that every variant will fail.
    return if (fit == DecodeFit.INCOMPATIBLE && signal != declared) DecodeFit.UNKNOWN else fit
}

internal object DeviceVideoDecoders {
    private val codecs by lazy {
        runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filterNot { it.isEncoder } }
            .getOrNull()
    }
    private val fits = ConcurrentHashMap<VideoSignal, DecodeFit>()

    fun hardwareAccelerated(name: String): Boolean? {
        if (Build.VERSION.SDK_INT < 29) return null
        val codec = codecs?.firstOrNull { it.name == name } ?: return null
        return when {
            codec.isHardwareAccelerated -> true
            codec.isSoftwareOnly -> false
            else -> null
        }
    }

    fun classify(signal: VideoSignal): DecodeFit {
        if (Build.VERSION.SDK_INT < 29 || !signal.complete) return DecodeFit.UNKNOWN
        return fits.getOrPut(signal) {
            val decoders = codecs?.filter { signal.mime in it.supportedTypes }
                ?: return@getOrPut DecodeFit.UNKNOWN
            val supported = decoders.map { decoder ->
                decoder to supportsVideoSignal(decoder, signal)
            }
            when {
                supported.any { (codec, fits) -> fits == true && codec.isHardwareAccelerated } ->
                    if (signal.width >= 3840 && signal.height >= 2160) DecodeFit.HARDWARE_4K else DecodeFit.HARDWARE
                supported.all { (_, fits) -> fits == false } -> DecodeFit.INCOMPATIBLE
                else -> DecodeFit.UNKNOWN
            }
        }
    }

    private fun supportsVideoSignal(codec: MediaCodecInfo, signal: VideoSignal): Boolean? =
        runCatching {
            codec.getCapabilitiesForType(signal.mime).videoCapabilities
                ?.areSizeAndRateSupported(signal.width, signal.height, signal.fps.toDouble())
        }.getOrNull()
}

private val hlsAttribute = Regex("""(?:^|,)([A-Z-]+)=("[^"]*"|[^,]*)""")

internal fun hlsVideoVariants(playlist: String): List<VideoSignal> = playlist.lineSequence()
    .map(String::trim)
    .filter { it.startsWith("#EXT-X-STREAM-INF:") }
    .map { line ->
        val attributes = hlsAttribute.findAll(line.substringAfter(':'))
            .associate { it.groupValues[1] to it.groupValues[2].trim().trim('"') }
        val size = attributes["RESOLUTION"].orEmpty().split('x')
        val mime = attributes["CODECS"].orEmpty().split(',').firstNotNullOfOrNull {
            when (it.trim().substringBefore('.').lowercase(Locale.ROOT)) {
                "avc1", "avc3" -> "video/avc"
                "hev1", "hvc1" -> "video/hevc"
                "av01" -> "video/av01"
                "vp09" -> "video/x-vnd.on2.vp9"
                "dvhe", "dvh1", "dvav", "dva1" -> "video/dolby-vision"
                else -> null
            }
        }
        VideoSignal(mime.orEmpty(), size.getOrNull(0)?.toIntOrNull() ?: 0,
            size.getOrNull(1)?.toIntOrNull() ?: 0, attributes["FRAME-RATE"]?.toFloatOrNull() ?: 0f)
    }.toList()

internal data class PlaybackDiagnostics(
    val attemptId: String = "",
    val line: Int? = null,
    val signal: VideoSignal? = null,
    val hdr: String? = null,
    val hardware: Boolean? = null,
    val decoderMs: Long? = null,
    val firstMediaLoadMs: Long? = null,
    val firstFrameMs: Long? = null,
    val selectionToFrameMs: Long? = null,
    val failureToStartMs: Long? = null,
    val failureToFrameMs: Long? = null,
    val probeHit: Boolean? = null,
    val droppedFrames: Int? = null
) {
    fun update(id: String?, change: (PlaybackDiagnostics) -> PlaybackDiagnostics): PlaybackDiagnostics =
        if (id != null && id == attemptId) change(this) else this
}
