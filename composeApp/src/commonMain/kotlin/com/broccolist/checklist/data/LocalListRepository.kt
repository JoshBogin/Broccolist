package com.broccolist.checklist.data

import app.cash.sqldelight.Query
import app.cash.sqldelight.db.SqlDriver
import com.broccolist.checklist.domain.CheckList
import com.broccolist.checklist.domain.GUEST_OWNER_ID
import com.broccolist.checklist.domain.GrocerySection
import com.broccolist.checklist.domain.Positioning
import com.broccolist.checklist.domain.Section
import com.broccolist.checklist.domain.SectionItem
import com.broccolist.db.BroccolistDatabase
import com.broccolist.db.Items
import com.broccolist.db.Lists
import com.broccolist.db.Sections
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The on-device copy of every list, backed by SQLDelight. This is what the UI
 * reads: guests' lists live only here, and a signed-in user's lists are kept
 * in step with Supabase by [ListRepository].
 *
 * Every change to an account's list also adds a row to the **outbox** in the
 * same transaction, describing what to send to the server. Guest lists
 * (owner [GUEST_OWNER_ID]) are never queued.
 *
 * Every change to a section or item also bumps its list's `edited_at`, which
 * is what "Jump back in" on the dashboard sorts by.
 */
class LocalListRepository(
    private val driver: SqlDriver,
    private val database: BroccolistDatabase,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val now: () -> String = { Clock.System.now().toString() },
) {
    // One at a time, in the order they were asked for.
    private val dispatcher = dispatcher.limitedParallelism(1)

    private val lists get() = database.listsQueries
    private val sections get() = database.sectionsQueries
    private val items get() = database.itemsQueries
    private val outbox get() = database.outboxQueries
    private val settings get() = database.settingsQueries

    // ---------- Reads ----------

    /** Every list owned by [ownerId], with sections and items, oldest first. */
    fun observeLists(ownerId: String): Flow<List<CheckList>> =
        observe { readLists(ownerId) }

    /** One list with its sections and items; null while it isn't on the device. */
    fun observeList(listId: String): Flow<CheckList?> =
        observe { readList(listId) }

    suspend fun getList(listId: String): CheckList? = withContext(dispatcher) { readList(listId) }

    /**
     * Re-runs [read] whenever any of the three list tables changes. One
     * listener for all three (rather than a flow per table) means each
     * emission is a consistent snapshot taken in a single transaction.
     */
    private fun <T> observe(read: () -> T): Flow<T> = callbackFlow {
        val listener = Query.Listener { trySend(Unit) }
        driver.addListener(*TABLES, listener = listener)
        trySend(Unit)
        awaitClose { driver.removeListener(*TABLES, listener = listener) }
    }
        .conflate()
        .map { read() }
        .distinctUntilChanged()
        .flowOn(dispatcher)

    private fun readLists(ownerId: String): List<CheckList> = database.transactionWithResult {
        val itemsBySection = items.selectByOwner(ownerId).executeAsList().groupBy { it.section_id }
        val sectionsByList = sections.selectByOwner(ownerId).executeAsList().groupBy { it.list_id }
        lists.selectByOwner(ownerId).executeAsList().map { list ->
            list.toDomain(sectionsByList[list.id].orEmpty(), itemsBySection)
        }
    }

    private fun readList(listId: String): CheckList? = database.transactionWithResult {
        val list = lists.selectById(listId).executeAsOneOrNull() ?: return@transactionWithResult null
        val itemsBySection = items.selectByList(listId).executeAsList().groupBy { it.section_id }
        list.toDomain(sections.selectByList(listId).executeAsList(), itemsBySection)
    }

    // ---------- Lists ----------

    suspend fun createList(name: String, ownerId: String): CheckList = write {
        val stamp = now()
        val list = CheckList(
            name = name,
            createdAt = stamp,
            editedAt = stamp,
            sections = emptyList(),
            userId = ownerId,
        )
        insertList(list)
        enqueue(ownerId, SyncTable.LISTS, list.id, ChangeKind.UPSERT) {
            put("id", list.id)
            put("user_id", ownerId)
            put("name", name)
            put("created_at", stamp)
            put("edited_at", stamp)
        }
        list
    }

    suspend fun renameList(listId: String, name: String): Unit = write {
        val stamp = now()
        lists.rename(name = name, edited_at = stamp, id = listId)
        enqueue(ownerOfList(listId), SyncTable.LISTS, listId, ChangeKind.UPDATE) {
            put("name", name)
            put("edited_at", stamp)
        }
    }

    suspend fun deleteList(listId: String): Unit = write {
        enqueueDelete(ownerOfList(listId), SyncTable.LISTS, listId)
        deleteListRows(listId)
    }

    // ---------- Sections ----------

    /**
     * Adds [section] to the end of its list. A list holds one section per
     * name, so if it already has one called this the existing section is
     * returned and nothing is written.
     */
    suspend fun addSection(section: Section): SectionWrite = write { findOrInsertSection(section) }

    suspend fun renameSection(sectionId: String, name: String): Unit = write {
        lists.touchBySection(now(), sectionId)
        sections.rename(name = name, id = sectionId)
        enqueue(ownerOfSection(sectionId), SyncTable.SECTIONS, sectionId, ChangeKind.UPDATE) {
            put("name", name)
        }
    }

    suspend fun deleteSection(sectionId: String): Unit = write {
        enqueueDelete(ownerOfSection(sectionId), SyncTable.SECTIONS, sectionId)
        lists.touchBySection(now(), sectionId)
        items.deleteBySection(sectionId)
        sections.deleteById(sectionId)
    }

    // ---------- Items ----------

    /**
     * Adds [item] to the end of [section], creating the section first if the
     * list doesn't have it yet (matched by id, then by name). An item whose
     * name is already in the section is not added again.
     */
    suspend fun addItem(section: Section, item: SectionItem): ItemWrite = write {
        val sectionWrite = findOrInsertSection(section)
        val target = sectionWrite.section
        val createdSection = target.takeIf { sectionWrite.created }

        if (items.countByName(target.id, item.name).executeAsOne() > 0) {
            return@write ItemWrite(createdSection, item = null)
        }
        val last = items.maxPosition(target.id).executeAsOne().max_position
        val placed = item.copy(sectionId = target.id, position = Positioning.after(last))
        insertItem(placed, target.id)
        lists.touch(now(), target.listId)
        enqueue(ownerOfList(target.listId), SyncTable.ITEMS, placed.id, ChangeKind.UPSERT) {
            put("id", placed.id)
            put("section_id", target.id)
            put("name", placed.name)
            put("is_checked", placed.isChecked)
            put("position", placed.position)
        }
        ItemWrite(createdSection, placed)
    }

    /** Saves an item's name and checked state. */
    suspend fun updateItem(item: SectionItem): Unit = write {
        lists.touchByItem(now(), item.id)
        items.updateContent(name = item.name, is_checked = item.isChecked, id = item.id)
        enqueue(ownerOfItem(item.id), SyncTable.ITEMS, item.id, ChangeKind.UPDATE) {
            put("name", item.name)
            put("is_checked", item.isChecked)
        }
    }

    suspend fun deleteItem(itemId: String): Unit = write {
        enqueueDelete(ownerOfItem(itemId), SyncTable.ITEMS, itemId)
        lists.touchByItem(now(), itemId)
        items.deleteById(itemId)
    }

    // ---------- Ordering ----------

    /** Saves the new positions (and, for items, sections) left by a drag. */
    suspend fun applyMoves(
        listId: String,
        movedSections: List<Section>,
        movedItems: List<SectionItem>,
    ): Unit = write {
        val owner = ownerOfList(listId)
        movedSections.forEach { section ->
            sections.move(position = section.position, id = section.id)
            enqueue(owner, SyncTable.SECTIONS, section.id, ChangeKind.UPDATE) {
                put("position", section.position)
            }
        }
        movedItems.forEach { item ->
            val sectionId = item.sectionId ?: return@forEach
            items.move(section_id = sectionId, position = item.position, id = item.id)
            enqueue(owner, SyncTable.ITEMS, item.id, ChangeKind.UPDATE) {
                put("section_id", sectionId)
                put("position", item.position)
            }
        }
        lists.touch(now(), listId)
    }

    // ---------- Guest → account ----------

    /**
     * Moves every guest list on the device into [userId]'s account: the rows
     * are re-owned in place (ids, order and checked state unchanged) and
     * queued for upload, parents before children. Returns how many lists
     * moved; 0 when there were none.
     *
     * Because the uploads sit in the outbox, the moved rows are protected
     * from the account's first pull exactly like any other unsent change.
     */
    suspend fun adoptGuestLists(userId: String): Int = write {
        require(userId != GUEST_OWNER_ID)
        val guestLists = lists.selectByOwner(GUEST_OWNER_ID).executeAsList()
        if (guestLists.isEmpty()) return@write 0
        val guestSections = sections.selectByOwner(GUEST_OWNER_ID).executeAsList()
        val guestItems = items.selectByOwner(GUEST_OWNER_ID).executeAsList()

        lists.reassignOwner(userId, GUEST_OWNER_ID)
        guestLists.forEach { list ->
            enqueue(userId, SyncTable.LISTS, list.id, ChangeKind.UPSERT) {
                put("id", list.id)
                put("user_id", userId)
                put("name", list.name)
                put("created_at", list.created_at)
                put("edited_at", list.edited_at)
            }
        }
        guestSections.forEach { section ->
            enqueue(userId, SyncTable.SECTIONS, section.id, ChangeKind.UPSERT) {
                put("id", section.id)
                put("list_id", section.list_id)
                put("name", section.name)
                put("position", section.position)
            }
        }
        guestItems.forEach { item ->
            enqueue(userId, SyncTable.ITEMS, item.id, ChangeKind.UPSERT) {
                put("id", item.id)
                put("section_id", item.section_id)
                put("name", item.name)
                put("is_checked", item.is_checked)
                put("position", item.position)
            }
        }
        guestLists.size
    }

    // ---------- Outbox ----------

    /** The oldest change [ownerId] made that the server hasn't confirmed. */
    suspend fun nextPendingChange(ownerId: String): PendingChange? = write {
        outbox.next(ownerId).executeAsOneOrNull()?.let { row ->
            PendingChange(
                seq = row.seq,
                table = SyncTable.of(row.table_name),
                rowId = row.row_id,
                kind = ChangeKind.of(row.kind),
                columns = Json.parseToJsonElement(row.columns) as JsonObject,
            )
        }
    }

    /** The server accepted [change]. */
    suspend fun confirmChange(change: PendingChange): Unit = write { outbox.remove(change.seq) }

    /**
     * The server refused [change] for good. Give up on it, and forget the
     * sync cursor so the next pull is a full one: that puts the device back
     * to what the server actually has, undoing the refused change here too.
     */
    suspend fun abandonChange(ownerId: String, change: PendingChange): Unit = write {
        outbox.remove(change.seq)
        settings.remove(cursorKey(ownerId))
    }

    suspend fun pendingChangeCount(ownerId: String): Long = write {
        outbox.countForOwner(ownerId).executeAsOne()
    }

    // ---------- Server → device ----------

    /** The `updated_at` up to which [ownerId]'s rows have been pulled; null before the first pull. */
    suspend fun syncCursor(ownerId: String): String? = write {
        settings.get(cursorKey(ownerId)).executeAsOneOrNull()
    }

    /**
     * Applies rows pulled from the server and records [newCursor].
     *
     * Last write wins, row by row: a pulled row replaces the device's copy.
     * The exception is a row with a change still in the outbox — the device's
     * version is newer than anything the server has seen, so it is left alone
     * until that change has gone up.
     *
     * @param complete [changes] is everything the server has for [ownerId]
     *   (a pull with no cursor), so any other row of theirs on the device no
     *   longer exists on the server and is removed.
     */
    suspend fun applyRemoteChanges(
        ownerId: String,
        changes: RemoteChanges,
        complete: Boolean,
        newCursor: String?,
    ): Unit = write {
        val pending = outbox.pendingRowIds(ownerId).executeAsList().toSet()

        if (complete) {
            val keepLists = changes.lists.filter { it.deletedAt == null }.map { it.id }.toSet() + pending
            val keepSections = changes.sections.filter { it.deletedAt == null }.map { it.id }.toSet() + pending
            val keepItems = changes.items.filter { it.deletedAt == null }.map { it.id }.toSet() + pending
            items.idsByOwner(ownerId).executeAsList().filterNot { it in keepItems }.forEach(items::deleteById)
            sections.idsByOwner(ownerId).executeAsList().filterNot { it in keepSections }.forEach { id ->
                items.deleteBySection(id)
                sections.deleteById(id)
            }
            lists.idsByOwner(ownerId).executeAsList().filterNot { it in keepLists }.forEach(::deleteListRows)
        }

        // Parents first, so a child always finds the row it belongs to. A
        // child whose parent isn't here belongs to something deleted; skip it.
        changes.lists.filterNot { it.id in pending }.forEach { row ->
            if (row.deletedAt != null) {
                deleteListRows(row.id)
            } else {
                // The device stamps `edited_at` the moment something changes;
                // keep its value if it is ahead of the server's so a pull
                // doesn't shuffle "Jump back in". ISO-8601 UTC sorts as text.
                val local = lists.selectById(row.id).executeAsOneOrNull()?.edited_at
                lists.upsert(
                    id = row.id,
                    user_id = row.userId,
                    name = row.name,
                    created_at = row.createdAt,
                    edited_at = listOfNotNull(row.editedAt, local).max(),
                )
            }
        }
        changes.sections.filterNot { it.id in pending }.forEach { row ->
            when {
                row.deletedAt != null -> {
                    items.deleteBySection(row.id)
                    sections.deleteById(row.id)
                }
                lists.selectById(row.listId).executeAsOneOrNull() != null -> sections.upsert(
                    id = row.id,
                    list_id = row.listId,
                    name = row.name,
                    position = row.position ?: 0.0,
                )
            }
        }
        changes.items.filterNot { it.id in pending }.forEach { row ->
            when {
                row.deletedAt != null -> items.deleteById(row.id)
                sections.selectById(row.sectionId).executeAsOneOrNull() != null -> items.upsert(
                    id = row.id,
                    section_id = row.sectionId,
                    name = row.name,
                    is_checked = row.isChecked,
                    position = row.position ?: 0.0,
                )
            }
        }

        if (newCursor != null) settings.put(cursorKey(ownerId), newCursor)
    }

    /**
     * Removes every list except those owned by one of [ownerIds], along with
     * the other owners' unsent changes and sync cursors.
     */
    suspend fun deleteAllExceptOwners(ownerIds: Collection<String>): Unit = write {
        items.deleteExceptOwners(ownerIds)
        sections.deleteExceptOwners(ownerIds)
        lists.deleteExceptOwners(ownerIds)
        outbox.deleteExceptOwners(ownerIds)
        settings.removeLikeExcept("$CURSOR_KEY_PREFIX%", ownerIds.map(::cursorKey))
    }

    // ---------- Helpers (call inside a transaction) ----------

    private suspend fun <T> write(block: () -> T): T = withContext(dispatcher) {
        database.transactionWithResult { block() }
    }

    /** Queues a change for the server, unless the row is a guest's (or already gone). */
    private fun enqueue(
        ownerId: String?,
        table: SyncTable,
        rowId: String,
        kind: ChangeKind,
        columns: JsonObjectBuilder.() -> Unit,
    ) {
        if (ownerId == null || ownerId == GUEST_OWNER_ID) return
        outbox.enqueue(
            owner_id = ownerId,
            table_name = table.tableName,
            row_id = rowId,
            kind = kind.key,
            columns = buildJsonObject(columns).toString(),
        )
    }

    /** Deletes are soft on the server: the row stays, marked, so other devices can learn of it. */
    private fun enqueueDelete(ownerId: String?, table: SyncTable, rowId: String) {
        enqueue(ownerId, table, rowId, ChangeKind.UPDATE) { put("deleted_at", now()) }
    }

    private fun ownerOfList(listId: String): String? = lists.ownerOf(listId).executeAsOneOrNull()
    private fun ownerOfSection(sectionId: String): String? = lists.ownerOfSection(sectionId).executeAsOneOrNull()
    private fun ownerOfItem(itemId: String): String? = lists.ownerOfItem(itemId).executeAsOneOrNull()

    private fun findOrInsertSection(section: Section): SectionWrite {
        val existing = sections.selectById(section.id).executeAsOneOrNull()
            ?: sections.selectByListAndName(section.listId, section.section.displayName).executeAsOneOrNull()
        if (existing != null) return SectionWrite(existing.toDomain(items = null), created = false)

        val last = sections.maxPosition(section.listId).executeAsOne().max_position
        val placed = section.copy(position = Positioning.after(last), items = emptyList())
        sections.upsert(
            id = placed.id,
            list_id = placed.listId,
            name = placed.section.displayName,
            position = placed.position,
        )
        lists.touch(now(), placed.listId)
        enqueue(ownerOfList(placed.listId), SyncTable.SECTIONS, placed.id, ChangeKind.UPSERT) {
            put("id", placed.id)
            put("list_id", placed.listId)
            put("name", placed.section.displayName)
            put("position", placed.position)
        }
        return SectionWrite(placed, created = true)
    }

    private fun insertList(list: CheckList) {
        val created = list.createdAt ?: now()
        lists.upsert(
            id = list.id,
            user_id = list.userId,
            name = list.name,
            created_at = created,
            edited_at = list.editedAt ?: created,
        )
    }

    private fun insertItem(item: SectionItem, sectionId: String) {
        items.upsert(
            id = item.id,
            section_id = sectionId,
            name = item.name,
            is_checked = item.isChecked,
            position = item.position,
        )
    }

    private fun deleteListRows(listId: String) {
        items.deleteByList(listId)
        sections.deleteByList(listId)
        lists.deleteById(listId)
    }

    private fun Lists.toDomain(
        sectionRows: List<Sections>,
        itemsBySection: Map<String, List<Items>>,
    ) = CheckList(
        id = id,
        name = name,
        createdAt = created_at,
        editedAt = edited_at,
        sections = sectionRows.map { it.toDomain(itemsBySection[it.id].orEmpty()) },
        userId = user_id,
    )

    private fun Sections.toDomain(items: List<Items>?) = Section(
        id = id,
        section = GrocerySection.fromString(name),
        items = items?.map { it.toDomain() },
        listId = list_id,
        position = position,
    )

    private fun Items.toDomain() = SectionItem(
        id = id,
        name = name,
        isChecked = is_checked,
        sectionId = section_id,
        position = position,
    )

    private companion object {
        val TABLES = arrayOf("lists", "sections", "items")
        const val CURSOR_KEY_PREFIX = "sync_cursor:"
        fun cursorKey(ownerId: String) = CURSOR_KEY_PREFIX + ownerId
    }
}

/** Outcome of [LocalListRepository.addSection]. */
data class SectionWrite(
    val section: Section,
    /** False when the list already had this section and nothing was written. */
    val created: Boolean,
)

/** Outcome of [LocalListRepository.addItem]: the rows that were actually written. */
data class ItemWrite(
    val section: Section?,
    val item: SectionItem?,
)
