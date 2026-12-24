package com.music.laya.desktop

import com.music.laya.connect.ConnectAction
import com.music.laya.connect.ConnectHandoff
import com.music.laya.connect.ConnectNode
import com.music.laya.connect.ConnectNotice
import com.music.laya.connect.ConnectPlatform
import com.music.laya.connect.ConnectPlayback
import com.music.laya.connect.ConnectPlayer
import com.music.laya.connect.ConnectReason
import com.music.laya.connect.ConnectState
import com.music.laya.connect.ConnectStore
import com.music.laya.connect.ConnectTracks
import com.music.laya.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress

/**
 * Laya Connect on the desktop: the setting, the shared [ConnectNode], and the player it drives.
 * The protocol lives in `:shared` (see `docs/CONNECT.md`). This file only supplies JmDNS, the
 * preferences store and the bridge to the window's player.
 */
internal object DesktopConnect {

    private const val KEY_ENABLED = "connect_enabled"

    private val persistence by lazy { DesktopPersistence() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _state = MutableStateFlow(ConnectState())
    val state: StateFlow<ConnectState> = _state.asStateFlow()

    /** The picker, opened from the player's audio output button. */
    val pickerOpen = MutableStateFlow(false)

    @Volatile private var node: ConnectNode? = null
    private var mirror: Job? = null
    @Volatile private var bridge: DesktopConnectPlayer? = null
    private var loaded = false

    private val store = object : ConnectStore {
        override fun get(key: String): String? = persistence.string(key).ifBlank { null }
        override fun put(key: String, value: String?) = persistence.saveString(key, value.orEmpty())
    }

    private val attachedPlayers = MutableStateFlow<DesktopConnectPlayer?>(null)

    /** What the node sees: the window's player once it is attached, or a refusal before that. */
    private val player = object : ConnectPlayer {
        override suspend fun snapshot(): ConnectPlayback? = bridge?.snapshot()
        override suspend fun apply(playback: ConnectPlayback): String? =
            bridge?.apply(playback) ?: ConnectReason.UNAVAILABLE
        override suspend fun pause() { bridge?.pause() }
        override suspend fun control(action: ConnectAction, positionMs: Long?) { bridge?.control(action, positionMs) }
        override fun refusal(): String? = when {
            bridge == null -> ConnectReason.UNAVAILABLE
            DesktopListenTogether.state.value.inParty -> ConnectReason.IN_PARTY
            else -> null
        }
        override suspend fun sendBlocker(): String? = when {
            DesktopListenTogether.state.value.inParty -> ConnectReason.IN_PARTY
            else -> bridge?.sendBlocker()
        }
        override val changes: Flow<Unit> = MutableStateFlow(0).let { ticks ->
            scope.launch {
                // Re-subscribe whenever the window attaches a new player.
                // collectLatest: a player's changes never end, so a plain collect would stay on the first one, never see a
                // later window's player, and keep the first one (and its engine) alive.
                attachedPlayers.collectLatest { attached -> attached?.changes?.collect { ticks.value++ } }
            }
            ticks.map { }
        }
    }
    /** Called by the window once its player exists. Starts the node if Connect is on. */
    fun attach(player: DesktopConnectPlayer) {
        bridge = player
        attachedPlayers.value = player
        if (!loaded) {
            loaded = true
            _enabled.value = persistence.boolean(KEY_ENABLED, false)
        }
        if (_enabled.value) startNode()
    }

    fun detach(player: DesktopConnectPlayer) {
        if (bridge === player) {
            bridge = null
            attachedPlayers.value = null
        }
    }

    fun setEnabled(on: Boolean) {
        loaded = true
        _enabled.value = on
        persistence.saveBoolean(KEY_ENABLED, on)
        if (on) startNode() else stopNode()
    }

    /** Whether Connect should be running; [startNode] and [stopNode] act on it in order, off the window's thread. */
    @Volatile private var wanted = false
    private val lifecycle = Mutex()

    private fun startNode() {
        wanted = true
        scope.launch {
            lifecycle.withLock {
                if (!wanted || node != null) return@withLock
                // Off the window's thread: the computer's name can take seconds to look up on macOS.
                val name = withContext(Dispatchers.IO) { deviceName() }
                if (!wanted) return@withLock
                val created = ConnectNode(
                    store = store,
                    discovery = DesktopConnectDiscovery(),
                    player = player,
                    deviceName = name,
                    platform = ConnectPlatform.DESKTOP,
                )
                node = created
                mirror = scope.launch {
                    var lastNotice: Long? = null
                    created.state.collect { s ->
                        _state.value = s
                        val notice = s.notice
                        if (notice != null && notice.seq != lastNotice) {
                            lastNotice = notice.seq
                            DesktopPlayerHost.showMessage(noticeText(notice))
                        }
                    }
                }
                created.start()
            }
        }
    }

    private fun stopNode() {
        wanted = false
        scope.launch {
            lifecycle.withLock {
                val old = node ?: return@withLock
                node = null
                mirror?.cancel()
                mirror = null
                _state.value = ConnectState()
                // Closing sockets and unregistering mDNS can block for a moment.
                withContext(Dispatchers.IO) { old.stop() }
            }
        }
    }

    // ---- actions, for the picker ----

    fun sendTo(id: String) = node?.sendTo(id)
    fun takeFrom(id: String) = node?.takeFrom(id)
    fun pair(id: String) = node?.pair(id)
    fun forget(id: String) = node?.forget(id)
    fun control(id: String, action: ConnectAction, positionMs: Long? = null) = node?.control(id, action, positionMs)
    fun answerPairing(accept: Boolean) = node?.answerPairing(accept)
    fun cancelPairing() = node?.cancelPairing()
    fun positionOf(device: com.music.laya.connect.ConnectDevice): Long = node?.positionOf(device) ?: 0L

    private fun deviceName(): String {
        val host = System.getenv("COMPUTERNAME")
            ?: macComputerName()
            ?: runCatching { InetAddress.getLocalHost().hostName }.getOrNull()
            ?: ""
        return if (host.isBlank()) "Laya" else "Laya on $host"
    }

    /** The name macOS shows for this Mac (Sharing settings), without a network lookup. */
    private fun macComputerName(): String? {
        if (!DesktopPlatform.isMac) return null
        return runCatching {
            val process = ProcessBuilder("/usr/sbin/scutil", "--get", "ComputerName").redirectErrorStream(true).start()
            if (!process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return null
            }
            process.inputStream.bufferedReader().readText().trim().takeIf { process.exitValue() == 0 && it.isNotBlank() }
        }.getOrNull()
    }

    /** The setting's description: what turning it on does, and the firewall prompt on Windows. */
    fun settingSubtitle(): String {
        val base = DesktopStrings[
            "d_connect_subtitle",
            "Hand playback between this computer and Laya on your phone. Devices on the same network can find this one; pairing needs your approval here.",
        ]
        if (!DesktopPlatform.isWindows) return base
        return base + " " + DesktopStrings[
            "d_connect_firewall",
            "Windows Firewall asks for permission the first time: allow Laya on private networks.",
        ]
    }

    fun reasonText(reason: String): String = when (reason) {
        ConnectReason.BUSY -> DesktopStrings["d_connect_reason_busy", "The other device is busy with another handoff."]
        ConnectReason.DECLINED -> DesktopStrings["d_connect_reason_declined", "Pairing was declined."]
        ConnectReason.TIMEOUT -> DesktopStrings["d_connect_reason_timeout", "The other device did not answer in time."]
        ConnectReason.AUTH -> DesktopStrings["d_connect_reason_auth", "Pairing failed. Try again."]
        ConnectReason.NOTHING_PLAYING -> DesktopStrings["d_connect_reason_nothing", "Nothing is playing."]
        ConnectReason.LOCAL_TRACK -> DesktopStrings["d_connect_reason_local", "Files on this device can't be played elsewhere."]
        ConnectReason.IN_PARTY -> DesktopStrings["d_connect_reason_party", "Not available during Listen Together."]
        ConnectReason.VERSION -> DesktopStrings["d_connect_reason_version", "Update Laya on both devices."]
        ConnectReason.DISABLED -> DesktopStrings["d_connect_reason_disabled", "Laya Connect is off on the other device."]
        else -> DesktopStrings["d_connect_reason_unavailable", "Couldn't reach the other device."]
    }

    private fun noticeText(notice: ConnectNotice): String = when (val outcome = notice.outcome) {
        is ConnectHandoff.Outcome.MovedTo -> DesktopStrings.format("d_connect_moved_to", notice.peerName, fallback = "Playing on %1\$s")
        is ConnectHandoff.Outcome.MovedHere -> DesktopStrings.format("d_connect_moved_here", notice.peerName, fallback = "Moved from %1\$s")
        is ConnectHandoff.Outcome.Failed -> DesktopStrings.format("d_connect_failed", notice.peerName, reasonText(outcome.reason), fallback = "%1\$s: %2\$s")
    }
}

/**
 * The window's player, seen by Laya Connect. Built by the one hook in `DesktopApp`, with the
 * window's own functions, so a handoff goes through exactly the paths a click would. Every call
 * moves to the UI thread, where the window's state lives.
 */
internal class DesktopConnectPlayer(
    private val engine: DesktopPlaybackEngine,
    private val queue: () -> Pair<List<Song>, Int>,
    /** Replaces the queue with [songs], standing on [index], and opens it at [startAtMs]. */
    private val load: (songs: List<Song>, index: Int, startAtMs: Long) -> Unit,
    private val play: () -> Unit,
    private val pause: () -> Unit,
    private val next: () -> Unit,
    private val previous: () -> Unit,
) {
    val changes: Flow<Unit> = engine.state
        .map { Triple(it.song?.videoId, it.isPlaying, it.seeks) }
        .distinctUntilChanged()
        .map { }

    suspend fun snapshot(): ConnectPlayback? = withContext(Dispatchers.Main) {
        val state = engine.state.value
        val (songs, index) = queue()
        if (state.song == null) return@withContext null
        val at = songs.getOrNull(index)?.takeIf { it.videoId == state.song.videoId }?.let { index }
            ?: songs.indexOfFirst { it.videoId == state.song.videoId }
        val (list, current) = if (at >= 0) songs to at else listOf(state.song) to 0
        ConnectTracks.snapshot(list, current, state.isPlaying, livePosition(state), state.durationMs)
    }

    suspend fun sendBlocker(): String? = withContext(Dispatchers.Main) {
        val song = engine.state.value.song ?: return@withContext ConnectReason.NOTHING_PLAYING
        if (!ConnectTracks.isShareable(song)) ConnectReason.LOCAL_TRACK else null
    }

    suspend fun apply(playback: ConnectPlayback): String? {
        val songs = playback.queue.map { it.toDesktopSong() }
        val target = songs.getOrNull(playback.index) ?: return ConnectReason.NOTHING_PLAYING
        withContext(Dispatchers.Main) { load(songs, playback.index, playback.positionMs) }
        // Reported as playing once the engine really is, so the sender pauses at the right moment.
        val started = withTimeoutOrNull(APPLY_TIMEOUT_MS) {
            engine.state.first { it.song?.videoId == target.videoId && (it.isPlaying || it.error != null) }
        }
        return when {
            started == null -> ConnectReason.TIMEOUT
            started.error != null -> ConnectReason.UNAVAILABLE
            else -> null
        }
    }

    suspend fun pause() = withContext(Dispatchers.Main) { pause.invoke() }

    suspend fun control(action: ConnectAction, positionMs: Long?) = withContext(Dispatchers.Main) {
        when (action) {
            ConnectAction.PLAY -> play()
            ConnectAction.PAUSE -> pause.invoke()
            ConnectAction.NEXT -> next()
            ConnectAction.PREVIOUS -> previous()
            ConnectAction.SEEK -> positionMs?.let { engine.seekTo(it.coerceAtLeast(0)) }
        }
    }

    private fun livePosition(state: DesktopPlaybackState): Long =
        if (state.isPlaying && state.positionSampledAtNanos > 0) {
            state.positionMs + (System.nanoTime() - state.positionSampledAtNanos) / 1_000_000
        } else {
            state.positionMs
        }

    private companion object {
        const val APPLY_TIMEOUT_MS = 15_000L
    }
}
