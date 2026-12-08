package com.broccolist.checklist.data

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.exceptions.RestException
import io.github.jan.supabase.exceptions.UnauthorizedRestException
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Order
import kotlinx.datetime.Instant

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
        val items = fetchChanged<ItemEntity>(SyncTable.ITEMS, since) { pageKey(it.updatedAt, it.id) }
        val sections = fetchChanged<SectionEntity>(SyncTable.SECTIONS, since) { pageKey(it.updatedAt, it.id) }
        val lists = fetchChanged<CheckListEntity>(SyncTable.LISTS, since) { pageKey(it.updatedAt, it.id) }
        return RemoteChanges(lists = lists, sections = sections, items = items)
    }

    /** Row-level security limits this to the signed-in user's rows. */
    private suspend inline fun <reified T : Any> fetchChanged(
        table: SyncTable,
        since: String?,
        crossinline keyOf: (T) -> PageKey?,
    ): List<T> =
        // PostgREST caps a response (1000 rows by default), so page through,
        // each page starting after the last row received. See [fetchAllPages]
        // for why this isn't an offset.
        fetchAllPages(PAGE_SIZE, { keyOf(it) }) { after ->
            client.from(table.tableName).select {
                filter {
                    when {
                        // (updated_at, id) > (after.updatedAt, after.id)
                        after != null -> or {
                            gt("updated_at", after.updatedAt)
                            and {
                                eq("updated_at", after.updatedAt)
                                gt("id", after.id)
                            }
                        }
                        since != null -> gt("updated_at", since)
                    }
                }
                order("updated_at", Order.ASCENDING)
                order("id", Order.ASCENDING)
                limit(PAGE_SIZE.toLong())
            }.decodeList<T>()
        }

    /**
     * The key of a pulled row, with its timestamp rewritten in UTC
     * (`…Z`). PostgREST sends `+00:00`, and a `+` inside a filter value is
     * easy to mangle on the way back; the instant is the same either way.
     */
    private fun pageKey(updatedAt: String?, id: String): PageKey? {
        updatedAt ?: return null
        val utc = runCatching { Instant.parse(updatedAt).toString() }.getOrDefault(updatedAt)
        return PageKey(utc, id)
    }

    private companion object {
        const val PAGE_SIZE = 500
        val RETRYABLE_STATUS_CODES = setOf(401, 408, 429)
    }
}
