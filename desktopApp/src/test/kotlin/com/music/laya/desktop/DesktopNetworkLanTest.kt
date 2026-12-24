package com.music.laya.desktop

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Laya Connect's phone is reached on the LAN, not through the app VPN; nothing else leaves the tunnel. */
class DesktopNetworkLanTest {

    @Test
    fun privateAndLinkLocalLiteralsAreLan() {
        listOf("192.168.0.12", "10.0.0.5", "172.16.4.1", "169.254.10.2", "fe80::1", "fd12:3456::1").forEach {
            assertTrue(DesktopNetwork.isLanAddress(it), it)
        }
    }

    @Test
    fun publicAddressesAndNamesAreNot() {
        listOf("8.8.8.8", "172.32.0.1", "300.1.2.3", "1.2.3", "192.168.0.012a", "2606:4700::1111", "tidal.com", "192.168.0.12.example.com", "", null).forEach {
            assertFalse(DesktopNetwork.isLanAddress(it), it.toString())
        }
    }
}
