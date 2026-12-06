package com.splitmate.app.notify

import android.content.Context
import com.splitmate.app.data.CloudGroupSyncRepository
import com.splitmate.app.data.GroupLedgerExtrasStore
import com.splitmate.app.data.PhoneIdentityValidator
import com.splitmate.app.data.SplitMateDao
import com.splitmate.app.data.cloud.CloudGroupRef
import com.splitmate.app.data.cloud.CloudLedgerBridge
import com.splitmate.app.data.cloud.CloudLedgerGateway
import com.splitmate.app.data.cloud.LiveSyncStatus
import com.splitmate.app.data.cloud.PhoneClaimState

/**
 * Step 5: one background check. Runs about every 15 minutes while the app is closed.
 *
 * 1. Reads one small record per active trip to see whether anyone uploaded a change.
 * 2. Syncs only the trips that changed (and picks up phone-number invites).
 * 3. Compares what is on the phone with what the person has already seen, and returns the
 *    notifications to show. Then everything counts as seen.
 *
 * While the app is on screen nothing is announced: whatever is on the phone counts as seen.
 */
class TripUpdateChecker(
    private val context: Context,
    private val dao: SplitMateDao,
    private val store: TripNotificationStore,
    /** Signed-in Google uid, or null. Without it only what is already on the phone is compared. */
    private val uid: String?,
    private val gateway: CloudLedgerGateway?,
    private val isAppOnScreen: () -> Boolean,
    /** False when this process exists only for the background check (no screen was ever opened). */
    private val hasLiveUi: () -> Boolean
) {

    suspend fun run(): List<TripNotification> {
        CloudGroupSyncRepository.init(context)
        GroupLedgerExtrasStore.init(context)

        if (isAppOnScreen() || !store.enabled) {
            store.saveSeen(TripChangeDetector.seenStateOf(snapshotTrips()))
            return emptyList()
        }

        val profile = dao.getUserProfile()
        val myPhone = PhoneIdentityValidator.normalizeIndianPhone10(profile?.userPhone.orEmpty())
        val myName = profile?.name?.ifBlank { null } ?: "You"

        val signedInUid = uid
        val cloud = gateway
        if (signedInUid != null && cloud != null && profile != null) {
            runCatching { syncChangedTrips(signedInUid, cloud, myPhone, myName) }
        }

        val trips = snapshotTrips()
        val notifications = TripChangeDetector.detect(trips, store.seen(), myPhone)
        store.saveSeen(TripChangeDetector.seenStateOf(trips))
        return notifications
    }

    private suspend fun syncChangedTrips(uid: String, gateway: CloudLedgerGateway, myPhone: String, myName: String) {
        // A process started only for this check has no signed-in gateway yet.
        val attachedHere = gateway.status.value is LiveSyncStatus.SignedOut
        if (attachedHere) gateway.setGroups(uid, emptyList())
        val bridge = CloudGroupSyncRepository.cloudLedger
            ?: CloudLedgerBridge(gateway).also { CloudGroupSyncRepository.cloudLedger = it }
        try {
            val activeGroups = dao.getAllGroups().filter { g ->
                !g.isDemoSeed && GroupLedgerExtrasStore.tripLifecycle(g.groupId)?.isEnded != true
            }
            val stamps = bridge.fetchChangeStamps(activeGroups.map { it.groupId }).orEmpty()
            for (group in activeGroups) {
                val stamp = stamps[group.groupId] ?: continue
                if (stamp == store.changeStamp(group.groupId)) continue
                val code = CloudGroupSyncRepository.loadLocalTombstones(context, group.groupId).joinCode6
                    .ifBlank { CloudGroupSyncRepository.deriveGroupJoinCode6(group.groupId) }
                val ready = runCatching {
                    bridge.join(CloudGroupRef(group.groupId, code, group.name, group.currencyCode))
                }.getOrDefault(false)
                if (!ready) continue
                val synced = runCatching {
                    CloudGroupSyncRepository.syncGroupWithCloud(
                        context = context,
                        dao = dao,
                        groupId = group.groupId,
                        localUserPhone10 = myPhone,
                        localUserName = myName,
                        isLocalMutation = false
                    )
                }.isSuccess
                // Only remember the stamp once the trip was really synced, so a failure is retried.
                if (synced) store.setChangeStamp(group.groupId, stamp)
            }

            // Phone-number invites: one more read. A waiting invite runs the normal restore.
            if (myPhone.length == 10) {
                val claim = runCatching { bridge.claimPhone(myPhone) }.getOrDefault(PhoneClaimState.NONE)
                if (claim == PhoneClaimState.OWNED) {
                    val localIds = dao.getAllGroups().mapTo(HashSet()) { it.groupId }
                    val waiting = runCatching { bridge.fetchInvites(myPhone) }.getOrNull().orEmpty()
                        .any { it.groupId !in localIds && !CloudGroupSyncRepository.isPhoneRemovedFromGroup(context, it.groupId, myPhone) }
                    if (waiting) {
                        runCatching {
                            CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(
                                context = context,
                                dao = dao,
                                phone10 = myPhone,
                                forceCloudDiscovery = true
                            )
                        }
                    }
                }
            }
        } finally {
            // Do not leave live listeners running in a process that has no screen.
            if (attachedHere && !hasLiveUi()) {
                runCatching { gateway.setGroups(null, emptyList()) }
            }
        }
    }

    private suspend fun snapshotTrips(): List<TripSnapshot> =
        dao.getAllGroups().filter { !it.isDemoSeed }.map { g ->
            val lifecycle = GroupLedgerExtrasStore.tripLifecycle(g.groupId)
            TripSnapshot(
                group = g,
                members = dao.getMembersForGroup(g.groupId),
                expenses = dao.getExpensesForGroup(g.groupId),
                splits = dao.getSplitsForGroup(g.groupId),
                settlements = dao.getSettlementsForGroup(g.groupId),
                ended = lifecycle?.isEnded == true,
                endedByPhone = lifecycle?.endedByPhone.orEmpty()
            )
        }

    companion object {
        /** Called when the app leaves the screen: whatever is on the phone now has been seen. */
        suspend fun markAllSeen(context: Context, dao: SplitMateDao, store: TripNotificationStore) {
            val checker = TripUpdateChecker(context, dao, store, uid = null, gateway = null, isAppOnScreen = { true }, hasLiveUi = { true })
            checker.run()
        }
    }
}
