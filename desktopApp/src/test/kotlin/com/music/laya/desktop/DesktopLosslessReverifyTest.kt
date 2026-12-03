package com.music.laya.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What is remembered of the Tidal/Qobuz sources a lost session switched off. */
class DesktopLosslessReverifyTest {

    @Test
    fun `the pending kinds round-trip in a fixed order`() {
        val stored = DesktopLosslessReverify.encode(listOf(DesktopSourceKind.TIDAL, DesktopSourceKind.QOBUZ))
        assertEquals("TIDAL,QOBUZ", stored)
        assertEquals(
            listOf(DesktopSourceKind.TIDAL, DesktopSourceKind.QOBUZ),
            DesktopLosslessReverify.decode("QOBUZ, TIDAL"),
        )
    }

    @Test
    fun `nothing pending is stored as nothing, and junk reads as nothing`() {
        assertNull(DesktopLosslessReverify.encode(emptyList()))
        assertEquals(emptyList(), DesktopLosslessReverify.decode(null))
        assertEquals(emptyList(), DesktopLosslessReverify.decode("YOUTUBE,whatever,"))
    }
}
