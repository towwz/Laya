package com.music.laya.desktop

import com.music.laya.data.lyrics.toEnhancedLrc
import com.music.laya.data.lyrics.toLrc
import com.music.laya.data.model.Song
import com.music.laya.data.model.artworkAt
import com.music.laya.data.model.artworkFallback
import com.music.laya.download.FlacTagger
import com.music.laya.download.Mp4Sidx
import com.music.laya.download.Mp4Tagger
import com.music.laya.download.WebmTagger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/**
 * Title, artist, album, cover and lyrics written into a download, as the phone does it
 * (`MediaTagger`, `LyricsTag` in the Android app), so the file reads properly in Finder, the Music
 * app and other players rather than only by its name — and so this app finds the words on disk
 * when it plays the file offline ([DesktopEmbeddedLyrics] reads what is written here).
 *
 * The writers are the phone's own ([FlacTagger], [Mp4Tagger], [WebmTagger]); nothing is
 * re-encoded. Best-effort throughout: a lyrics server that is down or a cover that will not load
 * costs the tags, never the download.
 */
internal object DesktopDownloadTags {
    /** The containers there is a writer for. A `.mp3`, `.ogg` or `.wav` keeps its name only. */
    private val TAGGABLE = setOf("m4a", "webm", "flac")

    /** Long side of the embedded cover: plenty for any player, without ballooning the file. */
    private const val COVER_MAX_SIDE = 1000

    /** As on the phone: a ceiling on a malformed or hostile response, not a judgement about songs. */
    private const val MAX_LRC_CHARS = 64_000

    /** How long a finished transfer may wait on the lyric and cover lookups started beside it. */
    private const val LOOKUP_MS = 30_000L

    /** How much of a FLAC to read to be sure its whole metadata chain is in hand. */
    private const val FLAC_HEAD_BYTES = 16 * 1024 * 1024

    class Lyrics(val plain: String, val enhanced: String?, val synced: Boolean)
    class Artwork(val bytes: ByteArray, val mime: String)
    class Extras(val lyrics: Lyrics?, val artwork: Artwork?) {
        val isEmpty: Boolean get() = lyrics == null && artwork == null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** One rewrite at a time: each holds a whole track in memory, and four at once is a lot of heap. */
    private val lock = Mutex()

    fun carriesTags(extension: String): Boolean = extension in TAGGABLE

    /** Starts the lyric and cover lookups for [track], to run while its audio is fetched. */
    fun prefetch(track: Song): Deferred<Extras> = scope.async {
        coroutineScope {
            val lyrics = async { lyricsFor(track) }
            val artwork = async { artworkFor(track) }
            Extras(lyrics.await(), artwork.await())
        }
    }

    /** What [pending] found, waiting at most [LOOKUP_MS]; nothing when it is not done by then. */
    suspend fun await(pending: Deferred<Extras>): Extras =
        withTimeoutOrNull(LOOKUP_MS) { pending.await() } ?: Extras(null, null).also { pending.cancel() }

    /**
     * Writes [extras] into [file] (a finished download of [extension]) in place. The original is
     * replaced in one move once the tagged copy is complete, and left alone on any failure.
     */
    suspend fun write(file: Path, extension: String, track: Song, extras: Extras) {
        if (!carriesTags(extension)) return
        lock.withLock {
            withContext(Dispatchers.IO) {
                runCatching { writeNow(file, extension, track, extras) }
                    .onFailure { DesktopTrackLog.log("download tags: could not tag '${track.title}': $it") }
            }
        }
    }

    /**
     * Timed lyrics also go beside the file as `<name>.lrc`, the form most players other than the
     * Music app look for. Never overwrites one already there.
     */
    fun writeSidecar(target: Path, lyrics: Lyrics?) {
        if (lyrics == null || !lyrics.synced) return
        val sidecar = sidecarOf(target)
        if (Files.exists(sidecar)) return
        runCatching { Files.writeString(sidecar, lyrics.plain + "\n") }
            .onFailure { DesktopTrackLog.log("download tags: could not save ${sidecar.fileName}: ${it.message}") }
    }

    /** `Song.flac` → `Song.lrc`. */
    fun sidecarOf(target: Path): Path {
        val name = target.fileName.toString()
        return target.resolveSibling(name.substringBeforeLast('.', name) + ".lrc")
    }

    internal fun writeNow(file: Path, extension: String, track: Song, extras: Extras) {
        if (extras.isEmpty && track.title.isBlank()) return
        val plain = extras.lyrics?.plain
        val words = extras.lyrics?.enhanced
        val cover = extras.artwork

        if (extension == "flac" && flacStreaming(file, track, plain, words, cover)) return

        val original = Files.readAllBytes(file)
        val tagged = when (extension) {
            // Indexed first: a fragmented file saved without a `sidx` plays but cannot seek.
            "m4a" -> Mp4Tagger.tag(
                Mp4Sidx.ensure(original), track.title, track.artist, track.albumName, plain,
                cover?.bytes, coverIsPng = false, wordLyrics = words,
            )
            "flac" -> FlacTagger.tag(
                original, track.title, track.artist, track.albumName, plain,
                cover?.bytes, cover?.mime ?: "image/jpeg", wordLyrics = words,
            )
            else -> WebmTagger.tag(
                original, track.title, track.artist, track.albumName, plain,
                cover?.bytes, cover?.mime ?: "image/jpeg", wordLyrics = words,
            )
        }
        // Every writer hands back the same array when there was nothing safe to do.
        if (tagged === original) return
        replace(file) { Files.write(it, tagged) }
    }

    /**
     * A FLAC tagged without holding it in memory: its metadata is a block chain at the front and
     * nothing addresses itself by file offset, so only the front is read and the rest copied.
     * False asks for the in-memory route.
     */
    private fun flacStreaming(file: Path, track: Song, plain: String?, words: String?, cover: Artwork?): Boolean {
        val head = Files.newInputStream(file).use { it.readUpTo(FLAC_HEAD_BYTES) }
        val wholeFile = head.size < FLAC_HEAD_BYTES
        val rewrite = FlacTagger.header(
            head, track.title, track.artist, track.albumName, plain,
            cover?.bytes, cover?.mime ?: "image/jpeg", wordLyrics = words,
        ) ?: return wholeFile
        replace(file) { temp ->
            Files.newOutputStream(temp).buffered().use { sink ->
                sink.write(rewrite.metadata)
                Files.newInputStream(file).use { source ->
                    source.skipFully(rewrite.audioStart.toLong())
                    source.copyTo(sink, 64 * 1024)
                }
            }
        }
        return true
    }

    /** Builds the new file beside [file] and moves it over in one step; [file] is untouched on failure. */
    private fun replace(file: Path, build: (Path) -> Unit) {
        val temp = file.resolveSibling(".${file.fileName}.tagging")
        try {
            build(temp)
            check(Files.size(temp) > 0L) { "tagged copy is empty" }
            runCatching { Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
                .getOrElse { Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING) }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private suspend fun lyricsFor(track: Song): Lyrics? = try {
        // The player's own lookup: the same providers, in the order and with the switches the
        // listener set, so a download never asks a source they turned off.
        val lines = DesktopLyricsClient.lookup(track.copy(localPath = null, localUri = null)).getOrNull()?.lines
        lines?.takeIf { found -> found.any { it.text.isNotBlank() } }?.let { found ->
            val plain = found.toLrc()
            if (plain.isBlank() || plain.length > MAX_LRC_CHARS) {
                null
            } else {
                Lyrics(
                    plain = plain,
                    enhanced = found.toEnhancedLrc().takeIf { it.isNotBlank() && it.length <= MAX_LRC_CHARS * 2 },
                    synced = found.any { it.timeMs > 0L },
                )
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        DesktopTrackLog.log("download tags: no lyrics for '${track.title}': ${failure.message}")
        null
    }

    private fun artworkFor(track: Song): Artwork? {
        val url = track.artworkAt(1200) ?: return null
        // A video's large frame is missing on old uploads; its 4:3 thumbnail stands in.
        return fetchCover(url) ?: url.artworkFallback()?.let(::fetchCover)
    }

    /** Through the app's own route (the app VPN when it is on), as every other request. */
    private fun fetchCover(url: String): Artwork? = runCatching {
        DesktopDownloadHttp.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) return@runCatching null
            coverJpeg(response.body.bytes())
        }
    }.onFailure { DesktopTrackLog.log("download tags: no cover from the artwork url: ${it.message}") }.getOrNull()

    /**
     * [raw] as a square JPEG no larger than [COVER_MAX_SIDE]: a music video's 16:9 frame is cut to
     * its middle square, so it sits in a player as an album cover does rather than letterboxed.
     */
    internal fun coverJpeg(raw: ByteArray): Artwork? {
        val image = ImageIO.read(ByteArrayInputStream(raw)) ?: return null
        val side = minOf(image.width, image.height)
        val square = if (maxOf(image.width, image.height) - side <= side / 50) {
            image
        } else {
            image.getSubimage((image.width - side) / 2, (image.height - side) / 2, side, side)
        }
        val scale = minOf(1.0, COVER_MAX_SIDE.toDouble() / maxOf(square.width, square.height))
        val width = (square.width * scale).toInt().coerceAtLeast(1)
        val height = (square.height * scale).toInt().coerceAtLeast(1)
        // RGB, not ARGB: the JPEG writer refuses an alpha channel.
        val out = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        out.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            drawImage(square, 0, 0, width, height, null)
            dispose()
        }
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val bytes = ByteArrayOutputStream()
        try {
            ImageIO.createImageOutputStream(bytes).use { stream ->
                writer.output = stream
                val param = writer.defaultWriteParam.apply {
                    compressionMode = ImageWriteParam.MODE_EXPLICIT
                    compressionQuality = 0.92f
                }
                writer.write(null, IIOImage(out, null, null), param)
            }
        } finally {
            writer.dispose()
        }
        return Artwork(bytes.toByteArray(), "image/jpeg")
    }

    private fun InputStream.readUpTo(max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (out.size() < max) {
            val read = read(buffer, 0, minOf(buffer.size, max - out.size()))
            if (read == -1) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /** [InputStream.skip] may skip short; landing one byte short would splice a frame header. */
    private fun InputStream.skipFully(count: Long) {
        var left = count
        while (left > 0) {
            val skipped = skip(left)
            if (skipped > 0) {
                left -= skipped
                continue
            }
            if (read() == -1) error("file ended ${left}B before its audio frames")
            left--
        }
    }
}
