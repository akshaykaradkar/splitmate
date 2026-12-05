package com.splitmate.app

import com.splitmate.app.data.CloudCustomCategory
import com.splitmate.app.data.CloudGroupLedgerDocument
import com.splitmate.app.data.CloudGroupSyncRepository
import com.splitmate.app.data.ExpenseEntity
import com.splitmate.app.data.ExpenseGroupEntity
import com.splitmate.app.data.ExpenseRevisionEntity
import com.splitmate.app.data.ExpenseSplitEntity
import com.splitmate.app.data.GroupMemberEntity
import com.splitmate.app.data.SettlementEntity
import com.splitmate.app.data.TripLifecycleRecord
import com.splitmate.app.data.TripLifecycleState
import com.splitmate.app.data.cloud.CloudRecord
import com.splitmate.app.data.cloud.LedgerRecordCodec
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SplitMateV250LedgerRecordCodecTest {

    @Before
    fun setup() {
        CloudGroupSyncRepository.resetInMemoryStateForTests()
    }

    @After
    fun tearDown() {
        CloudGroupSyncRepository.resetInMemoryStateForTests()
    }

    private fun richDoc(): CloudGroupLedgerDocument {
        val group = ExpenseGroupEntity(
            groupId = "grp_goa_2026",
            name = "Goa Escapade",
            currencyCode = "INR",
            iconName = "Flight",
            isDemoSeed = false,
            createdAt = 1_700_000_000_000L
        )
        val members = listOf(
            GroupMemberEntity("m_1", "grp_goa_2026", "Alice", "seed_a", isCurrentUser = true, upiId = "alice@upi", userPhone = "9876543210", inviteStatus = "JOINED"),
            GroupMemberEntity("m_2", "grp_goa_2026", "Bob", "seed_b", isCurrentUser = false, upiId = "bob@upi", userPhone = "9876543211", inviteStatus = "JOINED"),
            GroupMemberEntity("m_3", "grp_goa_2026", "Charlie", "seed_c", isCurrentUser = false, upiId = "", userPhone = "9876543212", inviteStatus = "PENDING")
        )
        val expenses = listOf(
            ExpenseEntity(
                expenseId = "exp_1",
                groupId = "grp_goa_2026",
                title = "Beach Shack",
                payerId = "m_1",
                baseSubtotalCents = 10000L,
                taxCents = 500L,
                tipCents = 500L,
                totalAmountCents = 11000L,
                lockedMultiplier = 1.1,
                unassignedBaseCents = 0L,
                currencyCode = "INR",
                lockedExchangeRate = 1.0,
                syncStatus = "SYNCED",
                createdAt = 1_700_000_100_000L
            ),
            ExpenseEntity(
                expenseId = "exp_2",
                groupId = "grp_goa_2026",
                title = "Dinner",
                payerId = "m_2",
                baseSubtotalCents = 9000L,
                taxCents = 0L,
                tipCents = 0L,
                totalAmountCents = 9000L,
                lockedMultiplier = 1.0,
                unassignedBaseCents = 0L,
                currencyCode = "INR",
                lockedExchangeRate = 1.0,
                expenseCategory = "DINING",
                syncStatus = "SYNCED",
                createdAt = 1_700_000_200_000L,
                categoryRef = "custom:cat_1",
                createdByPhone = "9876543211",
                rowVersion = 4L,
                rowUpdatedBy = "m_2"
            ),
            ExpenseEntity(
                expenseId = "exp_3",
                groupId = "grp_goa_2026",
                title = "Konkan Kanya",
                payerId = "m_1",
                baseSubtotalCents = 45000L,
                taxCents = 0L,
                tipCents = 0L,
                totalAmountCents = 45000L,
                lockedMultiplier = 1.0,
                unassignedBaseCents = 0L,
                currencyCode = "INR",
                lockedExchangeRate = 1.0,
                expenseCategory = "TRAIN",
                travelPnr = "1234567890",
                providerName = "IRCTC",
                scheduledAtEpochMs = 1_700_100_000_000L,
                syncStatus = "SYNCED",
                createdAt = 1_700_000_300_000L
            )
        )
        val splits = listOf(
            ExpenseSplitEntity("s_1a", "exp_1", "m_1", 5000L, 5500L, plusOneCent = false),
            ExpenseSplitEntity("s_1b", "exp_1", "m_2", 5000L, 5500L, plusOneCent = false),
            ExpenseSplitEntity("s_2a", "exp_2", "m_1", 3000L, 3000L, plusOneCent = false),
            ExpenseSplitEntity("s_2b", "exp_2", "m_2", 3000L, 3000L, plusOneCent = false),
            ExpenseSplitEntity("s_2c", "exp_2", "m_3", 3000L, 3000L, plusOneCent = false),
            ExpenseSplitEntity("s_3a", "exp_3", "m_1", 45000L, 45000L, plusOneCent = false)
        )
        val settlements = listOf(
            SettlementEntity("set_1", "grp_goa_2026", "m_2", "Bob", "m_1", "Alice", 2500L, "INR", 1.0, "SYNCED", 1_700_000_400_000L),
            SettlementEntity("advance_1", "grp_goa_2026", "m_3", "Charlie", "m_1", "Alice", 10000L, "INR", 1.0, "SYNCED", 1_700_000_500_000L)
        )
        val categories = listOf(
            CloudCustomCategory("cat_1", "Scooter", "TwoWheeler", "LOCAL_TRANSPORT", "9876543210", 5000L)
        )
        val lifecycle = TripLifecycleRecord(
            state = TripLifecycleState.ACTIVE,
            startDateEpochMs = 1_699_000_000L,
            endDateEpochMs = 1_699_500_000L,
            updatedAtEpochMs = 5000L
        )
        val revisions = listOf(
            ExpenseRevisionEntity("rev_1", "exp_2", "grp_goa_2026", 4L, "h4", "Dinner", 9000L, "m_2", "m_2", 6000L, "remote")
        )
        return CloudGroupLedgerDocument(
            group = group,
            members = members,
            expenses = expenses,
            splits = splits,
            settlements = settlements,
            deletedExpenseIds = mapOf("exp_del_1" to 1_700_000_111L),
            flightVaultByPnr = mapOf("AI-204" to """{"pnr":"AI-204"}"""),
            trainSnapshotByPnr = mapOf("1234567890" to """{"pnr":"1234567890"}"""),
            updatedAtEpochMs = 1_700_000_600_000L,
            memberPresenceByPhone = mapOf("9876543210" to 1_700_000_600_000L),
            organizerPhone10 = "9876543210",
            joinCode6 = "AB34CD",
            deletedMemberIds = mapOf("m_dead" to 1_700_000_333L),
            removedMemberPhones = mapOf("9111111111" to 1_700_000_444L),
            deletedSettlementIds = mapOf("set_del_1" to 1_700_000_222L),
            organizerRolesByKey = mapOf("m_1" to 5000L, "9876543210" to 5000L),
            customCategories = categories,
            tripLifecycle = lifecycle,
            revisions = revisions
        )
    }

    @Test
    fun `LRC_01 split then join preserves structural ledger hash`() {
        val doc = richDoc()
        val split = LedgerRecordCodec.split(doc)
        val rejoined = LedgerRecordCodec.join(doc.group.groupId, split.records)
        assertNotNull(rejoined)
        assertEquals(
            CloudGroupSyncRepository.computeStructuralLedgerHash(doc),
            CloudGroupSyncRepository.computeStructuralLedgerHash(rejoined!!)
        )
        assertEquals(doc.revisions.size, rejoined.revisions.size)
        assertEquals(doc.flightVaultByPnr, rejoined.flightVaultByPnr)
        assertEquals(doc.trainSnapshotByPnr, rejoined.trainSnapshotByPnr)
    }

    @Test
    fun `LRC_02 exact field-name sets on live records tombstones and meta`() {
        val doc = richDoc()
        val split = LedgerRecordCodec.split(doc)

        val liveExpense = split.records.getValue("expenses/exp_2")
        assertEquals(
            setOf("j", "title", "payerId", "totalAmountCents", "version", "deleted", "splits"),
            liveExpense.fields.keys
        )
        assertEquals(false, liveExpense.fields["deleted"])
        assertEquals(4L, liveExpense.fields["version"])

        val tombExpense = split.records.getValue("expenses/exp_del_1")
        assertEquals(true, tombExpense.fields["deleted"])
        assertEquals(LedgerRecordCodec.TOMBSTONE_VERSION, tombExpense.fields["version"])
        assertEquals(0L, tombExpense.fields["totalAmountCents"])
        assertEquals(emptyList<Map<String, Any?>>(), tombExpense.fields["splits"])

        val tombSettle = split.records.getValue("settlements/set_del_1")
        assertEquals(true, tombSettle.fields["deleted"])
        assertEquals(1L, tombSettle.fields["amountCents"])

        val meta = split.records.getValue(LedgerRecordCodec.META_PATH)
        assertEquals(setOf("j"), meta.fields.keys)
    }

    @Test
    fun `LRC_03 diff from null includes every record including meta and revisions`() {
        val doc = richDoc()
        val split = LedgerRecordCodec.split(doc)
        val allDiff = LedgerRecordCodec.diff(null, split)
        assertEquals(split.records.keys, allDiff.map { it.path }.toSet())
        assertTrue(allDiff.any { it.path == LedgerRecordCodec.META_PATH })
        assertTrue(allDiff.any { it.path == LedgerRecordCodec.REVISIONS_PATH })
    }

    @Test
    fun `LRC_04 diff against joined round-trip is empty`() {
        val doc = richDoc()
        val split = LedgerRecordCodec.split(doc)
        val joined = LedgerRecordCodec.join(doc.group.groupId, split.records)!!
        val baseSplit = LedgerRecordCodec.split(joined)
        assertTrue(LedgerRecordCodec.diff(baseSplit, split).isEmpty())
    }

    @Test
    fun `LRC_05 changing one expense produces diff with only that expense meta and revisions`() {
        val doc = richDoc()
        val baseSplit = LedgerRecordCodec.split(doc)
        val edited = doc.copy(
            expenses = doc.expenses.map {
                if (it.expenseId == "exp_1") it.copy(totalAmountCents = 12500L) else it
            }
        )
        val writes = LedgerRecordCodec.diff(baseSplit, LedgerRecordCodec.split(edited))
        assertEquals(
            setOf("expenses/exp_1", LedgerRecordCodec.META_PATH, LedgerRecordCodec.REVISIONS_PATH),
            writes.map { it.path }.toSet()
        )
    }

    @Test
    fun `LRC_06 non-structural metadata edits produce an empty diff`() {
        val doc = richDoc()
        val baseSplit = LedgerRecordCodec.split(doc)
        val cosmeticallyChanged = doc.copy(
            members = doc.members.map { it.copy(isCurrentUser = !it.isCurrentUser) },
            expenses = doc.expenses.map {
                it.copy(
                    syncStatus = "PENDING",
                    createdAt = it.createdAt + 99_999L,
                    rowUpdatedBy = "m_other"
                )
            },
            settlements = doc.settlements.map {
                it.copy(fromMemberName = "Renamed", toMemberName = "RenamedTo", syncStatus = "PENDING")
            },
            updatedAtEpochMs = doc.updatedAtEpochMs + 55_555L,
            memberPresenceByPhone = mapOf("9876543210" to doc.updatedAtEpochMs + 55_555L)
        )
        val writes = LedgerRecordCodec.diff(baseSplit, LedgerRecordCodec.split(cosmeticallyChanged))
        assertTrue(writes.isEmpty(), "Expected empty diff, got ${writes.map { it.path }}")
    }

    @Test
    fun `LRC_07 tombstoning an expense writes tombstone and meta and hides expense after join`() {
        val doc = richDoc()
        val baseSplit = LedgerRecordCodec.split(doc)
        val withDelete = doc.copy(
            expenses = doc.expenses.filterNot { it.expenseId == "exp_1" },
            splits = doc.splits.filterNot { it.expenseId == "exp_1" },
            deletedExpenseIds = doc.deletedExpenseIds + ("exp_1" to 1_700_000_999L)
        )
        val writes = LedgerRecordCodec.diff(baseSplit, LedgerRecordCodec.split(withDelete))
        assertEquals(
            setOf("expenses/exp_1", LedgerRecordCodec.META_PATH, LedgerRecordCodec.REVISIONS_PATH),
            writes.map { it.path }.toSet()
        )
        val mergedRecords = baseSplit.records.toMutableMap().apply {
            writes.forEach { put(it.path, it) }
        }
        val rejoined = LedgerRecordCodec.join(doc.group.groupId, mergedRecords)!!
        assertTrue("exp_1" in rejoined.deletedExpenseIds)
        assertFalse(rejoined.expenses.any { it.expenseId == "exp_1" })
    }

    @Test
    fun `LRC_08 unsafe ids with blanks or slashes are skipped without throwing`() {
        val base = richDoc()
        val unsafeDoc = base.copy(
            members = base.members + listOf(
                base.members.first().copy(memberId = ""),
                base.members.first().copy(memberId = "bad/member")
            ),
            expenses = base.expenses + base.expenses.first().copy(expenseId = "bad/exp"),
            settlements = base.settlements + base.settlements.first().copy(settlementId = ".."),
            deletedExpenseIds = base.deletedExpenseIds + ("__reserved__" to 1L)
        )
        val split = LedgerRecordCodec.split(unsafeDoc)
        assertFalse(split.records.keys.any { it.endsWith("/") || it.contains("bad/") || it.endsWith("..") || it.contains("__reserved__") })
    }

    @Test
    fun `LRC_09 join without meta returns null`() {
        val doc = richDoc()
        val withoutMeta = LedgerRecordCodec.split(doc).records.filterKeys { it != LedgerRecordCodec.META_PATH }
        assertNull(LedgerRecordCodec.join(doc.group.groupId, withoutMeta))

        val blankMeta = withoutMeta + (LedgerRecordCodec.META_PATH to CloudRecord(LedgerRecordCodec.META_PATH, mapOf("j" to "")))
        assertNull(LedgerRecordCodec.join(doc.group.groupId, blankMeta))
    }
}
