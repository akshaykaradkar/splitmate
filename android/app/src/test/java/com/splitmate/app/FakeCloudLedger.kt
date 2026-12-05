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
 * In-memory stand-in for Firestore used by Step 2 & Step 4 unit tests. Enforces the same
 * structural rules as `firebase/firestore.rules` for expenses (monotonic version, non-negative
 * amount), settlements (positive amount), group membership/closure, and joinCodes.
 */
class FakeCloudServer {
    data class FakeGroupDoc(
        val groupId: String,
        val name: String,
        val currencyCode: String = "INR",
        val joinCode6: String,
        val memberUids: MutableList<String>,
        val organizerUids: MutableList<String>,
        val closed: Boolean = false
    )

    private val groups = LinkedHashMap<String, MutableMap<String, CloudRecord>>()
    private val groupDocs = LinkedHashMap<String, FakeGroupDoc>()
    private val joinCodes = LinkedHashMap<String, String>()
    val failingPaths = mutableSetOf<String>()
    var writeCount: Int = 0
        private set

    fun seedGroupDoc(
        groupId: String,
        name: String = "Trip",
        currencyCode: String = "INR",
        joinCode6: String,
        memberUids: List<String>,
        organizerUids: List<String> = memberUids.take(1),
        closed: Boolean = false,
        publishJoinCode: Boolean = true
    ) = synchronized(this) {
        groupDocs[groupId] = FakeGroupDoc(
            groupId = groupId,
            name = name,
            currencyCode = currencyCode,
            joinCode6 = joinCode6.uppercase(),
            memberUids = memberUids.toMutableList(),
            organizerUids = organizerUids.toMutableList(),
            closed = closed
        )
        if (publishJoinCode && joinCode6.length == 6) {
            joinCodes[joinCode6.uppercase()] = groupId
        }
    }

    fun seedJoinCode(code6: String, groupId: String) = synchronized(this) {
        joinCodes[code6.trim().uppercase()] = groupId
    }

    fun groupDoc(groupId: String): FakeGroupDoc? = synchronized(this) {
        groupDocs[groupId]?.let {
            it.copy(
                memberUids = it.memberUids.toMutableList(),
                organizerUids = it.organizerUids.toMutableList()
            )
        }
    }

    fun findGroupIdByCode(code6: String): String? = synchronized(this) {
        joinCodes[code6.trim().uppercase()]
    }

    fun discoverFor(uid: String): List<CloudGroupRef> = synchronized(this) {
        groupDocs.values
            .filter { doc -> uid in doc.memberUids && !doc.closed }
            .map { doc ->
                CloudGroupRef(
                    groupId = doc.groupId,
                    joinCode6 = doc.joinCode6,
                    name = doc.name,
                    currencyCode = doc.currencyCode
                )
            }
    }

    fun joinGroupDoc(uid: String, ref: CloudGroupRef, allowCreate: Boolean = false): Boolean = synchronized(this) {
        val code = ref.joinCode6.trim().uppercase()
        val existing = groupDocs[ref.groupId]
        if (existing != null) {
            if (uid in existing.memberUids) return@synchronized true
            if (code == existing.joinCode6) {
                existing.memberUids.add(uid)
                return@synchronized true
            }
            return@synchronized false
        }
        if (!allowCreate) return@synchronized false
        groupDocs[ref.groupId] = FakeGroupDoc(
            groupId = ref.groupId,
            name = ref.name,
            currencyCode = ref.currencyCode,
            joinCode6 = code,
            memberUids = mutableListOf(uid),
            organizerUids = mutableListOf(uid)
        )
        if (code.length == 6) {
            joinCodes[code] = ref.groupId
        }
        true
    }

    fun leaveGroupDoc(uid: String, groupId: String): Boolean = synchronized(this) {
        val doc = groupDocs[groupId] ?: return@synchronized true
        if (uid !in doc.memberUids) return@synchronized true
        val remaining = doc.memberUids.filter { it != uid }.toMutableList()
        if (remaining.isEmpty()) {
            groupDocs[groupId] = doc.copy(closed = true)
            return@synchronized true
        }
        val nextOrgs = doc.organizerUids.filter { it != uid }.ifEmpty { remaining }.toMutableList()
        groupDocs[groupId] = doc.copy(memberUids = remaining, organizerUids = nextOrgs)
        true
    }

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
    val server: FakeCloudServer,
    var uid: String? = null
) : CloudLedgerGateway {

    var online: Boolean = true
    var joinOnlyAllowCreateForNegativeTest: Boolean = false
    val setGroupsCalls = mutableListOf<Pair<String?, List<CloudGroupRef>>>()
    val pendingLeaveGroupIds = LinkedHashSet<String>()
    val leaveGroupCalls = mutableListOf<String>()
    val joinGroupCalls = mutableListOf<CloudGroupRef>()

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
        this.uid = uid
        if (uid != null && online && pendingLeaveGroupIds.isNotEmpty()) {
            for (gid in pendingLeaveGroupIds.toList()) {
                if (server.leaveGroupDoc(uid, gid)) {
                    pendingLeaveGroupIds.remove(gid)
                }
            }
        }
    }

    override fun confirmedRecords(groupId: String): Map<String, CloudRecord>? {
        if (!online) return null
        return server.records(groupId)
    }

    override suspend fun writeRecords(groupId: String, writes: List<CloudRecord>): Set<String> {
        if (!online) return writes.mapTo(LinkedHashSet()) { it.path }
        return server.write(groupId, writes)
    }

    override suspend fun findGroupIdByCode(code6: String): String? {
        if (!online || uid == null) return null
        return server.findGroupIdByCode(code6)
    }

    override suspend fun discoverGroups(): List<CloudGroupRef>? {
        val currentUid = uid ?: return null
        if (!online) return null
        return server.discoverFor(currentUid).filter { it.groupId !in pendingLeaveGroupIds }
    }

    override suspend fun joinGroup(ref: CloudGroupRef, timeoutMs: Long): Boolean {
        joinGroupCalls.add(ref)
        val currentUid = uid ?: return false
        if (!online) return false
        pendingLeaveGroupIds.remove(ref.groupId)
        return server.joinGroupDoc(currentUid, ref, allowCreate = joinOnlyAllowCreateForNegativeTest)
    }

    override suspend fun leaveGroup(groupId: String): Boolean {
        leaveGroupCalls.add(groupId)
        val currentUid = uid ?: return false
        pendingLeaveGroupIds.add(groupId)
        if (!online) return false
        val ok = server.leaveGroupDoc(currentUid, groupId)
        if (ok) pendingLeaveGroupIds.remove(groupId)
        return ok
    }
}
