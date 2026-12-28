package com.airtv.receiver.ui

internal enum class LiveVideoOutput {
    SURFACE, TEXTURE, FFMPEG;

    companion object {
        // Some 32-bit TVs report rendered frames even when both MediaCodec outputs stay black.
        fun order(tvCrate: Boolean, is64Bit: Boolean): List<LiveVideoOutput> = when {
            !tvCrate -> listOf(SURFACE)
            is64Bit -> listOf(SURFACE, TEXTURE, FFMPEG)
            else -> listOf(FFMPEG, SURFACE, TEXTURE)
        }
    }
}
