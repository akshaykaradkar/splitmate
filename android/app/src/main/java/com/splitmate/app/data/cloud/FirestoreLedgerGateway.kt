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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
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
        private const val PREFS_NAME = "splitmate_cloud_attach"
        private const val ATTACH_TIMEOUT_MS = 20_000L
        private const val TIMEOUT_BACKOFF_MS = 60_000L
        private const val FAILURE_BACKOFF_MS = 600_000L
        private const val BATCH_TIMEOUT_MS = 15_000L
        private const val SINGLE_WRITE_TIMEOUT_MS = 10_000L
        private const val BATCH_CHUNK_SIZE = 400
    }

    private class GroupLink(@Volatile var ref: CloudGroupRef) {
        val mirrors: Map<String, ConcurrentHashMap<String, Map<String, Any?>>> =
            COLLECTIONS.associateWith { ConcurrentHashMap() }
        val confirmed = ConcurrentHashMap<String, Boolean>()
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
    private val links = LinkedHashMap<String, GroupLink>()

    private val _remoteChanges = MutableSharedFlow<String>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val remoteChanges: SharedFlow<String> = _remoteChanges.asSharedFlow()

    private val _status = MutableStateFlow<LiveSyncStatus>(LiveSyncStatus.SignedOut)
    override val status: StateFlow<LiveSyncStatus> = _status.asStateFlow()

    override fun setGroups(uid: String?, groups: List<CloudGroupRef>) {
        synchronized(lock) {
            if (uid != currentUid) {
                links.values.forEach { detachLocked(it) }
                links.clear()
                currentUid = uid
            }
            if (uid == null) {
                _status.value = LiveSyncStatus.SignedOut
                return
            }

            val desiredIds = groups.mapTo(HashSet()) { it.groupId }
            val removedKeys = links.keys.filter { it !in desiredIds }
            for (gid in removedKeys) {
                links.remove(gid)?.let { detachLocked(it) }
            }

            val now = System.currentTimeMillis()
            for (ref in groups) {
                val existing = links[ref.groupId]
                val link = if (existing != null) {
                    existing.ref = ref
                    existing
                } else {
                    GroupLink(ref).also { links[ref.groupId] = it }
                }
                val jobActive = link.attachJob?.isActive == true
                if (!link.listening && !jobActive && now >= link.retryAtMs) {
                    if (prefs.getBoolean("$uid|${ref.groupId}", false)) {
                        startListeningLocked(link, uid)
                    } else {
                        link.attachJob = scope.launch { attach(link, uid) }
                    }
                }
            }
            updateStatusLocked()
        }
    }

    override fun confirmedRecords(groupId: String): Map<String, CloudRecord>? {
        val link = synchronized(lock) { links[groupId] } ?: return null
        if (!link.listening || !COLLECTIONS.all { link.confirmed[it] == true }) return null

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
                for (record in chunk) {
                    val col = record.path.substringBefore("/")
                    val docId = record.path.substringAfter("/")
                    val docRef = groupDoc.collection(col).document(docId)
                    val ok = withTimeoutOrNull(SINGLE_WRITE_TIMEOUT_MS) {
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
                } else if (tryCreate()) {
                    true
                } else {
                    tryJoin()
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
