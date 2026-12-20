package com.music.laya.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopMuzoSourceTest {
    private val muzo = DesktopSourceConfig(MUZO_SOURCE_ID, DesktopSourceKind.ADDON, label = "Muzo", baseUrl = MUZO_URL, enabled = false)

    @Test
    fun `Muzo is not usable until it has a key`() {
        assertFalse(muzo.isComplete)
        assertTrue(muzo.copy(apiKey = "muzo_live_abc").isComplete)
        assertFalse(muzo.copy(apiKey = "   ").isComplete)
    }

    @Test
    fun `an ordinary addon still needs only its address`() {
        val addon = DesktopSourceConfig("other", DesktopSourceKind.ADDON, baseUrl = "https://example.com/addon")
        assertTrue(addon.isComplete)
        assertFalse(addon.isMuzo)
    }

    @Test
    fun `Muzo is built in, so it cannot be removed`() {
        assertFalse(muzo.isUserAdded)
        assertTrue(muzo.isReorderable)
    }

    @Test
    fun `Muzo is tried before Tidal and Qobuz by default`() {
        val order = listOf(
            DesktopSourceConfig("youtube", DesktopSourceKind.YOUTUBE),
            DesktopSourceConfig("qobuz", DesktopSourceKind.QOBUZ),
            DesktopSourceConfig("tidal", DesktopSourceKind.TIDAL),
            muzo,
        ).inSourceOrder(custom = false).map { it.id }
        assertEquals(listOf(MUZO_SOURCE_ID, "qobuz", "tidal", "youtube"), order)
    }
}
