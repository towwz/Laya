package com.music.laya.desktop

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopUpdaterCleanupTest {

    @Test
    fun `installers for the running version or older are removed, a newer one is kept`() {
        val dir = Files.createTempDirectory("laya-update-test").toFile()
        try {
            listOf(
                "Laya-1.9.7.3-windows-x64.msi",
                "Laya-1.9.7.4-windows-x64.msi",
                "Laya-1.9.7.5-windows-x64.msi",
                "Laya-1.9.7.6-windows-x64.msi.part",
                "install.cmd",
                "install.log",
            ).forEach { dir.resolve(it).writeText("x") }

            DesktopUpdater.cleanUp(current = "1.9.7.4", dir = dir)

            assertEquals(
                listOf("Laya-1.9.7.5-windows-x64.msi", "Laya-1.9.7.6-windows-x64.msi.part", "install.cmd", "install.log"),
                dir.list()!!.sorted(),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the version is read off the asset name`() {
        assertEquals("1.9.7.4", DesktopUpdater.installerVersion("Laya-1.9.7.4-windows-x64.msi"))
        assertEquals("2.0.0-beta2", DesktopUpdater.installerVersion("Laya-2.0.0-beta2-macos-arm64.zip"))
        assertNull(DesktopUpdater.installerVersion("install.cmd"))
    }
}
