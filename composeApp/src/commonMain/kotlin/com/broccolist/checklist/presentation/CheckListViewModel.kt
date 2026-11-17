package com.broccolist.checklist.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.broccolist.checklist.data.ListRepository
import com.broccolist.checklist.domain.CheckList
import com.broccolist.checklist.domain.Section
import com.broccolist.checklist.domain.SectionItem
import com.broccolist.checklist.domain.withItemMoved
import com.broccolist.checklist.domain.withSectionMoved
import com.broccolist.core.data.GuestModeRepository
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.auth
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Backs the single-list screen. The list on screen is whatever the local
 * store holds ([ListRepository.observeList]); every edit is written there and
 * comes back through that flow. Guests and signed-in users take the same
 * path — the repository decides whether a change also goes to the server.
 */
class CheckListViewModel(
    private val supabaseClient: SupabaseClient,
    private val listRepository: ListRepository,
    private val guestModeRepository: GuestModeRepository,
) : ViewModel() {
    private val _checkLists = MutableStateFlow<CheckList?>(null)
    val checkLists = _checkLists.asStateFlow()

    /** The id of the list currently bound to this ViewModel. */
    private var listId: String? = null
    private var observeJob: Job? = null

    /** True when the current data set is local-only (guest mode). */
    private val isGuest: Boolean get() = guestModeRepository.isGuest.value

    /**
     * True from the first move of a drag until its result is saved. The
     * dragged order exists only in [_checkLists] during that time, so updates
     * from the store are held back rather than snapping rows to where they
     * were.
     */
    private var reordering = false

    /**
     * Show list [listId]: follow the local copy and, for a signed-in user,
     * pull the server's latest into it. Called on screen entry from
     * [CheckListScreenRoute].
     */
    fun loadList(listId: String) {
        if (this.listId != listId) {
            this.listId = listId
            observeJob?.cancel()
            observeJob = viewModelScope.launch {
                listRepository.observeList(listId).collect { list ->
                    if (!reordering) _checkLists.value = list
                }
            }
        }
        if (!isGuest) {
            viewModelScope.launch { listRepository.refreshList(listId) }
        }
    }

    /** Adds a section to the end of the list (a no-op if it's already there). */
    fun addSection(section: Section) {
        val listId = listId ?: return
        viewModelScope.launch { listRepository.addSection(section.copy(listId = listId)) }
    }

    fun removeSection(section: Section) {
        updateSections { sections -> sections.filter { it.id != section.id } }
        viewModelScope.launch { listRepository.removeSection(section.id) }
    }

    /** Renames a section. */
    fun updateSection(section: Section) {
        updateSections { sections ->
            sections.map { if (it.id == section.id) it.copy(section = section.section) else it }
        }
        viewModelScope.launch { listRepository.renameSection(section) }
    }

    /** Adds an item to a section. If the section does not exist, it is created. */
    fun addItemToSection(section: Section, item: SectionItem) {
        val listId = listId ?: return
        viewModelScope.launch { listRepository.addItem(section.copy(listId = listId), item) }
    }

    fun removeItemFromSection(section: Section, item: SectionItem) {
        updateItems { items -> items.filter { it.id != item.id } }
        viewModelScope.launch { listRepository.removeItem(item.id) }
    }

    /** Saves an item's name and checked state. */
    fun updateItem(item: SectionItem) {
        updateItems { items ->
            items.map { if (it.id == item.id) it.copy(name = item.name, isChecked = item.isChecked) else it }
        }
        viewModelScope.launch { listRepository.updateItem(item) }
    }

    /*
     * Edits to rows already on screen are applied here straight away, ahead of
     * the store echoing them back, so a checkbox or a swipe never waits on a
     * database round trip.
     */
    private fun updateSections(transform: (List<Section>) -> List<Section>) {
        _checkLists.update { it?.copy(sections = transform(it.sections)) }
    }

    private fun updateItems(transform: (List<SectionItem>) -> List<SectionItem>) {
        updateSections { sections ->
            sections.map { it.copy(items = transform(it.items.orEmpty())) }
        }
    }

    /**
     * Sections as they were when the current drag started. Moves only touch
     * local state while the row is in the air; [commitReorder] diffs against
     * this to work out what to persist.
     */
    private var reorderSnapshot: List<Section>? = null

    /** Move an item to [toIndex] of section [toSectionId]; local only until [commitReorder]. */
    fun moveItem(itemId: String, toSectionId: String, toIndex: Int) {
        reorder { it.withItemMoved(itemId, toSectionId, toIndex) }
    }

    /** Move a section to [toIndex] of the list; local only until [commitReorder]. */
    fun moveSection(sectionId: String, toIndex: Int) {
        reorder { it.withSectionMoved(sectionId, toIndex) }
    }

    private fun reorder(transform: (List<Section>) -> List<Section>) {
        val current = _checkLists.value?.sections ?: return
        if (reorderSnapshot == null) {
            reorderSnapshot = current
            reordering = true
        }
        _checkLists.update { it?.copy(sections = transform(current)) }
    }

    /**
     * Persist the outcome of a drag. Normally that is one row (the one that
     * was dropped); a renumbered section or list writes every row in it.
     */
    fun commitReorder() {
        val before = reorderSnapshot ?: return
        reorderSnapshot = null
        val listId = listId
        val after = _checkLists.value?.sections
        if (listId == null || after == null) {
            reordering = false
            return
        }

        val oldSectionPositions = before.associate { it.id to it.position }
        val movedSections = after.filter { section ->
            val old = oldSectionPositions[section.id]
            old != null && old != section.position
        }
        val oldItems = before.flatMap { it.items.orEmpty() }.associateBy { it.id }
        val movedItems = after.flatMap { it.items.orEmpty() }.filter { item ->
            val old = oldItems[item.id]
            old != null && (old.sectionId != item.sectionId || old.position != item.position)
        }

        viewModelScope.launch {
            if (movedSections.isNotEmpty() || movedItems.isNotEmpty()) {
                listRepository.applyMoves(listId, movedSections, movedItems)
            }
            // Catch up on anything held back during the drag. A new drag may
            // have started while this one was saving; leave that one alone.
            if (reorderSnapshot == null) {
                _checkLists.value = listRepository.getList(listId)
                reordering = false
            }
        }
    }

    fun signOut() {
        // A guest's lists stay on the device; "Continue as Guest" brings
        // them back. An account's local copy is removed by AppViewModel once
        // Supabase reports the sign-out.
        if (isGuest) {
            guestModeRepository.exitGuestMode()
            return
        }
        try {
            viewModelScope.launch {
                supabaseClient.auth.signOut()
            }
            println("Signed out")
        } catch (e: Exception) {
            println("Error during sign out: $e")
        }
    }
}
