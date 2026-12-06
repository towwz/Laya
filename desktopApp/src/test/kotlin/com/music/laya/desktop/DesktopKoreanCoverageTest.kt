package com.music.laya.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Every string the desktop asks the catalogue for has a Korean entry.
 *
 * A key missing from both `ko.xml` and `desktop-ko.xml` falls back to the English written at the call site, so a new
 * screen read half in English and nothing said so: 84 had piled up before this was checked. Only Korean is held to
 * it — the fork is released for Korean listeners; the other languages keep the upstream rule in [DesktopStringsTest].
 */
class DesktopKoreanCoverageTest {

    private val lookup = Regex("""DesktopStrings(?:\.format|\.plural)?[\[(]\s*"([a-z0-9_]+)"""")

    @Test
    fun `every string the desktop shows has a Korean translation`() {
        val sources = File("src/main/kotlin")
        assertTrue(sources.isDirectory, "run from the desktopApp folder, as Gradle does: ${sources.absolutePath}")
        val used = sources.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file -> lookup.findAll(file.readText()).map { it.groupValues[1] } }
            .toSortedSet()
        assertTrue(used.size > 300, "found only ${used.size} keys; has the lookup changed shape?")

        val korean = keysIn("/strings/ko.xml") + keysIn("/strings/desktop-ko.xml")
        val missing = used - korean
        assertTrue(
            missing.isEmpty(),
            "${missing.size} strings have no Korean entry; add them to desktop-ko.xml: ${missing.joinToString()}",
        )
    }

    private fun keysIn(resource: String): Set<String> =
        DesktopStrings::class.java.getResourceAsStream(resource)!!.use { input ->
            Regex("""name="([^"]+)"""").findAll(input.readBytes().decodeToString())
                .map { it.groupValues[1].substringBefore('#') }
                .toSet()
        }
}
