package com.broccolist.checklist.data

import com.broccolist.checklist.domain.CheckList
import com.broccolist.checklist.domain.GUEST_OWNER_ID
import com.broccolist.checklist.domain.GrocerySection
import com.broccolist.checklist.domain.Section
import com.broccolist.checklist.domain.SectionItem
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalListRepositoryTest {
    private fun TestScope.repository() =
        testLocalRepository(testDriver(), StandardTestDispatcher(testScheduler))

    private fun section(list: CheckList, name: String) =
        Section(section = GrocerySection.fromString(name), items = emptyList(), listId = list.id)

    private fun item(name: String) = SectionItem(name = name, isChecked = false)

    private suspend fun LocalListRepository.list(id: String) = assertNotNull(getList(id))

    @Test
    fun listsAreKeptPerOwner() = runTest {
        val repo = repository()
        val guestList = repo.createList("Guest list", GUEST_OWNER_ID)
        val accountList = repo.createList("Account list", "user-1")

        assertEquals(listOf(guestList), repo.observeLists(GUEST_OWNER_ID).first())
        assertEquals(listOf(accountList), repo.observeLists("user-1").first())
    }

    @Test
    fun itemsAppendInOrderAndCreateTheirSection() = runTest {
        val repo = repository()
        val list = repo.createList("Weekly", GUEST_OWNER_ID)
        val produce = section(list, "Produce")

        val first = repo.addItem(produce, item("Apples"))
        val second = repo.addItem(produce, item("Pears"))

        assertEquals(produce.id, first.section?.id, "first add creates the section")
        assertNull(second.section, "second add reuses it")
        val saved = repo.list(list.id).sections.single()
        assertEquals(listOf("Apples", "Pears"), saved.items.orEmpty().map { it.name })
        assertEquals(listOf(1.0, 2.0), saved.items.orEmpty().map { it.position })
        assertTrue(saved.items.orEmpty().all { it.sectionId == produce.id })
    }

    @Test
    fun aListHasOneSectionPerNameAndASectionOneItemPerName() = runTest {
        val repo = repository()
        val list = repo.createList("Weekly", GUEST_OWNER_ID)
        val produce = section(list, "Produce")
        assertTrue(repo.addSection(produce).created)

        // A second "Produce" (different id, same name) resolves to the first.
        val again = repo.addSection(section(list, "Produce"))
        assertFalse(again.created)
        assertEquals(produce.id, again.section.id)

        repo.addItem(section(list, "Produce"), item("Apples"))
        val duplicate = repo.addItem(produce, item("Apples"))
        assertNull(duplicate.item)

        val saved = repo.list(list.id).sections.single()
        assertEquals(produce.id, saved.id)
        assertEquals(listOf("Apples"), saved.items.orEmpty().map { it.name })
    }

    @Test
    fun deletingASectionOrListRemovesWhatItContains() = runTest {
        val repo = repository()
        val list = repo.createList("Weekly", GUEST_OWNER_ID)
        val produce = section(list, "Produce")
        val dairy = section(list, "Dairy")
        repo.addItem(produce, item("Apples"))
        repo.addItem(dairy, item("Milk"))

        repo.deleteSection(produce.id)
        assertEquals(listOf(dairy.id), repo.list(list.id).sections.map { it.id })

        repo.deleteList(list.id)
        assertNull(repo.getList(list.id))
        // Nothing orphaned: a new list with the same section id starts empty.
        val other = repo.createList("Other", GUEST_OWNER_ID)
        repo.addSection(dairy.copy(listId = other.id))
        assertEquals(emptyList(), repo.list(other.id).sections.single().items)
    }

    @Test
    fun movesChangeSectionAndOrder() = runTest {
        val repo = repository()
        val list = repo.createList("Weekly", GUEST_OWNER_ID)
        val produce = section(list, "Produce")
        val dairy = section(list, "Dairy")
        val apples = assertNotNull(repo.addItem(produce, item("Apples")).item)
        repo.addItem(dairy, item("Milk"))

        repo.applyMoves(
            listId = list.id,
            movedSections = listOf(dairy.copy(position = 0.5)),
            movedItems = listOf(apples.copy(sectionId = dairy.id, position = 0.5)),
        )

        val sections = repo.list(list.id).sections
        assertEquals(listOf("Dairy", "Produce"), sections.map { it.section.displayName })
        assertEquals(listOf("Apples", "Milk"), sections.first().items.orEmpty().map { it.name })
        assertEquals(emptyList(), sections.last().items)
    }

    @Test
    fun everyChangeBumpsTheListsEditedAt() = runTest {
        val repo = repository()
        val list = repo.createList("Weekly", GUEST_OWNER_ID)
        val produce = section(list, "Produce")
        var last = assertNotNull(list.editedAt)

        suspend fun assertBumped(change: String) {
            val editedAt = assertNotNull(repo.list(list.id).editedAt)
            assertTrue(editedAt > last, "$change should bump edited_at ($last -> $editedAt)")
            last = editedAt
        }

        val apples = assertNotNull(repo.addItem(produce, item("Apples")).item)
        assertBumped("adding an item")
        repo.updateItem(apples.copy(isChecked = true))
        assertBumped("checking an item")
        repo.renameSection(produce.id, "Fruit")
        assertBumped("renaming a section")
        repo.deleteItem(apples.id)
        assertBumped("deleting an item")
        repo.deleteSection(produce.id)
        assertBumped("deleting a section")
    }

    @Test
    fun guestChangesAreNotQueuedButAccountChangesAre() = runTest {
        val repo = repository()
        val guestList = repo.createList("Guest list", GUEST_OWNER_ID)
        repo.addItem(section(guestList, "Produce"), item("Apples"))
        assertEquals(0, repo.pendingChangeCount(GUEST_OWNER_ID))

        val accountList = repo.createList("Account list", "user-1")
        val apples = assertNotNull(repo.addItem(section(accountList, "Produce"), item("Apples")).item)
        repo.updateItem(apples.copy(isChecked = true))
        repo.deleteItem(apples.id)

        val queued = buildList {
            while (true) {
                val change = repo.nextPendingChange("user-1") ?: break
                repo.confirmChange(change)
                val what = "${change.table.tableName} ${change.kind.key}"
                add(if (change.kind == ChangeKind.UPDATE) "$what ${change.columns.keys.toList()}" else what)
            }
        }
        assertEquals(
            listOf(
                "lists upsert", "sections upsert", "items upsert",
                "items update [name, is_checked]", "items update [deleted_at]",
            ),
            queued,
        )
    }

    private fun listRow(list: CheckList, name: String = list.name, deletedAt: String? = null) = CheckListEntity(
        id = list.id,
        createdAt = "2026-01-01T00:00:00Z",
        editedAt = "2026-01-01T00:00:00Z",
        name = name,
        userId = list.userId,
        deletedAt = deletedAt,
    )

    @Test
    fun pulledRowsReplaceLocalOnesExceptThoseWithUnsentChanges() = runTest {
        val repo = repository()
        val synced = repo.createList("Synced", "user-1")
        repo.confirmChange(assertNotNull(repo.nextPendingChange("user-1")))
        val edited = repo.createList("Edited here, not sent yet", "user-1")

        repo.applyRemoteChanges(
            ownerId = "user-1",
            changes = RemoteChanges(
                lists = listOf(listRow(synced, "Renamed elsewhere"), listRow(edited, "Stale server name")),
            ),
            complete = false,
            newCursor = "2026-01-01T00:05:00Z",
        )

        assertEquals("Renamed elsewhere", repo.list(synced.id).name)
        assertEquals("Edited here, not sent yet", repo.list(edited.id).name)
        assertEquals("2026-01-01T00:05:00Z", repo.syncCursor("user-1"))
    }

    @Test
    fun pulledDeletesRemoveTheRowAndWhatItContains() = runTest {
        val repo = repository()
        val list = repo.createList("Weekly", "user-1")
        val produce = section(list, "Produce")
        val apples = assertNotNull(repo.addItem(produce, item("Apples")).item)
        val dairy = section(list, "Dairy")
        repo.addItem(dairy, item("Milk"))
        while (true) repo.confirmChange(repo.nextPendingChange("user-1") ?: break)

        repo.applyRemoteChanges(
            ownerId = "user-1",
            changes = RemoteChanges(
                sections = listOf(
                    SectionEntity(id = dairy.id, name = "Dairy", listId = list.id, deletedAt = "2026-01-01T00:00:00Z"),
                ),
                items = listOf(
                    ItemEntity(
                        id = apples.id, name = "Apples", isChecked = false, sectionId = produce.id,
                        deletedAt = "2026-01-01T00:00:00Z",
                    ),
                    // Belongs to a section this device has never had (deleted
                    // before it first synced): ignored.
                    ItemEntity(id = "orphan", name = "Orphan", isChecked = false, sectionId = "gone"),
                ),
            ),
            complete = false,
            newCursor = null,
        )

        val sections = repo.list(list.id).sections
        assertEquals(listOf("Produce"), sections.map { it.section.displayName })
        assertEquals(emptyList(), sections.single().items)
    }

    @Test
    fun aCompletePullDropsRowsTheServerNoLongerHas() = runTest {
        val repo = repository()
        val guestList = repo.createList("Guest list", GUEST_OWNER_ID)
        val gone = repo.createList("Deleted elsewhere", "user-1")
        val kept = repo.createList("Kept", "user-1")
        while (true) repo.confirmChange(repo.nextPendingChange("user-1") ?: break)
        val unsent = repo.createList("Made offline", "user-1")

        repo.applyRemoteChanges(
            ownerId = "user-1",
            changes = RemoteChanges(lists = listOf(listRow(kept))),
            complete = true,
            newCursor = null,
        )

        assertNull(repo.getList(gone.id))
        assertEquals(setOf(kept.id, unsent.id), repo.observeLists("user-1").first().map { it.id }.toSet())
        assertEquals(listOf(guestList), repo.observeLists(GUEST_OWNER_ID).first())
    }

    @Test
    fun adoptingGuestListsReownsThemAndQueuesParentsBeforeChildren() = runTest {
        val repo = repository()
        val guestList = repo.createList("Weekly", GUEST_OWNER_ID)
        val produce = section(guestList, "Produce")
        val apples = assertNotNull(repo.addItem(produce, item("Apples")).item)
        repo.updateItem(apples.copy(isChecked = true))
        val before = repo.list(guestList.id)

        assertEquals(1, repo.adoptGuestLists("user-1"))

        assertEquals(emptyList(), repo.observeLists(GUEST_OWNER_ID).first())
        assertEquals(listOf(before.copy(userId = "user-1")), repo.observeLists("user-1").first())

        val queued = buildList {
            while (true) {
                val change = repo.nextPendingChange("user-1") ?: break
                repo.confirmChange(change)
                add(change)
            }
        }
        assertEquals(
            listOf(
                "lists upsert ${guestList.id}",
                "sections upsert ${produce.id}",
                "items upsert ${apples.id}",
            ),
            queued.map { "${it.table.tableName} ${it.kind.key} ${it.rowId}" },
        )
        // The upload carries the row as it is now, checked state included.
        assertEquals("user-1", queued[0].columns["user_id"].toString().trim('"'))
        assertEquals("true", queued[2].columns["is_checked"].toString())
        assertEquals(0, repo.adoptGuestLists("user-1"), "nothing left to adopt")
    }

    @Test
    fun clearingAccountsKeepsOnlyTheNamedOwners() = runTest {
        val repo = repository()
        val guestList = repo.createList("Guest list", GUEST_OWNER_ID)
        val accountList = repo.createList("Account list", "user-1")
        repo.addItem(section(accountList, "Produce"), item("Apples"))

        repo.deleteAllExceptOwners(listOf(GUEST_OWNER_ID))

        assertNull(repo.getList(accountList.id))
        assertEquals(0, repo.pendingChangeCount("user-1"))
        assertEquals(listOf(guestList), repo.observeLists(GUEST_OWNER_ID).first())
    }
}
