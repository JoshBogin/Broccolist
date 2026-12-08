package com.broccolist.checklist.data

/**
 * Where a page of a delta pull ends: the last row's `updated_at` and `id`.
 * The next page asks for rows strictly after this pair, in the same
 * `(updated_at, id)` order.
 */
internal data class PageKey(val updatedAt: String, val id: String)

/**
 * Reads every page of a pull, each starting after the last row of the one
 * before.
 *
 * Paging by offset ("skip the first 500") is not safe here: a row edited
 * between two requests moves to the end of the `updated_at` order, every row
 * behind it shifts up by one, and the row that slid across the page boundary
 * is never returned. Asking for "rows after the last one I received" can't
 * skip anything, whatever changes in between; a row that moves to the end is
 * just read again, which is harmless.
 *
 * @param fetchPage returns up to [pageSize] rows after `after` (from the
 *   start when null), ordered by `updated_at`, then `id`.
 */
internal suspend fun <T> fetchAllPages(
    pageSize: Int,
    keyOf: (T) -> PageKey?,
    fetchPage: suspend (after: PageKey?) -> List<T>,
): List<T> {
    val rows = mutableListOf<T>()
    var after: PageKey? = null
    while (true) {
        val page = fetchPage(after)
        rows += page
        if (page.size < pageSize) return rows
        // Every server row has an `updated_at`; one without it can't be
        // paged past, so stop rather than loop on the same page.
        after = keyOf(page.last()) ?: return rows
    }
}
