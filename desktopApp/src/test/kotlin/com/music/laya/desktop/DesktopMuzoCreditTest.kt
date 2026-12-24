package com.music.laya.desktop

import com.music.laya.data.model.Song
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * What playing from Muzo costs. Every request to its API but `/stream/add` is billed, failed ones
 * included, so these count the requests a stand-in server gets rather than only what plays.
 */
class DesktopMuzoCreditTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val base get() = "http://127.0.0.1:${server.address.port}"

    /** Every API request, in order; audio requests are free and are not listed. */
    private val asked = CopyOnWriteArrayList<String>()
    private val keysSentToAdd = CopyOnWriteArrayList<String>()
    private var links = DesktopMuzoLinks(null)

    /** The one signature the audio host accepts, and whether the lookup holds the track. */
    @Volatile private var goodSig = "a"
    @Volatile private var issuedSig = "a"
    @Volatile private var held = true

    private val config by lazy {
        DesktopSourceConfig(MUZO_SOURCE_ID, DesktopSourceKind.ADDON, label = "Muzo", baseUrl = "$base/api/stream/lossless", apiKey = "test-key")
    }

    @BeforeTest
    fun start() {
        DesktopAddonSource.muzoLinks = { links }
        server.createContext("/api") { exchange ->
            asked += exchange.requestURI.toString()
            if (exchange.requestURI.path.endsWith("/add")) {
                listOf("X-API-Key", "Authorization").mapNotNullTo(keysSentToAdd) { exchange.requestHeaders.getFirst(it) }
            }
            val found = held && exchange.requestURI.path == "/api/stream/lossless"
            val exp = System.currentTimeMillis() / 1000 + 4 * 3600
            val body = """{"url":"$base/flac?exp=$exp&sig=$issuedSig","format":"flac","quality":"lossless_24bit"}""".toByteArray()
            exchange.sendResponseHeaders(if (found) 200 else 404, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/flac") { exchange ->
            val ok = exchange.requestURI.query.endsWith("sig=$goodSig")
            val body = if (ok) flacHeader(seconds = 180) else "{}".toByteArray()
            exchange.sendResponseHeaders(if (ok) 206 else 403, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @AfterTest
    fun stop() {
        DesktopAddonSource.forget(MUZO_SOURCE_ID)
        DesktopAddonSource.muzoLinks = { DesktopMuzoLinks.shared }
        server.stop(0)
    }

    @Test
    fun `a first play makes one request, and no manifest call`() = runBlocking {
        val stream = assertNotNull(play())
        assertEquals(listOf("/api/stream/lossless?id=$ID"), asked.toList())
        assertEquals(180, stream.durationSec)
        assertEquals(24, stream.format.bitDepth)
    }

    @Test
    fun `playing it again makes none`() = runBlocking {
        play()
        restart()
        assertNotNull(play())
        assertEquals(1, asked.size)
    }

    @Test
    fun `a track Muzo lacks is put in its queue without the key`() = runBlocking {
        held = false
        assertNull(play())
        waitUntil { asked.size == 2 }
        assertEquals(listOf("/api/stream/lossless?id=$ID", "/api/stream/add?id=$ID"), asked.toList())
        assertEquals(emptyList(), keysSentToAdd.toList())
    }

    @Test
    fun `a link revoked early is looked up afresh, not from the answer still in memory`() = runBlocking {
        play()
        goodSig = "b"
        issuedSig = "b"
        assertNotNull(play())
        assertEquals(2, asked.size)
        restart()
        assertNotNull(play())
        assertEquals(2, asked.size)
    }

    @Test
    fun `a saved link outlives a spell offline`() = runBlocking {
        val exp = System.currentTimeMillis() / 1000 + 4 * 3600
        val offline = "http://127.0.0.1:1"
        links.put(ID, listOf("$offline/flac?exp=$exp&sig=a"))
        assertNull(DesktopAddonSource.stream(config.copy(baseUrl = "$offline/api/stream/lossless"), song(), "LOSSLESS").getOrThrow())
        assertNotNull(links.get(ID, 0))
        Unit
    }

    @Test
    fun `a link no host serves is not saved`() = runBlocking {
        goodSig = "other"
        assertNull(play())
        assertNull(links.get(ID, 0))
    }

    @Test
    fun `a different cut costs one lookup, not one a play`() = runBlocking {
        assertNull(play(length = "5:00"))
        restart()
        assertNull(play(length = "5:00"))
        assertEquals(1, asked.size)
    }

    private suspend fun play(length: String = "3:00") =
        DesktopAddonSource.stream(config, song(length), "LOSSLESS").getOrThrow()

    private fun song(length: String = "3:00") = Song(
        videoId = DesktopAddonSource.trackKey(MUZO_SOURCE_ID, ID),
        title = "T",
        artist = "A",
        thumbnailUrl = null,
        durationText = length,
    )

    /** Drops what is held in memory, as closing Laya does; the saved links are on disk. */
    private fun restart() = DesktopAddonSource.forget(MUZO_SOURCE_ID)

    private fun waitUntil(met: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!met() && System.currentTimeMillis() < deadline) Thread.sleep(10)
    }

    /** The first 42 bytes of a 44.1 kHz FLAC of [seconds]. */
    private fun flacHeader(seconds: Int): ByteArray {
        val head = ByteArray(42)
        "fLaC".toByteArray().copyInto(head)
        val rate = 44_100
        val samples = rate.toLong() * seconds
        head[18] = (rate shr 12).toByte()
        head[19] = (rate shr 4).toByte()
        head[20] = (rate shl 4).toByte()
        for (i in 0..3) head[22 + i] = (samples shr (24 - 8 * i)).toByte()
        return head
    }

    private companion object {
        const val ID = "sM7-oYA__fk"
    }
}
