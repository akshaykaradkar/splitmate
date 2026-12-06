package com.splitmate.app.data.cloud

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Firestore implementation of [CloudLedgerGateway]. This is the only file that imports Firestore.
 */
class FirestoreLedgerGateway(
    private val appContext: Context
) : CloudLedgerGateway {

    companion object {
        private val COLLECTIONS = listOf("members", "expenses", "settlements", "extras")
        private val JOIN_CODE_REGEX = Regex("^[2-9A-HJ-NP-Z]{6}$")
        private val PHONE_REGEX = Regex("^[0-9]{10}$")
        private const val CLAIM_PREFIX = "claim|"
        private const val INVITE_SENT_PREFIX = "inv|"
        private const val PREFS_NAME = "splitmate_cloud_attach"
        private const val PENDING_LEAVE_PREFIX = "pendingLeave|"
        private const val ATTACH_TIMEOUT_MS = 20_000L
        private const val TIMEOUT_BACKOFF_MS = 60_000L
        private const val FAILURE_BACKOFF_MS = 600_000L
        private const val PENDING_LEAVE_RETRY_MS = 60_000L
        private const val JOIN_POLL_INTERVAL_MS = 200L
        private const val BATCH_TIMEOUT_MS = 15_000L
        private const val SINGLE_WRITE_TIMEOUT_MS = 10_000L
        private const val FALLBACK_BUDGET_MS = 20_000L
        private const val ACCOUNT_PHONE_PREFIX = "acctPhone|"
        private const val ACCOUNT_PROFILE_PREFIX = "acctProfile|"
        private const val MAX_ACCOUNT_NAME_CHARS = 60
        private const val MAX_ACCOUNT_SEED_CHARS = 200
        private const val BATCH_CHUNK_SIZE = 400
    }

    private class GroupLink(
        @Volatile var ref: CloudGroupRef,
        @Volatile var joinOnly: Boolean = false
    ) {
        val mirrors: Map<String, ConcurrentHashMap<String, Map<String, Any?>>> =
            COLLECTIONS.associateWith { ConcurrentHashMap() }
        val confirmed = ConcurrentHashMap<String, Boolean>()

        /** Collections that still hold local writes the server has not acknowledged. */
        val pendingWrites = ConcurrentHashMap<String, Boolean>()
        val registrations = mutableListOf<ListenerRegistration>()

        @Volatile
        var attachJob: Job? = null

        @Volatile
        var listening: Boolean = false

        @Volatile
        var retryAtMs: Long = 0L
    }

    private val db: FirebaseFirestore by lazy {
        if (FirebaseApp.getApps(appContext).isEmpty()) {
            FirebaseApp.initializeApp(appContext)
        }
        FirebaseFirestore.getInstance()
    }

    private val prefs by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var currentUid: String? = null
    private var lastPendingLeaveRetryAtMs: Long = 0L
    private val links = LinkedHashMap<String, GroupLink>()
    private val pinned = LinkedHashMap<String, CloudGroupRef>()
    private val joinCodeBackfilledGids = ConcurrentHashMap.newKeySet<String>()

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

    /** Guarded by [lock]. */
    private var claimedPhone: String = ""
    private var inviteRegistration: ListenerRegistration? = null

    private fun resetClaimLocked() {
        inviteRegistration?.let { reg -> runCatching { reg.remove() } }
        inviteRegistration = null
        claimedPhone = ""
        _phoneClaim.value = PhoneClaimState.NONE
    }

    private fun pendingLeavesLocked(uid: String): Set<String> =
        prefs.getStringSet("$PENDING_LEAVE_PREFIX$uid", emptySet())?.toHashSet() ?: emptySet()

    private fun addPendingLeaveLocked(uid: String, groupId: String) {
        val next = pendingLeavesLocked(uid).toHashSet()
        if (next.add(groupId)) {
            prefs.edit().putStringSet("$PENDING_LEAVE_PREFIX$uid", next).apply()
        }
    }

    private fun removePendingLeave(uid: String, groupId: String) {
        synchronized(lock) {
            val next = pendingLeavesLocked(uid).toHashSet()
            if (next.remove(groupId)) {
                prefs.edit().putStringSet("$PENDING_LEAVE_PREFIX$uid", next).apply()
            }
        }
    }

    override fun setGroups(uid: String?, groups: List<CloudGroupRef>) {
        var pendingToRetry: List<String> = emptyList()
        synchronized(lock) {
            if (uid != currentUid) {
                links.values.forEach { detachLocked(it) }
                links.clear()
                pinned.clear()
                resetClaimLocked()
                lastPendingLeaveRetryAtMs = 0L
                currentUid = uid
            }
            if (uid == null) {
                _status.value = LiveSyncStatus.SignedOut
                return
            }

            val pending = pendingLeavesLocked(uid)
            val passed = groups.filter { it.groupId !in pending }
            val passedIds = passed.mapTo(HashSet()) { it.groupId }
            val pinnedIter = pinned.keys.iterator()
            while (pinnedIter.hasNext()) {
                val gid = pinnedIter.next()
                if (gid in passedIds || gid in pending) {
                    pinnedIter.remove()
                }
            }

            val desired = ArrayList<Pair<CloudGroupRef, Boolean>>(passed.size + pinned.size)
            for (ref in passed) {
                desired.add(ref to false)
            }
            for (ref in pinned.values) {
                if (ref.groupId !in passedIds && ref.groupId !in pending) {
                    desired.add(ref to true)
                }
            }

            val desiredIds = desired.mapTo(HashSet()) { it.first.groupId }
            val removedKeys = links.keys.filter { it !in desiredIds }
            for (gid in removedKeys) {
                links.remove(gid)?.let { detachLocked(it) }
            }

            val now = System.currentTimeMillis()
            for ((ref, isJoinOnly) in desired) {
                val existing = links[ref.groupId]
                val link = if (existing != null) {
                    existing.ref = ref
                    existing.joinOnly = isJoinOnly
                    existing
                } else {
                    GroupLink(ref = ref, joinOnly = isJoinOnly).also { links[ref.groupId] = it }
                }
                startOrAttachLinkLocked(link, uid, now)
            }
            updateStatusLocked()

            if (pending.isNotEmpty() && now - lastPendingLeaveRetryAtMs >= PENDING_LEAVE_RETRY_MS) {
                lastPendingLeaveRetryAtMs = now
                pendingToRetry = pending.toList()
            }
        }
        if (uid != null && pendingToRetry.isNotEmpty()) {
            scope.launch {
                for (gid in pendingToRetry) {
                    leaveGroupForUid(uid, gid)
                }
            }
        }
    }

    private fun startOrAttachLinkLocked(link: GroupLink, uid: String, now: Long) {
        val jobActive = link.attachJob?.isActive == true
        if (!link.listening && !jobActive && now >= link.retryAtMs) {
            if (prefs.getBoolean("$uid|${link.ref.groupId}", false)) {
                startListeningLocked(link, uid)
            } else {
                link.attachJob = scope.launch { attach(link, uid) }
            }
        }
    }

    override fun confirmedRecords(groupId: String): Map<String, CloudRecord>? {
        val link = synchronized(lock) { links[groupId] } ?: return null
        if (!link.listening || !COLLECTIONS.all { link.confirmed[it] == true }) return null
        // rc31: a write the server has not acknowledged yet is in the local mirror already. Reading
        // it as the server copy made the next sync see "nothing to upload" and mark rows as synced
        // before the server had accepted them.
        if (COLLECTIONS.any { link.pendingWrites[it] == true }) return null

        val out = LinkedHashMap<String, CloudRecord>()
        for (col in COLLECTIONS) {
            val mirror = link.mirrors[col] ?: continue
            for ((docId, fields) in mirror) {
                val path = "$col/$docId"
                out[path] = CloudRecord(path = path, fields = fields)
            }
        }
        return out
    }

    override suspend fun writeRecords(groupId: String, writes: List<CloudRecord>): Set<String> {
        if (writes.isEmpty()) return emptySet()
        val hasListeningLink = synchronized(lock) { links[groupId]?.listening == true }
        if (!hasListeningLink) return writes.mapTo(LinkedHashSet()) { it.path }

        val groupDoc = db.collection("groups").document(groupId)
        val failed = LinkedHashSet<String>()

        for (chunk in writes.chunked(BATCH_CHUNK_SIZE)) {
            val batch = db.batch()
            for (record in chunk) {
                val col = record.path.substringBefore("/")
                val docId = record.path.substringAfter("/")
                val docRef = groupDoc.collection(col).document(docId)
                batch.set(docRef, record.fields + ("updatedAt" to FieldValue.serverTimestamp()))
            }
            val commitOutcome: Result<Unit>? = withTimeoutOrNull(BATCH_TIMEOUT_MS) {
                try {
                    batch.commit().awaitFirestore()
                    Result.success(Unit)
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            }

            if (commitOutcome == null) {
                failed.addAll(chunk.map { it.path })
            } else if (commitOutcome.isFailure) {
                // rc31: one rejected record makes the whole batch fail, so each record is retried on
                // its own to find it. That retry gets one time budget for the whole chunk; it used
                // to be 10 s per record, which could hold up every other sync for minutes.
                val fallbackDeadline = System.currentTimeMillis() + FALLBACK_BUDGET_MS
                for (record in chunk) {
                    val remainingMs = fallbackDeadline - System.currentTimeMillis()
                    if (remainingMs <= 0L) {
                        failed.add(record.path)
                        continue
                    }
                    val col = record.path.substringBefore("/")
                    val docId = record.path.substringAfter("/")
                    val docRef = groupDoc.collection(col).document(docId)
                    val ok = withTimeoutOrNull(minOf(SINGLE_WRITE_TIMEOUT_MS, remainingMs)) {
                        try {
                            docRef.set(record.fields + ("updatedAt" to FieldValue.serverTimestamp()))
                                .awaitFirestore()
                            true
                        } catch (c: CancellationException) {
                            throw c
                        } catch (_: Throwable) {
                            false
                        }
                    } == true
                    if (!ok) failed.add(record.path)
                }
            }
        }
        return failed
    }

    override suspend fun findGroupIdByCode(code6: String): String? {
        val code = code6.trim().uppercase()
        if (!JOIN_CODE_REGEX.matches(code)) return null
        synchronized(lock) {
            if (currentUid == null) return null
        }
        if (!com.splitmate.app.data.CloudGroupSyncRepository.isInternetAvailable(appContext)) return null
        return try {
            withTimeoutOrNull(ATTACH_TIMEOUT_MS) {
                val snap = db.collection("joinCodes").document(code).get(Source.SERVER).awaitFirestore()
                if (!snap.exists()) return@withTimeoutOrNull null
                snap.getString("groupId")?.trim()?.takeIf { LedgerRecordCodec.isSafeId(it) }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }
    }

    override suspend fun discoverGroups(): List<CloudGroupRef>? {
        val uid: String
        val pending: Set<String>
        synchronized(lock) {
            uid = currentUid ?: return null
            pending = pendingLeavesLocked(uid)
        }
        if (!com.splitmate.app.data.CloudGroupSyncRepository.isInternetAvailable(appContext)) return null
        return try {
            withTimeoutOrNull(ATTACH_TIMEOUT_MS) {
                val snap = db.collection("groups")
                    .whereArrayContains("memberUids", uid)
                    .get(Source.SERVER)
                    .awaitFirestore()
                snap.documents.mapNotNull { doc ->
                    // rc31: "I left" is per person (leftUids). The older trip-wide `closed` flag only
                    // counts while nobody else has joined, so it can no longer hide a trip from others.
                    val memberCount = (doc.get("memberUids") as? List<*>)?.size ?: 0
                    val leftUids = (doc.get("leftUids") as? List<*>)?.filterIsInstance<String>().orEmpty()
                    if (uid in leftUids) return@mapNotNull null
                    if (doc.getBoolean("closed") == true && memberCount <= 1) return@mapNotNull null
                    val gid = doc.id
                    if (!LedgerRecordCodec.isSafeId(gid) || gid in pending) return@mapNotNull null
                    CloudGroupRef(
                        groupId = gid,
                        joinCode6 = doc.getString("joinCode6").orEmpty(),
                        name = doc.getString("name").orEmpty(),
                        currencyCode = doc.getString("currencyCode").orEmpty().ifBlank { "INR" }
                    )
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }
    }

    override suspend fun joinGroup(ref: CloudGroupRef, timeoutMs: Long): Boolean {
        val gid = ref.groupId
        val code = ref.joinCode6.trim().uppercase()
        if (!JOIN_CODE_REGEX.matches(code) || !LedgerRecordCodec.isSafeId(gid)) return false
        val normalizedRef = ref.copy(joinCode6 = code)

        val uid: String
        synchronized(lock) {
            uid = currentUid ?: return false
            val next = pendingLeavesLocked(uid).toHashSet()
            if (next.remove(gid)) {
                prefs.edit().putStringSet("$PENDING_LEAVE_PREFIX$uid", next).apply()
            }
            val existing = links[gid]
            if (existing != null && existing.listening && COLLECTIONS.all { existing.confirmed[it] == true }) {
                return true
            }
            val link = if (existing == null) {
                pinned[gid] = normalizedRef
                GroupLink(ref = normalizedRef, joinOnly = true).also { links[gid] = it }
            } else {
                existing.retryAtMs = 0L
                if (existing.joinOnly) {
                    pinned[gid] = normalizedRef
                    existing.ref = normalizedRef
                }
                existing
            }
            startOrAttachLinkLocked(link, uid, System.currentTimeMillis())
            updateStatusLocked()
        }

        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(JOIN_POLL_INTERVAL_MS)
        while (System.currentTimeMillis() < deadline) {
            if (confirmedRecords(gid) != null) return true
            val abortedOrFailed = synchronized(lock) {
                if (currentUid != uid) true
                else {
                    val link = links[gid]
                    link == null || (!link.listening && link.attachJob?.isActive != true)
                }
            }
            if (abortedOrFailed) break
            delay(JOIN_POLL_INTERVAL_MS)
        }
        if (confirmedRecords(gid) != null) return true

        synchronized(lock) {
            if (currentUid == uid) {
                val removedPin = pinned.remove(gid) != null
                if (removedPin || links[gid]?.joinOnly == true) {
                    links.remove(gid)?.let { detachLocked(it) }
                    updateStatusLocked()
                }
            }
        }
        return false
    }

    override suspend fun leaveGroup(groupId: String): Boolean {
        val uid: String
        synchronized(lock) {
            uid = currentUid ?: return false
            addPendingLeaveLocked(uid, groupId)
            pinned.remove(groupId)
            links.remove(groupId)?.let { detachLocked(it) }
            prefs.edit().remove("$uid|$groupId").apply()
            updateStatusLocked()
        }
        return leaveGroupForUid(uid, groupId)
    }

    private suspend fun leaveGroupForUid(uid: String, groupId: String): Boolean {
        if (!LedgerRecordCodec.isSafeId(groupId)) {
            removePendingLeave(uid, groupId)
            return true
        }
        if (!com.splitmate.app.data.CloudGroupSyncRepository.isInternetAvailable(appContext)) {
            return false
        }
        val succeeded = try {
            withTimeoutOrNull(ATTACH_TIMEOUT_MS) {
                val groupDoc = db.collection("groups").document(groupId)
                val snap = try {
                    groupDoc.get(Source.SERVER).awaitFirestore()
                } catch (e: FirebaseFirestoreException) {
                    if (e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                        return@withTimeoutOrNull true
                    }
                    throw e
                }
                if (!snap.exists()) return@withTimeoutOrNull true
                val memberUids = (snap.get("memberUids") as? List<*>)
                    ?.filterIsInstance<String>()
                    .orEmpty()
                if (uid !in memberUids) return@withTimeoutOrNull true

                val remaining = memberUids.filter { it != uid }
                if (remaining.isEmpty()) {
                    // The rules do not let the last member leave, so the trip is marked as left by
                    // this person only. Anyone who joins later still finds and restores it.
                    groupDoc.update(
                        mapOf(
                            "leftUids" to FieldValue.arrayUnion(uid),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).awaitFirestore()
                } else {
                    val organizerUids = (snap.get("organizerUids") as? List<*>)
                        ?.filterIsInstance<String>()
                        .orEmpty()
                    val otherOrganizers = organizerUids.filter { it != uid }
                    // arrayRemove (not a rewritten list) so someone joining at the same moment is kept.
                    val update = HashMap<String, Any>()
                    update["memberUids"] = FieldValue.arrayRemove(uid)
                    update["updatedAt"] = FieldValue.serverTimestamp()
                    if (uid in organizerUids) {
                        update["organizerUids"] = if (otherOrganizers.isNotEmpty()) {
                            FieldValue.arrayRemove(uid)
                        } else {
                            remaining
                        }
                    }
                    groupDoc.update(update).awaitFirestore()
                }
                true
            } == true
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            false
        }
        if (succeeded) {
            removePendingLeave(uid, groupId)
        }
        return succeeded
    }

    override suspend fun claimPhone(phone10: String): PhoneClaimState {
        if (!PHONE_REGEX.matches(phone10)) return PhoneClaimState.NONE
        val uid: String
        val previousPhone: String
        synchronized(lock) {
            uid = currentUid ?: return PhoneClaimState.NONE
            if (claimedPhone == phone10 && _phoneClaim.value != PhoneClaimState.NONE) {
                return _phoneClaim.value
            }
            previousPhone = prefs.getString("$CLAIM_PREFIX$uid", "").orEmpty()
        }
        if (!com.splitmate.app.data.CloudGroupSyncRepository.isInternetAvailable(appContext)) {
            return PhoneClaimState.NONE
        }

        // The number changed: release the old claim (only succeeds when this account holds it).
        if (previousPhone.isNotBlank() && previousPhone != phone10 && PHONE_REGEX.matches(previousPhone)) {
            try {
                withTimeoutOrNull(SINGLE_WRITE_TIMEOUT_MS) {
                    db.collection("phoneClaims").document(previousPhone).delete().awaitFirestore()
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                // Best-effort release
            }
        }

        val claimDoc = db.collection("phoneClaims").document(phone10)
        val outcome: PhoneClaimState = try {
            withTimeoutOrNull(ATTACH_TIMEOUT_MS) {
                val snap = try {
                    claimDoc.get(Source.SERVER).awaitFirestore()
                } catch (e: FirebaseFirestoreException) {
                    if (e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                        return@withTimeoutOrNull PhoneClaimState.TAKEN
                    }
                    throw e
                }
                if (snap.exists()) {
                    return@withTimeoutOrNull if (snap.getString("uid") == uid) {
                        PhoneClaimState.OWNED
                    } else {
                        PhoneClaimState.TAKEN
                    }
                }
                try {
                    claimDoc.set(
                        mapOf(
                            "uid" to uid,
                            "claimedAt" to FieldValue.serverTimestamp()
                        )
                    ).awaitFirestore()
                    PhoneClaimState.OWNED
                } catch (e: FirebaseFirestoreException) {
                    // Another account claimed it between the read and the write.
                    if (e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                        PhoneClaimState.TAKEN
                    } else {
                        throw e
                    }
                }
            } ?: PhoneClaimState.NONE
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            PhoneClaimState.NONE
        }

        synchronized(lock) {
            if (currentUid != uid) return PhoneClaimState.NONE
            if (outcome == PhoneClaimState.NONE) return outcome
            inviteRegistration?.let { reg -> runCatching { reg.remove() } }
            inviteRegistration = null
            claimedPhone = phone10
            _phoneClaim.value = outcome
            saveAccountPhone(uid, phone10)
            if (outcome == PhoneClaimState.OWNED) {
                prefs.edit().putString("$CLAIM_PREFIX$uid", phone10).apply()
                inviteRegistration = db.collection("invites").document(phone10).collection("groups")
                    .addSnapshotListener { snap, err ->
                        if (err != null || snap == null || snap.metadata.isFromCache) return@addSnapshotListener
                        val hasNewInvite = snap.documentChanges.any { it.type != DocumentChange.Type.REMOVED }
                        if (hasNewInvite) _inviteChanges.tryEmit(Unit)
                    }
            }
        }
        return outcome
    }

    /** Best-effort: remember the number on the Google account itself (`users/{uid}.phone10`). */
    private fun saveAccountPhone(uid: String, phone10: String) {
        val memoKey = "$ACCOUNT_PHONE_PREFIX$uid"
        if (prefs.getString(memoKey, "") == phone10) return
        scope.launch {
            try {
                val ok = withTimeoutOrNull(SINGLE_WRITE_TIMEOUT_MS) {
                    db.collection("users").document(uid).set(
                        mapOf(
                            "phone10" to phone10,
                            "updatedAt" to FieldValue.serverTimestamp()
                        ),
                        com.google.firebase.firestore.SetOptions.merge()
                    ).awaitFirestore()
                    true
                } == true
                if (ok) prefs.edit().putString(memoKey, phone10).apply()
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                // Best-effort
            }
        }
    }

    override suspend fun fetchAccountProfile(): AccountProfile? {
        val uid = synchronized(lock) { currentUid } ?: return null
        if (!com.splitmate.app.data.CloudGroupSyncRepository.isInternetAvailable(appContext)) return null
        return try {
            withTimeoutOrNull(ATTACH_TIMEOUT_MS) {
                val snap = db.collection("users").document(uid).get(Source.SERVER).awaitFirestore()
                val phone = snap.getString("phone10").orEmpty().trim()
                AccountProfile(
                    phone10 = if (PHONE_REGEX.matches(phone)) phone else "",
                    displayName = snap.getString("displayName").orEmpty().trim().take(MAX_ACCOUNT_NAME_CHARS),
                    avatarSeed = snap.getString("avatarSeed").orEmpty().trim().take(MAX_ACCOUNT_SEED_CHARS)
                )
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }
    }

    override suspend fun saveAccountProfile(displayName: String, avatarSeed: String): Boolean {
        val uid = synchronized(lock) { currentUid } ?: return false
        val name = displayName.trim().take(MAX_ACCOUNT_NAME_CHARS)
        val seed = avatarSeed.trim().take(MAX_ACCOUNT_SEED_CHARS)
        if (name.isEmpty()) return false
        val memoKey = "$ACCOUNT_PROFILE_PREFIX$uid"
        val memo = "$name\n$seed"
        if (prefs.getString(memoKey, "") == memo) return true
        if (!com.splitmate.app.data.CloudGroupSyncRepository.isInternetAvailable(appContext)) return false
        return try {
            val ok = withTimeoutOrNull(SINGLE_WRITE_TIMEOUT_MS) {
                db.collection("users").document(uid).set(
                    mapOf(
                        "displayName" to name,
                        "avatarSeed" to seed,
                        "updatedAt" to FieldValue.serverTimestamp()
                    ),
                    com.google.firebase.firestore.SetOptions.merge()
                ).awaitFirestore()
                true
            } == true
            if (ok) prefs.edit().putString(memoKey, memo).apply()
            ok
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            false
        }
    }

    override suspend fun fetchChangeStamps(groupIds: List<String>): Map<String, Long>? {
        synchronized(lock) { currentUid } ?: return null
        if (!com.splitmate.app.data.CloudGroupSyncRepository.isInternetAvailable(appContext)) return null
        val out = LinkedHashMap<String, Long>()
        for (gid in groupIds) {
            if (!LedgerRecordCodec.isSafeId(gid)) continue
            try {
                withTimeoutOrNull(SINGLE_WRITE_TIMEOUT_MS) {
                    val snap = db.collection("groups").document(gid)
                        .collection("extras").document("meta")
                        .get(Source.SERVER)
                        .awaitFirestore()
                    val stamp = snap.getTimestamp("updatedAt")?.toDate()?.time
                    if (snap.exists() && stamp != null) out[gid] = stamp
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                // Not readable (not a member any more, or a network error): leave this trip out.
            }
        }
        return out
    }

    override suspend fun fetchInvites(phone10: String): List<CloudGroupRef>? {
        val pending: Set<String>
        synchronized(lock) {
            val uid = currentUid ?: return null
            if (claimedPhone != phone10 || _phoneClaim.value != PhoneClaimState.OWNED) return null
            pending = pendingLeavesLocked(uid)
        }
        if (!com.splitmate.app.data.CloudGroupSyncRepository.isInternetAvailable(appContext)) return null
        return try {
            withTimeoutOrNull(ATTACH_TIMEOUT_MS) {
                val snap = db.collection("invites").document(phone10).collection("groups")
                    .get(Source.SERVER)
                    .awaitFirestore()
                snap.documents.mapNotNull { doc ->
                    val gid = doc.id
                    val code = doc.getString("joinCode6").orEmpty().trim().uppercase()
                    if (!LedgerRecordCodec.isSafeId(gid) || gid in pending || !JOIN_CODE_REGEX.matches(code)) {
                        return@mapNotNull null
                    }
                    CloudGroupRef(
                        groupId = gid,
                        joinCode6 = code,
                        name = doc.getString("groupName").orEmpty(),
                        currencyCode = doc.getString("currencyCode").orEmpty().ifBlank { "INR" }
                    )
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }
    }

    override suspend fun publishInvite(phone10: String, ref: CloudGroupRef, inviterName: String): Boolean {
        val gid = ref.groupId
        val code = ref.joinCode6.trim().uppercase()
        if (!PHONE_REGEX.matches(phone10) || !JOIN_CODE_REGEX.matches(code) || !LedgerRecordCodec.isSafeId(gid)) {
            return false
        }
        val memoKey: String
        synchronized(lock) {
            val uid = currentUid ?: return false
            if (links[gid]?.listening != true) return false
            memoKey = "$INVITE_SENT_PREFIX$uid|$gid|$phone10"
            if (prefs.getString(memoKey, "") == code) return true
        }
        if (!com.splitmate.app.data.CloudGroupSyncRepository.isInternetAvailable(appContext)) return false
        val ok = try {
            withTimeoutOrNull(SINGLE_WRITE_TIMEOUT_MS) {
                db.collection("invites").document(phone10).collection("groups").document(gid).set(
                    mapOf(
                        "groupName" to ref.name,
                        "inviterName" to inviterName,
                        "joinCode6" to code,
                        "currencyCode" to ref.currencyCode,
                        "createdAt" to FieldValue.serverTimestamp()
                    )
                ).awaitFirestore()
                true
            } == true
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            false
        }
        if (ok) prefs.edit().putString(memoKey, code).apply()
        return ok
    }

    override suspend fun deleteInvite(phone10: String, groupId: String, onlyIfPublishedHere: Boolean): Boolean {
        if (!PHONE_REGEX.matches(phone10) || !LedgerRecordCodec.isSafeId(groupId)) return false
        val memoKey: String
        synchronized(lock) {
            val uid = currentUid ?: return false
            memoKey = "$INVITE_SENT_PREFIX$uid|$groupId|$phone10"
            if (onlyIfPublishedHere && !prefs.contains(memoKey)) return true
        }
        if (!com.splitmate.app.data.CloudGroupSyncRepository.isInternetAvailable(appContext)) return false
        val ok = try {
            withTimeoutOrNull(SINGLE_WRITE_TIMEOUT_MS) {
                db.collection("invites").document(phone10).collection("groups").document(groupId)
                    .delete()
                    .awaitFirestore()
                true
            } == true
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            false
        }
        if (ok) prefs.edit().remove(memoKey).apply()
        return ok
    }

    /** Best-effort: being (back) in a trip removes this person's "I left" mark. */
    private fun clearLeftMark(gid: String, uid: String) {
        scope.launch {
            try {
                withTimeoutOrNull(SINGLE_WRITE_TIMEOUT_MS) {
                    db.collection("groups").document(gid).update(
                        mapOf(
                            "leftUids" to FieldValue.arrayRemove(uid),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).awaitFirestore()
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                // Best-effort
            }
        }
    }

    private fun maybeBackfillJoinCode(gid: String, rawCode: String) {
        val code = rawCode.trim().uppercase()
        if (!JOIN_CODE_REGEX.matches(code) || !LedgerRecordCodec.isSafeId(gid)) return
        if (!joinCodeBackfilledGids.add(gid)) return
        scope.launch {
            try {
                if (!com.splitmate.app.data.CloudGroupSyncRepository.isInternetAvailable(appContext)) return@launch
                withTimeoutOrNull(SINGLE_WRITE_TIMEOUT_MS) {
                    val docRef = db.collection("joinCodes").document(code)
                    val snap = docRef.get(Source.SERVER).awaitFirestore()
                    if (!snap.exists()) {
                        docRef.set(
                            mapOf(
                                "groupId" to gid,
                                "createdAt" to FieldValue.serverTimestamp()
                            )
                        ).awaitFirestore()
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                // Best-effort join code backfill
            }
        }
    }

    private suspend fun attach(link: GroupLink, uid: String) {
        if (!com.splitmate.app.data.CloudGroupSyncRepository.isInternetAvailable(appContext)) {
            synchronized(lock) {
                link.attachJob = null
                if (links[link.ref.groupId] === link && currentUid == uid) {
                    link.retryAtMs = System.currentTimeMillis() + TIMEOUT_BACKOFF_MS
                    updateStatusLocked()
                }
            }
            return
        }
        val ref = link.ref
        val gid = ref.groupId
        val code = ref.joinCode6
        if (!JOIN_CODE_REGEX.matches(code) || !LedgerRecordCodec.isSafeId(gid)) {
            synchronized(lock) {
                if (links[gid] === link && currentUid == uid) {
                    link.retryAtMs = Long.MAX_VALUE
                    link.attachJob = null
                    updateStatusLocked()
                }
            }
            return
        }

        val groupDoc = db.collection("groups").document(gid)

        suspend fun tryJoin(): Boolean {
            return try {
                groupDoc.update(
                    mapOf(
                        "memberUids" to FieldValue.arrayUnion(uid),
                        "joinProof" to code,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).awaitFirestore()
                true
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                false
            }
        }

        suspend fun tryCreate(): Boolean {
            return try {
                groupDoc.set(
                    mapOf(
                        "name" to ref.name,
                        "currencyCode" to ref.currencyCode,
                        "createdByUid" to uid,
                        "joinCode6" to code,
                        "memberUids" to listOf(uid),
                        "organizerUids" to listOf(uid),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).awaitFirestore()
                try {
                    db.collection("joinCodes").document(code).set(
                        mapOf(
                            "groupId" to gid,
                            "createdAt" to FieldValue.serverTimestamp()
                        )
                    ).awaitFirestore()
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    // Best-effort join code index creation
                }
                true
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                false
            }
        }

        val outcome: Boolean? = try {
            withTimeoutOrNull(ATTACH_TIMEOUT_MS) {
                if (tryJoin()) {
                    true
                } else if (!link.joinOnly && tryCreate()) {
                    true
                } else if (!link.joinOnly) {
                    tryJoin()
                } else {
                    false
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            false
        }

        val now = System.currentTimeMillis()
        synchronized(lock) {
            link.attachJob = null
            if (links[gid] !== link || currentUid != uid) return
            when (outcome) {
                true -> {
                    prefs.edit().putBoolean("$uid|$gid", true).apply()
                    maybeBackfillJoinCode(gid, code)
                    clearLeftMark(gid, uid)
                    startListeningLocked(link, uid)
                }
                null -> link.retryAtMs = now + TIMEOUT_BACKOFF_MS
                false -> link.retryAtMs = now + FAILURE_BACKOFF_MS
            }
            updateStatusLocked()
        }
    }

    private fun startListeningLocked(link: GroupLink, uid: String) {
        val gid = link.ref.groupId
        maybeBackfillJoinCode(gid, link.ref.joinCode6)
        val groupDoc = db.collection("groups").document(gid)
        link.listening = true

        for (col in COLLECTIONS) {
            val colMirror = link.mirrors.getValue(col)
            val reg = groupDoc.collection(col).addSnapshotListener(MetadataChanges.INCLUDE) { snap, err ->
                if (err != null) {
                    synchronized(lock) {
                        if (links[gid] !== link || currentUid != uid) return@addSnapshotListener
                        detachLocked(link)
                        val isPermDenied = err.code == FirebaseFirestoreException.Code.PERMISSION_DENIED
                        if (isPermDenied) {
                            prefs.edit().remove("$uid|$gid").apply()
                        }
                        link.retryAtMs = System.currentTimeMillis() +
                            if (isPermDenied) FAILURE_BACKOFF_MS else TIMEOUT_BACKOFF_MS
                        updateStatusLocked()
                    }
                    return@addSnapshotListener
                }
                if (snap == null) return@addSnapshotListener

                var remoteContentChanged = false
                for (ch in snap.documentChanges) {
                    val docId = ch.document.id
                    if (ch.type == DocumentChange.Type.REMOVED) {
                        val existed = colMirror.remove(docId) != null
                        if (existed && !ch.document.metadata.hasPendingWrites()) {
                            remoteContentChanged = true
                        }
                    } else {
                        val fields = ch.document.data.filterKeys { it != "updatedAt" }
                        val prev = colMirror.put(docId, fields)
                        if (prev != fields && !ch.document.metadata.hasPendingWrites()) {
                            remoteContentChanged = true
                        }
                    }
                }

                link.pendingWrites[col] = snap.metadata.hasPendingWrites()
                val wasConfirmed = link.confirmed.put(col, !snap.metadata.isFromCache) == true
                val allConfirmed = COLLECTIONS.all { link.confirmed[it] == true }
                if (allConfirmed && (remoteContentChanged || !wasConfirmed)) {
                    _remoteChanges.tryEmit(gid)
                }
                synchronized(lock) {
                    if (links[gid] === link && currentUid == uid) {
                        updateStatusLocked()
                    }
                }
            }
            link.registrations.add(reg)
        }
    }

    private fun detachLocked(link: GroupLink) {
        link.listening = false
        link.attachJob?.cancel()
        link.attachJob = null
        link.registrations.forEach { reg -> runCatching { reg.remove() } }
        link.registrations.clear()
        link.mirrors.values.forEach { it.clear() }
        link.confirmed.clear()
        link.pendingWrites.clear()
    }

    private fun updateStatusLocked() {
        if (currentUid == null) {
            _status.value = LiveSyncStatus.SignedOut
            return
        }
        val ready = links.values.count { link ->
            link.listening && COLLECTIONS.all { link.confirmed[it] == true }
        }
        _status.value = LiveSyncStatus.Active(readyGroups = ready, totalGroups = links.size)
    }

    private suspend fun <T> Task<T>.awaitFirestore(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { result ->
            if (cont.isActive) cont.resume(result)
        }
        addOnFailureListener { exc ->
            if (cont.isActive) cont.resumeWithException(exc)
        }
        addOnCanceledListener {
            if (cont.isActive) cont.cancel()
        }
    }
}
