package com.airtv.receiver.ui

internal enum class LiveVideoOutput {
    SURFACE, TEXTURE, FFMPEG, HARDWARE_TEXTURE;

    companion object {
        // Some 32-bit TVs report rendered frames even when both MediaCodec outputs stay black.
        fun order(tvCrate: Boolean, is64Bit: Boolean, okko: Boolean = false): List<LiveVideoOutput> = when {
            !tvCrate -> listOf(SURFACE)
            okko && !is64Bit -> listOf(HARDWARE_TEXTURE, FFMPEG, SURFACE)
            is64Bit -> listOf(SURFACE, TEXTURE, FFMPEG)
            else -> listOf(FFMPEG, SURFACE, TEXTURE)
        }
    }
}

/** Lower the software decoding budget only after repeated bursts of dropped frames. */
internal class SoftwareVideoQuality {
    var height = 1080
        private set
    private var bursts = 0

    fun dropped(count: Int, elapsedMs: Long): Boolean {
        if (height == 540) return false
        bursts = if (elapsedMs in 1..10_000L && count >= 10 && count * 1000L >= elapsedMs * 3) bursts + 1 else 0
        if (bursts < 2) return false
        bursts = 0
        height = if (height == 1080) 720 else 540
        return true
    }
}
