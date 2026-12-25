package com.displayswarm.client

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import kotlin.math.roundToInt

/**
 * Whether to tell the host this phone takes HEVC. Every phone lists some HEVC
 * decoder, but a software one, or a hardware one too small or too slow for this
 * panel, would turn the offer into a stuttering or black stream.
 */
object HevcSupport {
    private const val MIME = "video/hevc"

    /**
     * [accelerated] is `MediaCodecInfo.isHardwareAccelerated`, null before
     * Android 10, where only the name is left: these are the platform's and
     * vendors' software decoders.
     */
    fun isHardware(name: String, accelerated: Boolean?): Boolean {
        if (accelerated != null) return accelerated
        val n = name.lowercase()
        return !(n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.startsWith("c2.google.") ||
            n.startsWith("omx.ffmpeg.") || ".sw." in n || n.endsWith(".sw"))
    }

    /**
     * Decoders state their limits for aligned sizes and crop the rest, so an
     * unaligned panel (1080 rows with 16-row blocks) is rounded up before asking.
     */
    fun alignUp(value: Int, alignment: Int): Int =
        if (alignment <= 1) value else (value + alignment - 1) / alignment * alignment

    /** 59.94 Hz and 60.000004 Hz panels are both "60" to a decoder's limits. */
    fun frameRate(refreshMhz: Long): Int = (refreshMhz / 1000.0).roundToInt().coerceAtLeast(1)

    /** True if a hardware HEVC decoder takes [width] x [height] at [refreshMhz]. */
    fun available(width: Int, height: Int, refreshMhz: Long): Boolean = try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { decodes(it, width, height, refreshMhz) }
    } catch (_: Exception) {
        false
    }

    private fun decodes(info: MediaCodecInfo, width: Int, height: Int, refreshMhz: Long): Boolean {
        if (info.isEncoder) return false
        val type = info.supportedTypes.firstOrNull { it.equals(MIME, ignoreCase = true) } ?: return false
        if (!isHardware(info.name, if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else null)) return false
        val caps = info.getCapabilitiesForType(type).videoCapabilities ?: return false
        return caps.areSizeAndRateSupported(
            alignUp(width, caps.widthAlignment),
            alignUp(height, caps.heightAlignment),
            frameRate(refreshMhz).toDouble()
        )
    }
}
