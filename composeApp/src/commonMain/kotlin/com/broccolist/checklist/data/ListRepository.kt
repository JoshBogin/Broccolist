package com.broccolist.checklist.data

import com.broccolist.checklist.domain.CheckList
import com.broccolist.checklist.domain.GUEST_OWNER_ID
import com.broccolist.checklist.domain.Section
import com.broccolist.checklist.domain.SectionItem
import com.broccolist.core.data.GuestModeRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The one place screens read and change lists.
 *
 * Reads come from the device ([LocalListRepository]). A change is written to
 * the device first — so the UI updates at once, online or not — and, for a
 * signed-in user, then sent to Supabase in the background, in the order the
 * changes were made. Guests never touch the network.
 *
 * [refreshLists] / [refreshList] go the other way: they fetch the server's
 * copy and overwrite the device's.
 *
 * Known gap until the outbox lands: a change that fails to reach the server
 * (no signal) is only logged, and the next successful refresh overwrites it.
 *
 * @param scope outlives any one screen; background sends run in it.
 */
class ListRepository(
    private val local: LocalListRepository,
    private val remote: SupabaseRepository,
    private val guestMode: GuestModeRepository,
    scope: CoroutineScope,
) {
    /** Guards [generation] and keeps "write locally, queue the send" atomic. */
    private val writeLock = Mutex()

    /** Bumped on every local change; lets a refresh notice it raced one. */
    private var generation = 0L

    private val sends = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val pendingSends = MutableStateFlow(0)

    init {
        // A single consumer keeps sends in order: a section always reaches
        // the server before the item that was added to it.
        scope.launch {
            for (send in sends) {
                try {
                    send()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.printStackTrace()
                } finally {
                    pendingSends.update { it - 1 }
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
    suspend fun createList(name: String, ownerId: String): CheckList = change(
        write = { local.createList(name, ownerId) },
        send = { upsertList(it) },
    )

    suspend fun renameList(listId: String, name: String) {
        change(
            write = { local.renameList(listId, name) },
            send = { editedAt -> renameList(listId, name, editedAt) },
        )
    }

    suspend fun deleteList(listId: String) = change(
        write = { local.deleteList(listId) },
        send = { deleteList(listId) },
    )

    /** Adds [section] to the end of its list, unless the list already has one of that name. */
    suspend fun addSection(section: Section) {
        change(
            write = { local.addSection(section) },
            send = { if (it.created) upsertSection(it.section) },
        )
    }

    suspend fun renameSection(section: Section) = change(
        write = { local.renameSection(section.id, section.section.displayName) },
        send = { renameSection(section.id, section.section.displayName) },
    )

    suspend fun removeSection(sectionId: String) = change(
        write = { local.deleteSection(sectionId) },
        send = { deleteSection(sectionId) },
    )

    /**
     * Adds [item] to the end of [section], creating the section if the list
     * doesn't have it yet. See [LocalListRepository.addItem] for the rules.
     */
    suspend fun addItem(section: Section, item: SectionItem) {
        change(
            write = { local.addItem(section, item) },
            send = { written ->
                written.section?.let { upsertSection(it) }
                written.item?.let { upsertItem(it) }
            },
        )
    }

    /** Saves an item's name and checked state. */
    suspend fun updateItem(item: SectionItem) = change(
        write = { local.updateItem(item) },
        send = { updateItem(item) },
    )

    suspend fun removeItem(itemId: String) = change(
        write = { local.deleteItem(itemId) },
        send = { deleteItem(itemId) },
    )

    /** Saves the positions left by a drag: only the rows that actually moved. */
    suspend fun applyMoves(
        listId: String,
        movedSections: List<Section>,
        movedItems: List<SectionItem>,
    ) = change(
        write = { local.applyMoves(listId, movedSections, movedItems) },
        send = {
            movedSections.forEach { moveSection(it.id, it.position) }
            movedItems.forEach { item ->
                val sectionId = item.sectionId ?: return@forEach
                moveItem(item.id, sectionId, item.position)
            }
        },
    )

    // ---------- Server → device ----------

    /** Replaces the device's copy of [userId]'s lists with the server's. */
    suspend fun refreshLists(userId: String) = refresh(
        fetch = { remote.getListsForUser(userId) },
        apply = { local.replaceListsForOwner(userId, it) },
    )

    /**
     * Replaces the device's copy of one list with the server's. A list the
     * server doesn't have is left alone here; [refreshLists] is what drops
     * lists deleted elsewhere.
     */
    suspend fun refreshList(listId: String) = refresh(
        fetch = { remote.getListById(listId) },
        apply = { if (it != null) local.replaceList(it) },
    )

    /** Signed out: drop every account's lists from the device. Guest lists stay. */
    suspend fun clearAccountData() = keepOnly(listOf(GUEST_OWNER_ID))

    /** Signed in as [userId]: drop any other account's leftover lists. */
    suspend fun clearOtherAccounts(userId: String) = keepOnly(listOf(GUEST_OWNER_ID, userId))

    private suspend fun keepOnly(ownerIds: List<String>) = writeLock.withLock {
        // Counts as a change so a refresh already in flight can't put the
        // rows back.
        generation++
        local.deleteAllExceptOwners(ownerIds)
    }

    // ---------- Plumbing ----------

    private suspend fun <T> change(
        write: suspend () -> T,
        send: suspend SupabaseRepository.(T) -> Unit,
    ): T = writeLock.withLock {
        generation++
        val written = write()
        if (!guestMode.isGuest.value) {
            // Queued under the lock, so the server sees changes in the order
            // they happened on the device.
            pendingSends.update { it + 1 }
            sends.trySend { remote.send(written) }
        }
        written
    }

    /**
     * Fetches the server's copy and applies it — but only if nothing changed
     * on the device in the meantime. Otherwise the fetch may predate a change
     * that is still on its way up, and applying it would make that change
     * vanish from the screen until the next refresh; so wait for the sends to
     * finish and fetch again.
     *
     * A failed fetch (offline) leaves the device's copy as it is.
     */
    private suspend fun <T> refresh(fetch: suspend () -> T, apply: suspend (T) -> Unit) {
        repeat(MAX_REFRESH_ATTEMPTS) {
            pendingSends.first { it == 0 }
            val startedAt = writeLock.withLock {
                if (pendingSends.value == 0) generation else null
            } ?: return@repeat

            val fetched = try {
                fetch()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                return
            }

            val applied = writeLock.withLock {
                if (generation == startedAt) apply(fetched)
                generation == startedAt
            }
            if (applied) return
        }
    }

    private companion object {
        const val MAX_REFRESH_ATTEMPTS = 3
    }
}
