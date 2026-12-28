package com.airtv.receiver.ui

internal class LiveVideoStart(private val compatibility: Boolean) {
    enum class Action { NONE, SWITCH_OUTPUT, SITE_PLAYER }

    private var hasFrame = false
    private var blackSamples = 0

    fun rendered() {
        hasFrame = true
    }

    // Only classify a sustained, nearly uniform black picture. Failed reads are inconclusive.
    fun sample(pixels: IntArray) {
        if (hasFrame && pixels.isNotEmpty() && pixels.all {
                (it shr 16 and 255) <= 12 && (it shr 8 and 255) <= 12 && (it and 255) <= 12
            }) {
            blackSamples++
        } else {
            blackSamples = 0
        }
    }

    fun timeout(isPlaying: Boolean): Action = when {
        !isPlaying || (hasFrame && blackSamples < 3) -> Action.NONE
        compatibility -> Action.SITE_PLAYER
        else -> Action.SWITCH_OUTPUT
    }
}
