package com.music.laya.desktop

import com.music.laya.data.model.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Cross-catalogue matching for titles and credits outside a-z. */
class DesktopTrackMatcherTest {

    private fun song(id: String, title: String, artist: String, duration: String? = null) =
        Song(videoId = id, title = title, artist = artist, thumbnailUrl = null, durationText = duration)

    @Test
    fun `a Korean title is asked for, not erased`() {
        val queries = DesktopTrackMatcher.queries(song("v", "밤편지", "아이유", "4:13"))
        assertEquals(listOf("밤편지 아이유", "밤편지"), queries)
    }

    @Test
    fun `the same Korean recording matches and another title does not`() {
        val target = song("v", "밤편지", "아이유", "4:13")
        val same = song("t1", "밤편지", "아이유", "4:14")
        val other = song("t2", "좋은 날", "아이유", "4:13")
        assertSame(same, DesktopTrackMatcher.best(listOf(other, same), target))
        assertNull(DesktopTrackMatcher.best(listOf(other), target))
    }

    @Test
    fun `a one-letter Korean credit is compared`() {
        val target = song("v", "It's Raining", "비", "3:30")
        val right = song("t1", "It's Raining", "비", "3:31")
        val wrong = song("t2", "It's Raining", "Someone Else", "3:30")
        assertSame(right, DesktopTrackMatcher.best(listOf(right), target))
        assertNull(DesktopTrackMatcher.best(listOf(wrong), target))
    }

    @Test
    fun `a Korean credit is not skipped when an English title matches someone else`() {
        // Seen in the log: 실리카겔's 'NO PAIN' played as Marcus King's 'No Pain' from Tidal,
        // because the Hangul credit was erased and the artist check skipped.
        val target = song("v", "NO PAIN", "실리카겔", "4:02")
        val stranger = song("t", "No Pain", "Marcus King", "4:10")
        assertNull(DesktopTrackMatcher.best(listOf(stranger), target))
    }

    @Test
    fun `on Tidal and Qobuz one act credited in two scripts matches when the runtime agrees`() {
        // Seen in the log: 혁오's 'TOMBOY' had "no copy" on Tidal, which files it under HYUKOH.
        val target = song("v", "TOMBOY", "혁오", "4:22")
        val tidal = song("t", "TOMBOY", "HYUKOH", "4:23")
        assertEquals(listOf(tidal), DesktopTrackMatcher.ranked(listOf(tidal), target, creditsByRuntime = true))
        // Three seconds out is not the same master.
        assertTrue(DesktopTrackMatcher.ranked(listOf(song("f", "TOMBOY", "HYUKOH", "4:25")), target, creditsByRuntime = true).isEmpty())
        // Nor is it let through anywhere but the lossless catalogues.
        assertNull(DesktopTrackMatcher.best(listOf(tidal), target))
    }

    @Test
    fun `a properly credited row keeps a runtime-only row from being opened`() {
        val target = song("v", "It's Raining", "비", "3:30")
        val credited = song("a", "It's Raining", "비", "3:33")
        val namesake = song("b", "It's Raining", "Someone Else", "3:30")
        assertEquals(listOf(credited), DesktopTrackMatcher.ranked(listOf(namesake, credited), target, creditsByRuntime = true))
    }

    @Test
    fun `a remix keeps apart from the song with a Korean title`() {
        val target = song("v", "연애소설 (Love Soseol)", "tripleS", "2:59")
        val versionless = song("u", "연애소설", "tripleS", "2:59")
        assertSame(versionless, DesktopTrackMatcher.best(listOf(versionless), target))
        assertTrue(DesktopTrackMatcher.ranked(listOf(song("r", "연애소설 (Remix)", "tripleS", "2:59")), target).isEmpty())
    }

    @Test
    fun `Latin titles still fold as before`() {
        assertEquals("beyonce", DesktopTrackMatcher.parseTitle("Beyonce").core)
        assertEquals("crazyinlove", DesktopTrackMatcher.parseTitle("Crazy in Love (feat. JAY-Z)").core)
        val target = song("v", "Crazy in Love (feat. JAY-Z)", "Beyoncé", "3:56")
        val candidate = song("t", "Crazy In Love", "Beyoncé, JAY-Z", "3:56")
        assertSame(candidate, DesktopTrackMatcher.best(listOf(candidate), target))
    }
}
