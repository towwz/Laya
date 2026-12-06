package com.music.laya.desktop

import com.music.laya.data.model.HomeShelf
import com.music.laya.data.model.ShelfItem

/**
 * An artist's releases in one place: the page's Albums, Singles & EPs (and any other shelf of releases) laid
 * out together, filtered by shelf and sorted by year, rather than as sideways rows that each show a few.
 *
 * A shelf counts as releases when most of its cards open an album (`MPRE…`); that holds in every language,
 * where the shelf titles don't. The year is the last four-digit year in a card's subtitle ("Album • 2019").
 */
internal object DesktopDiscography {

    data class Release(val item: ShelfItem, val shelf: String, val year: Int?, val order: Int)

    enum class Sort { NEWEST, OLDEST, TITLE }

    private val year = Regex("""(?<!\d)(19|20)\d{2}(?!\d)""")

    fun isReleaseShelf(shelf: HomeShelf): Boolean {
        val releases = shelf.items.count { it.browseId?.startsWith("MPRE") == true }
        return shelf.items.isNotEmpty() && releases * 2 > shelf.items.size
    }

    fun releaseShelves(sections: List<HomeShelf>): List<HomeShelf> = sections.filter(::isReleaseShelf)

    /** Every release on the page once, in the page's own order, tagged with the shelf it was first found on. */
    fun releases(sections: List<HomeShelf>): List<Release> {
        val seen = HashSet<String>()
        var order = 0
        return releaseShelves(sections).flatMap { shelf ->
            shelf.items.mapNotNull { item ->
                val key = item.browseId ?: item.title
                if (!seen.add(key)) return@mapNotNull null
                Release(item, shelf.title, yearOf(item.subtitle), order++)
            }
        }
    }

    fun yearOf(subtitle: String): Int? = year.findAll(subtitle).lastOrNull()?.value?.toIntOrNull()

    fun arrange(releases: List<Release>, shelf: String?, sort: Sort): List<Release> {
        val shown = if (shelf == null) releases else releases.filter { it.shelf == shelf }
        return when (sort) {
            // Undated releases last either way, in the page's order.
            Sort.NEWEST -> shown.sortedWith(compareBy<Release> { it.year == null }.thenByDescending { it.year }.thenBy { it.order })
            Sort.OLDEST -> shown.sortedWith(compareBy<Release> { it.year == null }.thenBy { it.year }.thenBy { it.order })
            Sort.TITLE -> shown.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.item.title })
        }
    }
}
