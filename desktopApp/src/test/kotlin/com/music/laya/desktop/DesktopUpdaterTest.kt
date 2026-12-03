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

/** The fork's per-platform releases: four-part versions, mac-v tags for this build. */
class DesktopPortVersionTest {
    private fun newer(latest: String, current: String) = DesktopUpdateChecker.isNewer(latest, current)

    private fun release(tag: String, draft: Boolean = false, pre: Boolean = false) =
        kotlinx.serialization.json.buildJsonObject {
            put("tag_name", kotlinx.serialization.json.JsonPrimitive(tag))
            put("draft", kotlinx.serialization.json.JsonPrimitive(draft))
            put("prerelease", kotlinx.serialization.json.JsonPrimitive(pre))
        }

    @kotlin.test.Test
    fun forkCountsUp() {
        kotlin.test.assertTrue(newer("1.9.7.2", "1.9.7.1"))
        kotlin.test.assertTrue(newer("1.9.8.1", "1.9.7.9"))
        kotlin.test.assertTrue(newer("1.9.7.1", "1.9.7"))
        kotlin.test.assertFalse(newer("1.9.7.1", "1.9.7.1"))
        kotlin.test.assertFalse(newer("1.9.7", "1.9.7.1"))
    }

    @kotlin.test.Test
    fun onlyThisPlatformsPublishedReleasesCount() {
        val releases = listOf(
            release("win-v1.9.7.5"),
            release("mac-v1.9.7.1"),
            release("mac-v1.9.7.3", draft = true),
            release("mac-v1.9.7.2"),
            release("v1.9.9"),
        )
        kotlin.test.assertEquals("1.9.7.2", DesktopUpdateChecker.newestFor(releases, "mac-v")?.second)
        kotlin.test.assertEquals("1.9.7.5", DesktopUpdateChecker.newestFor(releases, "win-v")?.second)
    }

    @kotlin.test.Test
    fun updatesComeFromTheForksOwnReleases() {
        kotlin.test.assertFalse(DesktopUpdateChecker.releasesRepo.startsWith("impin2rex/"))
    }
}
