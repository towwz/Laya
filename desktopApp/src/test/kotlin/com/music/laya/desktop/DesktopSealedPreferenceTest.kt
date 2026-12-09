package com.music.laya.desktop

import java.nio.file.Files
import java.util.prefs.Preferences
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopSealedPreferenceTest {

    private val preferences = Preferences.userRoot().node("com.music.laya.desktop.test/sealed")

    @AfterTest
    fun clear() {
        preferences.removeNode()
    }

    private fun stored(): String = preferences.keys().joinToString("\n") { "$it=${preferences.get(it, "")}" }

    @Test
    fun `a value sealed on Windows reads back and is not stored in the clear`() {
        if (!DesktopPlatform.isWindows) return
        assertTrue(DesktopSealedPreference.write(preferences, "cookie", "SID=secret-cookie-value"))

        assertEquals("SID=secret-cookie-value", DesktopSealedPreference.read(preferences, "cookie"))
        assertFalse("secret-cookie-value" in stored())
    }

    @Test
    fun `a value an earlier build stored in the clear is sealed the first time it is read`() {
        if (!DesktopPlatform.isWindows) return
        DesktopPreferenceChunks.write(preferences, "vpn", "[Interface]\nPrivateKey = abc123")

        assertEquals("[Interface]\nPrivateKey = abc123", DesktopSealedPreference.read(preferences, "vpn"))
        assertFalse("abc123" in stored())
        assertEquals("[Interface]\nPrivateKey = abc123", DesktopSealedPreference.read(preferences, "vpn"))
    }

    @Test
    fun `elsewhere the value stays in the clear and remove forgets both forms`() {
        assertTrue(DesktopSealedPreference.write(preferences, "token", "discord-token", windows = false))
        assertEquals("discord-token", DesktopSealedPreference.read(preferences, "token", windows = false))

        DesktopSealedPreference.remove(preferences, "token")
        assertNull(DesktopSealedPreference.read(preferences, "token", windows = false))
        assertEquals("", stored())
    }

    @Test
    fun `the log starts over past its limit and keeps the previous one`() {
        val dir = Files.createTempDirectory("laya-log")
        val log = dir.resolve("desktop.log")
        Files.write(log, ByteArray(5 * 1024 * 1024 + 1))
        DesktopTrackLog.rotate(log)
        assertFalse(Files.exists(log))
        assertTrue(Files.exists(dir.resolve("desktop.log.1")))

        Files.writeString(log, "small")
        DesktopTrackLog.rotate(log)
        assertEquals("small", Files.readString(log))
        dir.toFile().deleteRecursively()
    }
}
