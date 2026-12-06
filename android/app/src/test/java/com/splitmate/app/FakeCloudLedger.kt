package com.splitmate.app

import com.splitmate.app.data.cloud.CloudGroupRef
import com.splitmate.app.data.cloud.CloudLedgerGateway
import com.splitmate.app.data.cloud.CloudRecord
import com.splitmate.app.data.cloud.LiveSyncStatus
import com.splitmate.app.data.cloud.PhoneClaimState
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
        val closed: Boolean = false,
        val leftUids: MutableSet<String> = LinkedHashSet()
    )

    private val groups = LinkedHashMap<String, MutableMap<String, CloudRecord>>()
    private val groupDocs = LinkedHashMap<String, FakeGroupDoc>()
    private val joinCodes = LinkedHashMap<String, String>()
    private val phoneClaims = LinkedHashMap<String, String>()
    private val accountPhones = LinkedHashMap<String, String>()

    /** Mirrors `users/{uid}.phone10`. */
    fun setAccountPhone(uid: String, phone10: String) = synchronized(this) { accountPhones[uid] = phone10 }

    fun accountPhone(uid: String): String = synchronized(this) { accountPhones[uid].orEmpty() }

    /** Mirrors `users/{uid}.displayName` / `.avatarSeed`. */
    private val accountNames = LinkedHashMap<String, Pair<String, String>>()
    var accountProfileWriteCount: Int = 0
        private set

    fun setAccountName(uid: String, displayName: String, avatarSeed: String) = synchronized(this) {
        accountNames[uid] = displayName to avatarSeed
        accountProfileWriteCount++
    }

    fun accountName(uid: String): Pair<String, String>? = synchronized(this) { accountNames[uid] }
    private val invites = LinkedHashMap<String, LinkedHashMap<String, CloudGroupRef>>()
    var inviteWriteCount: Int = 0
        private set

    /** Mirrors `phoneClaims/{phone}`: first account wins. Returns the owning uid after the call. */
    fun claimPhone(uid: String, phone10: String): String = synchronized(this) {
        phoneClaims.getOrPut(phone10) { uid }
    }

    fun phoneOwner(phone10: String): String? = synchronized(this) { phoneClaims[phone10] }

    /** Mirrors the invites create rule: only a member may write, and only with the trip's real code. */
    fun publishInvite(uid: String, phone10: String, ref: CloudGroupRef): Boolean = synchronized(this) {
        val doc = groupDocs[ref.groupId] ?: return@synchronized false
        if (uid !in doc.memberUids || ref.joinCode6.uppercase() != doc.joinCode6) return@synchronized false
        invites.getOrPut(phone10) { LinkedHashMap() }[ref.groupId] = ref
        inviteWriteCount++
        true
    }

    /** Mirrors the invites read rule: only the account that claimed the number may list them. */
    fun invitesFor(uid: String, phone10: String): List<CloudGroupRef>? = synchronized(this) {
        if (phoneClaims[phone10] != uid) return@synchronized null
        invites[phone10]?.values?.toList().orEmpty()
    }

    fun inviteExists(phone10: String, groupId: String): Boolean = synchronized(this) {
        invites[phone10]?.containsKey(groupId) == true
    }

    /** Mirrors the invites delete rule: a member of the trip or the claimant of the number. */
    fun deleteInvite(uid: String, phone10: String, groupId: String): Boolean = synchronized(this) {
        val isMember = groupDocs[groupId]?.memberUids?.contains(uid) == true
        if (!isMember && phoneClaims[phone10] != uid) return@synchronized false
        invites[phone10]?.remove(groupId)
        true
    }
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
                organizerUids = it.organizerUids.toMutableList(),
                leftUids = LinkedHashSet(it.leftUids)
            )
        }
    }

    fun findGroupIdByCode(code6: String): String? = synchronized(this) {
        joinCodes[code6.trim().uppercase()]
    }

    fun discoverFor(uid: String): List<CloudGroupRef> = synchronized(this) {
        groupDocs.values
            .filter { doc ->
                uid in doc.memberUids &&
                    uid !in doc.leftUids &&
                    !(doc.closed && doc.memberUids.size <= 1)
            }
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
            if (uid in existing.memberUids) {
                existing.leftUids.remove(uid)
                return@synchronized true
            }
            if (code == existing.joinCode6) {
                existing.memberUids.add(uid)
                existing.leftUids.remove(uid)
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
            doc.leftUids.add(uid)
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

    private val changeStamps = LinkedHashMap<String, Long>()

    /** Mirrors the server time of `extras/meta`: moves on every upload to the trip. */
    fun changeStamp(groupId: String): Long? = synchronized(this) { changeStamps[groupId] }

    fun isMember(uid: String, groupId: String): Boolean = synchronized(this) {
        groupDocs[groupId]?.memberUids?.contains(uid) == true
    }

    fun write(groupId: String, writes: List<CloudRecord>): Set<String> = synchronized(this) {
        if (writes.isNotEmpty()) changeStamps[groupId] = (changeStamps[groupId] ?: 0L) + 1L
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

    private val _inviteChanges = MutableSharedFlow<Unit>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val inviteChanges: SharedFlow<Unit> = _inviteChanges.asSharedFlow()

    private val _phoneClaim = MutableStateFlow(PhoneClaimState.NONE)
    override val phoneClaim: StateFlow<PhoneClaimState> = _phoneClaim.asStateFlow()

    private var claimedPhone: String = ""
    private val publishedInviteKeys = HashSet<String>()

    fun emitInviteChange() {
        _inviteChanges.tryEmit(Unit)
    }

    override suspend fun claimPhone(phone10: String): PhoneClaimState {
        val currentUid = uid ?: return PhoneClaimState.NONE
        if (!online) return PhoneClaimState.NONE
        val state = if (server.claimPhone(currentUid, phone10) == currentUid) {
            PhoneClaimState.OWNED
        } else {
            PhoneClaimState.TAKEN
        }
        claimedPhone = phone10
        _phoneClaim.value = state
        server.setAccountPhone(currentUid, phone10)
        return state
    }

    var changeStampReads: Int = 0

    override suspend fun fetchChangeStamps(groupIds: List<String>): Map<String, Long>? {
        val currentUid = uid ?: return null
        if (!online) return null
        val out = LinkedHashMap<String, Long>()
        for (gid in groupIds) {
            changeStampReads++
            if (!server.isMember(currentUid, gid)) continue
            server.changeStamp(gid)?.let { out[gid] = it }
        }
        return out
    }

    var accountProfileReads: Int = 0

    override suspend fun fetchAccountProfile(): com.splitmate.app.data.cloud.AccountProfile? {
        val currentUid = uid ?: return null
        if (!online) return null
        accountProfileReads++
        val saved = server.accountName(currentUid)
        return com.splitmate.app.data.cloud.AccountProfile(
            phone10 = server.accountPhone(currentUid),
            displayName = saved?.first.orEmpty(),
            avatarSeed = saved?.second.orEmpty()
        )
    }

    override suspend fun saveAccountProfile(displayName: String, avatarSeed: String): Boolean {
        val currentUid = uid ?: return false
        if (!online || displayName.isBlank()) return false
        if (server.accountName(currentUid) == (displayName to avatarSeed)) return true
        server.setAccountName(currentUid, displayName, avatarSeed)
        return true
    }

    override suspend fun fetchInvites(phone10: String): List<CloudGroupRef>? {
        val currentUid = uid ?: return null
        if (!online || claimedPhone != phone10 || _phoneClaim.value != PhoneClaimState.OWNED) return null
        return server.invitesFor(currentUid, phone10)?.filter { it.groupId !in pendingLeaveGroupIds }
    }

    override suspend fun publishInvite(phone10: String, ref: CloudGroupRef, inviterName: String): Boolean {
        val currentUid = uid ?: return false
        val key = "${ref.groupId}|$phone10|${ref.joinCode6}"
        if (key in publishedInviteKeys) return true
        if (!online) return false
        val ok = server.publishInvite(currentUid, phone10, ref)
        if (ok) publishedInviteKeys.add(key)
        return ok
    }

    override suspend fun deleteInvite(phone10: String, groupId: String, onlyIfPublishedHere: Boolean): Boolean {
        val currentUid = uid ?: return false
        val prefix = "$groupId|$phone10|"
        if (onlyIfPublishedHere && publishedInviteKeys.none { it.startsWith(prefix) }) return true
        if (!online) return false
        val ok = server.deleteInvite(currentUid, phone10, groupId)
        if (ok) publishedInviteKeys.removeAll { it.startsWith(prefix) }
        return ok
    }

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

    var discoverCalls: Int = 0

    override suspend fun discoverGroups(): List<CloudGroupRef>? {
        discoverCalls++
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
