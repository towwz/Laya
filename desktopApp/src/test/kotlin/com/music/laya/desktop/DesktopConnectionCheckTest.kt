package com.music.laya.desktop

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopConnectionCheckTest {
    @Test
    fun readsCloudflaresTrace() {
        val fields = DesktopConnectionCheck.parse("fl=29f\nh=www.cloudflare.com\nip=203.0.113.7\nloc=JP\nwarp=off\n")
        assertEquals("203.0.113.7", fields["ip"])
        assertEquals("JP", fields["loc"])
    }

    /** Against the real endpoint, direct; runs only with -Playa.liveTests=true. */
    @Test
    fun liveExit() = runBlocking {
        if (System.getProperty("laya.liveTests") != "true") return@runBlocking
        val exit = DesktopConnectionCheck.run().getOrThrow()
        println("exit ${exit.ip} ${exit.country} ${exit.countryName} ${exit.millis} ms")
        assertTrue(exit.ip.isNotBlank() && exit.country.length == 2)
    }
}
