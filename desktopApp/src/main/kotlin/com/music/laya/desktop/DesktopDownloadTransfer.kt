package com.music.laya.desktop

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * One file's bytes onto disk, carried on past a server that cuts the connection.
 *
 * YouTube's media servers end a long response partway (a few MB into a song, the body short of its
 * stated length: "unexpected end of stream"), which left a `.part` that every retry cut again at
 * about the same place. The transfer now asks for ranges and, when a connection is cut, asks again
 * from the byte it has, for as long as each try gets further. From YouTube it asks in
 * [YOUTUBE_CHUNK_BYTES] pieces from the start, as other clients do, so no single response is long
 * enough to be cut.
 */
internal class DesktopDownloadTransfer(
    private val url: String,
    private val userAgent: String,
    private val headers: Map<String, String>,
    /** Bytes per request, or null to ask for the rest of the file each time. */
    private val chunkBytes: Long? = chunkFor(url),
    private val maxStalls: Int = MAX_STALLS,
    private val retryDelayMs: Long = RETRY_DELAY_MS,
) {
    private class Leg(val total: Long?, val finished: Boolean)

    /** Fills [file] (resuming what is already in it) to the end. Throws once tries stop getting further. */
    suspend fun into(file: Path, onProgress: (downloaded: Long, total: Long?) -> Unit) {
        var total: Long? = null
        var stalls = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val have = sizeOf(file)
            if (total != null && have >= total) return
            try {
                val leg = fetch(file, have, total, onProgress)
                total = leg.total ?: total
                if (leg.finished) return
                // A whole piece arrived: the next one is asked for straight away.
                stalls = 0
            } catch (failure: IOException) {
                if (sizeOf(file) > have) {
                    stalls = 0
                } else if (++stalls >= maxStalls) {
                    throw failure
                }
                DesktopTrackLog.log(
                    "download: connection ended at ${sizeOf(file)} of ${total ?: "?"} bytes " +
                        "(${failure.message}); asking again from there",
                )
                delay(retryDelayMs * stalls.coerceAtLeast(1))
            }
        }
    }

    private suspend fun fetch(file: Path, have: Long, knownTotal: Long?, onProgress: (Long, Long?) -> Unit): Leg {
        val end = chunkBytes?.let { chunk ->
            val last = have + chunk - 1
            knownTotal?.let { minOf(last, it - 1) } ?: last
        }
        val ranged = have > 0L || end != null
        val request = DesktopDownloadHttp.request(
            url, userAgent, headers,
            rangeFrom = if (ranged) have else null,
            rangeTo = end,
        )
        DesktopDownloadHttp.client.newCall(request).execute().use { response ->
            // Asked from the end of a file that is already whole.
            if (response.code == HTTP_RANGE_NOT_SATISFIABLE && have > 0L) {
                val total = contentRangeTotal(response.header("Content-Range")) ?: have
                return Leg(total, finished = have >= total)
            }
            if (!response.isSuccessful) throw DownloadRefused("Download failed (HTTP ${response.code})")
            val body = response.body
            val partial = response.code == HTTP_PARTIAL
            if (partial) {
                val start = contentRangeStart(response.header("Content-Range"))
                if (start != null && start != have) throw IOException("server answered from byte $start, not $have")
            }
            val offset = if (partial) have else 0L
            val total = contentRangeTotal(response.header("Content-Range"))
                ?: body.contentLength().takeIf { it > 0L && !partial }
            val asked = end?.let { it - have + 1 }
            var received = 0L
            Files.newOutputStream(
                file,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                // A plain 200 is the whole file again, from its first byte.
                if (partial) StandardOpenOption.APPEND else StandardOpenOption.TRUNCATE_EXISTING,
            ).use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    onProgress(offset, total)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        output.write(buffer, 0, read)
                        received += read
                        onProgress(offset + received, total)
                    }
                }
            }
            val now = offset + received
            val finished = when {
                total != null -> now >= total
                // No length stated anywhere: a piece shorter than asked for was the last one, and a
                // request for the rest of the file ends with the file.
                asked != null && partial -> received < asked
                else -> true
            }
            return Leg(total, finished)
        }
    }

    /** An answer that will not change by asking again (403, 404 …). */
    class DownloadRefused(message: String) : IllegalStateException(message)

    companion object {
        const val YOUTUBE_CHUNK_BYTES = 10L * 1024 * 1024
        private const val MAX_STALLS = 5
        private const val RETRY_DELAY_MS = 1_000L
        private const val HTTP_PARTIAL = 206
        private const val HTTP_RANGE_NOT_SATISFIABLE = 416

        /** Pieces only from YouTube's media servers; other hosts get one request, resumed if cut. */
        fun chunkFor(url: String): Long? {
            val host = runCatching { URI(url).host }.getOrNull()?.lowercase() ?: return null
            return if (host == "googlevideo.com" || host.endsWith(".googlevideo.com")) YOUTUBE_CHUNK_BYTES else null
        }

        /** `bytes 0-99/1000` → 1000; null for an unstated length (`*`) or no header. */
        fun contentRangeTotal(header: String?): Long? =
            header?.substringAfterLast('/', "")?.trim()?.toLongOrNull()?.takeIf { it > 0L }

        /** `bytes 100-199/1000` → 100. */
        fun contentRangeStart(header: String?): Long? =
            header?.substringAfter("bytes", "")?.trim()?.substringBefore('-')?.toLongOrNull()

        private fun sizeOf(file: Path): Long = if (Files.isRegularFile(file)) Files.size(file) else 0L
    }
}
