package com.music.laya.desktop

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopMuzoLinksTest {
    private fun link(host: String, exp: Long) = "https://$host/muzo/cnd/flac/lossless/abc?exp=$exp&sig=x"

    @Test
    fun `a saved link is served until too little of it is left`() {
        var now = 1_000L
        val links = DesktopMuzoLinks(null) { now }
        links.put("abc", listOf(link("a", 10_000), link("b", 10_000)))
        assertEquals(2, links.get("abc", validForSec = 1_000)?.size)
        now = 9_500
        assertNull(links.get("abc", validForSec = 1_000))
    }

    @Test
    fun `the earliest expiry among the mirrors counts`() {
        val links = DesktopMuzoLinks(null) { 0 }
        links.put("abc", listOf(link("a", 5_000), link("b", 2_000)))
        assertNull(links.get("abc", validForSec = 3_000))
    }

    @Test
    fun `links without an expiry are not kept`() {
        val links = DesktopMuzoLinks(null) { 0 }
        links.put("abc", listOf("https://a/muzo/cnd/flac/lossless/abc"))
        assertNull(links.get("abc", validForSec = 0))
    }

    @Test
    fun `saved links survive a restart and can be forgotten`() {
        val file = Files.createTempDirectory("muzo").resolve("links.tsv")
        DesktopMuzoLinks(file) { 0 }.put("abc", listOf(link("a", 10_000)))
        val reopened = DesktopMuzoLinks(file) { 0 }
        assertEquals(listOf(link("a", 10_000)), reopened.get("abc", 0))
        reopened.forget("abc")
        assertNull(DesktopMuzoLinks(file) { 0 }.get("abc", 0))
    }
}
