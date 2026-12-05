package com.splitmate.app.data.cloud

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

data class CloudRecord(val path: String, val fields: Map<String, Any?>)

data class CloudGroupRef(
    val groupId: String,
    val joinCode6: String,
    val name: String,
    val currencyCode: String
)

sealed interface LiveSyncStatus {
    data object SignedOut : LiveSyncStatus
    data class Active(val readyGroups: Int, val totalGroups: Int) : LiveSyncStatus
}

interface CloudLedgerGateway {
    val remoteChanges: SharedFlow<String>
    val status: StateFlow<LiveSyncStatus>
    fun setGroups(uid: String?, groups: List<CloudGroupRef>)

    /** Server-confirmed records of the group, or null when not attached / not confirmed (offline). */
    fun confirmedRecords(groupId: String): Map<String, CloudRecord>?

    /** Writes (full overwrite per record). Returns the paths that FAILED (empty = all accepted). */
    suspend fun writeRecords(groupId: String, writes: List<CloudRecord>): Set<String>

    /** Looks up a groupId in `joinCodes/{code6}`. Null when missing, offline, or signed out. */
    suspend fun findGroupIdByCode(code6: String): String?

    /** Discovers active (non-closed, non-pending-leave) groups for the signed-in user. Null on error or signed out. */
    suspend fun discoverGroups(): List<CloudGroupRef>?

    /** Attaches in join-only mode and waits until confirmed server records arrive. */
    suspend fun joinGroup(ref: CloudGroupRef, timeoutMs: Long = 20_000L): Boolean

    /** Removes the signed-in user from `groups/{groupId}` (or closes a solo group). Persists retry state if offline. */
    suspend fun leaveGroup(groupId: String): Boolean
}
