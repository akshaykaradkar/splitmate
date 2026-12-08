package com.splitmate.app.data.cloud

import com.splitmate.app.data.CloudGroupLedgerDocument
import com.splitmate.app.data.CloudGroupSyncRepository
import com.splitmate.app.data.ExpenseSplitEntity
import com.splitmate.app.data.ExpenseVersionSync
import com.splitmate.app.data.GroupLedgerExtrasCodec
import com.splitmate.app.data.PhoneIdentityValidator
import org.json.JSONArray
import org.json.JSONObject

/**
 * Converts between the full-trip [CloudGroupLedgerDocument] and per-record Firestore documents under
 * `groups/{gid}/{members,expenses,settlements,extras}/{id}`.
 */
object LedgerRecordCodec {
    const val META_PATH = "extras/meta"
    const val REVISIONS_PATH = "extras/revisions"
    const val TOMBSTONE_VERSION = Long.MAX_VALUE
    const val DELETED_KEY = "deleted"

    private val RESERVED_DOC_ID_REGEX = Regex("^__.*__$")
    private val UNSAFE_PNR_CHARS_REGEX = Regex("[^A-Za-z0-9_-]")

    data class Split(
        val records: Map<String, CloudRecord>,
        val keys: Map<String, String>
    )

    internal fun isSafeId(id: String): Boolean {
        if (id.isBlank()) return false
        if ('/' in id) return false
        if (id == "." || id == "..") return false
        if (RESERVED_DOC_ID_REGEX.matches(id)) return false
        if (id.length > 500) return false
        return true
    }

    fun split(doc: CloudGroupLedgerDocument): Split {
        val root = JSONObject(CloudGroupSyncRepository.encodeGroupLedgerDocument(doc))
        val records = LinkedHashMap<String, CloudRecord>()
        val keys = LinkedHashMap<String, String>()

        // 1. Members
        val membersArr = root.optJSONArray("members")
        doc.members.forEachIndexed { index, m ->
            if (!isSafeId(m.memberId)) return@forEachIndexed
            val mObj = membersArr?.optJSONObject(index) ?: return@forEachIndexed
            val path = "members/${m.memberId}"
            val normPhone = PhoneIdentityValidator.extractMemberPhone10(m.userPhone, m.upiId)
                .ifBlank { m.userPhone }
            records[path] = CloudRecord(
                path = path,
                fields = mapOf(
                    "j" to mObj.toString(),
                    "name" to m.name,
                    "deleted" to false
                )
            )
            keys[path] = JSONObject().apply {
                put("memberId", m.memberId)
                put("name", m.name)
                put("avatarSeed", m.avatarSeed)
                put("upiId", m.upiId)
                put("userPhone", normPhone)
                put("inviteStatus", m.inviteStatus)
            }.toString()
        }

        // 2. Expense tombstones first
        for ((id, ts) in doc.deletedExpenseIds) {
            if (!isSafeId(id)) continue
            val path = "expenses/$id"
            records[path] = CloudRecord(
                path = path,
                fields = mapOf(
                    "deleted" to true,
                    "deletedAtMs" to ts,
                    "totalAmountCents" to 0L,
                    "version" to TOMBSTONE_VERSION,
                    "payerId" to "",
                    "splits" to emptyList<Map<String, Any?>>(),
                    "j" to ""
                )
            )
            keys[path] = DELETED_KEY
        }

        // 3. Live expenses (skipping any id that already has a tombstone)
        val splitJsonByExpense = HashMap<String, MutableList<JSONObject>>()
        val splitsJsonArr = root.optJSONArray("splits")
        if (splitsJsonArr != null) {
            for (i in 0 until splitsJsonArr.length()) {
                val sObj = splitsJsonArr.optJSONObject(i) ?: continue
                val expId = sObj.optString("expenseId", "")
                if (expId.isNotBlank()) {
                    splitJsonByExpense.getOrPut(expId) { ArrayList() }.add(sObj)
                }
            }
        }
        val docSplitsByExpense = doc.splits.groupBy { it.expenseId }
        val expensesArr = root.optJSONArray("expenses")

        doc.expenses.forEachIndexed { index, e ->
            if (e.expenseId in doc.deletedExpenseIds || !isSafeId(e.expenseId)) return@forEachIndexed
            val expObj = expensesArr?.optJSONObject(index) ?: return@forEachIndexed
            val path = "expenses/${e.expenseId}"
            val sJsonArr = JSONArray().apply {
                splitJsonByExpense[e.expenseId].orEmpty().forEach { put(it) }
            }
            val wrapperJson = JSONObject()
                .put("e", expObj)
                .put("s", sJsonArr)
                .toString()
            val expSplits = docSplitsByExpense[e.expenseId].orEmpty()
            val nativeSplits = expSplits.map { s ->
                mapOf<String, Any?>(
                    "memberId" to s.memberId,
                    "finalOwedCents" to s.finalOwedCents
                )
            }
            records[path] = CloudRecord(
                path = path,
                fields = mapOf(
                    "j" to wrapperJson,
                    "title" to e.title,
                    "payerId" to e.payerId,
                    "totalAmountCents" to e.totalAmountCents,
                    "version" to e.rowVersion,
                    "deleted" to false,
                    "splits" to nativeSplits
                )
            )
            val splitsKeyArr = JSONArray()
            expSplits
                .sortedWith(compareBy<ExpenseSplitEntity> { it.memberId }.thenBy { it.splitId })
                .forEach { s ->
                    splitsKeyArr.put("${s.splitId}:${s.memberId}:${s.baseClaimedCents}:${s.finalOwedCents}:${s.plusOneCent}")
                }
            keys[path] = JSONObject().apply {
                put("expenseId", e.expenseId)
                put("title", e.title)
                put("payerId", e.payerId)
                put("baseSubtotalCents", e.baseSubtotalCents)
                put("taxCents", e.taxCents)
                put("tipCents", e.tipCents)
                put("totalAmountCents", e.totalAmountCents)
                put("lockedMultiplier", e.lockedMultiplier)
                put("unassignedBaseCents", e.unassignedBaseCents)
                put("currencyCode", e.currencyCode)
                put("lockedExchangeRate", e.lockedExchangeRate)
                put("expenseCategory", e.expenseCategory)
                put("travelPnr", e.travelPnr)
                put("providerName", e.providerName)
                put("scheduledAtEpochMs", e.scheduledAtEpochMs ?: -1L)
                e.categoryRef?.takeIf { it.isNotBlank() }?.let { put("categoryRef", it) }
                e.createdByPhone?.takeIf { it.isNotBlank() }?.let { put("createdByPhone", it) }
                if (e.rowVersion > 0L) put("rv", e.rowVersion)
                // rc36: cancelling (or undoing) changes the record even when the amount stays the same.
                e.cancelInfo.takeIf { it.isNotBlank() }?.let { put("cx", it) }
                put("splits", splitsKeyArr)
            }.toString()
        }

        // 4. Settlement tombstones
        for ((id, ts) in doc.deletedSettlementIds) {
            if (!isSafeId(id)) continue
            val path = "settlements/$id"
            records[path] = CloudRecord(
                path = path,
                fields = mapOf(
                    "deleted" to true,
                    "deletedAtMs" to ts,
                    "amountCents" to 1L,
                    "j" to ""
                )
            )
            keys[path] = DELETED_KEY
        }

        // 5. Live settlements (skipping tombstoned and non-positive amounts)
        val settlementsArr = root.optJSONArray("settlements")
        doc.settlements.forEachIndexed { index, st ->
            if (st.settlementId in doc.deletedSettlementIds ||
                st.amountCents <= 0L ||
                !isSafeId(st.settlementId)
            ) {
                return@forEachIndexed
            }
            val stObj = settlementsArr?.optJSONObject(index) ?: return@forEachIndexed
            val path = "settlements/${st.settlementId}"
            records[path] = CloudRecord(
                path = path,
                fields = mapOf(
                    "j" to stObj.toString(),
                    "amountCents" to st.amountCents,
                    "deleted" to false,
                    "fromMemberId" to st.fromMemberId,
                    "toMemberId" to st.toMemberId
                )
            )
            keys[path] = "${st.settlementId}|${st.fromMemberId}|${st.toMemberId}|${st.amountCents}|${st.currencyCode}|${st.settledAt}"
        }

        // 6. Meta doc (extras/meta)
        val metaJson = JSONObject().apply {
            put("updatedAtEpochMs", root.optLong("updatedAtEpochMs", doc.updatedAtEpochMs))
            put("organizerPhone10", root.optString("organizerPhone10", ""))
            put("joinCode6", root.optString("joinCode6", ""))
            root.optJSONObject("group")?.let { put("group", it) }
            root.optJSONObject("deletedMemberIds")?.let { put("deletedMemberIds", it) }
            root.optJSONObject("removedMemberPhones")?.let { put("removedMemberPhones", it) }
            root.optJSONObject("organizerRolesByKey")?.let { put("organizerRolesByKey", it) }
            if (root.has(GroupLedgerExtrasCodec.KEY_CUSTOM_CATEGORIES)) {
                root.optJSONArray(GroupLedgerExtrasCodec.KEY_CUSTOM_CATEGORIES)?.let {
                    put(GroupLedgerExtrasCodec.KEY_CUSTOM_CATEGORIES, it)
                }
            }
            if (root.has(GroupLedgerExtrasCodec.KEY_TRIP_LIFECYCLE)) {
                root.optJSONObject(GroupLedgerExtrasCodec.KEY_TRIP_LIFECYCLE)?.let {
                    put(GroupLedgerExtrasCodec.KEY_TRIP_LIFECYCLE, it)
                }
            }
        }
        records[META_PATH] = CloudRecord(
            path = META_PATH,
            fields = mapOf("j" to metaJson.toString())
        )
        val resolvedOrganizerPhone = PhoneIdentityValidator.normalizeIndianPhone10(doc.organizerPhone10)
        val resolvedJoinCode = CloudGroupSyncRepository.normalizeJoinCode6(doc.joinCode6)
            .ifBlank { CloudGroupSyncRepository.deriveGroupJoinCode6(doc.group.groupId) }
        val rolesArr = JSONArray().apply {
            doc.organizerRolesByKey.entries.sortedBy { it.key }.forEach { (k, v) ->
                if (k.isNotBlank() && v != 0L) {
                    put("$k:${if (v > 0L) 1 else -1}")
                }
            }
        }
        keys[META_PATH] = JSONObject().apply {
            put("groupId", doc.group.groupId)
            put("name", doc.group.name)
            put("currencyCode", doc.group.currencyCode)
            put("iconName", doc.group.iconName)
            put("isDemoSeed", doc.group.isDemoSeed)
            put("organizerPhone10", resolvedOrganizerPhone)
            put("joinCode6", resolvedJoinCode)
            put("organizerRolesByKey", rolesArr)
            put("deletedMemberIds", JSONArray(doc.deletedMemberIds.keys.sorted()))
            put("removedMemberPhones", JSONArray(doc.removedMemberPhones.keys.sorted()))
            if (doc.customCategories.isNotEmpty()) {
                put(
                    GroupLedgerExtrasCodec.KEY_CUSTOM_CATEGORIES,
                    GroupLedgerExtrasCodec.canonicalCustomCategories(doc.customCategories)
                )
            }
            doc.tripLifecycle?.let {
                put(
                    GroupLedgerExtrasCodec.KEY_TRIP_LIFECYCLE,
                    GroupLedgerExtrasCodec.canonicalTripLifecycle(it)
                )
            }
        }.toString()

        // 7. Travel ticket snapshots
        for ((pnr, json) in doc.flightVaultByPnr) {
            val safePnr = pnr.replace(UNSAFE_PNR_CHARS_REGEX, "_")
            val docId = "flight_$safePnr"
            if (!isSafeId(docId)) continue
            val path = "extras/$docId"
            records[path] = CloudRecord(path = path, fields = mapOf("k" to pnr, "j" to json))
            keys[path] = json
        }
        for ((pnr, json) in doc.trainSnapshotByPnr) {
            val safePnr = pnr.replace(UNSAFE_PNR_CHARS_REGEX, "_")
            val docId = "train_$safePnr"
            if (!isSafeId(docId)) continue
            val path = "extras/$docId"
            records[path] = CloudRecord(path = path, fields = mapOf("k" to pnr, "j" to json))
            keys[path] = json
        }

        // 8. Revisions (rides along with expense writes)
        if (doc.revisions.isNotEmpty()) {
            root.optJSONArray(ExpenseVersionSync.KEY_REVISIONS)?.let { revArr ->
                records[REVISIONS_PATH] = CloudRecord(
                    path = REVISIONS_PATH,
                    fields = mapOf("j" to revArr.toString())
                )
                keys[REVISIONS_PATH] = ""
            }
        }

        return Split(records = records, keys = keys)
    }

    fun join(groupId: String, records: Map<String, CloudRecord>): CloudGroupLedgerDocument? {
        val meta = records[META_PATH] ?: return null
        val metaJson = (meta.fields["j"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val root = runCatching { JSONObject(metaJson) }.getOrNull() ?: return null

        val membersArr = JSONArray()
        val expensesArr = JSONArray()
        val splitsArr = JSONArray()
        val settlementsArr = JSONArray()
        val deletedExpenseIdsObj = JSONObject()
        val deletedSettlementIdsObj = JSONObject()
        val flightObj = JSONObject()
        val trainObj = JSONObject()

        for ((path, rec) in records) {
            val col = path.substringBefore("/", "")
            val docId = path.substringAfter("/", "")
            val isDeleted = rec.fields["deleted"] as? Boolean == true
            val jStr = (rec.fields["j"] as? String)?.takeIf { it.isNotBlank() }

            when (col) {
                "members" -> if (!isDeleted && jStr != null) {
                    runCatching { JSONObject(jStr) }.getOrNull()?.let { membersArr.put(it) }
                }

                "expenses" -> if (isDeleted) {
                    val ts = (rec.fields["deletedAtMs"] as? Number)?.toLong() ?: 1L
                    if (docId.isNotBlank()) deletedExpenseIdsObj.put(docId, ts)
                } else if (jStr != null) {
                    runCatching { JSONObject(jStr) }.getOrNull()?.let { wrapper ->
                        wrapper.optJSONObject("e")?.let { expensesArr.put(it) }
                        wrapper.optJSONArray("s")?.let { sArr ->
                            for (i in 0 until sArr.length()) {
                                sArr.optJSONObject(i)?.let { splitsArr.put(it) }
                            }
                        }
                    }
                }

                "settlements" -> if (isDeleted) {
                    val ts = (rec.fields["deletedAtMs"] as? Number)?.toLong() ?: 1L
                    if (docId.isNotBlank()) deletedSettlementIdsObj.put(docId, ts)
                } else if (jStr != null) {
                    runCatching { JSONObject(jStr) }.getOrNull()?.let { settlementsArr.put(it) }
                }

                "extras" -> when {
                    docId.startsWith("flight_") -> {
                        val k = (rec.fields["k"] as? String)?.takeIf { it.isNotBlank() }
                        val rawJ = rec.fields["j"] as? String
                        if (k != null && rawJ != null) flightObj.put(k, rawJ)
                    }

                    docId.startsWith("train_") -> {
                        val k = (rec.fields["k"] as? String)?.takeIf { it.isNotBlank() }
                        val rawJ = rec.fields["j"] as? String
                        if (k != null && rawJ != null) trainObj.put(k, rawJ)
                    }

                    path == REVISIONS_PATH && jStr != null -> {
                        runCatching { JSONArray(jStr) }.getOrNull()?.let { revArr ->
                            root.put(ExpenseVersionSync.KEY_REVISIONS, revArr)
                        }
                    }
                }
            }
        }

        root.put("members", membersArr)
        root.put("expenses", expensesArr)
        root.put("splits", splitsArr)
        root.put("settlements", settlementsArr)
        root.put("deletedExpenseIds", deletedExpenseIdsObj)
        root.put("deletedSettlementIds", deletedSettlementIdsObj)
        root.put("flightVaultByPnr", flightObj)
        root.put("trainSnapshotByPnr", trainObj)
        root.put("memberPresenceByPhone", JSONObject())

        return runCatching {
            CloudGroupSyncRepository.decodeGroupLedgerDocument(root.toString())
        }.getOrNull()
    }

    fun diff(base: Split?, merged: Split): List<CloudRecord> {
        val writes = ArrayList<CloudRecord>()
        for ((path, rec) in merged.records) {
            if (path == META_PATH || path == REVISIONS_PATH) continue
            val mergedKey = merged.keys[path]
            val baseKey = base?.keys?.get(path)
            if (baseKey == DELETED_KEY && mergedKey != DELETED_KEY) continue
            if (baseKey != mergedKey) {
                writes.add(rec)
            }
        }
        val metaChanged = base?.keys?.get(META_PATH) != merged.keys[META_PATH]
        if (writes.isEmpty() && !metaChanged) return emptyList()

        val hasExpenseWrite = writes.any { it.path.startsWith("expenses/") }
        merged.records[META_PATH]?.let { writes.add(it) }
        if (hasExpenseWrite) {
            merged.records[REVISIONS_PATH]?.let { writes.add(it) }
        }
        return writes
    }
}
