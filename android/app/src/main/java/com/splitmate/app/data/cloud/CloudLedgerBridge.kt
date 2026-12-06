package com.splitmate.app.data.cloud

import com.splitmate.app.data.CloudGroupLedgerDocument
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure bridge connecting [CloudGroupSyncRepository] with [CloudLedgerGateway]: converts Firestore
 * record maps into a snapshot for merge, diffs post-merge state per record, and guards against
 * short-window repeat pushes of identical content.
 */
class CloudLedgerBridge(
    private val gateway: CloudLedgerGateway,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        private const val REPEAT_GUARD_WINDOW_MS = 60_000L
    }

    data class Snapshot(
        val doc: CloudGroupLedgerDocument?,
        val split: LedgerRecordCodec.Split?
    )

    private val lastPushed = ConcurrentHashMap<String, Pair<String, Long>>()
    private val failedWritesByGroup = ConcurrentHashMap<String, Int>()
    private val _pendingUploadCount = MutableStateFlow(0)
    val pendingUploadCount: StateFlow<Int> = _pendingUploadCount.asStateFlow()

    suspend fun findGroupIdByCode(code6: String): String? = gateway.findGroupIdByCode(code6)

    suspend fun discover(): List<CloudGroupRef>? = gateway.discoverGroups()

    suspend fun join(ref: CloudGroupRef, timeoutMs: Long = 20_000L): Boolean =
        gateway.joinGroup(ref, timeoutMs)

    val inviteChanges get() = gateway.inviteChanges
    val phoneClaim: StateFlow<PhoneClaimState> get() = gateway.phoneClaim

    suspend fun claimPhone(phone10: String): PhoneClaimState = gateway.claimPhone(phone10)

    suspend fun fetchInvites(phone10: String): List<CloudGroupRef>? = gateway.fetchInvites(phone10)

    suspend fun deleteInvite(phone10: String, groupId: String, onlyIfPublishedHere: Boolean = false): Boolean =
        gateway.deleteInvite(phone10, groupId, onlyIfPublishedHere)

    /**
     * Publishes an invite for every phone in [invitePhones] and withdraws the ones in
     * [revokedPhones] ([forceRevokePhones] are deleted even when another phone wrote them).
     */
    suspend fun syncInvites(
        ref: CloudGroupRef,
        inviterName: String,
        invitePhones: Set<String>,
        revokedPhones: Set<String>,
        forceRevokePhones: Set<String> = emptySet()
    ) {
        for (phone in invitePhones) {
            if (phone in revokedPhones) continue
            runCatching { gateway.publishInvite(phone, ref, inviterName) }
        }
        for (phone in revokedPhones) {
            runCatching {
                gateway.deleteInvite(phone, ref.groupId, onlyIfPublishedHere = phone !in forceRevokePhones)
            }
        }
    }

    suspend fun leave(groupId: String): Boolean {
        val ok = gateway.leaveGroup(groupId)
        synchronized(failedWritesByGroup) {
            failedWritesByGroup.remove(groupId)
            _pendingUploadCount.value = failedWritesByGroup.values.sum()
        }
        return ok
    }

    private fun recordFailedWrites(groupId: String, count: Int) {
        synchronized(failedWritesByGroup) {
            if (count <= 0) {
                failedWritesByGroup.remove(groupId)
            } else {
                failedWritesByGroup[groupId] = count
            }
            _pendingUploadCount.value = failedWritesByGroup.values.sum()
        }
    }

    fun snapshot(groupId: String): Snapshot? {
        val records = gateway.confirmedRecords(groupId) ?: return null
        val doc = LedgerRecordCodec.join(groupId, records)
        return Snapshot(doc = doc, split = doc?.let(LedgerRecordCodec::split))
    }

    suspend fun push(
        groupId: String,
        base: Snapshot?,
        merged: CloudGroupLedgerDocument
    ): Boolean? {
        if (base == null) return null
        val mergedSplit = LedgerRecordCodec.split(merged)
        val rawDiff = LedgerRecordCodec.diff(base.split, mergedSplit)
        if (rawDiff.isEmpty()) {
            recordFailedWrites(groupId, 0)
            return true
        }

        val now = nowMs()
        val writes = rawDiff.filter { rec ->
            if (rec.path == LedgerRecordCodec.META_PATH || rec.path == LedgerRecordCodec.REVISIONS_PATH) {
                true
            } else {
                val key = mergedSplit.keys[rec.path] ?: ""
                val prev = lastPushed["$groupId|${rec.path}"]
                !(prev != null && prev.first == key && (now - prev.second) < REPEAT_GUARD_WINDOW_MS)
            }
        }

        val onlyMetaOrRevisions = writes.all {
            it.path == LedgerRecordCodec.META_PATH || it.path == LedgerRecordCodec.REVISIONS_PATH
        }
        val metaUnchanged = base.split?.keys?.get(LedgerRecordCodec.META_PATH) ==
            mergedSplit.keys[LedgerRecordCodec.META_PATH]
        if (writes.isEmpty() || (onlyMetaOrRevisions && metaUnchanged)) {
            recordFailedWrites(groupId, 0)
            return true
        }

        val failed = gateway.writeRecords(groupId, writes)
        val pushedAt = nowMs()
        for (rec in writes) {
            if (rec.path !in failed) {
                val key = mergedSplit.keys[rec.path] ?: ""
                lastPushed["$groupId|${rec.path}"] = key to pushedAt
            }
        }
        recordFailedWrites(groupId, failed.size)
        return failed.isEmpty()
    }
}
