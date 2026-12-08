package com.broccolist.checklist.data

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class KeysetPagingTest {
    private data class Row(val id: String, val updatedAt: String)

    private fun key(row: Row) = PageKey(row.updatedAt, row.id)

    /** A table answering "rows after this key", ordered by (updated_at, id). */
    private class Table(rows: List<Row>) {
        val rows = rows.toMutableList()
        var requests = 0

        fun page(after: PageKey?, size: Int): List<Row> {
            requests++
            return rows
                .sortedWith(compareBy({ it.updatedAt }, { it.id }))
                .filter { after == null || isAfter(it, after) }
                .take(size)
        }

        private fun isAfter(row: Row, key: PageKey): Boolean {
            val byTime = row.updatedAt.compareTo(key.updatedAt)
            return byTime > 0 || (byTime == 0 && row.id > key.id)
        }
    }

    private fun rows(count: Int, updatedAt: String = "2026-01-01T00:00:00Z") =
        (1..count).map { Row(id = "id-" + it.toString().padStart(3, '0'), updatedAt = updatedAt) }

    @Test
    fun readsEveryPage() = runTest {
        val table = Table(rows(7))
        val result = fetchAllPages(pageSize = 3, keyOf = ::key) { table.page(it, 3) }
        assertEquals(table.rows.map { it.id }, result.map { it.id })
        assertEquals(3, table.requests) // 3 + 3 + 1
    }

    @Test
    fun pagesThroughRowsThatShareOneTimestamp() = runTest {
        // Migration 003 stamped every existing row with the same updated_at.
        val table = Table(rows(10))
        val result = fetchAllPages(pageSize = 4, keyOf = ::key) { table.page(it, 4) }
        assertEquals(10, result.map { it.id }.toSet().size)
    }

    @Test
    fun aRowEditedBetweenPagesDoesNotHideAnother() = runTest {
        val table = Table(rows(6))
        var edited = false
        val result = fetchAllPages(pageSize = 3, keyOf = ::key) { after ->
            table.page(after, 3).also {
                // Another device edits the first row after page 1 is read: it
                // moves to the end. With offset paging, id-004 would be skipped.
                if (!edited) {
                    edited = true
                    table.rows[0] = table.rows[0].copy(updatedAt = "2026-01-02T00:00:00Z")
                }
            }
        }
        val ids = result.map { it.id }.toSet()
        assertEquals(table.rows.map { it.id }.toSet(), ids)
    }

    @Test
    fun anEmptyTableTakesOneRequest() = runTest {
        val table = Table(emptyList())
        assertEquals(emptyList<Row>(), fetchAllPages(pageSize = 3, keyOf = ::key) { table.page(it, 3) })
        assertEquals(1, table.requests)
    }
}
