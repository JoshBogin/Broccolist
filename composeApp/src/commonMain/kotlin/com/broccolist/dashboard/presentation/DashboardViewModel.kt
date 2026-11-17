package com.broccolist.dashboard.presentation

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

@OptIn(ExperimentalCoroutinesApi::class)
class DashboardViewModel(
    private val listRepository: ListRepository,
    guestModeRepository: GuestModeRepository,
) : ViewModel() {

    /** The signed-in account, if any; set by [refresh]. */
    private val userId = MutableStateFlow<String?>(null)

    /** Display name extracted from the session's email (or "Guest"). */
    private val _displayName = MutableStateFlow("Guest")

    /** Whose lists to show: the guest's, the account's, or nobody's yet. */
    private val lists = combine(guestModeRepository.isGuest, userId) { isGuest, userId ->
        if (isGuest) GUEST_OWNER_ID else userId
    }.flatMapLatest { ownerId ->
        if (ownerId == null) flowOf(emptyList()) else listRepository.observeLists(ownerId)
    }

    val state = combine(
        guestModeRepository.isGuest,
        lists,
        _displayName,
    ) { isGuest, lists, displayName ->
        DashboardState(
            displayName = displayName,
            isGuest = isGuest,
            personalListCount = lists.size,
            // Phase 4 + 5 will fill these in.
            sharedListCount = 0,
            recentLists = lists
                .sortedByDescending { it.editedAt ?: "" }
                .take(MAX_RECENT_LISTS),
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = DashboardState(),
    )

    /**
     * Point the dashboard at the supplied session (null for a guest) and, for
     * a signed-in user, pull the server's latest into the local store. Call
     * on screen entry. The lists themselves always come from the local store,
     * so they show straight away and without a connection.
     */
    fun refresh(userSession: UserSession?) {
        _displayName.value = userSession?.user?.email?.substringBefore('@')?.replaceFirstChar { it.uppercase() }
            ?: "Guest"
        val id = userSession?.user?.id?.takeIf { it.isNotBlank() }
        userId.value = id
        if (id == null) return
        viewModelScope.launch { listRepository.refreshLists(id) }
    }

    private companion object {
        const val MAX_RECENT_LISTS = 3
    }
}

data class DashboardState(
    val displayName: String = "",
    val isGuest: Boolean = false,
    val personalListCount: Int = 0,
    val sharedListCount: Int = 0,
    val recipeCount: Int = 0,
    val recentLists: List<CheckList> = emptyList(),
)
