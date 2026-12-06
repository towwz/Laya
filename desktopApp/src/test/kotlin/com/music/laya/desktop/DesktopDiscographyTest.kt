package com.music.laya.desktop

import com.music.laya.data.model.HomeShelf
import com.music.laya.data.model.ShelfItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopDiscographyTest {

    private fun release(title: String, subtitle: String, id: String = "MPRE$title") = ShelfItem(title, subtitle, null, null, id)

    private val page = listOf(
        HomeShelf("앨범", listOf(release("B", "앨범 • 2019"), release("A", "앨범 • 2023"), release("Undated", "앨범"))),
        HomeShelf("싱글 및 EP", listOf(release("S", "싱글 • 2021"), release("A", "앨범 • 2023"))),
        HomeShelf("Fans might also like", listOf(ShelfItem("Someone", "", null, null, "UCxyz"))),
        HomeShelf("Featured on", listOf(ShelfItem("Mix", "", null, null, "VLPLabc"), release("C", "2018"))),
    )

    @Test
    fun `releases come from shelves of albums only, each once`() {
        val releases = DesktopDiscography.releases(page)
        assertEquals(listOf("B", "A", "Undated", "S"), releases.map { it.item.title })
        assertEquals(listOf("앨범", "앨범", "앨범", "싱글 및 EP"), releases.map { it.shelf })
    }

    @Test
    fun `newest first keeps undated releases last`() {
        val arranged = DesktopDiscography.arrange(DesktopDiscography.releases(page), null, DesktopDiscography.Sort.NEWEST)
        assertEquals(listOf("A", "S", "B", "Undated"), arranged.map { it.item.title })
        val oldest = DesktopDiscography.arrange(DesktopDiscography.releases(page), "앨범", DesktopDiscography.Sort.OLDEST)
        assertEquals(listOf("B", "A", "Undated"), oldest.map { it.item.title })
    }

    @Test
    fun `the year is the last one in the subtitle`() {
        assertEquals(2020, DesktopDiscography.yearOf("Album • 1999 Remaster • 2020"))
        assertNull(DesktopDiscography.yearOf("EP • 12345 plays"))
    }
}
