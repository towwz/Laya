package com.music.laya.connect

import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The platform half of Connect's crypto: P-256 ECDH and AES-256-GCM, from the JDK and Android. */
internal object ConnectCrypto {

    private val random = SecureRandom()

    fun randomBytes(count: Int): ByteString = ByteArray(count).also(random::nextBytes).toByteString()

    /** A fresh P-256 key pair for one pairing. Supported on every Android release Laya runs on. */
    fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"), random)
    }.generateKeyPair()

    fun publicBytes(pair: KeyPair): ByteString = pair.public.encoded.toByteString()

    /** The ECDH secret with a peer's X.509-encoded public key. Throws on a malformed key. */
    fun agree(own: KeyPair, peerPublic: ByteString): ByteString {
        val peer = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(peerPublic.toByteArray()))
        return KeyAgreement.getInstance("ECDH").run {
            init(own.private)
            doPhase(peer, true)
            generateSecret().toByteString()
        }
    }
}

/**
 * Seals and opens session frames. Each direction has its own key, and its nonce is a 4-byte
 * direction tag plus an 8-byte counter, so a nonce is never reused and a replayed, reordered or
 * reflected frame fails to open.
 */
internal class FrameCipher(sendKey: ByteString, receiveKey: ByteString, isClient: Boolean) {
    private val sendKeySpec = SecretKeySpec(sendKey.toByteArray(), "AES")
    private val receiveKeySpec = SecretKeySpec(receiveKey.toByteArray(), "AES")
    private val sendTag = if (isClient) CLIENT_TAG else SERVER_TAG
    private val receiveTag = if (isClient) SERVER_TAG else CLIENT_TAG
    private var sent = 0L
    private var received = 0L

    @Synchronized
    fun seal(plain: ByteArray): ByteArray = Cipher.getInstance(TRANSFORM).run {
        init(Cipher.ENCRYPT_MODE, sendKeySpec, GCMParameterSpec(128, nonce(sendTag, sent++)))
        doFinal(plain)
    }

    /** Throws if the frame was not sealed by the peer as the next frame. */
    @Synchronized
    fun open(sealed: ByteArray): ByteArray = Cipher.getInstance(TRANSFORM).run {
        init(Cipher.DECRYPT_MODE, receiveKeySpec, GCMParameterSpec(128, nonce(receiveTag, received++)))
        doFinal(sealed)
    }

    private fun nonce(tag: Int, counter: Long): ByteArray =
        ByteBuffer.allocate(12).putInt(tag).putLong(counter).array()

    private companion object {
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val CLIENT_TAG = 0x4c43_0001 // "LC" 1
        const val SERVER_TAG = 0x4c43_0002
    }
}

/** Which addresses count as "this network". */
object ConnectLan {

    /** True for loopback, link-local, private IPv4 ranges, CGNAT and IPv6 unique-local addresses. */
    fun isLanAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress) return true
        return when (address) {
            is Inet4Address -> {
                val b = address.address
                // 100.64.0.0/10, the carrier-grade NAT range some routers hand out.
                (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64
            }
            is Inet6Address -> {
                val first = address.address[0].toInt() and 0xff
                // fc00::/7, unique local. An IPv4-mapped address is checked as IPv4.
                (first and 0xfe) == 0xfc || address.isIPv4CompatibleAddress && run {
                    val v4 = InetAddress.getByAddress(address.address.copyOfRange(12, 16))
                    isLanAddress(v4)
                }
            }
            else -> false
        }
    }

    /** The first private IPv4 address of an interface that is up, for binding discovery. */
    fun firstLanIpv4(): InetAddress? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual && !it.isPointToPoint }
            .sortedBy { iface -> if (iface.name.startsWith("wl") || iface.name.startsWith("eth") || iface.name.startsWith("en")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
    }.getOrNull()
}
