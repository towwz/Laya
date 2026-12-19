package com.music.laya.connect

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.ByteString
import java.io.IOException

/** The handshake ended without a session. [reason] is a [ConnectReason] or a short code. */
internal class ConnectHandshakeException(val reason: String) : IOException(reason)

internal class Authenticated(
    val peer: ConnectIdentity,
    val link: ConnectLink,
    /** The client's device id, which settles which of two crossing connections survives. */
    val initiatorId: String,
)

/**
 * Hello, then either re-authentication with the stored pair key or first-time pairing, exactly as
 * `docs/CONNECT.md` describes. On success the link is encrypted from its next frame.
 */
internal class ConnectHandshake(
    private val self: ConnectIdentity,
    private val peers: ConnectPeers,
    private val pairTimeoutMs: Long = PAIR_TIMEOUT_MS,
) {

    /**
     * [allowPairing] is true only when a person asked for this connection; background reconnects
     * never start a pairing. [showCode] is called once the comparison code is known, and
     * [clearCode] once the pairing has ended either way.
     */
    suspend fun asClient(
        link: ConnectLink,
        allowPairing: Boolean,
        showCode: (peerId: String, peerName: String, code: String) -> Unit = { _, _, _ -> },
        clearCode: () -> Unit = {},
    ): Authenticated {
        link.setReadTimeout(HANDSHAKE_READ_TIMEOUT_MS)
        val clientNonce = ConnectCrypto.randomBytes(ConnectPairing.NONCE_BYTES)
        send(link, ConnectMessage.Hello(PROTOCOL_VERSION, self.id, self.name, self.platform, ConnectPairing.b64(clientNonce)))
        val welcome = expect<ConnectMessage.Welcome>(link)
        if (welcome.v != PROTOCOL_VERSION) throw ConnectHandshakeException(ConnectReason.VERSION)
        if (welcome.id == self.id || welcome.id.isBlank()) throw ConnectHandshakeException(ConnectReason.AUTH)
        val serverNonce = nonce(welcome.nonce)
        val peer = ConnectIdentity(welcome.id, welcome.name, welcome.platform)

        val stored = peers.key(welcome.id)
        if (stored != null && welcome.known) {
            send(link, ConnectMessage.Auth(ConnectPairing.b64(ConnectPairing.authMac(stored, true, clientNonce, serverNonce, self.id, peer.id))))
            val ok = expect<ConnectMessage.AuthOk>(link)
            val expected = ConnectPairing.authMac(stored, false, clientNonce, serverNonce, self.id, peer.id)
            if (!macMatches(ok.mac, expected)) throw ConnectHandshakeException(ConnectReason.AUTH)
            peers.rename(peer.id, peer.name, peer.platform)
            establish(link, stored, clientNonce, serverNonce, isClient = true)
            return Authenticated(peer, link, self.id)
        }
        // The other side has forgotten this device: the old key is worth nothing now.
        if (stored != null) peers.remove(peer.id)
        if (!allowPairing) throw ConnectHandshakeException(UNPAIRED)

        val keys = ConnectCrypto.newKeyPair()
        val clientPub = ConnectCrypto.publicBytes(keys)
        send(link, ConnectMessage.PairStart(ConnectPairing.b64(clientPub)))
        val commit = expect<ConnectMessage.PairCommit>(link)
        val serverPub = ConnectPairing.unb64(commit.pub) ?: throw ConnectHandshakeException(ConnectReason.AUTH)
        val commitment = ConnectPairing.unb64(commit.commit) ?: throw ConnectHandshakeException(ConnectReason.AUTH)
        val pairClientNonce = ConnectCrypto.randomBytes(ConnectPairing.NONCE_BYTES)
        send(link, ConnectMessage.PairNonce(ConnectPairing.b64(pairClientNonce)))
        val reveal = expect<ConnectMessage.PairReveal>(link)
        val pairServerNonce = nonce(reveal.nonce)
        if (!ConnectPairing.constantTimeEquals(ConnectPairing.commitment(serverPub, clientPub, pairServerNonce), commitment)) {
            throw ConnectHandshakeException(ConnectReason.AUTH)
        }
        val transcript = ConnectPairing.transcript(self.id, peer.id, clientPub, serverPub, pairClientNonce, pairServerNonce)
        val pairKey = ConnectPairing.pairKey(agree(keys, serverPub), transcript)

        link.setReadTimeout((pairTimeoutMs + 5_000).toInt())
        showCode(peer.id, peer.name, ConnectPairing.comparisonCode(transcript))
        try {
            val accepted = expect<ConnectMessage.PairAccepted>(link)
            if (!macMatches(accepted.mac, ConnectPairing.acceptMac(pairKey, transcript))) {
                throw ConnectHandshakeException(ConnectReason.AUTH)
            }
            send(link, ConnectMessage.PairDone(ConnectPairing.b64(ConnectPairing.doneMac(pairKey, transcript))))
        } finally {
            clearCode()
        }
        peers.save(PairedPeer(peer.id, peer.name, peer.platform, ConnectPairing.b64(pairKey)))
        establish(link, pairKey, clientNonce, serverNonce, isClient = true)
        return Authenticated(peer, link, self.id)
    }

    /**
     * [askAccept] puts the code in front of a person and returns null once they accept, or a
     * [ConnectReason] (declined, busy, timeout).
     */
    suspend fun asServer(
        link: ConnectLink,
        askAccept: suspend (peerId: String, peerName: String, code: String) -> String?,
    ): Authenticated {
        link.setReadTimeout(HANDSHAKE_READ_TIMEOUT_MS)
        val hello = expect<ConnectMessage.Hello>(link)
        if (hello.v != PROTOCOL_VERSION) {
            refuse(link, ConnectReason.VERSION)
        }
        if (hello.id == self.id || hello.id.isBlank()) refuse(link, ConnectReason.AUTH)
        val clientNonce = nonce(hello.nonce)
        val serverNonce = ConnectCrypto.randomBytes(ConnectPairing.NONCE_BYTES)
        val peer = ConnectIdentity(hello.id, hello.name, hello.platform)
        val stored = peers.key(hello.id)
        send(link, ConnectMessage.Welcome(PROTOCOL_VERSION, self.id, self.name, self.platform, ConnectPairing.b64(serverNonce), known = stored != null))

        when (val next = read(link)) {
            is ConnectMessage.Auth -> {
                if (stored == null) refuse(link, ConnectReason.AUTH)
                val expected = ConnectPairing.authMac(stored, true, clientNonce, serverNonce, peer.id, self.id)
                if (!macMatches(next.mac, expected)) refuse(link, ConnectReason.AUTH)
                send(link, ConnectMessage.AuthOk(ConnectPairing.b64(ConnectPairing.authMac(stored, false, clientNonce, serverNonce, peer.id, self.id))))
                peers.rename(peer.id, peer.name, peer.platform)
                establish(link, stored, clientNonce, serverNonce, isClient = false)
                return Authenticated(peer, link, peer.id)
            }
            is ConnectMessage.PairStart -> {
                val clientPub = ConnectPairing.unb64(next.pub) ?: refuse(link, ConnectReason.AUTH)
                val keys = ConnectCrypto.newKeyPair()
                val serverPub = ConnectCrypto.publicBytes(keys)
                val pairServerNonce = ConnectCrypto.randomBytes(ConnectPairing.NONCE_BYTES)
                send(
                    link,
                    ConnectMessage.PairCommit(
                        ConnectPairing.b64(serverPub),
                        ConnectPairing.b64(ConnectPairing.commitment(serverPub, clientPub, pairServerNonce)),
                    ),
                )
                val pairClientNonce = nonce(expect<ConnectMessage.PairNonce>(link).nonce)
                send(link, ConnectMessage.PairReveal(ConnectPairing.b64(pairServerNonce)))
                val transcript = ConnectPairing.transcript(peer.id, self.id, clientPub, serverPub, pairClientNonce, pairServerNonce)
                val pairKey = ConnectPairing.pairKey(agree(keys, clientPub), transcript)

                val refusal = askAccept(peer.id, peer.name, ConnectPairing.comparisonCode(transcript))
                if (refusal != null) refuse(link, refusal)
                send(link, ConnectMessage.PairAccepted(ConnectPairing.b64(ConnectPairing.acceptMac(pairKey, transcript))))
                val done = expect<ConnectMessage.PairDone>(link)
                if (!macMatches(done.mac, ConnectPairing.doneMac(pairKey, transcript))) refuse(link, ConnectReason.AUTH)
                peers.save(PairedPeer(peer.id, peer.name, peer.platform, ConnectPairing.b64(pairKey)))
                establish(link, pairKey, clientNonce, serverNonce, isClient = false)
                return Authenticated(peer, link, peer.id)
            }
            else -> refuse(link, ConnectReason.AUTH)
        }
    }

    private fun establish(link: ConnectLink, pairKey: ByteString, clientNonce: ByteString, serverNonce: ByteString, isClient: Boolean) {
        val (c2s, s2c) = ConnectPairing.sessionKeys(pairKey, clientNonce, serverNonce)
        link.cipher = if (isClient) FrameCipher(c2s, s2c, isClient = true) else FrameCipher(s2c, c2s, isClient = false)
        link.setReadTimeout(SESSION_READ_TIMEOUT_MS)
    }

    private fun agree(keys: java.security.KeyPair, peerPublic: ByteString): ByteString =
        runCatching { ConnectCrypto.agree(keys, peerPublic) }.getOrElse { throw ConnectHandshakeException(ConnectReason.AUTH) }

    private fun nonce(text: String): ByteString =
        ConnectPairing.unb64(text)?.takeIf { it.size == ConnectPairing.NONCE_BYTES }
            ?: throw ConnectHandshakeException(ConnectReason.AUTH)

    private fun macMatches(text: String, expected: ByteString): Boolean =
        ConnectPairing.unb64(text)?.let { ConnectPairing.constantTimeEquals(it, expected) } == true

    private fun refuse(link: ConnectLink, reason: String): Nothing {
        link.close(reason)
        throw ConnectHandshakeException(reason)
    }

    private suspend fun send(link: ConnectLink, message: ConnectMessage) =
        withContext(Dispatchers.IO) { link.send(message) }

    private suspend fun read(link: ConnectLink): ConnectMessage {
        val message = withContext(Dispatchers.IO) { link.receive() }
            ?: throw ConnectHandshakeException(ConnectReason.AUTH)
        if (message is ConnectMessage.Bye) throw ConnectHandshakeException(message.reason.ifBlank { ConnectReason.DISCONNECTED })
        return message
    }

    private suspend inline fun <reified T : ConnectMessage> expect(link: ConnectLink): T =
        read(link) as? T ?: throw ConnectHandshakeException(ConnectReason.AUTH)

    companion object {
        const val UNPAIRED = "unpaired"
        const val PAIR_TIMEOUT_MS = 60_000L
        const val HANDSHAKE_READ_TIMEOUT_MS = 15_000
        const val SESSION_READ_TIMEOUT_MS = 45_000
    }
}
