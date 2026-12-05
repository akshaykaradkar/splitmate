package com.splitmate.app

import com.splitmate.app.data.cloud.CloudGroupRef
import com.splitmate.app.data.cloud.CloudLedgerGateway
import com.splitmate.app.data.cloud.CloudRecord
import com.splitmate.app.data.cloud.LiveSyncStatus
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * In-memory stand-in for Firestore used by Step 2 unit tests. Enforces the same structural rules
 * as `firebase/firestore.rules` for expenses (monotonic version, non-negative amount) and
 * settlements (positive amount).
 */
class FakeCloudServer {
    private val groups = LinkedHashMap<String, MutableMap<String, CloudRecord>>()
    val failingPaths = mutableSetOf<String>()
    var writeCount: Int = 0
        private set

    fun records(groupId: String): Map<String, CloudRecord> = synchronized(this) {
        groups[groupId]?.toMap().orEmpty()
    }

    fun resetWriteCount() = synchronized(this) {
        writeCount = 0
    }

    fun write(groupId: String, writes: List<CloudRecord>): Set<String> = synchronized(this) {
        val groupMap = groups.getOrPut(groupId) { LinkedHashMap() }
        val failed = LinkedHashSet<String>()
        for (rec in writes) {
            if (rec.path in failingPaths) {
                failed.add(rec.path)
                continue
            }
            val col = rec.path.substringBefore("/", "")
            val valid = when (col) {
                "expenses" -> {
                    val total = (rec.fields["totalAmountCents"] as? Number)?.toLong()
                    val ver = (rec.fields["version"] as? Number)?.toLong()
                    val deleted = rec.fields["deleted"] as? Boolean
                    val payerId = rec.fields["payerId"] as? String
                    val splits = rec.fields["splits"] as? List<*>
                    val prevVer = (groupMap[rec.path]?.fields?.get("version") as? Number)?.toLong()
                    total != null && total >= 0L &&
                        ver != null &&
                        deleted != null &&
                        payerId != null &&
                        splits != null &&
                        (prevVer == null || ver >= prevVer)
                }

                "settlements" -> {
                    val amt = (rec.fields["amountCents"] as? Number)?.toLong()
                    val deleted = rec.fields["deleted"] as? Boolean
                    amt != null && amt > 0L && deleted != null
                }

                else -> true
            }
            if (!valid) {
                failed.add(rec.path)
                continue
            }
            groupMap[rec.path] = rec
            writeCount++
        }
        failed
    }
}

class FakeCloudLedgerGateway(
    val server: FakeCloudServer
) : CloudLedgerGateway {

    var online: Boolean = true
    val setGroupsCalls = mutableListOf<Pair<String?, List<CloudGroupRef>>>()

    private val _remoteChanges = MutableSharedFlow<String>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val remoteChanges: SharedFlow<String> = _remoteChanges.asSharedFlow()

    private val _status = MutableStateFlow<LiveSyncStatus>(LiveSyncStatus.SignedOut)
    override val status: StateFlow<LiveSyncStatus> = _status.asStateFlow()

    fun emitRemoteChange(groupId: String) {
        _remoteChanges.tryEmit(groupId)
    }

    fun emitStatus(status: LiveSyncStatus) {
        _status.value = status
    }

    override fun setGroups(uid: String?, groups: List<CloudGroupRef>) {
        setGroupsCalls.add(uid to groups)
    }

    override fun confirmedRecords(groupId: String): Map<String, CloudRecord>? {
        if (!online) return null
        return server.records(groupId)
    }

    override suspend fun writeRecords(groupId: String, writes: List<CloudRecord>): Set<String> {
        if (!online) return writes.mapTo(LinkedHashSet()) { it.path }
        return server.write(groupId, writes)
    }
}
