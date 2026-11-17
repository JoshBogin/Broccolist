package com.broccolist.personallists.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.broccolist.checklist.data.ListRepository
import com.broccolist.checklist.domain.CheckList
import com.broccolist.checklist.domain.GUEST_OWNER_ID
import com.broccolist.core.data.GuestModeRepository
import io.github.jan.supabase.auth.user.UserSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * ViewModel backing the Personal Lists index. Guests and signed-in users take
 * the same path through [ListRepository]; the only difference is whose lists
 * are shown.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PersonalListsViewModel(
    private val listRepository: ListRepository,
    private val guestModeRepository: GuestModeRepository,
) : ViewModel() {

    /** The signed-in account, if any; set by [refresh]. */
    private val userId = MutableStateFlow<String?>(null)

    /** Whose lists these are: the guest's, the account's, or nobody's yet. */
    private val ownerId = combine(guestModeRepository.isGuest, userId) { isGuest, userId ->
        if (isGuest) GUEST_OWNER_ID else userId
    }.stateIn(viewModelScope, SharingStarted.Eagerly, initialOwnerId())

    val state = combine(
        guestModeRepository.isGuest,
        ownerId.flatMapLatest { ownerId ->
            if (ownerId == null) flowOf(emptyList()) else listRepository.observeLists(ownerId)
        },
    ) { isGuest, lists ->
        PersonalListsState(isGuest = isGuest, lists = lists)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = PersonalListsState(),
    )

    private fun initialOwnerId(): String? =
        if (guestModeRepository.isGuest.value) GUEST_OWNER_ID else null

    /**
     * Point the screen at the supplied session (null for a guest) and, for a
     * signed-in user, pull the server's latest into the local store.
     */
    fun refresh(userSession: UserSession?) {
        val id = userSession?.user?.id?.takeIf { it.isNotBlank() }
        userId.value = id
        if (id == null) return
        viewModelScope.launch { listRepository.refreshLists(id) }
    }

    fun createList(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val owner = ownerId.value ?: return
        viewModelScope.launch { listRepository.createList(trimmed, owner) }
    }

    fun renameList(listId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch { listRepository.renameList(listId, trimmed) }
    }

    fun deleteList(listId: String) {
        viewModelScope.launch { listRepository.deleteList(listId) }
    }
}

data class PersonalListsState(
    val isGuest: Boolean = false,
    val lists: List<CheckList> = emptyList(),
)
