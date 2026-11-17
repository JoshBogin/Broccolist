package com.broccolist.checklist.data

import app.cash.sqldelight.Query
import app.cash.sqldelight.db.SqlDriver
import com.broccolist.checklist.domain.CheckList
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock

/**
 * The on-device copy of every list, backed by SQLDelight. This is what the UI
 * reads: guests' lists live only here, and a signed-in user's lists are
 * mirrored here from Supabase (see [ListRepository]).
 *
 * Every change to a section or item also bumps its list's `edited_at`, which
 * is what "Jump back in" on the dashboard sorts by.
 */
@OptIn(ExperimentalCoroutinesApi::class)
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
        list
    }

    /** Renames the list and returns the `edited_at` it was stamped with. */
    suspend fun renameList(listId: String, name: String): String = write {
        val stamp = now()
        lists.rename(name = name, edited_at = stamp, id = listId)
        stamp
    }

    suspend fun deleteList(listId: String): Unit = write { deleteListRows(listId) }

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
    }

    suspend fun deleteSection(sectionId: String): Unit = write {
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
        ItemWrite(createdSection, placed)
    }

    /** Saves an item's name and checked state. */
    suspend fun updateItem(item: SectionItem): Unit = write {
        lists.touchByItem(now(), item.id)
        items.updateContent(name = item.name, is_checked = item.isChecked, id = item.id)
    }

    suspend fun deleteItem(itemId: String): Unit = write {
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
        movedSections.forEach { sections.move(position = it.position, id = it.id) }
        movedItems.forEach { item ->
            val sectionId = item.sectionId ?: return@forEach
            items.move(section_id = sectionId, position = item.position, id = item.id)
        }
        lists.touch(now(), listId)
    }

    // ---------- Mirroring the server ----------

    /**
     * Makes the device's copy of [ownerId]'s lists match [remoteLists]: lists
     * the server no longer has are dropped, the rest are rewritten.
     */
    suspend fun replaceListsForOwner(ownerId: String, remoteLists: List<CheckList>): Unit = write {
        val localEditedAt = lists.selectByOwner(ownerId).executeAsList().associate { it.id to it.edited_at }
        items.deleteByOwner(ownerId)
        sections.deleteByOwner(ownerId)
        lists.deleteByOwner(ownerId)
        remoteLists.forEach { insertListTree(it, localEditedAt[it.id]) }
    }

    /** Makes the device's copy of one list match [remoteList]. */
    suspend fun replaceList(remoteList: CheckList): Unit = write {
        val localEditedAt = lists.selectById(remoteList.id).executeAsOneOrNull()?.edited_at
        deleteListRows(remoteList.id)
        insertListTree(remoteList, localEditedAt)
    }

    /** Removes every list except those owned by one of [ownerIds]. */
    suspend fun deleteAllExceptOwners(ownerIds: Collection<String>): Unit = write {
        items.deleteExceptOwners(ownerIds)
        sections.deleteExceptOwners(ownerIds)
        lists.deleteExceptOwners(ownerIds)
    }

    // ---------- Helpers (call inside a transaction) ----------

    private suspend fun <T> write(block: () -> T): T = withContext(dispatcher) {
        database.transactionWithResult { block() }
    }

    private fun findOrInsertSection(section: Section): SectionWrite {
        val existing = sections.selectById(section.id).executeAsOneOrNull()
            ?: sections.selectByListAndName(section.listId, section.section.displayName).executeAsOneOrNull()
        if (existing != null) return SectionWrite(existing.toDomain(items = null), created = false)

        val last = sections.maxPosition(section.listId).executeAsOne().max_position
        val placed = section.copy(position = Positioning.after(last), items = emptyList())
        insertSection(placed)
        lists.touch(now(), placed.listId)
        return SectionWrite(placed, created = true)
    }

    private fun insertListTree(list: CheckList, localEditedAt: String?) {
        // The server only stamps `edited_at` on create and rename; the device
        // stamps it on every change. Keep whichever is later so a refresh
        // doesn't shuffle "Jump back in". Both are ISO-8601 UTC, which sorts
        // as text.
        val editedAt = listOfNotNull(list.editedAt, localEditedAt).maxOrNull()
        insertList(list.copy(editedAt = editedAt))
        list.sections.forEach { section ->
            insertSection(section)
            section.items.orEmpty().forEach { insertItem(it, section.id) }
        }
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

    private fun insertSection(section: Section) {
        sections.upsert(
            id = section.id,
            list_id = section.listId,
            name = section.section.displayName,
            position = section.position,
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
