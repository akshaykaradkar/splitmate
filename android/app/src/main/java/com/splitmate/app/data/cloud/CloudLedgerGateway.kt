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

/** Whether this Google account holds the claim on the user's phone number (needed to receive invites). */
enum class PhoneClaimState { NONE, OWNED, TAKEN }

/**
 * What the Google account remembers about its owner (`users/{uid}`). Empty strings mean "not saved".
 */
data class AccountProfile(val phone10: String, val displayName: String, val avatarSeed: String)

interface CloudLedgerGateway {
    val remoteChanges: SharedFlow<String>
    val status: StateFlow<LiveSyncStatus>

    /** Fires when a new invite for the claimed phone number arrives while the app is open. */
    val inviteChanges: SharedFlow<Unit>
    val phoneClaim: StateFlow<PhoneClaimState>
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

    /**
     * Claims `phoneClaims/{phone10}` for the signed-in user (first account wins; the number is not
     * verified). OWNED also starts listening for invites to that number.
     */
    suspend fun claimPhone(phone10: String): PhoneClaimState

    /** Invites waiting for the claimed number, or null when not claimed / offline / signed out. */
    suspend fun fetchInvites(phone10: String): List<CloudGroupRef>?

    /**
     * Writes `invites/{phone10}/groups/{gid}` once per (group, number, code); later calls are no-ops
     * until [deleteInvite] clears it. Returns false when the write failed.
     */
    suspend fun publishInvite(phone10: String, ref: CloudGroupRef, inviterName: String): Boolean

    /**
     * Deletes an invite. With [onlyIfPublishedHere] the delete is skipped unless this phone wrote it
     * (used for members seen as removed on a passive sync).
     */
    suspend fun deleteInvite(phone10: String, groupId: String, onlyIfPublishedHere: Boolean = false): Boolean

    /**
     * The phone number this Google account last used in the app (saved in `users/{uid}` whenever
     * the number is claimed). "" when none is saved; null when it could not be read (offline,
     * signed out). Lets a new phone that was set up without a number still restore its trips.
     */
    suspend fun fetchAccountPhone(): String? = fetchAccountProfile()?.phone10

    /**
     * rc33: the phone number, name and avatar saved on this Google account. Null when it could not
     * be read (offline, signed out). One read.
     */
    suspend fun fetchAccountProfile(): AccountProfile?

    /**
     * rc33: remembers the user's own name and avatar on the Google account so a new phone can bring
     * them back after sign-in. Repeating the same values costs nothing. False when not saved.
     */
    suspend fun saveAccountProfile(displayName: String, avatarSeed: String): Boolean

    /**
     * Step 5 (background check): one cheap read per trip. Returns, per group id, a number that
     * changes whenever anyone uploads a change to that trip (the server time of its settings
     * record, which is rewritten with every upload). Trips that could not be read are left out;
     * null when signed out or offline.
     */
    suspend fun fetchChangeStamps(groupIds: List<String>): Map<String, Long>?
}
