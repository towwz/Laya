package com.music.laya.desktop

import java.awt.EventQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopTaskbarButtonsTest {

    @Test
    fun `each glyph is a square of mostly transparent pixels with some white ink`() {
        for (size in listOf(16, 20, 24, 32)) {
            for (glyph in DesktopTaskbarButtons.Glyph.entries) {
                val pixels = DesktopTaskbarButtons.glyph(size, glyph)
                assertEquals(size * size, pixels.size)
                val inked = pixels.count { (it ushr 24) > 0x80 }
                assertTrue(inked in size..(size * size / 2), "$glyph at $size px has $inked inked pixels")
                assertTrue(pixels.all { (it ushr 24) == 0 || (it and 0xFFFFFF) == 0xFFFFFF }, "$glyph is not white")
                // The corners are left clear.
                assertEquals(0, pixels[0] ushr 24)
                assertEquals(0, pixels[size * size - 1] ushr 24)
            }
        }
    }

    @Test
    fun `previous is next mirrored`() {
        val size = 24
        val next = DesktopTaskbarButtons.glyph(size, DesktopTaskbarButtons.Glyph.NEXT)
        val previous = DesktopTaskbarButtons.glyph(size, DesktopTaskbarButtons.Glyph.PREVIOUS)
        var differing = 0
        for (y in 0 until size) for (x in 0 until size) {
            val a = next[y * size + x] ushr 24
            val b = previous[y * size + (size - 1 - x)] ushr 24
            if (kotlin.math.abs(a - b) > 40) differing++
        }
        assertTrue(differing <= size, "mirrored glyphs differ in $differing pixels")
    }

    @Test
    fun `a press reaches the bound player, and nothing once unbound`() {
        val pressed = mutableListOf<String>()
        val controller = DesktopTaskbarButtons.Controller(
            onPrevious = { pressed += "previous" },
            onPlayPause = { pressed += "playPause" },
            onNext = { pressed += "next" },
        )
        DesktopTaskbarButtons.bind(controller)
        DesktopTaskbarButtons.onButton(DesktopTaskbarButtons.BUTTON_PREVIOUS)
        DesktopTaskbarButtons.onButton(DesktopTaskbarButtons.BUTTON_PLAY_PAUSE)
        DesktopTaskbarButtons.onButton(DesktopTaskbarButtons.BUTTON_NEXT)
        DesktopTaskbarButtons.onButton(7)
        EventQueue.invokeAndWait {}
        assertEquals(listOf("previous", "playPause", "next"), pressed)

        DesktopTaskbarButtons.unbind(controller)
        DesktopTaskbarButtons.onButton(DesktopTaskbarButtons.BUTTON_NEXT)
        EventQueue.invokeAndWait {}
        assertEquals(3, pressed.size)
    }

    @Test
    fun `off Windows nothing native is touched`() {
        if (DesktopPlatform.isWindows) return
        // Would throw UnsatisfiedLinkError if any of these reached the library.
        DesktopTaskbarButtons.publish(isPlaying = true, hasTrack = true)
        DesktopTaskbarButtons.detach()
    }
}
