package com.music.laya.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopUpdaterTest {

    private val hash = "a".repeat(64)
    private val sums = """
        ${"b".repeat(64)}  Laya-1.8.3-macos-arm64.zip
        $hash  Laya-1.8.3-windows-x64.msi
        ${"C".repeat(64)} *Laya-1.8.3-linux-x86_64.AppImage
    """.trimIndent()

    @Test
    fun findsTheNamedFile() {
        assertEquals(hash, DesktopUpdater.expectedHash(sums, "Laya-1.8.3-windows-x64.msi"))
    }

    @Test
    fun readsBinaryModeAndLowercases() {
        assertEquals("c".repeat(64), DesktopUpdater.expectedHash(sums, "Laya-1.8.3-linux-x86_64.AppImage"))
    }

    @Test
    fun unlistedOrPartialNamesAreNotTrusted() {
        assertNull(DesktopUpdater.expectedHash(sums, "Laya-1.8.3-windows-x64-setup.exe"))
        assertNull(DesktopUpdater.expectedHash(sums, "Laya-1.8.3-windows-x64"))
    }

    @Test
    fun aMalformedHashIsNotTrusted() {
        assertNull(DesktopUpdater.expectedHash("abc123  Laya.msi", "Laya.msi"))
    }
}

/** The port's own versions (`<upstream>-mac.<n>`) against each other and against plain ones. */
class DesktopPortVersionTest {
    private fun newer(latest: String, current: String) = DesktopUpdateChecker.isNewer(latest, current)

    @kotlin.test.Test
    fun portRevisionsCountUp() {
        kotlin.test.assertTrue(newer("1.9.7-mac.2", "1.9.7-mac.1"))
        kotlin.test.assertTrue(newer("1.9.8-mac.1", "1.9.7-mac.9"))
        kotlin.test.assertTrue(newer("1.9.7-mac.1", "1.9.7"))
        kotlin.test.assertTrue(newer("1.9.10-mac.1", "1.9.9-mac.4"))
    }

    @kotlin.test.Test
    fun sameOrOlderIsNotAnUpdate() {
        kotlin.test.assertFalse(newer("1.9.7-mac.1", "1.9.7-mac.1"))
        kotlin.test.assertFalse(newer("1.9.7-mac.1", "1.9.7-mac.2"))
        kotlin.test.assertFalse(newer("1.9.7", "1.9.7-mac.1"))
    }

    @kotlin.test.Test
    fun updatesComeFromThePortsOwnReleases() {
        kotlin.test.assertTrue(DesktopUpdateChecker.releasesRepo.isNotBlank())
        kotlin.test.assertFalse(DesktopUpdateChecker.releasesRepo.startsWith("impin2rex/"))
    }
}
