package com.broccolist.checklist.data

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.exceptions.RestException
import io.github.jan.supabase.exceptions.UnauthorizedRestException
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Order

class SupabaseRepositoryImpl(
    private val client: SupabaseClient
) : SupabaseRepository {

    override suspend fun push(change: PendingChange) {
        val table = client.from(change.table.tableName)
        try {
            when (change.kind) {
                ChangeKind.UPSERT -> table.upsert(change.columns)
                ChangeKind.UPDATE -> table.update(change.columns) {
                    filter { eq("id", change.rowId) }
                }
            }
        } catch (e: RestException) {
            if (e.isRejection()) {
                throw RejectedChangeException("${change.table.tableName} ${change.kind.key} refused: ${e.message}", e)
            }
            throw e
        }
    }

    /**
     * A 4xx means the server looked at the request and said no. The
     * exceptions are the ones that clear up by themselves: an expired token
     * (401), a timeout (408) and rate limiting (429).
     */
    private fun RestException.isRejection(): Boolean =
        this !is UnauthorizedRestException &&
            statusCode in 400..499 &&
            statusCode !in RETRYABLE_STATUS_CODES

    override suspend fun pullChanges(since: String?): RemoteChanges {
        // Children before parents: a row created while these three requests
        // are running then can't arrive without the parent it belongs to.
        val items = fetchChanged<ItemEntity>(SyncTable.ITEMS, since)
        val sections = fetchChanged<SectionEntity>(SyncTable.SECTIONS, since)
        val lists = fetchChanged<CheckListEntity>(SyncTable.LISTS, since)
        return RemoteChanges(lists = lists, sections = sections, items = items)
    }

    /** Row-level security limits this to the signed-in user's rows. */
    private suspend inline fun <reified T : Any> fetchChanged(table: SyncTable, since: String?): List<T> {
        val rows = mutableListOf<T>()
        // PostgREST caps a response (1000 rows by default), so page through.
        while (true) {
            val page = client.from(table.tableName).select {
                if (since != null) filter { gt("updated_at", since) }
                order("updated_at", Order.ASCENDING)
                order("id", Order.ASCENDING)
                range(rows.size.toLong(), rows.size.toLong() + PAGE_SIZE - 1)
            }.decodeList<T>()
            rows += page
            if (page.size < PAGE_SIZE) return rows
        }
    }

    private companion object {
        const val PAGE_SIZE = 500
        val RETRYABLE_STATUS_CODES = setOf(401, 408, 429)
    }
}
