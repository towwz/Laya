package com.music.laya.data

import com.music.laya.data.model.HomeShelf
import com.music.laya.data.model.ShelfItem
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ArtistShelfExpansionTest {
    private fun release(id: String) = ShelfItem(id, "Single • 2026", null, null, "MPREb_$id")

    private val singles = HomeShelf("Singles & EPs", listOf(release("a"), release("b")))

    @Test
    fun takesTheFullDiscographyWhenItHoldsTheLandingCards() {
        assertTrue(YtMusicRepository.expandsShelf(singles, listOf(release("a"), release("b"), release("c"))))
    }

    @Test
    fun keepsTheLandingCardsWhenTheFullListIsSomeoneElsesRecords() {
        assertFalse(YtMusicRepository.expandsShelf(singles, listOf(release("x"), release("y"), release("a"))))
    }
}
