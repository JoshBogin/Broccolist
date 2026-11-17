package com.broccolist.checklist.data

import com.broccolist.checklist.domain.CheckList
import com.broccolist.checklist.domain.GUEST_OWNER_ID
import com.broccolist.checklist.domain.GrocerySection
import com.broccolist.checklist.domain.Section
import com.broccolist.checklist.domain.SectionItem
import com.broccolist.core.data.GuestModeRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class ListRepositoryTest {
    private class FakeGuestMode(guest: Boolean) : GuestModeRepository {
        override val isGuest = MutableStateFlow(guest)
        override fun enterGuestMode() { isGuest.value = true }
        override fun exitGuestMode() { isGuest.value = false }
    }

    /** Records what was sent; serves [lists] back on fetch. */
    private class FakeRemote : SupabaseRepository {
        val calls = mutableListOf<String>()
        val lists = mutableMapOf<String, CheckList>()
        var offline = false

        /** When set, the next fetch waits here after reading [lists]. */
        var holdFetch: CompletableDeferred<Unit>? = null

        private fun record(call: String) {
            if (offline) error("offline")
            calls += call
        }

        override suspend fun getListsForUser(userId: String): List<CheckList> {
            if (offline) error("offline")
            val snapshot = lists.values.filter { it.userId == userId }
            holdFetch?.also { holdFetch = null }?.await()
            return snapshot
        }

        override suspend fun getListById(listId: String): CheckList? {
            if (offline) error("offline")
            return lists[listId]
        }

        override suspend fun upsertList(list: CheckList) {
            record("upsertList:${list.name}")
            lists[list.id] = list
        }
        override suspend fun renameList(listId: String, name: String, editedAt: String) = record("renameList:$name")
        override suspend fun deleteList(listId: String) = record("deleteList")
        override suspend fun upsertSection(section: Section) = record("upsertSection:${section.section.displayName}")
        override suspend fun renameSection(sectionId: String, name: String) = record("renameSection:$name")
        override suspend fun deleteSection(sectionId: String) = record("deleteSection")
        override suspend fun upsertItem(item: SectionItem) = record("upsertItem:${item.name}")
        override suspend fun updateItem(item: SectionItem) = record("updateItem:${item.name}")
        override suspend fun deleteItem(itemId: String) = record("deleteItem")
        override suspend fun moveItem(itemId: String, sectionId: String, position: Double) = record("moveItem")
        override suspend fun moveSection(sectionId: String, position: Double) = record("moveSection")
    }

    private class Fixture(scope: TestScope, guest: Boolean) {
        val remote = FakeRemote()
        val guestMode = FakeGuestMode(guest)
        val repository = ListRepository(
            local = testLocalRepository(testDriver(), StandardTestDispatcher(scope.testScheduler)),
            remote = remote,
            guestMode = guestMode,
            scope = scope.backgroundScope,
        )
    }

    /**
     * Lets queued sends finish. They run in the background scope, which
     * `advanceUntilIdle` alone doesn't wait for.
     */
    private fun TestScope.settle() {
        advanceUntilIdle()
        runCurrent()
    }

    private fun section(list: CheckList, name: String) =
        Section(section = GrocerySection.fromString(name), items = emptyList(), listId = list.id)

    private fun item(name: String) = SectionItem(name = name, isChecked = false)

    @Test
    fun guestChangesStayOnTheDevice() = runTest {
        val fixture = Fixture(this, guest = true)
        val list = fixture.repository.createList("Weekly", GUEST_OWNER_ID)
        fixture.repository.addItem(section(list, "Produce"), item("Apples"))
        settle()

        assertEquals(emptyList(), fixture.remote.calls)
        assertEquals(listOf("Weekly"), fixture.repository.observeLists(GUEST_OWNER_ID).first().map { it.name })
    }

    @Test
    fun accountChangesAreSentInTheOrderTheyWereMade() = runTest {
        val fixture = Fixture(this, guest = false)
        val list = fixture.repository.createList("Weekly", "user-1")
        val produce = section(list, "Produce")
        fixture.repository.addItem(produce, item("Apples"))
        fixture.repository.addItem(produce, item("Apples")) // duplicate: nothing to send
        fixture.repository.renameList(list.id, "Weekend")
        settle()

        assertEquals(
            listOf("upsertList:Weekly", "upsertSection:Produce", "upsertItem:Apples", "renameList:Weekend"),
            fixture.remote.calls,
        )
    }

    @Test
    fun aChangeThatCannotBeSentIsStillSavedLocally() = runTest {
        val fixture = Fixture(this, guest = false)
        fixture.remote.offline = true
        val list = fixture.repository.createList("Weekly", "user-1")
        settle()

        // The refresh fails too, and must leave the local copy alone.
        fixture.repository.refreshLists("user-1")
        assertEquals(listOf(list), fixture.repository.observeLists("user-1").first())
    }

    @Test
    fun refreshMirrorsTheServer() = runTest {
        val fixture = Fixture(this, guest = false)
        val local = fixture.repository.createList("Weekly", "user-1")
        settle()
        val elsewhere = CheckList(name = "Made on another device", sections = emptyList(), userId = "user-1")
        fixture.remote.lists[elsewhere.id] = elsewhere
        fixture.remote.lists.remove(local.id)

        fixture.repository.refreshLists("user-1")

        assertEquals(
            listOf("Made on another device"),
            fixture.repository.observeLists("user-1").first().map { it.name },
        )
    }

    @Test
    fun refreshDoesNotUndoAChangeMadeWhileItWasFetching() = runTest {
        val fixture = Fixture(this, guest = false)
        val first = fixture.repository.createList("First", "user-1")
        settle()

        // The fetch reads the server (one list), then stalls...
        val gate = CompletableDeferred<Unit>()
        fixture.remote.holdFetch = gate
        val refresh = launch { fixture.repository.refreshLists("user-1") }
        settle()
        // ...while a second list is created and sent...
        val second = fixture.repository.createList("Second", "user-1")
        settle()
        // ...and only then does the stale answer come back.
        gate.complete(Unit)
        refresh.join()

        val lists = fixture.repository.observeLists("user-1").first()
        assertEquals(setOf(first.id, second.id), lists.map { it.id }.toSet())
    }

    @Test
    fun signingOutRemovesAccountListsButNotGuestLists() = runTest {
        val fixture = Fixture(this, guest = true)
        val guestList = fixture.repository.createList("Guest list", GUEST_OWNER_ID)
        fixture.guestMode.exitGuestMode()
        val accountList = fixture.repository.createList("Account list", "user-1")
        settle()

        fixture.repository.clearAccountData()

        assertEquals(null, fixture.repository.getList(accountList.id))
        assertNotNull(fixture.repository.getList(guestList.id))
    }
}
