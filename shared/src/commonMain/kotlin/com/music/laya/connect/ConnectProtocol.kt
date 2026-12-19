package com.music.laya.connect

import com.music.laya.data.listentogether.PartyTrack
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Laya Connect's wire format: what a phone and a desktop say to each other on the LAN.
 *
 * The design and the reasons behind it are in `docs/CONNECT.md`, which is the contract. Every
 * message is a JSON object with a `"t"` discriminator. Unknown fields are ignored, so a minor
 * revision may add fields. A change that an older peer would misread bumps [PROTOCOL_VERSION].
 */
const val PROTOCOL_VERSION: Int = 1

/** The DNS-SD service type both platforms advertise and browse. */
const val CONNECT_SERVICE_TYPE: String = "_laya-connect._tcp."

/** Tried first so a firewall rule can name it; any free port is used if it is taken. */
const val CONNECT_PREFERRED_PORT: Int = 47820

/** TXT record keys of the advertisement. */
object ConnectTxt {
    const val ID = "id"
    const val VERSION = "v"
    const val PLATFORM = "p"
}

@Serializable
enum class ConnectPlatform {
    @SerialName("android") ANDROID,
    @SerialName("desktop") DESKTOP,
    @SerialName("other") OTHER;

    val wire: String get() = name.lowercase()

    companion object {
        fun fromWire(value: String?): ConnectPlatform =
            entries.firstOrNull { it.wire == value } ?: OTHER
    }
}

/**
 * What a device is playing, as another device needs it to carry on.
 *
 * Tracks are Listen Together's [PartyTrack]: ids and display metadata, never a stream. The
 * receiver resolves each through its own sources, a lossless match included.
 */
@Serializable
data class ConnectPlayback(
    val queue: List<PartyTrack> = emptyList(),
    val index: Int = -1,
    val isPlaying: Boolean = false,
    /** The position at the moment the snapshot was taken. */
    val positionMs: Long = 0,
    val shuffle: Boolean = false,
) {
    val track: PartyTrack? get() = queue.getOrNull(index)

    /**
     * Where this playback is [elapsedMs] after it was read. Clocks are never compared: the reader
     * measures [elapsedMs] on its own clock from when the frame arrived.
     */
    fun positionAfter(elapsedMs: Long): Long {
        val moved = if (isPlaying) positionMs + elapsedMs.coerceAtLeast(0) else positionMs
        val duration = track?.durationMs
        return if (duration != null && duration > 0) moved.coerceIn(0, duration) else moved.coerceAtLeast(0)
    }

    companion object {
        const val MAX_QUEUE = 200
        const val MAX_AHEAD = 150

        /**
         * A queue cut to what is worth sending: at most [MAX_QUEUE] entries, at most [MAX_AHEAD]
         * of them after the current one, the rest before it. The index moves with the cut.
         */
        fun windowed(
            queue: List<PartyTrack>,
            index: Int,
            isPlaying: Boolean,
            positionMs: Long,
            shuffle: Boolean = false,
        ): ConnectPlayback? {
            if (index !in queue.indices) return null
            val end = minOf(queue.size, index + 1 + MAX_AHEAD)
            val start = maxOf(0, end - MAX_QUEUE).coerceAtMost(index)
            return ConnectPlayback(
                queue = queue.subList(start, end).toList(),
                index = index - start,
                isPlaying = isPlaying,
                positionMs = positionMs.coerceAtLeast(0),
                shuffle = shuffle,
            )
        }
    }
}

@Serializable
enum class ConnectAction { PLAY, PAUSE, NEXT, PREVIOUS, SEEK }

/** Reasons a peer gives in [ConnectMessage.Bye] and [ConnectMessage.HandoffResult]. */
object ConnectReason {
    const val VERSION = "version"
    const val BUSY = "busy"
    const val DECLINED = "declined"
    const val TIMEOUT = "timeout"
    const val AUTH = "auth"
    const val NOTHING_PLAYING = "nothing_playing"
    const val LOCAL_TRACK = "local_track"
    const val IN_PARTY = "in_party"
    const val UNAVAILABLE = "unavailable"
    const val FAILED = "failed"
    const val DISABLED = "disabled"
    const val REPLACED = "replaced"
    const val DISCONNECTED = "disconnected"
}

@Serializable
sealed class ConnectMessage {

    // ---- handshake (plaintext) ----

    @Serializable
    @SerialName("hello")
    data class Hello(
        val v: Int,
        val id: String,
        val name: String,
        val platform: ConnectPlatform,
        val nonce: String,
    ) : ConnectMessage()

    @Serializable
    @SerialName("welcome")
    data class Welcome(
        val v: Int,
        val id: String,
        val name: String,
        val platform: ConnectPlatform,
        val nonce: String,
        /** Whether the server holds a pair key for the client. */
        val known: Boolean,
    ) : ConnectMessage()

    @Serializable
    @SerialName("auth")
    data class Auth(val mac: String) : ConnectMessage()

    @Serializable
    @SerialName("auth_ok")
    data class AuthOk(val mac: String) : ConnectMessage()

    @Serializable
    @SerialName("pair_start")
    data class PairStart(val pub: String) : ConnectMessage()

    @Serializable
    @SerialName("pair_commit")
    data class PairCommit(val pub: String, val commit: String) : ConnectMessage()

    @Serializable
    @SerialName("pair_nonce")
    data class PairNonce(val nonce: String) : ConnectMessage()

    @Serializable
    @SerialName("pair_reveal")
    data class PairReveal(val nonce: String) : ConnectMessage()

    @Serializable
    @SerialName("pair_accepted")
    data class PairAccepted(val mac: String) : ConnectMessage()

    @Serializable
    @SerialName("pair_done")
    data class PairDone(val mac: String) : ConnectMessage()

    // ---- session (encrypted) ----

    @Serializable
    @SerialName("state")
    data class State(val playback: ConnectPlayback? = null) : ConnectMessage()

    @Serializable
    @SerialName("handoff")
    data class Handoff(val id: String, val playback: ConnectPlayback) : ConnectMessage()

    @Serializable
    @SerialName("handoff_request")
    data class HandoffRequest(val id: String) : ConnectMessage()

    @Serializable
    @SerialName("handoff_result")
    data class HandoffResult(val id: String, val ok: Boolean, val reason: String? = null) : ConnectMessage()

    @Serializable
    @SerialName("control")
    data class Control(val action: ConnectAction, val positionMs: Long? = null) : ConnectMessage()

    @Serializable
    @SerialName("ping")
    data object Ping : ConnectMessage()

    @Serializable
    @SerialName("pong")
    data object Pong : ConnectMessage()

    @Serializable
    @SerialName("bye")
    data class Bye(val reason: String = "") : ConnectMessage()
}

/** The one codec both ends use. */
object ConnectCodec {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
        classDiscriminator = "t"
    }

    fun encode(message: ConnectMessage): String = json.encodeToString(ConnectMessage.serializer(), message)

    /** Null for anything that is not a message this version understands. */
    fun decode(text: String): ConnectMessage? =
        runCatching { json.decodeFromString(ConnectMessage.serializer(), text) }.getOrNull()
}
