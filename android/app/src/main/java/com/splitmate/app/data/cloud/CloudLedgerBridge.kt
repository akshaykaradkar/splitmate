package com.splitmate.app.data.cloud

import com.splitmate.app.data.CloudGroupLedgerDocument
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
        if (rawDiff.isEmpty()) return true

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
        return failed.isEmpty()
    }
}
