package com.music.laya.desktop

import kotlinx.serialization.Serializable
import java.net.URI

/** The kinds of source this build knows how to talk to. */
@Serializable
internal enum class DesktopSourceKind(
    private val labelEn: String,
    private val detailEn: String,
    private val labelsEn: List<String>,
    val needsServer: Boolean,
    val supportsLossless: Boolean,
    val rank: Int,
) {
    /** An addon server the user pointed at themselves. */
    ADDON(
        labelEn = "Addon",
        detailEn = "An addon server you host or were given a link to. Searched and streamed over " +
            "plain HTTP — no code is downloaded or run.",
        labelsEn = listOf("FLAC", "Lossless", "Hi-Res"),
        needsServer = true,
        supportsLossless = true,
        rank = 0,
    ),

    /** A module index the user pointed at themselves. */
    CUSTOM_MODULE(
        labelEn = DesktopStrings["d_custom_module", "Custom module"],
        detailEn = "Your own compatible module index. Tried before the built-in one.",
        labelsEn = listOf("FLAC", "Lossless", "Hi-Res", "Plugins"),
        needsServer = true,
        supportsLossless = true,
        rank = 0,
    ),

    /** A module index seeded from a build-time URL. */
    MODULE(
        labelEn = DesktopStrings["d_module_source", "Module source"],
        detailEn = "JavaScript modules for FLAC, lossless, Hi-Res and more.",
        labelsEn = listOf("FLAC", "Lossless", "Hi-Res", "Plugins"),
        needsServer = true,
        supportsLossless = true,
        rank = 1,
    ),
    /** Built-in Tidal through the SpotiFLAC extensions' broker; see [DesktopLossless]. */
    TIDAL(
        labelEn = "Tidal",
        detailEn = "Lossless FLAC from Tidal",
        labelsEn = listOf("FLAC", "Lossless"),
        needsServer = false,
        supportsLossless = true,
        rank = 1,
    ),
    QOBUZ(
        labelEn = "Qobuz",
        detailEn = "Lossless and Hi-Res FLAC from Qobuz",
        labelsEn = listOf("FLAC", "Lossless", "Hi-Res"),
        needsServer = false,
        supportsLossless = true,
        rank = 1,
    ),
    JIOSAAVN(
        labelEn = "JioSaavn",
        detailEn = "High Quality · 320kbps",
        labelsEn = listOf("High Quality", "320kbps"),
        needsServer = false,
        supportsLossless = false,
        rank = 2,
    ),
    YOUTUBE(
        labelEn = "YouTube Music",
        detailEn = "Lossy · Full catalogue · Radio",
        labelsEn = listOf("Lossy", "Full catalogue", "Radio"),
        needsServer = false,
        supportsLossless = false,
        rank = 3,
    ),
    ;

    /** The name, in the language in force when it is read. */
    val label: String get() = DesktopStrings["d_src_label_${name.lowercase()}", labelEn]

    /** The one-line description, resolved at display time. */
    val detail: String get() = DesktopStrings["d_src_detail_${name.lowercase()}", detailEn]

    /** The capability chips; those with no catalogue entry (FLAC, 320kbps…) read as written. */
    val labels: List<String>
        get() = labelsEn.map { DesktopStrings["d_tag_${it.lowercase().replace(Regex("[^a-z0-9]+"), "_")}", it] }
}

/** The stream ceiling in force, as the rungs the settings sheet offers. */
internal enum class DesktopAudioQuality(
    /** Ceiling for the YouTube ladder. */
    val maxKbps: Int,
    private val labelEn: String,
    private val detailEn: String,
) {
    LOW(64, "Low", "~64 kbps · smallest download"),
    MEDIUM(Int.MAX_VALUE, "Medium", "Best available · ~171 kbps Opus"),
    HIGH(Int.MAX_VALUE, "High", "JioSaavn up to 320kbps, YouTube fallback"),
    LOSSLESS(Int.MAX_VALUE, "Lossless", "Your addons + JioSaavn, bit-exact where available"),
    ;

    val label: String
        get() = DesktopStrings[if (this == LOSSLESS) "d_tag_lossless" else "d_q_label_${name.lowercase()}", labelEn]

    val detail: String get() = DesktopStrings["d_q_detail_${name.lowercase()}", detailEn]

    /** Whether a stream started under this ceiling may be served by [kind]. */
    fun permits(kind: DesktopSourceKind): Boolean = when (this) {
        LOSSLESS -> true
        // No lossless answer is wanted here, and a source that can serve one is the slow half of
        // the list.
        HIGH -> !kind.supportsLossless
        MEDIUM, LOW -> kind == DesktopSourceKind.YOUTUBE
    }

    companion object {
        /** The stored rung, migrating what older builds wrote. */
        fun stored(raw: String?, hasFourRungs: Boolean): DesktopAudioQuality {
            val value = raw?.trim()?.uppercase()?.takeIf { it.isNotBlank() } ?: return LOSSLESS
            val parsed = entries.firstOrNull { it.name == value }
                ?: if (value == "STANDARD") MEDIUM else return LOSSLESS
            return if (!hasFourRungs && parsed == HIGH) LOSSLESS else parsed
        }
    }
}

/** One source entry, including the user-visible name and enabled state. */
@Serializable
internal data class DesktopSourceConfig(
    val id: String,
    val kind: DesktopSourceKind,
    val label: String = "",
    val baseUrl: String = "",
    val enabled: Boolean = true,
    /** The addon manifest's `allowDownloads`, as last read. */
    val allowDownloads: Boolean = true,
    /**
     * The User-Agent this addon is asked with, or blank for [DesktopAddonClient.USER_AGENT]. Some
     * addons only answer the client they were written for — `BitChord/v1.8.1`, say.
     */
    val userAgent: String = "",
    val apiKey: String = "",
) {
    val displayName: String
        get() = label.ifBlank {
            baseUrl.takeIf(String::isNotBlank)
                ?.let { runCatching { URI.create(it).host }.getOrNull() }
                ?.takeIf(String::isNotBlank)
                ?: kind.label
        }

    val isComplete: Boolean
        get() = (!kind.needsServer || baseUrl.isNotBlank()) && (!isMuzo || apiKey.isNotBlank())

    /** The built-in Muzo entry: a keyed addon that is nothing without the listener's own key. */
    val isMuzo: Boolean
        get() = id == MUZO_SOURCE_ID

    /** Whether this entry exists because the user added it, and so can be removed. */
    val isUserAdded: Boolean
        get() = (kind == DesktopSourceKind.ADDON || kind == DesktopSourceKind.CUSTOM_MODULE) && !isMuzo

    /**
     * Placed with the user's own addons: those, and Muzo, which is built in (not removable) but asked
     * first by default. The build-seeded Nightly addon has a fixed place.
     */
    val isReorderable: Boolean
        get() = (isUserAdded || isMuzo) && id != NIGHTLY_SOURCE_ID
}

/** The build-seeded HiRes-Nightly addon's id. */
internal const val NIGHTLY_SOURCE_ID = "__build_nightly__"

/**
 * Muzo Data (data.kouzu.in): FLAC by YouTube video id, one credit per lookup on the listener's
 * own key. Its answer is the keyed-addon shape — `{ url, format, quality }` for `?id=` — so it is
 * an addon entry with a fixed address; see [DesktopAddonClient.stream].
 */
internal const val MUZO_SOURCE_ID = "muzo"
internal const val MUZO_URL = "https://data.kouzu.in/api/v1/stream/lossless"
internal const val MUZO_KEY_PAGE = "https://data.kouzu.in/console"

/** The CDN node that takes the API key as a bearer token (the other two want a signed URL). */
internal const val MUZO_CDN = "https://broken-sunset-356a.veltrix620.workers.dev"

/** Muzo's open ingest queue: no key, no credit. */
internal const val MUZO_ADD_URL = "https://data.kouzu.in/api/v1/stream/add"

/** Muzo's account endpoint: quota-exempt, so the key check costs no credit. */
internal const val MUZO_ACCOUNT_URL = "https://data.kouzu.in/api/v1/user/me"

/**
 * The walk order. Until the listener arranges the list it is by kind rank, and within a rank by the
 * order the list is stored in; once they have ([DesktopSourceOrder.custom]) it is the stored order
 * itself, with YouTube Music always last — it is the fallback every other source is tried before.
 */
internal fun List<DesktopSourceConfig>.inSourceOrder(
    custom: Boolean = DesktopSourceOrder.custom,
): List<DesktopSourceConfig> =
    if (custom) sortedBy { it.kind == DesktopSourceKind.YOUTUBE } else inDefaultOrder()

/** The original app's order: added sources, Qobuz, Tidal, the build-seeded Nightly addon, then the rest. */
private fun List<DesktopSourceConfig>.inDefaultOrder(): List<DesktopSourceConfig> {
    val userAddons = filter(DesktopSourceConfig::isReorderable)
    val nightly = firstOrNull { it.id == NIGHTLY_SOURCE_ID }
    val lossless = filter { it.kind == DesktopSourceKind.QOBUZ || it.kind == DesktopSourceKind.TIDAL }
        .sortedBy { it.kind != DesktopSourceKind.QOBUZ }
    val rest = filter {
        !it.isUserAdded && !it.isMuzo && it.kind != DesktopSourceKind.QOBUZ && it.kind != DesktopSourceKind.TIDAL
    }
        .sortedBy { it.kind.rank }
    return userAddons + lossless + listOfNotNull(nightly) + rest
}

/** Whether the listener has put the sources in an order of their own (Settings → Sources). */
internal object DesktopSourceOrder {
    private const val KEY = "source_order_custom"

    @Volatile
    var custom: Boolean = runCatching { DesktopPersistence().boolean(KEY, false) }.getOrDefault(false)
        private set

    fun markCustom() {
        DesktopPersistence().saveBoolean(KEY, true)
        custom = true
    }
}

/**
 * Moves any source but YouTube Music one place up or down the walk, across kinds: Qobuz above Tidal,
 * Tidal above an addon. YouTube Music stays last. Returns the whole list in its new order.
 */
internal fun moveSource(
    configs: List<DesktopSourceConfig>,
    sourceId: String,
    delta: Int,
    custom: Boolean = DesktopSourceOrder.custom,
): List<DesktopSourceConfig> {
    val ordered = configs.inSourceOrder(custom)
    val movable = ordered.filter { it.kind != DesktopSourceKind.YOUTUBE }.toMutableList()
    val from = movable.indexOfFirst { it.id == sourceId }
    if (from < 0) return ordered
    val to = (from + delta).coerceIn(0, movable.lastIndex)
    if (from != to) movable.add(to, movable.removeAt(from))
    return movable + ordered.filter { it.kind == DesktopSourceKind.YOUTUBE }
}

/** URL identity used to reject a second config for the same addon. */
internal fun canonicalSourceUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    return runCatching {
        val uri = URI.create(trimmed)
        val scheme = uri.scheme?.lowercase() ?: return@runCatching trimmed
        val host = uri.host?.lowercase() ?: return@runCatching trimmed
        val port = when {
            uri.port < 0 -> ""
            scheme == "http" && uri.port == 80 -> ""
            scheme == "https" && uri.port == 443 -> ""
            else -> ":${uri.port}"
        }
        val path = uri.rawPath.orEmpty().trimEnd('/').let { if (it == "/") "" else it }
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        "$scheme://$host$port$path$query"
    }.getOrDefault(trimmed)
}

internal fun List<DesktopSourceConfig>.duplicateOf(url: String, exceptId: String? = null): DesktopSourceConfig? {
    val wanted = canonicalSourceUrl(url)
    if (wanted.isBlank()) return null
    return firstOrNull { it.id != exceptId && canonicalSourceUrl(it.baseUrl) == wanted }
}

/** Moves one user-added source within the priority group shared by addons and legacy indexes. */
internal fun moveUserSource(
    configs: List<DesktopSourceConfig>,
    sourceId: String,
    delta: Int,
): List<DesktopSourceConfig> {
    val userAdded = configs.inSourceOrder().filter(DesktopSourceConfig::isReorderable).toMutableList()
    val from = userAdded.indexOfFirst { it.id == sourceId }
    if (from < 0) return configs
    val to = (from + delta).coerceIn(0, userAdded.lastIndex)
    if (from == to) return configs
    val moved = userAdded.removeAt(from)
    userAdded.add(to, moved)
    return (userAdded + configs.filterNot(DesktopSourceConfig::isReorderable)).inSourceOrder()
}
