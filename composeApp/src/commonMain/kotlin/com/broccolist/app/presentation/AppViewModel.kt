package com.broccolist.app.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.broccolist.checklist.data.ListRepository
import com.broccolist.core.data.AuthApi
import com.broccolist.core.data.GuestModeRepository
import com.broccolist.core.data.SessionLoader
import io.github.jan.supabase.auth.status.SessionStatus
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class AppViewModel(
    private val authApi: AuthApi,
    private val guestModeRepository: GuestModeRepository,
    private val sessionLoader: SessionLoader,
    private val listRepository: ListRepository,
) : ViewModel() {
    init {
        // Load the saved session (idempotent — on Android the process
        // lifecycle observer also calls this; SessionLoader dedupes).
        sessionLoader.start()

        // If a guest later signs in (email/password, Google, or via email
        // verification deep link), drop the guest flag; `onSignedIn` then
        // moves the guest's lists into the account and uploads them.
        //
        // The same stream tells the list store whose data to sync: signing
        // in starts syncing for that account (and removes anything a
        // previous account left behind); signing out stops it and removes
        // the account's data from the device.
        viewModelScope.launch {
            authApi.sessionStatus().collect { status ->
                when (status) {
                    is SessionStatus.Authenticated -> {
                        if (guestModeRepository.isGuest.value) guestModeRepository.exitGuestMode()
                        status.session.user?.id?.let { listRepository.onSignedIn(it) }
                    }
                    is SessionStatus.NotAuthenticated ->
                        if (status.isSignOut) listRepository.onSignedOut()
                    else -> Unit
                }
            }
        }
    }

    /**
     * Combined auth state: Supabase session takes precedence (a real session
     * always wins), then guest mode, then the various unauthenticated /
     * initializing states from Supabase.
     */
    val authState = combine(
        authApi.sessionStatus(),
        guestModeRepository.isGuest,
        sessionLoader.initialLoadComplete,
    ) { sessionStatus, isGuest, initialLoadComplete ->
        when (sessionStatus) {
            is SessionStatus.Authenticated -> AppAuthState.Authenticated(sessionStatus.session)
            is SessionStatus.RefreshFailure -> AppAuthState.RefreshFailure
            is SessionStatus.Initializing -> AppAuthState.Initializing
            // With autoLoadFromStorage off, supabase-kt reports
            // NotAuthenticated before SessionLoader has even read storage.
            // Hold on the spinner until that first load finishes so a
            // signed-in user isn't bounced to Login mid-refresh.
            is SessionStatus.NotAuthenticated -> when {
                isGuest -> AppAuthState.Guest
                !initialLoadComplete -> AppAuthState.Initializing
                else -> AppAuthState.NotAuthenticated
            }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = AppAuthState.Initializing,
    )

    /**
     * The app came to the foreground: catch up on anything that changed on
     * the server (or is still waiting to be sent) while it was away.
     */
    fun onAppForeground() {
        listRepository.requestSync()
    }

    /** Called from the sign-out path to drop guest state alongside Supabase. */
    fun exitGuestMode() {
        guestModeRepository.exitGuestMode()
    }

    /**
     * Backs the "Try again" action on [SessionRefreshFailureScreen].
     * Re-loads the saved session from storage and refreshes it (cancelling
     * any attempt parked in supabase-kt's 10s network-retry delay). On
     * success `sessionStatus` flips to `Authenticated` and
     * `AuthenticatedContent` swaps screens automatically; on another network
     * failure we stay here; if Supabase rejects the refresh token the session
     * is cleared and the user lands on Login.
     */
    fun retrySession() {
        sessionLoader.retry()
    }

    /**
     * Backs the "Sign in again" action on [SessionRefreshFailureScreen].
     * Signs out (drops the bad refresh token) and clears guest state so
     * the next launch lands cleanly on Login.
     */
    fun signOutAndExit() {
        guestModeRepository.exitGuestMode()
        viewModelScope.launch {
            sessionLoader.cancel()
            runCatching { authApi.signOut() }
                .onFailure { it.printStackTrace() }
        }
    }
}
