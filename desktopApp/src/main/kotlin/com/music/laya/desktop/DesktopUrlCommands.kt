package com.music.laya.desktop

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.awt.Desktop
import java.net.URI
import java.net.URLDecoder

/**
 * `laya://` links, the desktop's stand-in for the iOS fork's Siri and Shortcuts actions (#25): a
 * JVM app cannot offer App Intents, but macOS Shortcuts' "Open URL" reaches these.
 *
 * - `laya://play` — resume; `laya://play?q=<words>` — search and play the first song
 * - `laya://search?q=<words>` — show the results
 * - `laya://pause`, `laya://next`, `laya://previous`
 */
internal object DesktopUrlCommands {
    sealed interface Command {
        data class Play(val query: String?) : Command
        data class Search(val query: String) : Command
        data object Pause : Command
        data object Next : Command
        data object Previous : Command
    }

    private val _commands = MutableSharedFlow<Command>(replay = 1, extraBufferCapacity = 8)
    val commands: SharedFlow<Command> = _commands.asSharedFlow()

    /** From main, before the window: macOS delivers a launching link right away. */
    fun install() {
        if (!DesktopPlatform.isMac) return
        runCatching {
            val desktop = Desktop.getDesktop()
            if (desktop.isSupported(Desktop.Action.APP_OPEN_URI)) {
                desktop.setOpenURIHandler { event -> parse(event.uri)?.let { _commands.tryEmit(it) } }
            }
        }.onFailure { DesktopTrackLog.log("url scheme: ${it.javaClass.simpleName}") }
    }

    /** Clears the replayed command once it has been acted on. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun consumed() = _commands.resetReplayCache()

    internal fun parse(uri: URI): Command? {
        if (!uri.scheme.equals("laya", ignoreCase = true)) return null
        val action = (uri.host ?: uri.schemeSpecificPart.removePrefix("//").substringBefore('?')).lowercase().trim('/')
        val query = uri.rawQuery.orEmpty().split('&')
            .map { it.split('=', limit = 2) }
            .firstOrNull { it[0] == "q" }
            ?.getOrNull(1)
            ?.let { URLDecoder.decode(it, Charsets.UTF_8) }
            ?.trim()?.takeIf(String::isNotEmpty)
            ?.take(200)
        return when (action) {
            "play" -> Command.Play(query)
            "search" -> query?.let(Command::Search)
            "pause" -> Command.Pause
            "next" -> Command.Next
            "previous", "prev" -> Command.Previous
            else -> null
        }
    }
}
