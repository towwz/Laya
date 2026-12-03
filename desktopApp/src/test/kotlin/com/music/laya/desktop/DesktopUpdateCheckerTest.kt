package com.music.laya.desktop

import kotlin.test.Test
import kotlin.test.assertFalse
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
        assertTrue(DesktopProject.LATEST_RELEASE_API.startsWith("https://api.github.com/repos/${DesktopProject.REPOSITORY}/"))
    }
}
