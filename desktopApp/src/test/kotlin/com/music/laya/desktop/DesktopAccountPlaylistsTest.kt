package com.music.laya.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopAccountPlaylistsTest {

    @Test
    fun onlyYouTubeVideoIdsGoStraightToThePlaylist() {
        assertTrue(DesktopAccountPlaylists.isYouTubeVideoId("dQw4w9WgXcQ"))
        assertTrue(DesktopAccountPlaylists.isYouTubeVideoId("a-b_c1D2e3F"))
        assertFalse(DesktopAccountPlaylists.isYouTubeVideoId("lossless:tidal:9"))
        assertFalse(DesktopAccountPlaylists.isYouTubeVideoId("local:3f2a"))
        assertFalse(DesktopAccountPlaylists.isYouTubeVideoId("jiosaavn:wfTj8NYC"))
        assertFalse(DesktopAccountPlaylists.isYouTubeVideoId("src:x::dQw4w9WgXcQ"))
        assertFalse(DesktopAccountPlaylists.isYouTubeVideoId(""))
    }

    @Test
    fun aRefusalReadsAsASentenceNotTheResponseBody() {
        val ktor = IllegalStateException(
            "Client request(POST https://music.youtube.com/youtubei/v1/browse/edit_playlist?prettyPrint=false&hl=ko) " +
                "invalid: 403 . Text: \"{\"error\":{\"code\":403,\"status\":\"PERMISSION_DENIED\"}}\"",
        )
        val message = DesktopAccountPlaylists.failureMessage(ktor, "fallback")
        assertFalse(message.contains("Client request"), message)
        assertFalse(message.contains("{"), message)
    }

    @Test
    fun otherStatusesNameTheirCodeAndPlainMessagesPassThrough() {
        val server = IllegalStateException("Client request(POST https://x) invalid: 500 . Text: \"oops\"")
        assertTrue(DesktopAccountPlaylists.failureMessage(server, "fallback").contains("500"))
        assertEquals("No network", DesktopAccountPlaylists.failureMessage(IllegalStateException("No network"), "fallback"))
        assertEquals("fallback", DesktopAccountPlaylists.failureMessage(IllegalStateException(), "fallback"))
    }
}
