package com.airtv.receiver.ui

internal class LiveVideoStart(private val compatibility: Boolean) {
    enum class Action { NONE, SWITCH_OUTPUT, SHOW_ERROR }

    private var hasFrame = false

    fun rendered() {
        hasFrame = true
    }

    fun timeout(isPlaying: Boolean): Action = when {
        hasFrame || !isPlaying -> Action.NONE
        compatibility -> Action.SHOW_ERROR
        else -> Action.SWITCH_OUTPUT
    }
}
