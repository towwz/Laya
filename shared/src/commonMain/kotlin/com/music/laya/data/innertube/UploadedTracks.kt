package com.music.laya.data.innertube

import com.music.laya.platform.ConcurrentMap

/** Video ids known to be the signed-in user's own uploads, which need an upload-hinted request. */
object UploadedTracks {

    private const val MAX_REMEMBERED = 20_000

    private val ids = ConcurrentMap<String, Boolean>()

    fun mark(videoId: String) {
        if (videoId.isBlank()) return
        if (ids.size >= MAX_REMEMBERED) ids.clear()
        ids[videoId] = true
    }

    fun contains(videoId: String): Boolean = videoId in ids

    /** Takes back a [mark] that turned out to be a guess: asked as an upload, [videoId] did not play. */
    fun forget(videoId: String) {
        ids.remove(videoId)
    }

    /** Forgets everything — an account switch is a different private library. */
    fun clear() {
        ids.clear()
    }
}
