package com.broccolist.checklist.data

/**
 * The server side of list storage. Screens never call this directly — they go
 * through [ListRepository], which keeps the device and the server in step.
 */
interface SupabaseRepository {
    /**
     * Sends one change.
     *
     * @throws RejectedChangeException if the server refuses it for good.
     *   Any other exception means "couldn't reach the server; try again".
     */
    suspend fun push(change: PendingChange)

    /**
     * Every row the signed-in user can see that changed after [since]
     * (everything, when null), including rows that were deleted.
     */
    suspend fun pullChanges(since: String?): RemoteChanges
}
