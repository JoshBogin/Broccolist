package com.broccolist.checklist.data

import com.broccolist.checklist.domain.CheckList
import com.broccolist.checklist.domain.Section
import com.broccolist.checklist.domain.SectionItem

/**
 * The server side of list storage. Screens never call this directly — they go
 * through [ListRepository], which writes to the device first and then here.
 *
 * Every method throws if the request fails; callers decide what a failure
 * means. Rows carry client-generated ids, and the `upsert*` calls are safe to
 * repeat.
 */
interface SupabaseRepository {
    /** All lists owned by [userId], each with its sections and items. */
    suspend fun getListsForUser(userId: String): List<CheckList>

    /** One list with its sections and items, or null if the server has no such list. */
    suspend fun getListById(listId: String): CheckList?

    suspend fun upsertList(list: CheckList)
    suspend fun renameList(listId: String, name: String, editedAt: String)

    /** Delete a list; cascading deletes wipe its sections and items. */
    suspend fun deleteList(listId: String)

    suspend fun upsertSection(section: Section)
    suspend fun renameSection(sectionId: String, name: String)
    suspend fun deleteSection(sectionId: String)

    suspend fun upsertItem(item: SectionItem)

    /** Save an item's name and checked state. */
    suspend fun updateItem(item: SectionItem)
    suspend fun deleteItem(itemId: String)

    /** Persist an item's new place: its section and its position within it. */
    suspend fun moveItem(itemId: String, sectionId: String, position: Double)

    /** Persist a section's new position within its list. */
    suspend fun moveSection(sectionId: String, position: Double)
}
