package com.music.laya.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.laya.data.settings.AppSettings
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import com.music.laya.data.settings.IosCustomization as P

/*
 * The iOS fork's "player and convenience" settings, on the desktop: lyric fonts and source line,
 * keeping the lyric version from track to track, opening the player on a pick, hiding the Listen
 * Together and video buttons, scheduled cache clearing. The values live in the shared
 * IosCustomization (installed in Main with the "desktop_" prefix), as on the phone.
 */

@Composable
private fun Toggle(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().desktopRowClickable { onChange(!checked) }.padding(vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, color = DesktopSecondary, style = MaterialTheme.typography.bodyMedium, maxLines = 3)
        }
        Spacer(Modifier.width(18.dp))
        Switch(checked = checked, onCheckedChange = onChange, colors = desktopSwitchColors())
    }
}

@Composable
private fun SliderRow(label: String, value: Int, range: IntRange, step: Int, format: (Int) -> String, onChange: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth()) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(format(value), color = DesktopSecondary, style = MaterialTheme.typography.bodyMedium)
        }
        DesktopBareSlider(
            value = value.toFloat(),
            onValueChange = { onChange(((it / step).roundToInt() * step).coerceIn(range)) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = (range.last - range.first) / step - 1,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** Lyrics: font size and weight (one for all, or Korean and Latin apart), the source line, the kept version. */
@Composable
internal fun DesktopLyricsCustomization() {
    val showProvider by P.showLyricsProvider.collectAsState()
    val retained by AppSettings.retainedLyricsMode.collectAsState()
    val separate by P.separateFonts.collectAsState()
    val size by P.fontSize.collectAsState()
    val weight by P.fontWeight.collectAsState()
    val koSize by P.koreanSize.collectAsState()
    val koWeight by P.koreanWeight.collectAsState()
    val laSize by P.latinSize.collectAsState()
    val laWeight by P.latinWeight.collectAsState()

    Toggle(
        DesktopStrings["cz_lyrics_provider", "Show lyrics source and change"],
        DesktopStrings["cz_lyrics_provider_sub", "The line under the lyrics naming where they came from, with its change button"],
        showProvider,
    ) { P.set("show_lyrics_provider", P.showLyricsProvider, it) }
    Toggle(
        DesktopStrings["cz_retain_lyrics", "Keep translation and romanization"],
        DesktopStrings["cz_retain_lyrics_sub", "The next track opens in the lyric version you chose last"],
        retained != null,
    ) { AppSettings.setRetainLyricsMode(it) }
    Toggle(
        DesktopStrings["cz_separate_fonts", "Separate Korean and Latin fonts"],
        DesktopStrings["cz_separate_fonts_sub", "Size and weight for Hangul and for other letters apart"],
        separate,
    ) { P.set("separate_fonts", P.separateFonts, it) }

    val sizeFormat: (Int) -> String = { "$it" }
    val weightFormat: (Int) -> String = { "$it" }
    if (!separate) {
        SliderRow(DesktopStrings["cz_font_size", "Lyrics size"], size, 18..52, 1, sizeFormat) { P.set("font_size", P.fontSize, it) }
        SliderRow(DesktopStrings["cz_font_weight", "Lyrics weight"], weight, 100..900, 100, weightFormat) { P.set("font_weight", P.fontWeight, it) }
    } else {
        SliderRow(DesktopStrings["cz_korean_size", "Korean size"], koSize, 18..52, 1, sizeFormat) { P.set("korean_size", P.koreanSize, it) }
        SliderRow(DesktopStrings["cz_korean_weight", "Korean weight"], koWeight, 100..900, 100, weightFormat) { P.set("korean_weight", P.koreanWeight, it) }
        SliderRow(DesktopStrings["cz_latin_size", "Latin size"], laSize, 18..52, 1, sizeFormat) { P.set("latin_size", P.latinSize, it) }
        SliderRow(DesktopStrings["cz_latin_weight", "Latin weight"], laWeight, 100..900, 100, weightFormat) { P.set("latin_weight", P.latinWeight, it) }
    }
    // Live preview, drawn the way the player draws a line (34 is the player's own lyric size).
    Text(
        lyricPreview(separate, size, weight, koSize, koWeight, laSize, laWeight),
        modifier = Modifier.padding(top = 10.dp, bottom = 6.dp),
    )
}

private fun lyricPreview(separate: Boolean, size: Int, weight: Int, ks: Int, kw: Int, ls: Int, lw: Int): AnnotatedString {
    // The settings page shows it at 60% of the player's size.
    fun style(s: Int, w: Int) = SpanStyle(fontSize = (s * 0.6f).sp, fontWeight = FontWeight(w))
    return buildAnnotatedString {
        withStyle(if (separate) style(ks, kw) else style(size, weight)) { append("너를 만나 ") }
        withStyle(if (separate) style(ls, lw) else style(size, weight)) { append("I'm in love") }
    }
}

/** The player: open it on a pick, and the two buttons the fork hides by default. */
@Composable
internal fun DesktopPlayerCustomization() {
    val openPlayer by P.openPlayer.collectAsState()
    val hideParty by P.hideParty.collectAsState()
    val hideVideo by P.hideVideo.collectAsState()
    Toggle(
        DesktopStrings["cz_open_player", "Open the player when a song is picked"],
        DesktopStrings["cz_open_player_sub", "Choosing a song from a list opens the full player"],
        openPlayer,
    ) { P.set("open_player", P.openPlayer, it) }
    Toggle(
        DesktopStrings["cz_hide_party", "Hide the Listen Together button"],
        DesktopStrings["cz_hide_party_sub", "Listen Together still works from Settings"],
        hideParty,
    ) { P.set("hide_party", P.hideParty, it) }
    Toggle(
        DesktopStrings["cz_hide_video", "Hide the video button"],
        DesktopStrings["cz_hide_video_sub", "Music videos can still be opened from the song menu"],
        hideVideo,
    ) { P.set("hide_video", P.hideVideo, it) }
}

/** Storage: clear every cache on a schedule (the fork's #27). */
@Composable
internal fun DesktopCacheScheduleRow() {
    val days by P.cacheAutoClearDays.collectAsState()
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        Text(DesktopStrings["cz_cache_auto", "Clear cache automatically"], style = MaterialTheme.typography.bodyLarge)
        Text(
            DesktopStrings["cz_cache_auto_sub", "Songs, images and lyric translations; downloads are never touched"],
            color = DesktopSecondary,
            style = MaterialTheme.typography.bodyMedium,
        )
        Row(Modifier.padding(top = 8.dp)) {
            P.CACHE_AUTO_CLEAR_DAYS.forEach { option ->
                FilterChip(
                    selected = days == option,
                    onClick = { P.setCacheAutoClearDays(option) },
                    label = {
                        Text(
                            when (option) {
                                0 -> DesktopStrings["cz_off", "Off"]
                                1 -> DesktopStrings["cz_daily", "Daily"]
                                else -> DesktopStrings.format("cz_every_days", option, fallback = "Every %1\$d days")
                            },
                        )
                    },
                    colors = desktopChipColors(),
                    modifier = Modifier.padding(end = 8.dp),
                )
            }
        }
    }
}

/** Every cache the desktop keeps, emptied through its owner. Downloads and local music are not caches. */
internal object DesktopCacheCleaner {
    private const val DAY_MS = 24 * 60 * 60 * 1000L

    fun clearAll() {
        DesktopMediaCache.clear()
        DesktopArtworkCache.clear()
        DesktopSignatureImages.clear()
        com.music.laya.data.canvas.AppleArtistArtRepository.clear()
        DesktopArtistSignatures.clear()
        P.cacheClearedAtMs = System.currentTimeMillis()
        DesktopTrackLog.log("cache: cleared")
    }

    /** At launch: clears once the chosen number of days has passed since the last clear. */
    fun clearIfDue(scope: CoroutineScope) {
        val days = P.cacheAutoClearDays.value
        val last = P.cacheClearedAtMs
        val now = System.currentTimeMillis()
        // The first launch with the setting starts the clock rather than clearing at once.
        if (last == 0L) { P.cacheClearedAtMs = now; return }
        if (days == 0 || now - last < days * DAY_MS) return
        scope.launch(Dispatchers.IO) { runCatching { clearAll() } }
    }
}

/**
 * Keeps the display awake while lyrics are on screen and playing (the fork's IosScreenAwake), with a
 * macOS power assertion: released the moment either stops, and with the process.
 */
internal object DesktopScreenAwake {
    @Suppress("FunctionName")
    private interface IOKit : Library {
        fun IOPMAssertionCreateWithName(type: Pointer, level: Int, name: Pointer, id: IntByReference): Int
        fun IOPMAssertionRelease(id: Int): Int
    }

    @Suppress("FunctionName")
    private interface CF : Library {
        fun CFStringCreateWithCString(alloc: Pointer?, text: String, encoding: Int): Pointer
    }

    private const val UTF8 = 0x08000100
    private const val ON = 255
    private val iokit by lazy { if (DesktopPlatform.isMac) runCatching { Native.load("IOKit", IOKit::class.java) }.getOrNull() else null }
    private val cf by lazy { if (DesktopPlatform.isMac) runCatching { Native.load("CoreFoundation", CF::class.java) }.getOrNull() else null }
    private var assertion: Int? = null

    @Synchronized
    fun keep(awake: Boolean) {
        val io = iokit ?: return
        if (awake && assertion == null) {
            val c = cf ?: return
            val id = IntByReference()
            val type = c.CFStringCreateWithCString(null, "PreventUserIdleDisplaySleep", UTF8)
            val name = c.CFStringCreateWithCString(null, "Laya is showing lyrics", UTF8)
            if (io.IOPMAssertionCreateWithName(type, ON, name, id) == 0) assertion = id.value
        } else if (!awake) {
            assertion?.let(io::IOPMAssertionRelease)
            assertion = null
        }
    }
}

/** The Home feed as last loaded, for the section editor in Settings (which has no feed of its own). */
internal object DesktopHomeFeed {
    val shelves = kotlinx.coroutines.flow.MutableStateFlow<List<com.music.laya.data.model.HomeShelf>>(emptyList())

    /** The profile the "My Playlist" row belongs to: one list per account profile, as on the phone. */
    fun profileKey(): String? = DesktopAccounts.activeProfileId()
}

/**
 * The iOS fork's Home editor (HomeLayoutScreen): every section in its order, each with a switch and
 * up/down moves, plus "My Playlist" — playlists of your own pinned to Home by link.
 */
@Composable
internal fun DesktopHomeLayoutEditor() {
    val layout by com.music.laya.data.settings.HomeLayoutPreferences.layout.collectAsState()
    val feed by DesktopHomeFeed.shelves.collectAsState()
    val profile = DesktopHomeFeed.profileKey()
    val order = androidx.compose.runtime.remember(layout, feed) { layout.editorOrder(feed) }
    val korean = DesktopStrings.resolvedTag().startsWith("ko")
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var link by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf("") }
    var linkStatus by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<String?>(null) }

    fun label(id: String): String {
        com.music.laya.data.settings.HomeSection.entries.firstOrNull { it.id == id }?.let {
            return if (korean) it.korean else it.english
        }
        val title = id.removePrefix("feed:")
        return feed.firstOrNull { com.music.laya.data.settings.HomeSection.idFor(it) == id }?.title ?: title
    }

    fun move(id: String, by: Int) {
        val list = order.toMutableList()
        val at = list.indexOf(id)
        val to = (at + by).coerceIn(0, list.lastIndex)
        if (at < 0 || at == to) return
        list.add(to, list.removeAt(at))
        com.music.laya.data.settings.HomeLayoutPreferences.setOrder(list)
    }

    Text(
        DesktopStrings["cz_home_order_sub", "Recents always stay first. Sections YouTube adds later follow this order."],
        color = DesktopSecondary,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(vertical = 6.dp),
    )
    order.forEachIndexed { index, id ->
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label(id), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            androidx.compose.material3.IconButton(onClick = { move(id, -1) }, enabled = index > 0) {
                androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Rounded.KeyboardArrowUp, DesktopStrings["cz_move_up", "Move up"])
            }
            androidx.compose.material3.IconButton(onClick = { move(id, 1) }, enabled = index < order.lastIndex) {
                androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Rounded.KeyboardArrowDown, DesktopStrings["cz_move_down", "Move down"])
            }
            Switch(
                checked = id !in layout.hidden,
                onCheckedChange = { com.music.laya.data.settings.HomeLayoutPreferences.setVisible(id, it) },
                colors = desktopSwitchColors(),
            )
        }
    }
    Text(
        DesktopStrings["cz_reset_sections", "Reset order"],
        color = DesktopSecondary,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(vertical = 10.dp).desktopRowClickable { com.music.laya.data.settings.HomeLayoutPreferences.resetSections() },
    )

    // My Playlist: pin playlists by their YouTube or Spotify link.
    Text(
        DesktopStrings["cz_my_playlist", "My Playlist"].uppercase(),
        color = DesktopSecondary,
        style = MaterialTheme.typography.labelSmall,
        modifier = Modifier.padding(top = 14.dp, bottom = 4.dp),
    )
    val pinned = layout.playlists(profile)
    pinned.forEach { playlist ->
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(playlist.title, style = MaterialTheme.typography.bodyLarge)
                Text(playlist.subtitle, color = DesktopSecondary, style = MaterialTheme.typography.bodySmall)
            }
            Text(
                DesktopStrings["cz_remove", "Remove"],
                color = DesktopDestructive,
                modifier = Modifier.desktopRowClickable {
                    com.music.laya.data.settings.HomeLayoutPreferences.setPlaylists(profile, pinned - playlist)
                }.padding(8.dp),
            )
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.material3.OutlinedTextField(
            value = link,
            onValueChange = { link = it; linkStatus = null },
            singleLine = true,
            placeholder = { Text(DesktopStrings["cz_playlist_link", "YouTube or Spotify playlist link"]) },
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            DesktopStrings["cz_add", "Add"],
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.desktopRowClickable {
                val text = link
                linkStatus = DesktopStrings["cz_adding", "Adding…"]
                scope.launch {
                    runCatching { com.music.laya.data.settings.HomePlaylist.fromLink(text) }
                        .onSuccess { found ->
                            if (found == null) {
                                linkStatus = DesktopStrings["cz_link_invalid", "Not a YouTube or Spotify playlist link"]
                            } else {
                                com.music.laya.data.settings.HomeLayoutPreferences.setPlaylists(profile, pinned + found)
                                link = ""
                                linkStatus = null
                            }
                        }
                        .onFailure { linkStatus = it.message ?: DesktopStrings["cz_link_failed", "Could not open that playlist"] }
                }
            }.padding(12.dp),
        )
    }
    linkStatus?.let { Text(it, color = DesktopSecondary, style = MaterialTheme.typography.bodySmall) }
}

/** Downloads: the iOS fork's liked-song downloads, off by default. */
@Composable
internal fun DesktopLikedDownloadsToggle() {
    val on by P.downloadLikes.collectAsState()
    Toggle(
        DesktopStrings["cz_download_likes", "Download liked songs"],
        DesktopStrings[
            "cz_download_likes_sub",
            "Your liked songs, and each new like, are saved for offline. Unliking never deletes a download.",
        ],
        on,
    ) { P.set("download_likes", P.downloadLikes, it) }
}
