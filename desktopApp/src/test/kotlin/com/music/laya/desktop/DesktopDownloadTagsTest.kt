package com.music.laya.desktop

import com.music.laya.data.model.Song
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopDownloadTagsTest {
    private val song = Song(videoId = "abc", title = "NO PAIN", artist = "실리카겔", thumbnailUrl = null, albumName = "POWER ANDRE 99")
    private val frames = ByteArray(4096) { (it % 251).toByte() }
    private val lrc = "[00:01.00]첫 줄\n[00:05.50]둘째 줄"

    /** The smallest FLAC the tagger accepts: the magic, a last STREAMINFO block, then "frames". */
    private fun flac(): ByteArray = ByteArrayOutputStream().apply {
        write("fLaC".toByteArray())
        write(byteArrayOf(0x80.toByte(), 0, 0, 34))
        write(ByteArray(34))
        write(frames)
    }.toByteArray()

    private fun jpeg(width: Int, height: Int): ByteArray = ByteArrayOutputStream().also {
        ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "jpeg", it)
    }.toByteArray()

    @Test
    fun `a downloaded FLAC gets its lyrics and cover, and keeps its audio byte for byte`() {
        val file = Files.createTempFile("laya-tags", ".flac")
        try {
            Files.write(file, flac())
            val cover = DesktopDownloadTags.coverJpeg(jpeg(600, 600))
            val extras = DesktopDownloadTags.Extras(DesktopDownloadTags.Lyrics(lrc, null, synced = true), cover)

            DesktopDownloadTags.writeNow(file, "flac", song, extras)

            val bytes = Files.readAllBytes(file)
            assertEquals(lrc, DesktopEmbeddedLyrics.read(file))
            assertContentEquals(frames, bytes.copyOfRange(bytes.size - frames.size, bytes.size))
            val text = String(bytes, Charsets.UTF_8)
            assertTrue("TITLE=NO PAIN" in text)
            assertTrue("ARTIST=실리카겔" in text)
            assertTrue("ALBUM=POWER ANDRE 99" in text)
            assertTrue("image/jpeg" in text, "a PICTURE block")
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun `a video's wide frame becomes a square cover no larger than 1000 pixels`() {
        val cover = assertNotNull(DesktopDownloadTags.coverJpeg(jpeg(1920, 1080)))
        val image = ImageIO.read(ByteArrayInputStream(cover.bytes))
        assertEquals(1000, image.width)
        assertEquals(1000, image.height)
        assertEquals("image/jpeg", cover.mime)
    }

    @Test
    fun `something that is not an image is no cover`() {
        assertEquals(null, DesktopDownloadTags.coverJpeg("not an image".toByteArray()))
    }

    @Test
    fun `timed lyrics are saved beside the song, once`() {
        val dir = Files.createTempDirectory("laya-sidecar")
        try {
            val target = dir.resolve("실리카겔 - NO PAIN.flac")
            val sidecar = DesktopDownloadTags.sidecarOf(target)
            assertEquals("실리카겔 - NO PAIN.lrc", sidecar.fileName.toString())

            DesktopDownloadTags.writeSidecar(target, DesktopDownloadTags.Lyrics(lrc, null, synced = true))
            assertEquals(lrc + "\n", Files.readString(sidecar))

            // One the listener already has is theirs.
            Files.writeString(sidecar, "mine")
            DesktopDownloadTags.writeSidecar(target, DesktopDownloadTags.Lyrics(lrc, null, synced = true))
            assertEquals("mine", Files.readString(sidecar))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `lyrics with no timing stay inside the file only`() {
        val dir = Files.createTempDirectory("laya-sidecar")
        try {
            val target = dir.resolve("song.m4a")
            DesktopDownloadTags.writeSidecar(target, DesktopDownloadTags.Lyrics("just words", null, synced = false))
            assertFalse(Files.exists(DesktopDownloadTags.sidecarOf(target)))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `only the containers with a writer are tagged`() {
        assertTrue(DesktopDownloadTags.carriesTags("flac"))
        assertTrue(DesktopDownloadTags.carriesTags("m4a"))
        assertTrue(DesktopDownloadTags.carriesTags("webm"))
        assertFalse(DesktopDownloadTags.carriesTags("mp3"))
        assertFalse(DesktopDownloadTags.carriesTags("wav"))
        assertFalse(DesktopDownloadTags.carriesTags("ogg"))
    }

    @Test
    fun `a file the writer does not recognise is left exactly as it was`() {
        val file = Files.createTempFile("laya-tags", ".flac")
        try {
            Files.write(file, frames)
            DesktopDownloadTags.writeNow(file, "flac", song, DesktopDownloadTags.Extras(DesktopDownloadTags.Lyrics(lrc, null, true), null))
            assertContentEquals(frames, Files.readAllBytes(file))
        } finally {
            Files.deleteIfExists(file)
        }
    }
}
