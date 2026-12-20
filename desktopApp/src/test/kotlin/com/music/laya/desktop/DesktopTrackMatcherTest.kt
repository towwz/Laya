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

    @Test
    fun `a Japanese title with its translation after a dash is asked for by the Japanese`() {
        val target = song("v", "ひみつ基地 - Secret base", "kessoku band", "3:47")
        assertEquals(
            listOf("ひみつ基地 kessoku band", "ひみつ基地", "secret base kessoku band"),
            DesktopTrackMatcher.queries(target),
        )
        val tidal = song("t", "ひみつ基地", "kessoku band", "3:48")
        assertSame(tidal, DesktopTrackMatcher.best(listOf(tidal), target))
        val other = song("o", "カラカラ", "kessoku band", "3:47")
        assertNull(DesktopTrackMatcher.best(listOf(other), target))
    }

    @Test
    fun `a credit with its name in another script in brackets matches either`() {
        val target = song("v", "晴る", "Yorushika(ヨルシカ)", "4:12")
        val latin = song("t1", "晴る", "Yorushika", "4:12")
        val kana = song("t2", "晴る", "ヨルシカ", "4:12")
        assertSame(latin, DesktopTrackMatcher.best(listOf(latin), target))
        assertSame(kana, DesktopTrackMatcher.best(listOf(kana), target))
    }

    @Test
    fun `a Hangul credit for a Japanese song matches its Latin credit only at the same length`() {
        val target = song("v", "花になって - Be a flower", "녹황색사회", "3:52")
        val same = song("t", "花になって", "Ryokuoushoku Shakai", "3:53")
        val longer = song("l", "花になって", "Ryokuoushoku Shakai", "4:10")
        assertSame(same, DesktopTrackMatcher.best(listOf(same), target))
        assertNull(DesktopTrackMatcher.best(listOf(longer), target))
    }

    @Test
    fun `a cover under a kana credit is not the Latin-credited original`() {
        // Seen in the log: Tidal matched kessoku band's '青春コンプレックス' to 北澤ゆうほ's cover.
        val target = song("v", "青春コンプレックス - seisyun complex", "kessoku band", "3:24")
        val cover = song("c", "青春コンプレックス - from CrosSing", "北澤ゆうほ", "3:24")
        assertNull(DesktopTrackMatcher.best(listOf(cover), target))
    }

    @Test
    fun `a catalogue that files the song under its translation is matched by it`() {
        // Seen in the log: Tidal and Qobuz list kessoku band's 'ひみつ基地' as 'Secret base'.
        val target = song("v", "ひみつ基地 - Secret base", "kessoku band", "3:52")
        val english = song("t", "Secret base", "Kessoku Band", "3:52")
        val live = song("l", "Secret base -Fixed Star- Concert version", "Kessoku Band", "3:52")
        val other = song("o", "That band", "kessoku band", "3:34")
        assertSame(english, DesktopTrackMatcher.best(listOf(other, live, english), target))
        assertNull(DesktopTrackMatcher.best(listOf(live), target))
        val guitar = song("v2", "ギターと孤独と蒼い惑星 - Guitar, Loneliness and Blue Planet", "kessoku band", "3:49")
        val guitarTidal = song("t2", "Guitar, Loneliness and Blue Planet", "kessoku band", "3:49")
        assertSame(guitarTidal, DesktopTrackMatcher.best(listOf(guitarTidal), guitar))
    }

    @Test
    fun `a version after the dash is still a version, not a translation`() {
        val target = song("v", "Secret base", "kessoku band", "3:52")
        val live = song("l", "Secret base - Live", "kessoku band", "3:52")
        assertNull(DesktopTrackMatcher.best(listOf(live), target))
    }
}
