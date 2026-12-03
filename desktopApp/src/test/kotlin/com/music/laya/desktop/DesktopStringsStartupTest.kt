package com.music.laya.desktop

import java.io.File
import java.net.URLClassLoader
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The catalogue loaded when DesktopStrings first initialises — what a restart shows. Its init used
 * to run before the regex its parser needs, so every launch came up with an empty catalogue (all
 * English) whatever language had been chosen. Checked in a fresh class loader, since this JVM's
 * DesktopStrings is long initialised by other tests.
 */
class DesktopStringsStartupTest {
    @Test
    fun aFreshStartLoadsTheCatalogue() {
        val urls = System.getProperty("java.class.path").split(File.pathSeparator).map { File(it).toURI().toURL() }
        URLClassLoader(urls.toTypedArray(), ClassLoader.getPlatformClassLoader()).use { loader ->
            val type = loader.loadClass("com.music.laya.desktop.DesktopStrings")
            val instance = type.getField("INSTANCE").get(null)
            val current = type.getDeclaredField("current").apply { isAccessible = true }.get(instance) as Map<*, *>
            assertTrue(current.size > 500, "catalogue at startup has ${current.size} strings")
        }
    }
}
