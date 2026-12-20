package com.music.laya.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Muzo's signed FLAC links, kept until they expire. Each `/stream/lossless` lookup costs a credit,
 * but the links it returns (`?exp=…&sig=…`, about four hours) play for free, so a track heard again
 * before then is served from here without asking. The links hold no key. Kept on disk so a restart
 * does not cost a second credit either.
 */
internal class DesktopMuzoLinks(
    private val file: Path?,
    private val nowSec: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private class Entry(val expSec: Long, val urls: List<String>)

    private val entries = LinkedHashMap<String, Entry>()
    private var loaded = false

    /** The saved links for [trackId], if they stay valid for [validForSec] more seconds. */
    @Synchronized
    fun get(trackId: String, validForSec: Long): List<String>? {
        load()
        val entry = entries[trackId] ?: return null
        return entry.urls.takeIf { entry.expSec - nowSec() >= validForSec }
    }

    @Synchronized
    fun put(trackId: String, urls: List<String>) {
        val links = urls.filter { it.isNotBlank() }.distinct()
        val exp = links.mapNotNull(::expiryOf).minOrNull() ?: return
        load()
        entries.remove(trackId)
        entries[trackId] = Entry(exp, links)
        save()
    }

    /** Drops a link that stopped answering before its stated expiry. */
    @Synchronized
    fun forget(trackId: String) {
        load()
        if (entries.remove(trackId) != null) save()
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val lines = file?.takeIf(Files::exists)?.let { runCatching { Files.readAllLines(it) }.getOrNull() } ?: return
        for (line in lines) {
            val parts = line.split('\t')
            val exp = parts.getOrNull(1)?.toLongOrNull() ?: continue
            if (parts.size < 3) continue
            entries[parts[0]] = Entry(exp, parts.drop(2))
        }
    }

    private fun save() {
        val now = nowSec()
        entries.entries.removeIf { it.value.expSec <= now }
        while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
        val target = file ?: return
        runCatching {
            Files.createDirectories(target.parent)
            val temp = target.resolveSibling("${target.fileName}.tmp")
            Files.write(temp, entries.map { (id, e) -> (listOf(id, e.expSec.toString()) + e.urls).joinToString("\t") })
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
    }

    companion object {
        private const val MAX_ENTRIES = 2_000

        /** Seconds of life a link needs to play a track of [durationSec] to its end, with room for pauses. */
        fun neededFor(durationSec: Int): Long = durationSec.coerceAtLeast(0) + 15 * 60L

        internal fun expiryOf(url: String): Long? =
            Regex("[?&]exp=(\\d+)").find(url)?.groupValues?.get(1)?.toLongOrNull()

        val shared: DesktopMuzoLinks by lazy {
            DesktopMuzoLinks(runCatching { DesktopMediaCache.directory.parent.resolve("muzo-links.tsv") }.getOrNull())
        }
    }
}
