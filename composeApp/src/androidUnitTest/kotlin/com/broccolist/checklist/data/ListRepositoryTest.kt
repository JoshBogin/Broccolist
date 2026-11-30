package com.broccolist.checklist.data

import com.broccolist.checklist.domain.CheckList
import com.broccolist.checklist.domain.GUEST_OWNER_ID
import com.broccolist.checklist.domain.GrocerySection
import com.broccolist.checklist.domain.Section
import com.broccolist.checklist.domain.SectionItem
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class ListRepositoryTest {
    /**
     * Stands in for Supabase: stores rows as the columns it was sent, stamps
     * `updated_at` from its own clock on every write, and answers delta pulls.
     */
    private class FakeServer : SupabaseRepository {
        private val json = Json { ignoreUnknownKeys = true }
        private val rows = SyncTable.entries.associateWith { mutableMapOf<String, JsonObject>() }
        private var clock = Instant.parse("2026-01-01T00:00:00Z")

        val pushed = mutableListOf<String>()
        var offline = false
        var rejectNextPush = false
        var pulls = 0

        fun names(table: SyncTable): List<String> = rows.getValue(table).values
            .filter { it["deleted_at"] == null }
            .map { (it.getValue("name") as JsonPrimitive).content }

        override suspend fun push(change: PendingChange) {
            if (offline) error("offline")
            if (rejectNextPush) {
                rejectNextPush = false
                throw RejectedChangeException("refused")
            }
            pushed += "${change.table.tableName} ${change.kind.key}"
            val table = rows.getValue(change.table)
            val existing = table[change.rowId]
            if (existing == null && change.kind == ChangeKind.UPDATE) return
            // A minute per write: well clear of the overlap pulls re-read.
            clock += 1.minutes
            table[change.rowId] = JsonObject(
                existing.orEmpty() + change.columns + ("updated_at" to JsonPrimitive(clock.toString())),
            )
        }

        override suspend fun pullChanges(since: String?): RemoteChanges {
            if (offline) error("offline")
            pulls++
            val after = since?.let(Instant::parse)
            fun changed(table: SyncTable) = rows.getValue(table).values.filter { row ->
                after == null || Instant.parse((row.getValue("updated_at") as JsonPrimitive).content) > after
            }
            return RemoteChanges(
                lists = changed(SyncTable.LISTS).map { json.decodeFromJsonElement(it) },
                sections = changed(SyncTable.SECTIONS).map { json.decodeFromJsonElement(it) },
                items = changed(SyncTable.ITEMS).map { json.decodeFromJsonElement(it) },
            )
        }
    }

    /** One install of the app, talking to [server]. */
    private class Device(scope: TestScope, server: FakeServer) {
        val local = testLocalRepository(testDriver(), StandardTestDispatcher(scope.testScheduler))
        val repository = ListRepository(local = local, remote = server, scope = scope.backgroundScope)

        suspend fun listNames(ownerId: String = USER) = repository.observeLists(ownerId).first().map { it.name }
        suspend fun itemsOf(listId: String) =
            repository.getList(listId)?.sections.orEmpty().flatMap { it.items.orEmpty() }
    }

    /**
     * Lets a requested sync run to completion. It runs in the background
     * scope, which `advanceUntilIdle` alone doesn't wait for.
     */
    private fun TestScope.settle() {
        repeat(3) {
            advanceUntilIdle()
            runCurrent()
        }
    }

    private fun section(list: CheckList, name: String) =
        Section(section = GrocerySection.fromString(name), items = emptyList(), listId = list.id)

    private fun item(name: String) = SectionItem(name = name, isChecked = false)

    @Test
    fun guestChangesStayOnTheDevice() = runTest {
        val server = FakeServer()
        val device = Device(this, server)
        val list = device.repository.createList("Weekly", GUEST_OWNER_ID)
        device.repository.addItem(section(list, "Produce"), item("Apples"))
        settle()

        assertEquals(emptyList(), server.pushed)
        assertEquals(0, server.pulls)
        assertEquals(listOf("Weekly"), device.listNames(GUEST_OWNER_ID))
    }

    @Test
    fun accountChangesAreSentInTheOrderTheyWereMade() = runTest {
        val server = FakeServer()
        val device = Device(this, server)
        device.repository.onSignedIn(USER)
        val list = device.repository.createList("Weekly", USER)
        val produce = section(list, "Produce")
        device.repository.addItem(produce, item("Apples"))
        device.repository.addItem(produce, item("Apples")) // duplicate: nothing to send
        device.repository.renameList(list.id, "Weekend")
        settle()

        assertEquals(listOf("lists upsert", "sections upsert", "items upsert", "lists update"), server.pushed)
        assertEquals(listOf("Weekend"), server.names(SyncTable.LISTS))
        assertEquals(0, device.local.pendingChangeCount(USER))
    }

    @Test
    fun changesMadeOfflineAreKeptAndSentOnceTheServerIsReachable() = runTest {
        val server = FakeServer()
        val device = Device(this, server)
        device.repository.onSignedIn(USER)
        settle()

        server.offline = true
        val list = device.repository.createList("Made offline", USER)
        device.repository.addItem(section(list, "Produce"), item("Apples"))
        settle()
        assertEquals(emptyList(), server.pushed)
        assertEquals(3, device.local.pendingChangeCount(USER))
        assertEquals(listOf("Made offline"), device.listNames())

        // Back online; nothing asks for a sync — the retry timer does it.
        server.offline = false
        advanceTimeBy(5.seconds)
        settle()

        assertEquals(listOf("lists upsert", "sections upsert", "items upsert"), server.pushed)
        assertEquals(0, device.local.pendingChangeCount(USER))
        assertEquals(listOf("Made offline"), device.listNames())
    }

    @Test
    fun twoDevicesOnOneAccountConverge() = runTest {
        val server = FakeServer()
        val phone = Device(this, server).also { it.repository.onSignedIn(USER) }
        val tablet = Device(this, server).also { it.repository.onSignedIn(USER) }

        // Phone makes a list; the tablet picks it up.
        val list = phone.repository.createList("Weekly", USER)
        phone.repository.addItem(section(list, "Produce"), item("Apples"))
        phone.repository.addItem(section(list, "Produce"), item("Pears"))
        settle()
        tablet.repository.requestSync()
        settle()
        assertEquals(listOf("Apples", "Pears"), tablet.itemsOf(list.id).map { it.name })

        // Tablet checks one off and renames the list; the phone picks that up.
        val apples = tablet.itemsOf(list.id).first()
        tablet.repository.updateItem(apples.copy(isChecked = true))
        tablet.repository.renameList(list.id, "Weekend")
        settle()
        phone.repository.requestSync()
        settle()
        assertEquals(listOf(true, false), phone.itemsOf(list.id).map { it.isChecked })
        assertEquals(listOf("Weekend"), phone.listNames())

        // Phone deletes an item, then the whole list.
        phone.repository.removeItem(apples.id)
        settle()
        tablet.repository.requestSync()
        settle()
        assertEquals(listOf("Pears"), tablet.itemsOf(list.id).map { it.name })

        phone.repository.deleteList(list.id)
        settle()
        tablet.repository.requestSync()
        settle()
        assertNull(tablet.repository.getList(list.id))
    }

    @Test
    fun aNewInstallDoesNotResurrectDeletedRows() = runTest {
        val server = FakeServer()
        val phone = Device(this, server).also { it.repository.onSignedIn(USER) }
        val list = phone.repository.createList("Weekly", USER)
        val produce = section(list, "Produce")
        phone.repository.addItem(produce, item("Apples"))
        phone.repository.addItem(section(list, "Dairy"), item("Milk"))
        settle()
        phone.repository.removeSection(produce.id)
        phone.repository.createList("Gone", USER).also { phone.repository.deleteList(it.id) }
        settle()

        val fresh = Device(this, server).also { it.repository.onSignedIn(USER) }
        settle()

        assertEquals(listOf("Weekly"), fresh.listNames())
        assertEquals(listOf("Milk"), fresh.itemsOf(list.id).map { it.name })
    }

    @Test
    fun aChangeTheServerRefusesIsUndoneAndDoesNotBlockTheQueue() = runTest {
        val server = FakeServer()
        val device = Device(this, server)
        device.repository.onSignedIn(USER)
        val kept = device.repository.createList("Kept", USER)
        settle()

        server.rejectNextPush = true
        device.repository.renameList(kept.id, "Refused name")
        device.repository.createList("Sent after the refusal", USER)
        settle()

        assertEquals(setOf("Kept", "Sent after the refusal"), device.listNames().toSet())
        assertEquals(setOf("Kept", "Sent after the refusal"), server.names(SyncTable.LISTS).toSet())
        assertEquals(0, device.local.pendingChangeCount(USER))
    }

    @Test
    fun signingOutRemovesAccountListsAndUnsentChangesButNotGuestLists() = runTest {
        val server = FakeServer()
        val device = Device(this, server)
        device.repository.onSignedIn(USER)
        settle()
        // Made after sign-in, so sign-in's adoption of guest lists doesn't
        // take it into the account.
        val guestList = device.repository.createList("Guest list", GUEST_OWNER_ID)
        server.offline = true
        val accountList = device.repository.createList("Account list", USER)
        settle()

        device.repository.onSignedOut()
        server.offline = false
        advanceTimeBy(10.minutes)
        settle()

        assertNull(device.repository.getList(accountList.id))
        assertNotNull(device.repository.getList(guestList.id))
        assertEquals(0, device.local.pendingChangeCount(USER))
        assertEquals(emptyList(), server.pushed)
    }

    @Test
    fun signingInUploadsListsMadeAsAGuestAlongsideTheAccountsOwn() = runTest {
        val server = FakeServer()
        // The account already has a list, made on another device.
        val otherDevice = Device(this, server).also { it.repository.onSignedIn(USER) }
        otherDevice.repository.createList("Made on the tablet", USER)
        settle()

        // On this device, someone uses the app as a guest, offline.
        val phone = Device(this, server)
        val guestList = phone.repository.createList("Made as a guest", GUEST_OWNER_ID)
        val produce = section(guestList, "Produce")
        phone.repository.addItem(produce, item("Apples"))
        val apples = phone.itemsOf(guestList.id).single()
        phone.repository.updateItem(apples.copy(isChecked = true))
        settle()
        assertEquals(emptyList(), server.pushed.filter { "Made as a guest" in it })

        // Then signs in.
        phone.repository.onSignedIn(USER)
        settle()

        assertEquals(emptyList(), phone.listNames(GUEST_OWNER_ID))
        assertEquals(setOf("Made on the tablet", "Made as a guest"), phone.listNames().toSet())
        assertEquals(setOf("Made on the tablet", "Made as a guest"), server.names(SyncTable.LISTS).toSet())
        assertEquals(0, phone.local.pendingChangeCount(USER))

        // And the other device sees it, item and checked state included.
        otherDevice.repository.requestSync()
        settle()
        assertEquals(listOf("Apples" to true), otherDevice.itemsOf(guestList.id).map { it.name to it.isChecked })
    }

    @Test
    fun guestListsMadeOfflineAreUploadedOnceTheServerIsReachable() = runTest {
        val server = FakeServer()
        val phone = Device(this, server)
        val guestList = phone.repository.createList("Made as a guest", GUEST_OWNER_ID)
        phone.repository.addItem(section(guestList, "Produce"), item("Apples"))

        server.offline = true
        phone.repository.onSignedIn(USER)
        settle()
        // Already the account's on the device, waiting to go up.
        assertEquals(listOf("Made as a guest"), phone.listNames())
        assertEquals(3, phone.local.pendingChangeCount(USER))

        server.offline = false
        advanceTimeBy(5.seconds)
        settle()

        assertEquals(listOf("Made as a guest"), server.names(SyncTable.LISTS))
        assertEquals(0, phone.local.pendingChangeCount(USER))
        assertEquals(listOf("Apples"), phone.itemsOf(guestList.id).map { it.name })
    }

    private companion object {
        const val USER = "user-1"
    }
}
