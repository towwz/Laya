package com.music.laya.connect

/**
 * Who has the music, and what has to happen to move it. This is the handoff state machine from
 * `docs/CONNECT.md`.
 *
 * It is pure: each call takes an event and returns the effects the caller must carry out. It does
 * no I/O and reads no clock of its own, so every transition can be tested. [ConnectNode] drives it
 * from the sessions and carries out the effects.
 *
 * Not thread-safe: the caller serialises the calls (the node uses one mutex).
 */
class ConnectHandoff(
    private val newId: () -> String,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {

    sealed interface Phase {
        data object Idle : Phase
        /** This device sent its playback to [peer] and keeps playing until it hears back. */
        data class Pushing(val id: String, val peer: String, val startedAtMs: Long) : Phase
        /** This device asked [peer] for its playback. */
        data class Pulling(val id: String, val peer: String, val startedAtMs: Long) : Phase
    }

    sealed interface Outcome {
        /** The music now plays on [peer], and this device has paused. */
        data class MovedTo(val peer: String) : Outcome
        /** The music now plays here, taken from [peer]. */
        data class MovedHere(val peer: String) : Outcome
        data class Failed(val peer: String, val reason: String) : Outcome
    }

    sealed interface Effect {
        data class Send(val peer: String, val message: ConnectMessage) : Effect
        /** Start [playback] here. Report back with [applied] and the same [id]. */
        data class Apply(val peer: String, val id: String, val playback: ConnectPlayback) : Effect
        data object PauseHere : Effect
        data class Notify(val outcome: Outcome) : Effect
    }

    var phase: Phase = Phase.Idle
        private set

    val busy: Boolean get() = phase != Phase.Idle

    /**
     * Ids of incoming handoffs being applied here, with the peer that sent each. Kept apart from
     * [phase] because applying can take a few seconds while the stream resolves.
     */
    private val applying = mutableMapOf<String, String>()

    /** Send [playback] to [peer]. A null playback means nothing plays here. */
    fun push(peer: String, playback: ConnectPlayback?, nowMs: Long): List<Effect> {
        if (busy) return listOf(Effect.Notify(Outcome.Failed(peer, ConnectReason.BUSY)))
        if (playback?.track == null) return listOf(Effect.Notify(Outcome.Failed(peer, ConnectReason.NOTHING_PLAYING)))
        val id = newId()
        phase = Phase.Pushing(id, peer, nowMs)
        return listOf(Effect.Send(peer, ConnectMessage.Handoff(id, playback)))
    }

    /** Ask [peer] to send what it plays here. */
    fun pull(peer: String, nowMs: Long): List<Effect> {
        if (busy) return listOf(Effect.Notify(Outcome.Failed(peer, ConnectReason.BUSY)))
        val id = newId()
        phase = Phase.Pulling(id, peer, nowMs)
        return listOf(Effect.Send(peer, ConnectMessage.HandoffRequest(id)))
    }

    /**
     * A message from [peer]. [localPlayback] is read only for a [ConnectMessage.HandoffRequest];
     * pass a lambda so it costs nothing otherwise. [canReceive] is null if this device may take
     * playback now, or else the reason it refuses (in a party, for example).
     */
    fun onMessage(
        peer: String,
        message: ConnectMessage,
        nowMs: Long,
        localPlayback: () -> ConnectPlayback?,
        canReceive: () -> String? = { null },
    ): List<Effect> = when (message) {
        is ConnectMessage.Handoff -> onHandoff(peer, message, canReceive)
        is ConnectMessage.HandoffRequest -> onRequest(peer, message, nowMs, localPlayback)
        is ConnectMessage.HandoffResult -> onResult(peer, message)
        else -> emptyList()
    }

    private fun onHandoff(peer: String, message: ConnectMessage.Handoff, canReceive: () -> String?): List<Effect> {
        val current = phase
        val solicited = current is Phase.Pulling && current.id == message.id && current.peer == peer
        if (!solicited && busy) {
            return listOf(Effect.Send(peer, ConnectMessage.HandoffResult(message.id, ok = false, reason = ConnectReason.BUSY)))
        }
        val refusal = canReceive()
            ?: if (message.playback.track == null) ConnectReason.NOTHING_PLAYING else null
        if (refusal != null) {
            if (solicited) phase = Phase.Idle
            return buildList {
                add(Effect.Send(peer, ConnectMessage.HandoffResult(message.id, ok = false, reason = refusal)))
                if (solicited) add(Effect.Notify(Outcome.Failed(peer, refusal)))
            }
        }
        applying[message.id] = peer
        return listOf(Effect.Apply(peer, message.id, message.playback))
    }

    private fun onRequest(
        peer: String,
        message: ConnectMessage.HandoffRequest,
        nowMs: Long,
        localPlayback: () -> ConnectPlayback?,
    ): List<Effect> {
        if (busy) {
            return listOf(Effect.Send(peer, ConnectMessage.HandoffResult(message.id, ok = false, reason = ConnectReason.BUSY)))
        }
        val playback = localPlayback()
        if (playback?.track == null) {
            return listOf(
                Effect.Send(peer, ConnectMessage.HandoffResult(message.id, ok = false, reason = ConnectReason.NOTHING_PLAYING)),
            )
        }
        phase = Phase.Pushing(message.id, peer, nowMs)
        return listOf(Effect.Send(peer, ConnectMessage.Handoff(message.id, playback)))
    }

    private fun onResult(peer: String, message: ConnectMessage.HandoffResult): List<Effect> {
        val current = phase
        val matches = when (current) {
            is Phase.Pushing -> current.id == message.id && current.peer == peer
            is Phase.Pulling -> current.id == message.id && current.peer == peer
            Phase.Idle -> false
        }
        if (!matches) return emptyList()
        phase = Phase.Idle
        val reason = message.reason ?: ConnectReason.FAILED
        return when {
            current is Phase.Pushing && message.ok -> listOf(Effect.PauseHere, Effect.Notify(Outcome.MovedTo(peer)))
            // A puller never gets an ok result: it is the one that answers. Anything else failed.
            else -> listOf(Effect.Notify(Outcome.Failed(peer, reason)))
        }
    }

    /** The outcome of an [Effect.Apply]: the playback started here, or did not. */
    fun applied(id: String, ok: Boolean, reason: String? = null): List<Effect> {
        val peer = applying.remove(id) ?: return emptyList()
        val current = phase
        val solicited = current is Phase.Pulling && current.id == id
        if (solicited) phase = Phase.Idle
        val result = ConnectMessage.HandoffResult(id, ok, if (ok) null else reason ?: ConnectReason.FAILED)
        return buildList {
            add(Effect.Send(peer, result))
            add(
                Effect.Notify(
                    if (ok) Outcome.MovedHere(peer) else Outcome.Failed(peer, reason ?: ConnectReason.FAILED),
                ),
            )
        }
    }

    /** Ends a handoff that has waited longer than the timeout. Call it about once a second. */
    fun tick(nowMs: Long): List<Effect> {
        val (peer, started) = when (val current = phase) {
            is Phase.Pushing -> current.peer to current.startedAtMs
            is Phase.Pulling -> current.peer to current.startedAtMs
            Phase.Idle -> return emptyList()
        }
        if (nowMs - started < timeoutMs) return emptyList()
        phase = Phase.Idle
        return listOf(Effect.Notify(Outcome.Failed(peer, ConnectReason.TIMEOUT)))
    }

    /** [peer] went away: whatever was in flight with it has failed. */
    fun disconnected(peer: String): List<Effect> {
        applying.entries.removeAll { it.value == peer }
        val pendingPeer = when (val current = phase) {
            is Phase.Pushing -> current.peer
            is Phase.Pulling -> current.peer
            Phase.Idle -> null
        }
        if (pendingPeer != peer) return emptyList()
        phase = Phase.Idle
        return listOf(Effect.Notify(Outcome.Failed(peer, ConnectReason.DISCONNECTED)))
    }

    companion object {
        /** Long enough for a receiver to resolve a stream on a slow connection. */
        const val DEFAULT_TIMEOUT_MS = 20_000L
    }
}
