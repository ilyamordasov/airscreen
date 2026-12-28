package com.airtv.receiver.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class LiveVideoStartTest {
    @Test
    fun `an unreadable frame alone does not force a restart`() {
        val start = LiveVideoStart(compatibility = false)
        start.rendered()
        assertEquals(LiveVideoStart.Action.NONE, start.timeout(isPlaying = true))
    }

    @Test
    fun `a reported frame does not hide a sustained black picture`() {
        val start = LiveVideoStart(compatibility = false)
        start.rendered()
        repeat(3) { start.sample(IntArray(144) { 0xff000000.toInt() }) }
        assertEquals(LiveVideoStart.Action.SWITCH_OUTPUT, start.timeout(isPlaying = true))
    }

    @Test
    fun `a brief fade or dark letterbox cannot interrupt visible video`() {
        val start = LiveVideoStart(compatibility = true)
        start.rendered()
        repeat(2) { start.sample(IntArray(144)) }
        start.sample(IntArray(144) { if (it in 50..90) 0xff234522.toInt() else 0 })
        start.sample(IntArray(144))
        assertEquals(LiveVideoStart.Action.NONE, start.timeout(isPlaying = true))
    }

    @Test
    fun `persistent black video in compatibility mode reaches the site player`() {
        val start = LiveVideoStart(compatibility = true)
        start.rendered()
        repeat(3) { start.sample(IntArray(144) { 0xff050505.toInt() }) }
        assertEquals(LiveVideoStart.Action.SITE_PLAYER, start.timeout(isPlaying = true))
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
        assertEquals(LiveVideoStart.Action.SITE_PLAYER, start.timeout(isPlaying = true))
    }
}
