package com.music.laya.connect

import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString

/**
 * The hashing half of Connect's pairing and authentication, kept free of platform crypto so it can
 * be tested in common code. ECDH and AES live in `jvmSharedMain`.
 *
 * Every derived value is an HMAC-SHA256 over a domain label and length-prefixed parts, so no two
 * purposes can collide and no concatenation is ambiguous. See `docs/CONNECT.md`.
 */
object ConnectPairing {

    const val NONCE_BYTES = 16
    const val KEY_BYTES = 32

    /** Encodes all parts with a 4-byte length in front of each. */
    fun framed(label: String, vararg parts: ByteString): ByteString {
        val buffer = Buffer()
        val labelBytes = label.encodeToByteArray()
        buffer.writeInt(labelBytes.size).write(labelBytes)
        parts.forEach { buffer.writeInt(it.size).write(it) }
        return buffer.readByteString()
    }

    fun mac(key: ByteString, label: String, vararg parts: ByteString): ByteString =
        framed(label, *parts).hmacSha256(key)

    /** What [ConnectMessage.PairCommit] binds the server to before it sees the client's nonce. */
    fun commitment(serverPub: ByteString, clientPub: ByteString, serverNonce: ByteString): ByteString =
        framed("laya-connect/commit", serverPub, clientPub, serverNonce).sha256()

    /** Everything both sides agreed on during pairing, in one fixed order. */
    fun transcript(
        clientId: String,
        serverId: String,
        clientPub: ByteString,
        serverPub: ByteString,
        clientNonce: ByteString,
        serverNonce: ByteString,
    ): ByteString = framed(
        "laya-connect/transcript/v$PROTOCOL_VERSION",
        clientId.utf8(),
        serverId.utf8(),
        clientPub,
        serverPub,
        clientNonce,
        serverNonce,
    ).sha256()

    /** The six digits both screens show. Leading zeros are kept. */
    fun comparisonCode(transcript: ByteString): String {
        val digest = framed("laya-connect/sas", transcript).sha256()
        val value = ((digest[0].toLong() and 0xff) shl 24) or
            ((digest[1].toLong() and 0xff) shl 16) or
            ((digest[2].toLong() and 0xff) shl 8) or
            (digest[3].toLong() and 0xff)
        return (value % 1_000_000).toString().padStart(6, '0')
    }

    /** The long-term key two paired devices share, from the ECDH secret and the transcript. */
    fun pairKey(sharedSecret: ByteString, transcript: ByteString): ByteString =
        mac(sharedSecret, "laya-connect/pair-key", transcript)

    fun acceptMac(pairKey: ByteString, transcript: ByteString): ByteString =
        mac(pairKey, "laya-connect/accept", transcript)

    fun doneMac(pairKey: ByteString, transcript: ByteString): ByteString =
        mac(pairKey, "laya-connect/done", transcript)

    /** [fromClient] picks the label, so a reflected MAC never verifies. */
    fun authMac(
        pairKey: ByteString,
        fromClient: Boolean,
        clientNonce: ByteString,
        serverNonce: ByteString,
        clientId: String,
        serverId: String,
    ): ByteString = mac(
        pairKey,
        if (fromClient) "laya-connect/auth-c" else "laya-connect/auth-s",
        clientNonce,
        serverNonce,
        clientId.utf8(),
        serverId.utf8(),
    )

    /** Session keys, one per direction: client to server first. */
    fun sessionKeys(pairKey: ByteString, clientNonce: ByteString, serverNonce: ByteString): Pair<ByteString, ByteString> =
        mac(pairKey, "laya-connect/c2s", clientNonce, serverNonce) to
            mac(pairKey, "laya-connect/s2c", clientNonce, serverNonce)

    /** Compares in time independent of where the inputs differ. */
    fun constantTimeEquals(a: ByteString, b: ByteString): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in 0 until a.size) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    fun b64(bytes: ByteString): String = bytes.base64()

    fun unb64(text: String?): ByteString? = text?.decodeBase64()

    private fun String.utf8(): ByteString = encodeToByteArray().toByteString()
}
