package com.airtv.receiver.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class LiveVideoStartTest {
    @Test fun okkoOn32BitUsesHardwareTextureWithSoftwareRecovery() {
        val modes = LiveVideoOutput.order(tvCrate = true, is64Bit = false, okko = true)
        assertEquals(LiveVideoOutput.HARDWARE_TEXTURE, modes.first())
        assertEquals(LiveVideoOutput.FFMPEG, modes[1])
    }

    @Test fun sustainedDropsReduceSoftwareResolutionButAnIsolatedBurstDoesNot() {
        val quality = SoftwareVideoQuality()
        quality.dropped(10, 1000)
        quality.dropped(10, 9000)
        quality.dropped(10, 1500)
        assertEquals(1080, quality.height)
        quality.dropped(12, 2000)
        assertEquals(720, quality.height)
        repeat(5) { quality.dropped(10, 1500) }
        assertEquals(540, quality.height)
    }

    @Test
    fun `32 bit TVCrate tries software before either platform output`() {
        val outputs = LiveVideoOutput.order(tvCrate = true, is64Bit = false)
        assertEquals(listOf(LiveVideoOutput.FFMPEG, LiveVideoOutput.SURFACE, LiveVideoOutput.TEXTURE), outputs)
    }

    @Test
    fun `other streams keep platform playback and 64 bit TVCrate retains a software fallback`() {
        assertEquals(listOf(LiveVideoOutput.SURFACE), LiveVideoOutput.order(tvCrate = false, is64Bit = false))
        assertEquals(listOf(LiveVideoOutput.SURFACE, LiveVideoOutput.TEXTURE, LiveVideoOutput.FFMPEG),
            LiveVideoOutput.order(tvCrate = true, is64Bit = true))
    }

    @Test
    fun `an unreadable frame alone does not force a restart`() {
        val start = LiveVideoStart(lastOutput = false)
        start.rendered()
        assertEquals(LiveVideoStart.Action.NONE, start.timeout(isPlaying = true))
    }

    @Test
    fun `a reported frame does not hide a sustained black picture`() {
        val start = LiveVideoStart(lastOutput = false)
        start.rendered()
        repeat(3) { start.sample(IntArray(144) { 0xff000000.toInt() }) }
        assertEquals(LiveVideoStart.Action.SWITCH_OUTPUT, start.timeout(isPlaying = true))
    }

    @Test
    fun `a brief fade or dark letterbox cannot interrupt visible video`() {
        val start = LiveVideoStart(lastOutput = true)
        start.rendered()
        repeat(2) { start.sample(IntArray(144)) }
        start.sample(IntArray(144) { if (it in 50..90) 0xff234522.toInt() else 0 })
        start.sample(IntArray(144))
        assertEquals(LiveVideoStart.Action.NONE, start.timeout(isPlaying = true))
    }

    @Test
    fun `persistent black video on the last output reaches the site player`() {
        val start = LiveVideoStart(lastOutput = true)
        start.rendered()
        repeat(3) { start.sample(IntArray(144) { 0xff050505.toInt() }) }
        assertEquals(LiveVideoStart.Action.SITE_PLAYER, start.timeout(isPlaying = true))
    }

    @Test
    fun `a pause or buffering does not trigger a restart`() {
        val start = LiveVideoStart(lastOutput = false)
        assertEquals(LiveVideoStart.Action.NONE, start.timeout(isPlaying = false))
        assertEquals(LiveVideoStart.Action.SWITCH_OUTPUT, start.timeout(isPlaying = true))
    }

    @Test
    fun `audio without a picture cannot loop through recovery`() {
        val start = LiveVideoStart(lastOutput = true)
        assertEquals(LiveVideoStart.Action.SITE_PLAYER, start.timeout(isPlaying = true))
    }
}
