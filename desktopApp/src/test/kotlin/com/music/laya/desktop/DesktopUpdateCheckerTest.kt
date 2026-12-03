package com.music.laya.desktop

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopUpdateCheckerTest {

    @Test
    fun aForkBuildIsNewerThanTheReleaseItIsBasedOn() {
        assertTrue(DesktopUpdateChecker.isNewer("1.9.7.1", "1.9.7"))
        assertFalse(DesktopUpdateChecker.isNewer("1.9.7", "1.9.7.1"))
    }

    @Test
    fun forkBuildsCountUp() {
        assertTrue(DesktopUpdateChecker.isNewer("1.9.7.2", "1.9.7.1"))
        assertFalse(DesktopUpdateChecker.isNewer("1.9.7.1", "1.9.7.1"))
    }

    @Test
    fun aForkOfTheNextReleaseIsNewer() {
        assertTrue(DesktopUpdateChecker.isNewer("1.9.8.1", "1.9.7.3"))
    }

    @Test
    fun looksForUpdatesInTheFork() {
        assertTrue(DesktopProject.RELEASES_API.startsWith("https://api.github.com/repos/${DesktopProject.REPOSITORY}/"))
    }

    private fun release(tag: String, draft: Boolean = false, prerelease: Boolean = false): JsonObject =
        buildJsonObject {
            put("tag_name", tag)
            put("draft", draft)
            put("prerelease", prerelease)
        }

    @Test
    fun keepsToItsOwnPlatform() {
        val releases = listOf(release("mac-v1.9.7.5"), release("win-v1.9.7.2"), release("win-v1.9.7.1"))
        assertEquals("1.9.7.2", DesktopUpdateChecker.newestFor(releases, "win-v")?.second)
        assertEquals("1.9.7.5", DesktopUpdateChecker.newestFor(releases, "mac-v")?.second)
    }

    @Test
    fun picksTheHighestVersionNotTheMostRecent() {
        val releases = listOf(release("win-v1.9.7.1"), release("win-v1.9.7.10"), release("win-v1.9.7.9"))
        assertEquals("1.9.7.10", DesktopUpdateChecker.newestFor(releases, "win-v")?.second)
    }

    @Test
    fun skipsDraftsPreReleasesAndTheOriginalsTags() {
        val releases = listOf(
            release("win-v1.9.7.3", draft = true),
            release("win-v1.9.7.2", prerelease = true),
            release("v1.9.9"),
        )
        assertNull(DesktopUpdateChecker.newestFor(releases, "win-v"))
    }
}
