package com.music.laya.data.aifilter

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AiSongsTest {
    @Test
    fun anUploaderHandleIsReadOffTheOembedAuthorUrl() {
        assertEquals("fredinfocus", AiSongs.handleOf("https://www.youtube.com/@FredinFocus"))
        assertEquals("lo-fi-rock-metal", AiSongs.handleOf("https://www.youtube.com/@lo-fi-rock-metal/videos"))
        // A non-ASCII handle arrives percent-encoded.
        assertEquals("müzik", AiSongs.handleOf("https://www.youtube.com/@M%C3%BCzik"))
        // A Topic channel is a channel id, with no handle to match.
        assertEquals("", AiSongs.handleOf("https://www.youtube.com/channel/UCLeR-eGh2OFy9ydX7IUcOTw"))
        assertEquals("", AiSongs.handleOf(null))
    }

    @Test
    fun theListKeepsHandlesAndSkipsComments() {
        val list = AiSongs.parseBlocklist(
            """
            ! Title: AISList - Blocklist
            ! Format: @channelhandle
            @ChickofHonor-l
              @SuperCatLeague
            not a handle

            """.trimIndent(),
        )
        assertTrue("chickofhonor-l" in list)
        assertTrue("supercatleague" in list)
        assertFalse("not a handle" in list)
        assertFalse("channelhandle" in list)
    }

    @Test
    fun everyHandleOfALongListIsFoundAndNoOther() {
        val list = AiSongs.parseBlocklist((0 until 5_000).joinToString("\n") { "@Channel$it" })
        assertTrue((0 until 5_000).all { "channel$it" in list })
        assertTrue((5_000 until 10_000).none { "channel$it" in list })
    }
}
