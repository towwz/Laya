package com.music.laya.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopCanvasMatchingTest {

    private fun clip(title: String, artist: String) = DesktopCanvasArtwork("u", title = title, artist = artist)

    @Test
    fun `Korean and Japanese names are compared, not erased`() {
        assertEquals("금붕어", "금붕어".normalizeForCanvasMatch())
        assertTrue(clip("금붕어", "한로로").matches("금붕어", "한로로", null))
        assertFalse(clip("Dracula", "Tame Impala").matches("금붕어", "한로로", null))
        assertFalse(clip("사랑", "한로로").matches("금붕어", "한로로", null))
    }

    @Test
    fun `a title or credit written in two languages matches either half`() {
        assertTrue(clip("あのバンド", "結束バンド").matches("あのバンド - That band", "kessoku band(結束バンド)", null))
        assertTrue(clip("CHOOM", "BABYMONSTER").matches("춤 (CHOOM)", "BABYMONSTER", null))
        assertTrue(clip("밤양갱", "BIBI").matches("밤양갱", "비비 (BIBI)", null))
        assertTrue(clip("晴る", "ヨルシカ").matches("晴る", "Yorushika(ヨルシカ)", null))
        assertFalse(clip("晴る", "Ado").matches("晴る", "Yorushika(ヨルシカ)", null))
    }

    @Test
    fun `every credited artist still has to be there`() {
        assertFalse(clip("金木犀", "WhaleDontSleep").matches("金木犀", "WhaleDontSleep & Ado", null))
        assertTrue(clip("金木犀", "WhaleDontSleep, Ado").matches("金木犀", "WhaleDontSleep & Ado", null))
    }

    @Test
    fun `the original title is searched before the translated one`() {
        assertEquals(listOf("あのバンド", "あのバンド - That band"), canvasSearchTitles("あのバンド - That band"))
        assertEquals(listOf("Blinding Lights"), canvasSearchTitles("Blinding Lights"))
        assertEquals(listOf("Artist - Song"), canvasSearchTitles("Artist - Song"))
    }
}
