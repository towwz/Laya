package com.music.laya.desktop

import com.music.laya.data.NerdStats
import com.music.laya.data.model.Song
import com.music.laya.data.sources.lossless.VerificationRequired

/**
 * Why Tidal or Qobuz gave nothing for a track, so the player can say so under its badge instead of quietly
 * playing YouTube's copy: an expired session wants the listener to verify again, a track the catalogue
 * doesn't have wants nothing at all, and the two looked the same until now.
 *
 * Keyed by the queue row's videoId. A lookup is made for the YouTube row, but the stream is asked for with the
 * catalogue's own row, so [matched] remembers which queue row each catalogue row was found for.
 */
internal object DesktopLosslessMisses {

    enum class Reason {
        EXPIRED, UNVERIFIED, NOT_FOUND, FAILED;

        fun describe(provider: String): String = when (this) {
            EXPIRED -> DesktopStrings.format("lossless_miss_expired", provider, fallback = "%1\$s session expired")
            UNVERIFIED -> DesktopStrings.format("lossless_miss_unverified", provider, fallback = "%1\$s not verified")
            NOT_FOUND -> DesktopStrings.format("lossless_miss_not_found", provider, fallback = "Not on %1\$s")
            FAILED -> DesktopStrings.format("lossless_miss_failed", provider, fallback = "%1\$s couldn't be reached")
        }

        companion object {
            /** A failed call's reason: a session the broker turned away, or anything else that went wrong. */
            fun of(failure: Throwable?): Reason = when (failure) {
                null -> NOT_FOUND
                is VerificationRequired -> EXPIRED
                else -> FAILED
            }
        }
    }

    private const val KEEP = 200

    private val lock = Any()
    /** Queue row → provider → reason, oldest first. */
    private val misses = LinkedHashMap<String, MutableMap<String, Reason>>()
    /** Catalogue row → the queue row it was matched for. */
    private val origins = LinkedHashMap<String, String>()

    fun miss(videoId: String, provider: String, reason: Reason) = edit { misses.getOrPut(videoId, ::LinkedHashMap)[provider] = reason }

    /** [found] are [provider]'s copies of [videoId]; whichever is streamed reports back under that row. */
    fun matched(videoId: String, provider: String, found: List<Song>) = edit {
        misses[videoId]?.remove(provider)
        found.forEach { origins[it.videoId] = videoId }
    }

    /** The catalogue row [rowId] had no stream, or failed with [failure]. */
    fun streamMissed(rowId: String, provider: String, failure: Throwable?) = edit {
        val origin = origins[rowId] ?: rowId
        misses.getOrPut(origin, ::LinkedHashMap)[provider] = Reason.of(failure)
    }

    fun served(rowId: String, provider: String) = edit { misses[origins[rowId] ?: rowId]?.remove(provider) }

    /** Each track's reasons as one line, e.g. "Qobuz session expired · Not on Tidal". */
    internal fun notes(): Map<String, String> = synchronized(lock) {
        misses.filterValues { it.isNotEmpty() }
            .mapValues { (_, reasons) -> reasons.entries.joinToString(" · ") { (provider, reason) -> reason.describe(provider) } }
    }

    internal fun clear() = edit {
        misses.clear()
        origins.clear()
    }

    private inline fun edit(block: () -> Unit) {
        val published = synchronized(lock) {
            block()
            while (misses.size > KEEP) misses.remove(misses.keys.first())
            while (origins.size > KEEP * 4) origins.remove(origins.keys.first())
            notes()
        }
        NerdStats.losslessMisses.value = published
    }
}
