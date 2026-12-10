package com.music.laya.desktop

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The app's own copy, in whichever language is in force.
 *
 * The catalogues are Android's own, copied in at build time from its `res` values folders,
 * so a translation written once is read by both targets and desktop never drifts into its own
 * wording for a string Android already has.
 *
 * A key with no translation in the chosen language falls back to English rather than showing the
 * key: a half-translated locale should read as mostly-English, not as a debug build.
 */
object DesktopStrings {

    /** The languages there are catalogues for, by IETF tag. */
    val available: List<DesktopLanguage> = listOf(
        DesktopLanguage("", "System default"),
        DesktopLanguage("en", "English"),
        DesktopLanguage("de", "Deutsch"),
        DesktopLanguage("es", "Español"),
        DesktopLanguage("fr", "Français"),
        DesktopLanguage("he", "עברית"),
        DesktopLanguage("hi", "हिन्दी"),
        DesktopLanguage("bn", "বাংলা"),
        DesktopLanguage("id", "Bahasa Indonesia"),
        DesktopLanguage("it", "Italiano"),
        DesktopLanguage("ja", "日本語"),
        DesktopLanguage("ko", "한국어"),
        DesktopLanguage("pl", "Polski"),
        DesktopLanguage("pt", "Português"),
        DesktopLanguage("ru", "Русский"),
        DesktopLanguage("th", "ไทย"),
        DesktopLanguage("tr", "Türkçe"),
        DesktopLanguage("vi", "Tiếng Việt"),
        DesktopLanguage("zh-Hans", "简体中文"),
        DesktopLanguage("zh-Hant", "繁體中文"),
    )

    /** Upstream's plain-English copy in the current language; see [literal]. Declared before init. */
    @Volatile private var literals: Map<String, String> = emptyMap()

    /** The JVM's locale as the process started, before any pick here replaced it. */
    private val systemLocale: Locale = Locale.getDefault()

    private val english: Map<String, String> by lazy { catalogue("en") }

    @Volatile
    private var current: Map<String, String> = emptyMap()

    private val _language = MutableStateFlow(DesktopPersistence().string(KEY_LANGUAGE))

    /** The stored choice: a tag, or blank for the system's own language. */
    val language: StateFlow<String> = _language


    /** From main, before any window: the JVM locale must be set before Compose first reads it. */
    fun install() = Unit

    /**
     * The shared player UI (desktopUi's Compose resources) reads the JVM locale, not this choice:
     * an explicitly picked language is made the default so the player speaks it too (a pick made
     * while running reaches those parts from the next launch).
     */
    private fun applyToJvm() {
        val system = systemLocale
        runCatching {
            Locale.setDefault(if (_language.value.isBlank()) system else Locale.forLanguageTag(resolvedTag()))
        }
    }

    /** Which catalogue is actually in use, after the system default is resolved. */
    fun resolvedTag(): String = resolvedTag(_language.value)

    private fun resolvedTag(chosen: String): String {
        // Migrate legacy single "zh" (Simplified) to explicit script tag.
        if (chosen.isNotBlank()) {
            if (chosen == "zh") return "zh-Hans"
            if (available.any { it.tag.equals(chosen, ignoreCase = true) }) return chosen
            return com.music.laya.data.LocaleTags.normalizeAppTag(chosen)
        }
        val system = com.music.laya.data.LocaleTags.normalizeAppTag(
            systemLocale.toLanguageTag(),
        )
        return if (available.any { it.tag.equals(system, ignoreCase = true) }) system else "en"
    }

    /**
     * One language, both layers.
     *
     * `<tag>.xml` is Android's own catalogue, copied in at build time. `desktop-<tag>.xml` holds
     * the copy only this target has — its window chrome, the source editor, output precision — and
     * is laid over the top, so a desktop key never collides with an Android one.
     *
     * zh-Hant/zh-Hans fall back to legacy "zh" files so old installs keep
     * working while the script-tagged catalogues roll out.
     */
    private fun catalogue(tag: String): Map<String, String> = when (tag) {
        "zh-Hant" ->
            load("zh-Hant").ifEmpty { load("zh") } +
                load("desktop-zh-Hant").ifEmpty { load("desktop-zh") }
        "zh-Hans" ->
            load("zh-Hans").ifEmpty { load("zh") } +
                load("desktop-zh-Hans").ifEmpty { load("desktop-zh") }
        else -> load(tag) + load("desktop-$tag")
    }

    /**
     * Upstream's plain-English UI copy (labels written as literals, not keys), in the chosen
     * language when `literals-<tag>.tsv` has the sentence; otherwise as written.
     */
    fun literal(english: String): String = literals[english] ?: english

    private fun loadLiterals(tag: String): Map<String, String> = runCatching {
        val stream = DesktopStrings::class.java.getResourceAsStream("/strings/literals-$tag.tsv") ?: return@runCatching emptyMap()
        stream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.filter { it.isNotBlank() && !it.startsWith("#") && '\t' in it }
                .associate { line -> line.substringBefore('\t') to line.substringAfter('\t') }
        }
    }.getOrDefault(emptyMap())

    fun setLanguage(tag: String) {
        DesktopPersistence().apply {
            saveString(KEY_LANGUAGE, tag)
            // Written through at once: a relaunch (the app VPN's) or a quick quit lost it otherwise.
            runCatching { preferences.flush() }
        }
        // The shared code's own language (the iOS fork's Korean/English copy) follows.
        com.music.laya.data.settings.IosCustomization.setLanguage(if (resolvedTag(tag).startsWith("ko")) "ko" else "en")
        _language.value = tag
        current = catalogue(resolvedTag())
        literals = loadLiterals(resolvedTag())
        applyToJvm()
    }

    /** The label shown for the stored choice. */
    fun languageLabel(): String =
        available.firstOrNull { it.tag == _language.value }?.label ?: "System default"

    /**
     * The string for [key], or [fallback] when no catalogue has one.
     *
     * The fallback is the English text the call site would otherwise have held literally, so an
     * untranslated key still reads as the sentence it was written as.
     */
    operator fun get(key: String, fallback: String = key): String =
        current[key] ?: english[key] ?: fallback

    /** As [get], with Android's `%1$s`-style positional arguments filled in. */
    fun format(key: String, vararg arguments: Any?, fallback: String = key): String =
        runCatching { String.format(get(key, fallback), *arguments) }.getOrDefault(get(key, fallback))

    /**
     * The `<plurals>` entry [key] for [count], with [count] filled in as `%1$d` (plus any [extra]).
     *
     * Catalogues hold them as `key#quantity`. A language with no entry for the quantity its rule
     * picks falls back to `other`, then to English, then to [fallbackOne]/[fallbackOther].
     */
    fun plural(key: String, count: Int, fallbackOne: String, fallbackOther: String, vararg extra: Any?): String {
        val quantity = pluralQuantity(resolvedTag(), count)
        val text = current["$key#$quantity"] ?: current["$key#other"]
            ?: english["$key#${pluralQuantity("en", count)}"] ?: english["$key#other"]
            ?: if (count == 1) fallbackOne else fallbackOther
        return runCatching { String.format(text, count, *extra) }.getOrDefault(text)
    }

    /** CLDR plural category for [n], for the languages the catalogues cover. */
    internal fun pluralQuantity(tag: String, n: Int): String {
        val lang = tag.substringBefore('-').lowercase()
        val m10 = n % 10
        val m100 = n % 100
        return when (lang) {
            "ja", "ko", "zh", "th", "vi", "id" -> "other"
            "fr" -> if (n == 0 || n == 1) "one" else "other"
            "hi", "bn" -> if (n == 0 || n == 1) "one" else "other"
            "he" -> when (n) { 1 -> "one"; 2 -> "two"; else -> "other" }
            "ru" -> when {
                m10 == 1 && m100 != 11 -> "one"
                m10 in 2..4 && m100 !in 12..14 -> "few"
                else -> "many"
            }
            "pl" -> when {
                n == 1 -> "one"
                m10 in 2..4 && m100 !in 12..14 -> "few"
                else -> "many"
            }
            else -> if (n == 1) "one" else "other"
        }
    }

    private fun load(tag: String): Map<String, String> = runCatching {
        val stream = DesktopStrings::class.java.getResourceAsStream("/strings/$tag.xml")
            ?: return@runCatching emptyMap()
        val document = stream.use {
            DocumentBuilderFactory.newInstance()
                .apply { isNamespaceAware = false }
                .newDocumentBuilder()
                .parse(it)
        }
        val nodes = document.getElementsByTagName("string")
        val plurals = document.getElementsByTagName("plurals")
        buildMap {
            for (index in 0 until plurals.length) {
                val node = plurals.item(index)
                val name = node.attributes?.getNamedItem("name")?.nodeValue ?: continue
                val items = node.childNodes
                for (i in 0 until items.length) {
                    val item = items.item(i)
                    val quantity = item.attributes?.getNamedItem("quantity")?.nodeValue ?: continue
                    put("$name#$quantity", unescape(item.textContent.orEmpty()))
                }
            }
            for (index in 0 until nodes.length) {
                val node = nodes.item(index)
                val name = node.attributes?.getNamedItem("name")?.nodeValue ?: continue
                put(name, unescape(node.textContent.orEmpty()))
            }
        }
    }.onFailure { DesktopTrackLog.log("language: $tag.xml could not be read: ${it.javaClass.simpleName}: ${it.message}") }
        .getOrDefault(emptyMap())

    /**
     * A catalogue value as the UI should read it.
     *
     * Android escapes an apostrophe for its own resource parser, and a `\uXXXX` can survive a
     * round trip out of source into a catalogue — either of which would otherwise be drawn
     * literally, which is how "Don't" once reached the screen as "Don\u2019t".
     */
    internal fun unescape(raw: String): String {
        val decoded = UNICODE_ESCAPE.replace(raw) { it.groupValues[1].toInt(16).toChar().toString() }
        return decoded.replace("\\'", "'").replace("\\\"", "\"").replace("\\n", "\n")
    }

    private val UNICODE_ESCAPE = Regex("""\\u([0-9a-fA-F]{4})""")

    internal const val KEY_LANGUAGE = "app_language"

    // Last in the object, after every property it reads (UNICODE_ESCAPE above): placed at the top,
    // it ran first, the regex was still null, every catalogue failed to parse, and a restart came
    // up in English whatever language had been chosen.
    init {
        current = catalogue(resolvedTag())
        literals = loadLiterals(resolvedTag())
        applyToJvm()
        DesktopTrackLog.log(
            "language: ${_language.value.ifBlank { "system" }} → ${resolvedTag()} " +
                "(${current.size} strings, ${literals.size} literals, thread ${Thread.currentThread().name})",
        )
    }
}

/** One entry in the language picker. */
data class DesktopLanguage(val tag: String, val label: String)
