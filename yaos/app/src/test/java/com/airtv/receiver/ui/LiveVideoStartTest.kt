package com.airtv.receiver.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class LiveVideoStartTest {
    @Test
    fun `a first frame cancels recovery even if the timeout is already queued`() {
        val start = LiveVideoStart(compatibility = false)
        start.rendered()
        assertEquals(LiveVideoStart.Action.NONE, start.timeout(isPlaying = true))
    }

    @Test
    fun `a pause or buffering does not trigger a restart`() {
        val start = LiveVideoStart(compatibility = false)
        assertEquals(LiveVideoStart.Action.NONE, start.timeout(isPlaying = false))
        assertEquals(LiveVideoStart.Action.SWITCH_OUTPUT, start.timeout(isPlaying = true))
    }

    @Test
    fun `audio without a picture cannot loop through recovery`() {
        val start = LiveVideoStart(compatibility = true)
        assertEquals(LiveVideoStart.Action.SHOW_ERROR, start.timeout(isPlaying = true))
    }
}
