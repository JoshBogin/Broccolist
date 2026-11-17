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
    fun replacingAnOwnersListsLeavesOtherOwnersAlone() = runTest {
        val repo = repository()
        val guestList = repo.createList("Guest list", GUEST_OWNER_ID)
        val stale = repo.createList("Deleted elsewhere", "user-1")
        val kept = repo.createList("Kept", "user-1")

        val remoteSection = section(kept, "Produce")
            .copy(items = listOf(item("Apples").copy(position = 1.0)), position = 1.0)
        repo.replaceListsForOwner(
            "user-1",
            listOf(kept.copy(name = "Renamed elsewhere", editedAt = "a-long-time-ago", sections = listOf(remoteSection))),
        )

        val lists = repo.observeLists("user-1").first()
        assertEquals(listOf("Renamed elsewhere"), lists.map { it.name })
        assertEquals(listOf("Apples"), lists.single().sections.single().items.orEmpty().map { it.name })
        assertEquals(kept.editedAt, lists.single().editedAt, "the later edited_at wins")
        assertNull(repo.getList(stale.id))
        assertEquals(listOf(guestList), repo.observeLists(GUEST_OWNER_ID).first())
    }

    @Test
    fun clearingAccountsKeepsOnlyTheNamedOwners() = runTest {
        val repo = repository()
        val guestList = repo.createList("Guest list", GUEST_OWNER_ID)
        val accountList = repo.createList("Account list", "user-1")
        repo.addItem(section(accountList, "Produce"), item("Apples"))

        repo.deleteAllExceptOwners(listOf(GUEST_OWNER_ID))

        assertNull(repo.getList(accountList.id))
        assertEquals(listOf(guestList), repo.observeLists(GUEST_OWNER_ID).first())
    }
}
