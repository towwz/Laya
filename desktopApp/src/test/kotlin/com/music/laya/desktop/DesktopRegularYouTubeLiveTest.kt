package com.music.laya.desktop

import com.music.laya.data.model.SearchResult
import kotlinx.coroutines.runBlocking
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * YouTube mode against the real youtube.com: search, resolve a public audio stream, fetch its first
 * bytes, and build an autoplay mix. Network-dependent, so it runs only with `-Playa.liveTests=true`.
 */
class DesktopRegularYouTubeLiveTest {
    @Test
    fun searchResolveAndAutoplay() = runBlocking {
        if (System.getProperty("laya.liveTests") != "true") {
            println("SKIPPED: live YouTube test (pass -Playa.liveTests=true)")
            return@runBlocking
        }
        val results = DesktopRegularYouTube.search("IU Blueming")
        val song = results.filterIsInstance<SearchResult.Track>().first().song
        println("search: ${results.size} results, first '${song.title}' by ${song.artist} regular=${song.isRegularYouTube}")
        assertTrue(song.isRegularYouTube)

        val audio = DesktopRegularYouTube.resolve(song, lowQuality = false)
        println("resolve: ${audio.mime} ${audio.kbps} kbps, ${audio.length} bytes")
        val head = DesktopNetwork.javaHttpClient().build().send(
            HttpRequest.newBuilder(URI(audio.url)).header("Range", "bytes=0-1023")
                .apply { audio.headers.forEach { (k, v) -> header(k, v) } }.build(),
            HttpResponse.BodyHandlers.ofByteArray(),
        )
        println("media: HTTP ${head.statusCode()}, ${head.body().size} bytes")
        assertTrue(head.statusCode() == 206 && head.body().isNotEmpty())

        val mix = DesktopRegularYouTube.autoplay(song)
        println("autoplay: ${mix.size} tracks")
        assertTrue(mix.isNotEmpty())
    }
}
