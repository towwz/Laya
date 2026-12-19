package com.music.laya.connect

import com.music.laya.data.listentogether.PartyTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectProtocolTest {

    private fun track(i: Int) = PartyTrack(videoId = "v$i", title = "Song $i", artist = "A", durationMs = 200_000)

    @Test
    fun `every message survives a round trip`() {
        val playback = ConnectPlayback(queue = listOf(track(1), track(2)), index = 1, isPlaying = true, positionMs = 42_000)
        val messages = listOf(
            ConnectMessage.Hello(1, "id", "Pixel", ConnectPlatform.ANDROID, "bm9uY2U="),
            ConnectMessage.Welcome(1, "id2", "PC", ConnectPlatform.DESKTOP, "bm9uY2U=", known = true),
            ConnectMessage.Auth("mac"),
            ConnectMessage.AuthOk("mac"),
            ConnectMessage.PairStart("pub"),
            ConnectMessage.PairCommit("pub", "commit"),
            ConnectMessage.PairNonce("n"),
            ConnectMessage.PairReveal("n"),
            ConnectMessage.PairAccepted("m"),
            ConnectMessage.PairDone("m"),
            ConnectMessage.State(playback),
            ConnectMessage.State(null),
            ConnectMessage.Handoff("h1", playback),
            ConnectMessage.HandoffRequest("h2"),
            ConnectMessage.HandoffResult("h3", ok = false, reason = ConnectReason.BUSY),
            ConnectMessage.Control(ConnectAction.SEEK, 1_000),
            ConnectMessage.Ping,
            ConnectMessage.Pong,
            ConnectMessage.Bye(ConnectReason.VERSION),
        )
        messages.forEach { assertEquals(it, ConnectCodec.decode(ConnectCodec.encode(it))) }
    }

    @Test
    fun `the wire names are the documented ones`() {
        val text = ConnectCodec.encode(ConnectMessage.Hello(1, "id", "PC", ConnectPlatform.DESKTOP, "n"))
        assertTrue(text.contains("\"t\":\"hello\""), text)
        assertTrue(text.contains("\"platform\":\"desktop\""), text)
        assertTrue(ConnectCodec.encode(ConnectMessage.Ping).contains("\"t\":\"ping\""))
    }

    @Test
    fun `unknown fields are ignored and unknown types are dropped`() {
        val newer = """{"t":"control","action":"PLAY","volume":0.5}"""
        assertEquals(ConnectMessage.Control(ConnectAction.PLAY), ConnectCodec.decode(newer))
        assertNull(ConnectCodec.decode("""{"t":"teleport"}"""))
        assertNull(ConnectCodec.decode("not json"))
    }

    @Test
    fun `position moves only while playing and stays inside the track`() {
        val playing = ConnectPlayback(listOf(track(1)), 0, isPlaying = true, positionMs = 10_000)
        assertEquals(12_500, playing.positionAfter(2_500))
        assertEquals(200_000, playing.positionAfter(10_000_000))
        assertEquals(10_000, playing.copy(isPlaying = false).positionAfter(2_500))
        assertEquals(10_000, playing.positionAfter(-50))
    }

    @Test
    fun `a long queue is cut around the current track`() {
        val queue = (0 until 1_000).map(::track)
        val cut = ConnectPlayback.windowed(queue, 500, isPlaying = true, positionMs = 5)!!
        assertEquals(ConnectPlayback.MAX_QUEUE, cut.queue.size)
        assertEquals("v500", cut.track?.videoId)
        assertEquals(ConnectPlayback.MAX_AHEAD, cut.queue.size - cut.index - 1)

        val nearStart = ConnectPlayback.windowed(queue, 3, isPlaying = false, positionMs = 0)!!
        assertEquals("v3", nearStart.track?.videoId)
        assertEquals(3, nearStart.index)

        val short = ConnectPlayback.windowed(queue.take(5), 4, isPlaying = false, positionMs = 0)!!
        assertEquals(5, short.queue.size)
        assertNull(ConnectPlayback.windowed(queue.take(5), 5, isPlaying = false, positionMs = 0))
    }
}

class ConnectTracksTest {
    private fun song(id: String, duration: String? = "3:00") =
        com.music.laya.data.model.Song(videoId = id, title = id, artist = "A", thumbnailUrl = null, durationText = duration)

    @Test
    fun `device files are left out and the index follows`() {
        val queue = listOf(song("a"), song("local:xyz"), song("content://media/1"), song("b"), song("c"))
        val snap = ConnectTracks.snapshot(queue, 3, isPlaying = true, positionMs = 1_000, currentDurationMs = 241_000)!!
        assertEquals(listOf("a", "b", "c"), snap.queue.map { it.videoId })
        assertEquals(1, snap.index)
        assertEquals(241_000L, snap.track?.durationMs)
        assertEquals(180_000L, snap.queue[0].durationMs)
    }

    @Test
    fun `a device file playing now cannot be handed over`() {
        assertNull(ConnectTracks.snapshot(listOf(song("file:///x.flac")), 0, true, 0, 0))
        assertNull(ConnectTracks.snapshot(emptyList(), 0, true, 0, 0))
    }

    @Test
    fun `durations are read from the row text`() {
        assertEquals(205_000, ConnectTracks.durationMs("3:25"))
        assertEquals(3_723_000, ConnectTracks.durationMs("1:02:03"))
        assertEquals(0, ConnectTracks.durationMs("live"))
        assertEquals(0, ConnectTracks.durationMs(null))
    }
}
