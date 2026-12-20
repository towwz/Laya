package com.music.laya.connect

import okio.ByteString.Companion.encodeUtf8
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ConnectPairingTest {

    private val pubC = "client-public".encodeUtf8()
    private val pubS = "server-public".encodeUtf8()
    private val nC = "0123456789abcdef".encodeUtf8()
    private val nS = "fedcba9876543210".encodeUtf8()

    @Test
    fun `both sides derive the same code and key from the same transcript`() {
        val a = ConnectPairing.transcript("c", "s", pubC, pubS, nC, nS)
        val b = ConnectPairing.transcript("c", "s", pubC, pubS, nC, nS)
        assertEquals(ConnectPairing.comparisonCode(a), ConnectPairing.comparisonCode(b))
        val code = ConnectPairing.comparisonCode(a)
        assertEquals(6, code.length)
        assertTrue(code.all(Char::isDigit))
        val secret = "ecdh".encodeUtf8()
        assertEquals(ConnectPairing.pairKey(secret, a), ConnectPairing.pairKey(secret, b))
        assertEquals(ConnectPairing.KEY_BYTES, ConnectPairing.pairKey(secret, a).size)
    }

    @Test
    fun `a different key or nonce gives a different transcript`() {
        val base = ConnectPairing.transcript("c", "s", pubC, pubS, nC, nS)
        assertNotEquals(base, ConnectPairing.transcript("c", "s", "other".encodeUtf8(), pubS, nC, nS))
        assertNotEquals(base, ConnectPairing.transcript("c", "s", pubC, pubS, nS, nC))
        assertNotEquals(base, ConnectPairing.transcript("s", "c", pubC, pubS, nC, nS))
    }

    @Test
    fun `framing makes concatenation unambiguous`() {
        assertNotEquals(
            ConnectPairing.framed("x", "ab".encodeUtf8(), "c".encodeUtf8()),
            ConnectPairing.framed("x", "a".encodeUtf8(), "bc".encodeUtf8()),
        )
    }

    @Test
    fun `codes are spread over all six digits`() {
        val codes = (0 until 2_000).map { i ->
            ConnectPairing.comparisonCode(ConnectPairing.transcript("c$i", "s", pubC, pubS, nC, nS))
        }
        assertTrue(codes.toSet().size > 1_990, "too many collisions: ${codes.toSet().size}")
        assertTrue(codes.any { it.startsWith("0") }, "leading zeros must be kept")
    }

    @Test
    fun `auth macs differ by direction`() {
        val key = ConnectPairing.pairKey("k".encodeUtf8(), "t".encodeUtf8())
        val fromClient = ConnectPairing.authMac(key, true, nC, nS, "c", "s")
        val fromServer = ConnectPairing.authMac(key, false, nC, nS, "c", "s")
        assertNotEquals(fromClient, fromServer)
        val (c2s, s2c) = ConnectPairing.sessionKeys(key, nC, nS)
        assertNotEquals(c2s, s2c)
    }

    @Test
    fun `commitment binds the server nonce`() {
        val commit = ConnectPairing.commitment(pubS, pubC, nS)
        assertTrue(ConnectPairing.constantTimeEquals(commit, ConnectPairing.commitment(pubS, pubC, nS)))
        assertFalse(ConnectPairing.constantTimeEquals(commit, ConnectPairing.commitment(pubS, pubC, nC)))
        assertFalse(ConnectPairing.constantTimeEquals(commit, commit.substring(1)))
    }
}
