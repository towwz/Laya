package com.music.laya.connect

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import okio.ByteString
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.util.UUID

/** One TCP connection carrying length-prefixed frames: JSON until [cipher] is set, then sealed JSON. */
internal class ConnectLink(private val socket: Socket) : Closeable {

    private val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
    private val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
    private val sendLock = Any()

    @Volatile
    var cipher: FrameCipher? = null

    @Volatile
    var closed: Boolean = false
        private set

    val remoteHost: String get() = socket.inetAddress?.hostAddress.orEmpty()

    init {
        socket.tcpNoDelay = true
        socket.keepAlive = true
    }

    fun setReadTimeout(ms: Int) {
        runCatching { socket.soTimeout = ms }
    }

    /** Blocking. Throws [IOException] once the connection is gone. */
    fun send(message: ConnectMessage) {
        val plain = ConnectCodec.encode(message).encodeToByteArray()
        synchronized(sendLock) {
            if (closed) throw IOException("closed")
            val frame = cipher?.seal(plain) ?: plain
            output.writeInt(frame.size)
            output.write(frame)
            output.flush()
        }
    }

    /**
     * Blocking. Returns null for a well-formed frame holding a message this version does not know,
     * which a session skips. Throws on a closed connection, an oversized frame or a frame that
     * fails to open.
     */
    fun receive(): ConnectMessage? {
        val size = input.readInt()
        if (size < 0 || size > MAX_FRAME) throw IOException("frame of $size bytes")
        val frame = ByteArray(size)
        input.readFully(frame)
        val plain = cipher?.let { runCatching { it.open(frame) }.getOrElse { throw IOException("bad frame", it) } } ?: frame
        return ConnectCodec.decode(plain.decodeToString())
    }

    /** Sends a [ConnectMessage.Bye] if it can, then closes. */
    fun close(reason: String) {
        if (closed) return
        runCatching { send(ConnectMessage.Bye(reason)) }
        close()
    }

    override fun close() {
        closed = true
        runCatching { socket.close() }
    }

    companion object {
        const val MAX_FRAME = 1 shl 20
    }
}

@Serializable
internal data class PairedPeer(
    val id: String,
    val name: String,
    val platform: ConnectPlatform = ConnectPlatform.OTHER,
    /** Base64 of the 32-byte pair key. */
    val key: String,
)

/** The device id and the paired devices with their keys, kept in a [ConnectStore]. */
internal class ConnectPeers(private val store: ConnectStore) {

    private val listSerializer = ListSerializer(PairedPeer.serializer())

    @Synchronized
    fun deviceId(): String = store.get(KEY_DEVICE_ID)?.takeIf { it.isNotBlank() }
        ?: UUID.randomUUID().toString().also { store.put(KEY_DEVICE_ID, it) }

    @Synchronized
    fun all(): List<PairedPeer> = store.get(KEY_PEERS)
        ?.let { runCatching { ConnectCodec.json.decodeFromString(listSerializer, it) }.getOrNull() }
        .orEmpty()

    fun find(id: String): PairedPeer? = all().firstOrNull { it.id == id }

    fun key(id: String): ByteString? = find(id)?.let { ConnectPairing.unb64(it.key) }
        ?.takeIf { it.size == ConnectPairing.KEY_BYTES }

    @Synchronized
    fun save(peer: PairedPeer) = write(all().filterNot { it.id == peer.id } + peer)

    /** Keeps the key and updates the name a peer now goes by. */
    @Synchronized
    fun rename(id: String, name: String, platform: ConnectPlatform) {
        val peers = all()
        val existing = peers.firstOrNull { it.id == id } ?: return
        if (existing.name == name && existing.platform == platform) return
        write(peers.map { if (it.id == id) it.copy(name = name, platform = platform) else it })
    }

    @Synchronized
    fun remove(id: String) = write(all().filterNot { it.id == id })

    private fun write(peers: List<PairedPeer>) =
        store.put(KEY_PEERS, ConnectCodec.json.encodeToString(listSerializer, peers))

    companion object {
        const val KEY_DEVICE_ID = "connect_device_id"
        const val KEY_PEERS = "connect_paired_peers"
    }
}
