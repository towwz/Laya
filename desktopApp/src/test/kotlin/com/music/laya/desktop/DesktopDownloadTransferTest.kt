package com.music.laya.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopDownloadTransferTest {
    private val data = ByteArray(5_000) { (it * 7 % 256).toByte() }
    private val ranges: MutableList<String?> = Collections.synchronizedList(mutableListOf())
    private var server: HttpServer? = null
    private val file = Files.createTempFile("laya-transfer", ".part").also { Files.delete(it) }

    @AfterTest
    fun cleanUp() {
        server?.stop(0)
        Files.deleteIfExists(file)
    }

    /**
     * Serves [data] with Range support. [cutAfter] bytes into every response the connection is
     * dropped short of the length it promised, as YouTube's media servers do; [status] overrides.
     */
    private fun serve(cutAfter: Int? = null, status: Int? = null): String {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/audio") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            ranges += range
            if (status != null) {
                exchange.sendResponseHeaders(status, -1)
                exchange.close()
                return@createContext
            }
            var from = 0
            var to = data.size - 1
            if (range != null) {
                val spec = range.removePrefix("bytes=")
                from = spec.substringBefore('-').toInt()
                spec.substringAfter('-').takeIf { it.isNotEmpty() }?.let { to = minOf(it.toInt(), data.size - 1) }
                exchange.responseHeaders.add("Content-Range", "bytes $from-$to/${data.size}")
            }
            val length = to - from + 1
            exchange.sendResponseHeaders(if (range != null) 206 else 200, length.toLong())
            val sent = cutAfter?.coerceAtMost(length) ?: length
            runCatching {
                exchange.responseBody.write(data, from, sent)
                exchange.responseBody.flush()
            }
            // Closing short of the stated length drops the connection.
            runCatching { exchange.close() }
        }
        http.start()
        server = http
        return "http://127.0.0.1:${http.address.port}/audio"
    }

    private fun transfer(url: String, chunk: Long? = null) =
        DesktopDownloadTransfer(url, "UA", emptyMap(), chunkBytes = chunk, maxStalls = 3, retryDelayMs = 0)

    @Test
    fun `a connection cut partway is picked up from the byte it reached`() = runBlocking {
        transfer(serve(cutAfter = 1_200)).into(file) { _, _ -> }
        assertContentEquals(data, Files.readAllBytes(file))
        assertNull(ranges.first(), "the first request asks for the whole file")
        assertTrue(ranges.drop(1).all { it != null && it.endsWith("-") }, "each retry asks from where it stopped: $ranges")
        assertEquals(listOf("bytes=1200-", "bytes=2400-", "bytes=3600-", "bytes=4800-"), ranges.drop(1))
    }

    @Test
    fun `YouTube is asked for in pieces`() = runBlocking {
        transfer(serve(), chunk = 2_000).into(file) { _, _ -> }
        assertContentEquals(data, Files.readAllBytes(file))
        assertEquals(listOf("bytes=0-1999", "bytes=2000-3999", "bytes=4000-4999"), ranges.toList())
    }

    @Test
    fun `a part left by an earlier try is carried on, not started again`() = runBlocking {
        Files.write(file, data.copyOf(3_000))
        transfer(serve()).into(file) { _, _ -> }
        assertContentEquals(data, Files.readAllBytes(file))
        assertEquals(listOf("bytes=3000-"), ranges.toList())
    }

    @Test
    fun `a server that refuses is not asked again`() {
        assertFailsWith<DesktopDownloadTransfer.DownloadRefused> {
            runBlocking { transfer(serve(status = 403)).into(file) { _, _ -> } }
        }
        assertEquals(1, ranges.size)
    }

    @Test
    fun `a server that sends nothing at all is given up on`() {
        assertFailsWith<java.io.IOException> {
            runBlocking { transfer(serve(cutAfter = 0)).into(file) { _, _ -> } }
        }
        assertEquals(3, ranges.size)
    }

    @Test
    fun `only YouTube's media servers are asked in pieces`() {
        assertEquals(
            DesktopDownloadTransfer.YOUTUBE_CHUNK_BYTES,
            DesktopDownloadTransfer.chunkFor("https://rr3---sn-abc.googlevideo.com/videoplayback?id=1"),
        )
        assertNull(DesktopDownloadTransfer.chunkFor("https://sp-pr-fa.audio.tidal.com/x.flac"))
        assertNull(DesktopDownloadTransfer.chunkFor("https://evilgooglevideo.com/x"))
    }

    @Test
    fun `content ranges are read`() {
        assertEquals(1000L, DesktopDownloadTransfer.contentRangeTotal("bytes 0-99/1000"))
        assertNull(DesktopDownloadTransfer.contentRangeTotal("bytes 0-99/*"))
        assertEquals(100L, DesktopDownloadTransfer.contentRangeStart("bytes 100-199/1000"))
    }
}
