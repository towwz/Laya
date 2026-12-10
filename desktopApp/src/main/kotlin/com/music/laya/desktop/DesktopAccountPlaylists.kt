package com.music.laya.desktop

import com.music.laya.data.model.Song

/**
 * What an account playlist (YouTube Music's) can be sent, and what to say when it refuses.
 *
 * A row from a local file, Tidal/Qobuz, an addon, a module or JioSaavn carries Laya's own id
 * (`local:…`, `lossless:…`, `addon:…`), which YouTube Music answers with an error the dialog
 * used to show as raw JSON. Such a row is added as its YouTube Music match instead.
 */
internal object DesktopAccountPlaylists {

    private val YOUTUBE_VIDEO_ID = Regex("[A-Za-z0-9_-]{11}")

    /** Whether [id] is a YouTube video id rather than one of Laya's source-prefixed ids. */
    fun isYouTubeVideoId(id: String): Boolean = YOUTUBE_VIDEO_ID.matches(id)

    /** The video id to add [song] under: its own, or its best YouTube Music match; null when none. */
    suspend fun videoIdFor(song: Song): String? =
        if (isYouTubeVideoId(song.videoId)) song.videoId
        else DesktopSourceRegistry.youTubeMatchFor(song)?.videoId?.takeIf(::isYouTubeVideoId)

    private val HTTP_STATUS = Regex("""invalid: (\d{3})""")

    /**
     * A sentence for a failed playlist call. Ktor's message is the whole request and response
     * body (`Client request(POST …) invalid: 403. Text: "{ … }"`), which means nothing to a listener.
     */
    fun failureMessage(error: Throwable, fallback: String): String {
        val message = error.message.orEmpty()
        val status = HTTP_STATUS.find(message)?.groupValues?.get(1)?.toIntOrNull()
        return when {
            status == 403 -> DesktopStrings[
                "d_playlist_refused",
                "YouTube Music refused this change. Some videos can't be added to playlists.",
            ]
            status != null -> DesktopStrings.format(
                "d_playlist_http_failed", status.toString(),
                fallback = "YouTube Music couldn't make this change (HTTP %1\$s). Try again later.",
            )
            message.isBlank() || message.contains("Client request(") -> fallback
            else -> message
        }
    }
}
