package com.music.laya.desktop

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import com.music.laya.data.model.artworkAt

/**
 * macOS Now Playing: the media keys (F7/F8/F9), Control Center's and the menu bar's Now Playing
 * card, AirPods' controls. The macOS half of [DesktopWindowsMedia] (SMTC) and the Linux MPRIS
 * controller, with the same contract: the player hands it state, it hands back button presses.
 *
 * Also watches CoreAudio's default output device, so a song keeps playing on AirPods or a new
 * display the moment macOS switches to them ([DesktopAudioDevices.systemChanged]).
 *
 * The work is in native/nowplaying/LayaNowPlaying.swift (liblaya_nowplaying.dylib). Absent, all of
 * this is a no-op.
 */
internal object DesktopMacMedia {
    @Suppress("FunctionName")
    private interface Native_ : Library {
        fun laya_np_start(callback: CommandCallback): Boolean
        fun laya_np_update(title: String, artist: String, album: String, artPath: String, durationSeconds: Double, positionSeconds: Double, playing: Boolean)
        fun laya_np_clear()
        fun laya_audio_watch(callback: DeviceCallback): Boolean
    }

    fun interface CommandCallback : Callback { fun invoke(command: Int, value: Double) }
    fun interface DeviceCallback : Callback { fun invoke() }

    private val native: Native_? by lazy {
        if (!DesktopPlatform.isMac) return@lazy null
        runCatching {
            Native.load(DesktopAnalysisRuntime.nativePath("laya_nowplaying"), Native_::class.java,
                mapOf(Library.OPTION_STRING_ENCODING to "UTF-8"))
        }.onFailure { DesktopTrackLog.log("macOS media controls unavailable: ${it.message}") }.getOrNull()
    }

    private val started = AtomicBoolean(false)
    @Volatile private var controller: DesktopWindowsMedia.Controller? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Held for good: native code keeps calling them. */
    private val commandCallback = CommandCallback { command, value -> onCommand(command, value) }
    private val deviceCallback = DeviceCallback { DesktopAudioDevices.systemChanged() }

    /**
     * The player's own play state, read by a toggle (the F8 key sends toggle, not play or pause): asked at the
     * press, not remembered from the last [publish], which can be behind it.
     */
    @Volatile private var isPlaying: () -> Boolean = { false }

    fun start(controller: DesktopWindowsMedia.Controller, isPlaying: () -> Boolean) {
        this.controller = controller
        this.isPlaying = isPlaying
        val lib = native ?: return
        if (!started.compareAndSet(false, true)) return
        if (!lib.laya_np_start(commandCallback)) DesktopTrackLog.log("macOS media controls could not start")
        if (!lib.laya_audio_watch(deviceCallback)) DesktopTrackLog.log("macOS output-device listener could not start")
    }

    /** Starts the output-device listener on its own, before the window: the engine needs it from the first track. */
    fun watchDevices() {
        native?.laya_audio_watch(deviceCallback)
    }

    fun stop() {
        controller = null
        if (started.compareAndSet(true, false)) runCatching { native?.laya_np_clear() }
    }

    private var lastArtUrl: String? = null
    @Volatile private var artPath: String = ""

    /** Publishes the current track; called on every change the system would show. */
    fun publish(state: DesktopPlaybackState) {
        val lib = native ?: return
        if (!started.get()) return
        val song = state.song ?: return runCatching { lib.laya_np_clear() }.let { }
        val art = song.thumbnailUrl
        if (art != lastArtUrl) {
            lastArtUrl = art
            artPath = ""
            if (art != null) fetchArt(art) { publish(state) }
        }
        runCatching {
            lib.laya_np_update(
                song.title, song.artist, song.albumName.orEmpty(), artPath,
                state.durationMs / 1000.0, state.positionMs / 1000.0, state.isPlaying,
            )
        }
    }

    /**
     * The cover as a local file for MediaPlayer. Fetched here, through the app's own network route
     * (the app VPN), not by AppKit from the URL, which would connect directly.
     */
    private fun fetchArt(url: String, then: () -> Unit) {
        scope.launch {
            val square = DesktopSystemArt.forUrl(url)?.file?.let { runCatching { java.nio.file.Path.of(URI(it)) }.getOrNull() }
            val path = square ?: runCatching {
                val target = DesktopMediaCache.pathFor(url, "nowplaying.jpg")
                if (!Files.isReadable(target) || Files.size(target) == 0L) {
                    val bytes = URI(url.artworkAt(ART_PX) ?: url).toURL().openConnection().apply {
                        connectTimeout = 10_000
                        readTimeout = 10_000
                    }.getInputStream().use { it.readBytes() }
                    Files.write(target, bytes)
                }
                target
            }.getOrNull()
            if (path != null && lastArtUrl == url) {
                artPath = path.toString()
                then()
            }
        }
    }

    private fun onCommand(command: Int, value: Double) {
        val target = controller ?: return DesktopTrackLog.log("media key $command with no player to take it")
        // Native calls arrive on AppKit's main thread; the player's actions are AWT/Compose work.
        java.awt.EventQueue.invokeLater {
            when (command) {
                CMD_PLAY -> target.onPlay()
                CMD_PAUSE -> target.onPause()
                CMD_TOGGLE -> if (isPlaying()) target.onPause() else target.onPlay()
                CMD_NEXT -> target.onNext()
                CMD_PREVIOUS -> target.onPrevious()
                CMD_STOP -> target.onStop()
                CMD_SEEK -> target.onSeek((value * 1000).toLong())
            }
        }
    }

    private const val ART_PX = 600
    private const val CMD_PLAY = 0
    private const val CMD_PAUSE = 1
    private const val CMD_NEXT = 2
    private const val CMD_PREVIOUS = 3
    private const val CMD_STOP = 4
    private const val CMD_TOGGLE = 5
    private const val CMD_SEEK = 6
}
