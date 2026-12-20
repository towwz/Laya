package com.music.laya.desktop

import com.music.laya.data.model.Song
import com.music.laya.data.model.durationMillis
import java.util.Locale
import kotlin.math.abs

/** Conservative cross-catalogue matching for source fallback. */
internal object DesktopTrackMatcher {

    /** A title split into what it is and what is said about it. */
    internal data class TitleParts(
        val words: List<String>,
        val core: String,
        val versions: Set<String>,
        /**
         * The same title said another way after a dash — "ひみつ基地 - Secret base" — which a
         * catalogue may file the track under instead ("Secret base" by kessoku band on Tidal).
         */
        val alternates: List<List<String>> = emptyList(),
    ) {
        val cores: Set<String> get() = setOf(core) + alternates.map { it.joinToString("") }
    }

    fun best(candidates: List<Song>, target: Song): Song? = ranked(candidates, target).firstOrNull()

    /**
     * Every candidate that is the same recording, most confident first.
     *
     * [creditsByRuntime] lets a runtime agreeing to the second vouch for credits that name nobody in
     * common — for Tidal and Qobuz only, see [score]. Elsewhere (JioSaavn, addons) the same title
     * under another artist at the same length is a real cover often enough that it stays refused.
     */
    fun ranked(candidates: List<Song>, target: Song, creditsByRuntime: Boolean = false): List<Song> = candidates
        .mapNotNull { candidate -> score(candidate, target, creditsByRuntime)?.let { candidate to it } }
        // A row let in on runtime alone is a last resort: with any properly credited row in hand,
        // it is not opened at all.
        .let { scored -> scored.filter { it.second >= 100 }.ifEmpty { scored } }
        .sortedByDescending { it.second }
        .map { it.first }

    /** Whether two rows agree on runtime to within [seconds]. */
    fun withinSeconds(candidate: Song, target: Song, seconds: Int): Boolean {
        val wanted = target.durationMillis().takeIf { it > 0L } ?: return false
        val got = candidate.durationMillis().takeIf { it > 0L } ?: return false
        return abs(wanted - got) <= seconds * 1_000L
    }

    /** What to ask a catalogue for, in the order to ask it. */
    fun queries(target: Song): List<String> {
        val title = searchableTitle(target.title, target.artist)
        if (title.isBlank()) return emptyList()
        val artist = primaryArtist(target.artist)
        val own = if (artist.isBlank()) listOf(title) else listOf("$title $artist", title)
        // Last, the title's translation, for a catalogue that files the track under that alone.
        val translated = parseTitle(target.title, target.artist).alternates
            .map { it.joinToString(" ") }
            .filter { it.isNotBlank() && it != title }
            .map { if (artist.isBlank()) it else "$it $artist" }
        return (own + translated).distinct()
    }

    /** The title with the packaging taken off, version markers kept. */
    internal fun searchableTitle(title: String, artist: String = ""): String =
        parseTitle(title, artist).let { (it.words + it.versions).joinToString(" ") }

    /** The first credited artist — who a catalogue is most likely to file the track under. */
    internal fun primaryArtist(artist: String): String =
        artist.lowercase(Locale.ROOT).split(ARTIST_SEPARATOR).firstOrNull()?.trim().orEmpty()

    private fun score(candidate: Song, target: Song, creditsByRuntime: Boolean): Int? {
        val wanted = parseTitle(target.title, target.artist)
        val got = parseTitle(candidate.title, candidate.artist)
        if (wanted.core.isEmpty() || got.core.isEmpty()) return null
        // Either side's own title or its translation after a dash.
        if (wanted.cores.none { it.isNotEmpty() && it in got.cores }) return null
        // Direction matters both ways round: asking for the album cut must not land on the live
        // take, and asking for the live take must not land on the album cut.
        if (wanted.versions != got.versions) return null

        val targetArtists = artistNames(target.artist)
        val candidateArtists = artistNames(candidate.artist)
        val wantedDuration = target.durationMillis().takeIf { it > 0L }
        val candidateDuration = candidate.durationMillis().takeIf { it > 0L }
        val artistsAgree = targetArtists.isEmpty() || candidateArtists.isEmpty() ||
            targetArtists.any { wanted -> candidateArtists.any { got -> sameArtist(wanted, got) } }
        var crossScript = false
        if (!artistsAgree) {
            // A credit YouTube Music localised into Hangul or kana against the catalogue's Latin
            // one — "녹황색사회" against "Ryokuoushoku Shakai" — cannot be compared, only told apart
            // from a stranger. A title in its own script that also runs the same length is that; a
            // Latin title is not ("NO PAIN" by 실리카겔 is not Marcus King's). One way only: a
            // Latin credit against a catalogue's kana one is a cover more often than not
            // ("青春コンプレックス" by 北澤ゆうほ is not kessoku band's).
            crossScript = nonLatinOnly(targetArtists) && latinOnly(candidateArtists) &&
                wanted.core.any { it.code > 127 && it.isLetter() } &&
                wantedDuration != null && candidateDuration != null &&
                abs(wantedDuration - candidateDuration) <= CROSS_SCRIPT_TOLERANCE_MS
            // Credits that name nobody in common are otherwise also how one artist reads in two scripts
            // the other way round: YouTube Music in Korean credits 혁오, Tidal and Qobuz credit HYUKOH.
            // For Tidal/Qobuz ([creditsByRuntime]) the same exact title at a runtime agreeing to the
            // second is the same master, as the phone's TrackMatcher (CREDIT_OVERRIDE_SEC) has it.
            val byRuntime = creditsByRuntime && !target.isVideo && withinSeconds(candidate, target, CREDIT_OVERRIDE_SEC)
            if (!crossScript && !byRuntime) return null
        }

        if (wantedDuration != null && candidateDuration != null &&
            abs(wantedDuration - candidateDuration) > DURATION_TOLERANCE_MS
        ) return null

        val artistScore = when {
            !artistsAgree && !crossScript -> -30
            !artistsAgree -> 0
            targetArtists.isEmpty() || candidateArtists.isEmpty() -> 0
            targetArtists == candidateArtists -> 30
            else -> 20
        }
        val durationScore = when {
            wantedDuration == null || candidateDuration == null -> 0
            else -> (20 - (abs(wantedDuration - candidateDuration) / 1_000L).toInt()).coerceAtLeast(0)
        }
        return 100 + artistScore + durationScore
    }

    /** A title split into its core words and the qualifiers around them. */
    internal fun parseTitle(raw: String, artist: String = ""): TitleParts {
        val versions = sortedSetOf<String>()
        var text = raw.lowercase(Locale.ROOT).replace("&", " and ")

        // Bracketed asides, innermost first: (From "Awarapan 2"), [Official Audio], (Live at
        // Wembley).
        repeat(BRACKET_PASSES) {
            if (!BRACKETED.containsMatchIn(text)) return@repeat
            text = BRACKETED.replace(text) { match ->
                classify(match.groupValues[1], versions)
                " "
            }
        }
        // An unbalanced bracket — a title truncated mid-aside — takes the rest of the line with it
        // rather than leaving half an aside in the core.
        text.indexOfFirst { it == '(' || it == '[' }.takeIf { it >= 0 }?.let { open ->
            classify(text.substring(open), versions)
            text = text.substring(0, open)
        }
        // Dash- and pipe-separated tails.
        val alternates = mutableListOf<List<String>>()
        repeat(DASH_PASSES) {
            val dash = DASH.find(text) ?: return@repeat
            val head = text.substring(0, dash.range.first)
            val tail = text.substring(dash.range.last + 1)
            text = if (isArtistName(head, artist)) {
                classify(head, versions)
                tail
            } else {
                // A tail that says nothing about the version is the title again in other words.
                if (!classify(tail, versions)) plainWords(tail)?.let { alternates += it }
                head
            }
        }
        // A feat.
        text = text.replace(FEATURING, " ")

        var words = text.split(WORD_SEPARATOR)
            .map { it.replace(NON_ALNUM, "") }
            .filter { it.isNotEmpty() && it !in JOINING_WORDS }
        // An upload's trailing label, printed without brackets to hang it on.
        while (words.size > 1 && words.last() in TRAILING_NOISE) {
            words = words.dropLast(1)
        }
        return TitleParts(words = words, core = words.joinToString(""), versions = versions, alternates = alternates)
    }

    /** [segment]'s words, or null when it has none or is only packaging ("Official Audio"). */
    private fun plainWords(segment: String): List<String>? {
        val words = segment.replace(FEATURING, " ").split(WORD_SEPARATOR)
            .map { it.replace(NON_ALNUM, "") }
            .filter { it.isNotEmpty() && it !in JOINING_WORDS }
        val kept = words.dropLastWhile { it in TRAILING_NOISE }
        return kept.takeIf { it.isNotEmpty() && kept.joinToString("") !in NEUTRAL_SEGMENTS }
    }

    /** Files one dropped segment under [versions], or discards it. True when it named a version. */
    private fun classify(segment: String, versions: MutableSet<String>): Boolean {
        val words = segment.split(WORD_SEPARATOR)
            .map { it.replace(NON_ALNUM, "") }
            .filter { it.isNotEmpty() }
        if (words.isEmpty()) return false
        if (words.joinToString("") in NEUTRAL_SEGMENTS) return false
        val marks = words.filter { it in VERSION_WORDS }
        if (marks.isNotEmpty()) versions += marks
        return marks.isNotEmpty()
    }

    private fun isArtistName(text: String, artist: String): Boolean {
        if (artist.isBlank()) return false
        val words = text.split(WORD_SEPARATOR).map { it.replace(NON_ALNUM, "") }.filter { it.isNotEmpty() }
        if (words.isEmpty()) return false
        val credited = artist.lowercase(Locale.ROOT).split(WORD_SEPARATOR)
            .map { it.replace(NON_ALNUM, "") }
            .filter { it.isNotEmpty() }
            .toSet()
        return words.all { it in credited }
    }

    private fun artistNames(value: String): Set<List<String>> {
        val normalized = value.lowercase(Locale.ROOT).trim()
        if (normalized.isUnknownArtist()) return emptySet()
        // "Yorushika(ヨルシカ)": the bracket is the same artist in another script, so each is a name.
        val asides = BRACKETED.findAll(normalized).map { it.groupValues[1] }.toList()
        return (listOf(BRACKETED.replace(normalized, " ")) + asides)
            .flatMap { it.split(ARTIST_SEPARATOR) }
            .map { name ->
                name.split(WORD_SEPARATOR)
                    .map { it.replace(NON_ALNUM, "") }
                    // Single letters go — "A. R. Rahman" is "AR Rahman" — but a single non-Latin
                    // letter can be the whole credit, as 비 is.
                    .filter { it.length > 1 || it.any { letter -> letter.code > 127 && letter.isLetter() } }
            }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    private fun latinOnly(names: Set<List<String>>) = names.flatten().all { word -> word.none { it.code > 127 } }
    private fun nonLatinOnly(names: Set<List<String>>) = names.flatten().all { word -> word.none { it in 'a'..'z' } }

    private fun String.isUnknownArtist(): Boolean =
        this in setOf("unknown", "unknown artist", "unknown artist(s)")

    private fun sameArtist(first: List<String>, second: List<String>): Boolean =
        containsWords(first, second) || containsWords(second, first)

    private fun containsWords(outer: List<String>, inner: List<String>): Boolean =
        inner.isNotEmpty() && inner.size <= outer.size &&
            (0..outer.size - inner.size).any { start ->
                outer.subList(start, start + inner.size) == inner
            }

    private const val BRACKET_PASSES = 3
    private const val DASH_PASSES = 3

    private val WORD_SEPARATOR = Regex("""[\s.·]+""")
    // Letters of every script: a-z alone erased Hangul, kana and CJK, so a Korean or Japanese title
    // had no core to match and no query to ask a catalogue with (from the Windows build).
    private val NON_ALNUM = Regex("""[^\p{L}\p{N}]""")
    private val BRACKETED = Regex("""[(\[]([^()\[\]]*)[)\]]""")
    private val DASH = Regex("""\s+[-–—|]+\s+""")
    private val FEATURING = Regex("""\b(feat|ft|featuring|with)\b.*""")
    private val ARTIST_SEPARATOR =
        Regex("""\s*(?:[,&/;·|]|\band\b|\bx\b|\bvs\.?\b|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b|\bwith\b)\s*""")

    private val VERSION_WORDS = setOf(
        "remix", "remixes", "rmx", "refix", "flip", "bootleg", "mashup", "medley",
        "live", "concert", "unplugged", "acoustic", "instrumental", "karaoke",
        // A stem is not the song: "Vocals Only", "Acapella" and friends carry the right title and
        // the right artist and are not remotely the recording anybody asked for.
        "vocals", "vocal", "acapella", "acappella", "backing", "stems", "stem",
        "cover", "demo", "reprise", "remake", "rework", "extended", "edit",
        "version", "mix", "dub", "vip", "session", "sessions",
        "sped", "slowed", "reverb", "nightcore", "lofi", "orchestral", "symphonic",
        "part", "pt", "chapter",
    )

    private val NEUTRAL_SEGMENTS = setOf(
        "albumversion", "originalversion", "originalmix", "singleversion",
        "radioversion", "radioedit", "stereoversion", "monoversion",
        "studioversion", "fullversion", "standardversion", "explicitversion",
        "deluxeversion", "originaltrack",
    )

    private val TRAILING_NOISE = setOf(
        "song", "songs", "video", "audio", "lyrics", "lyric", "lyrical",
        "official", "full", "hd", "hq", "4k", "mp3", "ost", "soundtrack",
    )

    private val JOINING_WORDS = setOf("and")

    private const val DURATION_TOLERANCE_MS = 30_000L
    private const val CROSS_SCRIPT_TOLERANCE_MS = 2_000L

    /** How exactly two runtimes must agree to vouch for credits that disagree. */
    private const val CREDIT_OVERRIDE_SEC = 2
}
