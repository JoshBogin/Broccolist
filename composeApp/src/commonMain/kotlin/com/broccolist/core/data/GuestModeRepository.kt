package com.broccolist.core.data

import com.broccolist.db.BroccolistDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tracks whether the current session is a guest (no Supabase account).
 *
 * Single-source-of-truth pattern: any consumer that needs to know whether
 * we're in guest mode collects [isGuest]. Mutations go through
 * [enterGuestMode] / [exitGuestMode] so the call sites are easy to find.
 */
interface GuestModeRepository {
    val isGuest: StateFlow<Boolean>
    fun enterGuestMode()
    fun exitGuestMode()
}

/**
 * Keeps the flag in the local database, so a guest who closes the app comes
 * back to their lists rather than to the login screen. Leaving guest mode
 * doesn't delete the guest's lists; they are there again on "Continue as
 * Guest".
 */
internal class PersistedGuestModeRepository(
    private val database: BroccolistDatabase,
) : GuestModeRepository {
    private val settings get() = database.settingsQueries

    // One tiny synchronous read at startup: the first screen depends on it.
    private val _isGuest = MutableStateFlow(settings.get(KEY).executeAsOneOrNull() == ON)
    override val isGuest: StateFlow<Boolean> = _isGuest.asStateFlow()

    override fun enterGuestMode() {
        settings.put(KEY, ON)
        _isGuest.value = true
    }

    override fun exitGuestMode() {
        settings.remove(KEY)
        _isGuest.value = false
    }

    private companion object {
        const val KEY = "guest_mode"
        const val ON = "1"
    }
}
