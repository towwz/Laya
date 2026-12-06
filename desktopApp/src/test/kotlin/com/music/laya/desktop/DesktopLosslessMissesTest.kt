package com.music.laya.desktop

import com.music.laya.data.NerdStats
import com.music.laya.data.model.Song
import com.music.laya.data.sources.lossless.VerificationRequired
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopLosslessMissesTest {

    @AfterTest
    fun tearDown() = DesktopLosslessMisses.clear()

    @Test
    fun `an expired session and a missing track read differently`() {
        DesktopLosslessMisses.miss("yt1", "Qobuz", DesktopLosslessMisses.Reason.EXPIRED)
        DesktopLosslessMisses.miss("yt1", "Tidal", DesktopLosslessMisses.Reason.of(null))
        assertEquals("Qobuz session expired · Not on Tidal", NerdStats.losslessMisses.value["yt1"])
    }

    @Test
    fun `a stream failure is filed under the queue row the match was made for`() {
        DesktopLosslessMisses.matched("yt2", "Tidal", listOf(Song(videoId = "lossless:tidal:9", title = "x", artist = "y", thumbnailUrl = "", fromAutoplay = false)))
        DesktopLosslessMisses.streamMissed("lossless:tidal:9", "Tidal", VerificationRequired())
        assertEquals("Tidal session expired", NerdStats.losslessMisses.value["yt2"])

        DesktopLosslessMisses.served("lossless:tidal:9", "Tidal")
        assertNull(NerdStats.losslessMisses.value["yt2"])
    }

    @Test
    fun `any other failure says the source couldn't be reached`() {
        DesktopLosslessMisses.miss("yt3", "Qobuz", DesktopLosslessMisses.Reason.of(IllegalStateException("HTTP 500")))
        assertEquals("Qobuz couldn't be reached", NerdStats.losslessMisses.value["yt3"])
    }
}
