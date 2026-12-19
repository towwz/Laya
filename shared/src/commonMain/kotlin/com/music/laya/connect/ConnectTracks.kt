package com.music.laya.connect

import com.music.laya.data.model.Song
import com.music.laya.data.model.isUnresolvedSpotify
import com.music.laya.playback.toPartyTrack

/** Turning a player's queue into a [ConnectPlayback], the same way on both platforms. */
object ConnectTracks {

    /**
     * Whether another device can play [song] from its id. A file that only exists on this device
     * (a media-store URI, a file URI or a scanned local file) cannot; a download can, since its
     * video id still streams anywhere.
     */
    fun isShareable(song: Song): Boolean {
        val id = song.videoId
        if (id.isBlank() || song.isUnresolvedSpotify) return false
        return !(id.startsWith("content://") || id.startsWith("file://") || id.startsWith("local:"))
    }

    /**
     * What a device plays, ready to send. Tracks that cannot be shared are left out and the index
     * follows. Null when nothing is loaded or the current track itself cannot be shared.
     */
    fun snapshot(
        queue: List<Song>,
        index: Int,
        isPlaying: Boolean,
        positionMs: Long,
        currentDurationMs: Long,
        shuffle: Boolean = false,
    ): ConnectPlayback? {
        val current = queue.getOrNull(index) ?: return null
        if (!isShareable(current)) return null
        var newIndex = -1
        val tracks = ArrayList<com.music.laya.data.listentogether.PartyTrack>(queue.size)
        queue.forEachIndexed { i, song ->
            if (i == index) {
                newIndex = tracks.size
                tracks += song.toPartyTrack(currentDurationMs)
            } else if (isShareable(song)) {
                // The duration rides along: a lossless match on the other side is made on it.
                tracks += song.toPartyTrack(durationMs(song.durationText))
            }
        }
        return ConnectPlayback.windowed(tracks, newIndex, isPlaying, positionMs, shuffle)
    }

    /** "3:25" or "1:02:03" as milliseconds; 0 when there is nothing readable. */
    fun durationMs(text: String?): Long {
        val parts = text?.trim()?.split(':')?.map { it.toLongOrNull() ?: return 0L } ?: return 0L
        if (parts.isEmpty() || parts.size > 3) return 0L
        return parts.fold(0L) { total, part -> total * 60 + part } * 1_000
    }
}
