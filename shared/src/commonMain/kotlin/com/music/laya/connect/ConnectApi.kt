package com.music.laya.connect

import kotlinx.coroutines.flow.Flow

/**
 * What each app provides so that the shared node can run on it. Keep the implementations thin:
 * the protocol, pairing, sessions and handoff logic are all shared.
 */

/** This device, as others see it. [id] is random and kept for good. */
data class ConnectIdentity(
    val id: String,
    val name: String,
    val platform: ConnectPlatform,
)

/** A Laya found on the network. */
data class ConnectService(
    val id: String,
    /** The DNS-SD instance name, which is the key that a "lost" event carries. */
    val instanceName: String,
    val name: String,
    val platform: ConnectPlatform,
    val version: Int,
    val host: String,
    val port: Int,
)

interface ConnectDiscovery {
    /** Advertise [self] on [port] and report other Laya devices until [stop]. */
    fun start(
        self: ConnectIdentity,
        port: Int,
        onFound: (ConnectService) -> Unit,
        onLost: (instanceName: String) -> Unit,
    )

    fun stop()
}

/** Small string settings: the device id and the paired devices with their keys. */
interface ConnectStore {
    fun get(key: String): String?
    fun put(key: String, value: String?)
}

/** The app's player, seen from Connect. Implementations switch to their own thread themselves. */
interface ConnectPlayer {
    /** What plays (or is paused) here now. Null when there is nothing to hand over. */
    suspend fun snapshot(): ConnectPlayback?

    /**
     * Replace the queue with [playback] and start it at its position. Returns null once it plays,
     * or a [ConnectReason] if it cannot.
     */
    suspend fun apply(playback: ConnectPlayback): String?

    suspend fun pause()

    suspend fun control(action: ConnectAction, positionMs: Long?)

    /** Null if this device may take playback now, or else a [ConnectReason] (for example `in_party`). */
    fun refusal(): String? = null

    /** Null if what plays here can be sent elsewhere, or else a [ConnectReason] (`local_track`, `in_party`). */
    suspend fun sendBlocker(): String? = null

    /** Emits whenever the track, the queue or play/pause changes. */
    val changes: Flow<Unit>
}

// ---- what the picker shows ----

data class ConnectDevice(
    val id: String,
    val name: String,
    val platform: ConnectPlatform,
    val paired: Boolean,
    /** Seen on the network now. */
    val online: Boolean,
    /** An authenticated session is open. */
    val connected: Boolean,
    val connecting: Boolean = false,
    /** Its latest reported playback, read at [playbackAtMs] on this device's clock. */
    val playback: ConnectPlayback? = null,
    val playbackAtMs: Long = 0,
) {
    val isPlaying: Boolean get() = connected && playback?.isPlaying == true
}

/** A pairing waiting for a person: on the device asked, [incoming] is true and it needs Accept. */
data class ConnectPairingPrompt(
    val peerId: String,
    val peerName: String,
    val code: String,
    val incoming: Boolean,
)

/** One-off news for a snackbar or a line in the picker. [seq] changes each time. */
data class ConnectNotice(
    val seq: Long,
    val outcome: ConnectHandoff.Outcome,
    val peerName: String,
)

data class ConnectState(
    val running: Boolean = false,
    val self: ConnectIdentity? = null,
    val port: Int = 0,
    val devices: List<ConnectDevice> = emptyList(),
    val pairing: ConnectPairingPrompt? = null,
    /** The peer a handoff is in flight with, if any. */
    val handoffPeer: String? = null,
    val notice: ConnectNotice? = null,
    /** Why the node could not start, if it could not. */
    val error: String? = null,
) {
    /** The paired, connected device that is playing, if this one is not the one playing. */
    val remotePlaying: ConnectDevice? get() = devices.filter { it.isPlaying }.maxByOrNull { it.playbackAtMs }
}
