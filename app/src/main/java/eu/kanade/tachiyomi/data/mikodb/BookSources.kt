package eu.kanade.tachiyomi.data.mikodb

/**
 * Novel source ids that serve whole books rather than chapter lists
 * (Anna's Archive 6400, Library Genesis 6401, …).
 *
 * Book sources get book-source UX: no auto chapter fetch, a "Download
 * book" action instead of per-chapter downloads, `isBook` work
 * resolution, and BOOK library subtype. Add new book-carrier source
 * ids here — the 6400s block is the MikoNovelSources multi-language
 * range, so pick the next free id per extension.
 */
object BookSources {
    private val ids: Set<Long> = setOf(
        6400L, // Anna's Archive
        6401L, // Library Genesis
    )

    fun isBookSource(sourceId: Long): Boolean = sourceId in ids
}
