package com.broccolist.checklist.data

import com.broccolist.checklist.domain.CheckList
import com.broccolist.checklist.domain.GUEST_OWNER_ID
import com.broccolist.checklist.domain.Section
import com.broccolist.checklist.domain.SectionItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Instant
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The one place screens read and change lists.
 *
 * Reads come from the device ([LocalListRepository]). A change is written
 * there first — so the UI updates at once, online or not — together with an
 * outbox entry describing it. Guests stop there.
 *
 * For a signed-in account, one background loop keeps the device and Supabase
 * in step. Each **sync** does two things, in order:
 *
 * 1. **Push**: send the outbox, oldest change first, removing each entry as
 *    the server accepts it.
 * 2. **Pull**: fetch every row that changed on the server since the last
 *    pull (the *cursor*) and apply it to the device.
 *
 * A sync runs when asked for ([requestSync]: after every change, on screen
 * entry, when the app comes to the foreground). If it fails — no signal, a
 * server error — it is retried with a growing delay until it succeeds, so
 * nothing in the outbox is ever lost by being offline.
 *
 * @param scope outlives any one screen; the sync loop runs in it.
 */
class ListRepository(
    private val local: LocalListRepository,
    private val remote: SupabaseRepository,
    scope: CoroutineScope,
) {
    /** The signed-in account, or null (signed out, or a guest). */
    @Volatile
    private var accountId: String? = null

    /** Conflated: asking twice while a sync is running means one more sync, not two. */
    private val syncRequests = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            var failures = 0
            while (true) {
                if (failures == 0) {
                    syncRequests.receive()
                } else {
                    // Waiting to retry; a new request cuts the wait short.
                    withTimeoutOrNull(retryDelay(failures)) { syncRequests.receive() }
                }
                val account = accountId
                failures = when {
                    account == null -> 0
                    sync(account) -> 0
                    else -> failures + 1
                }
            }
        }
    }

    // ---------- Reads ----------

    fun observeLists(ownerId: String): Flow<List<CheckList>> = local.observeLists(ownerId)

    fun observeList(listId: String): Flow<CheckList?> = local.observeList(listId)

    suspend fun getList(listId: String): CheckList? = local.getList(listId)

    // ---------- Changes ----------

    /** Creates a list owned by [ownerId] (an account id, or [GUEST_OWNER_ID]). */
    suspend fun createList(name: String, ownerId: String): CheckList =
        local.createList(name, ownerId).also { requestSync() }

    suspend fun renameList(listId: String, name: String) {
        local.renameList(listId, name)
        requestSync()
    }

    suspend fun deleteList(listId: String) {
        local.deleteList(listId)
        requestSync()
    }

    /** Adds [section] to the end of its list, unless the list already has one of that name. */
    suspend fun addSection(section: Section) {
        local.addSection(section)
        requestSync()
    }

    suspend fun renameSection(section: Section) {
        local.renameSection(section.id, section.section.displayName)
        requestSync()
    }

    suspend fun removeSection(sectionId: String) {
        local.deleteSection(sectionId)
        requestSync()
    }

    /**
     * Adds [item] to the end of [section], creating the section if the list
     * doesn't have it yet. See [LocalListRepository.addItem] for the rules.
     */
    suspend fun addItem(section: Section, item: SectionItem) {
        local.addItem(section, item)
        requestSync()
    }

    /** Saves an item's name and checked state. */
    suspend fun updateItem(item: SectionItem) {
        local.updateItem(item)
        requestSync()
    }

    suspend fun removeItem(itemId: String) {
        local.deleteItem(itemId)
        requestSync()
    }

    /** Saves the positions left by a drag: only the rows that actually moved. */
    suspend fun applyMoves(
        listId: String,
        movedSections: List<Section>,
        movedItems: List<SectionItem>,
    ) {
        local.applyMoves(listId, movedSections, movedItems)
        requestSync()
    }

    // ---------- Sync ----------

    /**
     * Signed in as [userId]: sync for that account from now on, drop any
     * other account's leftover lists from the device, and move any guest
     * lists on the device into the account.
     */
    suspend fun onSignedIn(userId: String) {
        accountId = userId
        local.deleteAllExceptOwners(listOf(GUEST_OWNER_ID, userId))
        // Lists made as a guest on this device become the account's and
        // are uploaded by the sync below. A no-op when there are none, so
        // it is safe on every sign-in and every repeat of one.
        local.adoptGuestLists(userId)
        requestSync()
    }

    /**
     * Signed out: stop syncing and drop every account's lists from the
     * device, including changes that hadn't been sent yet. Guest lists stay.
     */
    suspend fun onSignedOut() {
        accountId = null
        local.deleteAllExceptOwners(listOf(GUEST_OWNER_ID))
    }

    /**
     * Asks for a sync soon. Cheap, and safe to call from anywhere; a no-op
     * for guests and when signed out.
     */
    fun requestSync() {
        syncRequests.trySend(Unit)
    }

    /** Pushes then pulls for [account]. False means it couldn't finish and should be retried. */
    private suspend fun sync(account: String): Boolean = try {
        push(account)
        pull(account)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        println("ListRepository: sync failed, will retry: $e")
        false
    }

    private suspend fun push(account: String) {
        while (true) {
            val change = local.nextPendingChange(account) ?: return
            try {
                remote.push(change)
                local.confirmChange(change)
            } catch (e: RejectedChangeException) {
                // Retrying can't fix this one, and leaving it would block
                // everything queued behind it.
                println("ListRepository: dropping a change the server refused: $e")
                local.abandonChange(account, change)
            }
        }
    }

    private suspend fun pull(account: String) {
        val cursor = local.syncCursor(account)
        val changes = remote.pullChanges(since = cursor?.let(::withOverlap))
        // Signed out while the request was in flight: the device has been
        // wiped, so don't put this account's rows back.
        if (accountId != account) return
        local.applyRemoteChanges(
            ownerId = account,
            changes = changes,
            complete = cursor == null,
            newCursor = latest(changes.updatedAts + listOfNotNull(cursor)),
        )
    }

    private companion object {
        val FIRST_RETRY_DELAY = 2.seconds
        val MAX_RETRY_DELAY = 5.minutes

        /**
         * How far behind the cursor each pull starts. A row's `updated_at`
         * is stamped when its write begins, not when it lands, so a write
         * that was in flight during the last pull can carry a timestamp
         * slightly older than the cursor. Re-reading a few seconds costs
         * nothing: applying a row twice is harmless.
         */
        val PULL_OVERLAP = 10.seconds

        /** 2s, 4s, 8s, … capped at [MAX_RETRY_DELAY]. */
        fun retryDelay(failures: Int): Duration {
            val doublings = (failures - 1).coerceIn(0, 16)
            return (FIRST_RETRY_DELAY * (1 shl doublings)).coerceAtMost(MAX_RETRY_DELAY)
        }

        fun withOverlap(cursor: String): String =
            parse(cursor)?.let { (it - PULL_OVERLAP).toString() } ?: cursor

        /** The most recent of [timestamps], as originally written. */
        fun latest(timestamps: List<String>): String? =
            timestamps.maxWithOrNull(compareBy<String> { parse(it) ?: Instant.DISTANT_PAST }.thenBy { it })

        fun parse(timestamp: String): Instant? = runCatching { Instant.parse(timestamp) }.getOrNull()
    }
}
