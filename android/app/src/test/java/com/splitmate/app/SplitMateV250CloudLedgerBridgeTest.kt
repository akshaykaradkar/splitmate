package com.splitmate.app

import com.splitmate.app.data.CloudGroupLedgerDocument
import com.splitmate.app.data.CloudGroupSyncRepository
import com.splitmate.app.data.ExpenseEntity
import com.splitmate.app.data.ExpenseGroupEntity
import com.splitmate.app.data.ExpenseSplitEntity
import com.splitmate.app.data.GroupMemberEntity
import com.splitmate.app.data.cloud.CloudLedgerBridge
import com.splitmate.app.data.cloud.CloudRecord
import com.splitmate.app.data.cloud.LedgerRecordCodec
import kotlinx.coroutines.runBlocking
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
class SplitMateV250CloudLedgerBridgeTest {

    private val groupId = "grp_bridge_1"
    private val phoneA = "9876543210"
    private val phoneB = "9876543211"

    private lateinit var server: FakeCloudServer
    private lateinit var gatewayA: FakeCloudLedgerGateway
    private lateinit var gatewayB: FakeCloudLedgerGateway
    private var clockMs: Long = 100_000L
    private lateinit var bridgeA: CloudLedgerBridge
    private lateinit var bridgeB: CloudLedgerBridge

    @Before
    fun setup() {
        CloudGroupSyncRepository.resetInMemoryStateForTests()
        server = FakeCloudServer()
        gatewayA = FakeCloudLedgerGateway(server)
        gatewayB = FakeCloudLedgerGateway(server)
        clockMs = 100_000L
        bridgeA = CloudLedgerBridge(gatewayA) { clockMs }
        bridgeB = CloudLedgerBridge(gatewayB) { clockMs }
    }

    @After
    fun tearDown() {
        CloudGroupSyncRepository.resetInMemoryStateForTests()
    }

    private fun baseDoc(): CloudGroupLedgerDocument {
        val group = ExpenseGroupEntity(groupId, "Coorg", "INR", "Terrain", false, 1000L)
        val members = listOf(
            GroupMemberEntity("m_a", groupId, "Alice", "a", isCurrentUser = true, upiId = "${phoneA}@upi", userPhone = phoneA),
            GroupMemberEntity("m_b", groupId, "Bob", "b", isCurrentUser = false, upiId = "${phoneB}@upi", userPhone = phoneB)
        )
        return CloudGroupLedgerDocument(
            group = group,
            members = members,
            expenses = emptyList(),
            splits = emptyList(),
            settlements = emptyList(),
            updatedAtEpochMs = 1000L,
            organizerPhone10 = phoneA,
            joinCode6 = "AB34CD"
        )
    }

    private fun makeExpense(
        id: String,
        title: String,
        cents: Long,
        payer: String = "m_a",
        rowVersion: Long = 0L
    ): Pair<ExpenseEntity, List<ExpenseSplitEntity>> {
        val e = ExpenseEntity(
            expenseId = id,
            groupId = groupId,
            title = title,
            payerId = payer,
            baseSubtotalCents = cents,
            taxCents = 0L,
            tipCents = 0L,
            totalAmountCents = cents,
            lockedMultiplier = 1.0,
            unassignedBaseCents = 0L,
            currencyCode = "INR",
            lockedExchangeRate = 1.0,
            createdAt = 2000L,
            rowVersion = rowVersion
        )
        val half = cents / 2
        val splits = listOf(
            ExpenseSplitEntity("${id}_sa", id, "m_a", half, half),
            ExpenseSplitEntity("${id}_sb", id, "m_b", cents - half, cents - half)
        )
        return e to splits
    }

    private suspend fun syncPhone(
        local: CloudGroupLedgerDocument,
        phone: String,
        bridge: CloudLedgerBridge
    ): Pair<CloudGroupLedgerDocument, Boolean?> {
        val base = bridge.snapshot(groupId)
        val merged = CloudGroupSyncRepository.mergeGroupLedgerDocuments(local, base?.doc, phone)
        val pushed = bridge.push(groupId, base, merged)
        return merged to pushed
    }

    @Test
    fun `BR_01 phone A adds expense and syncs then phone B gets it with zero writes`() = runBlocking {
        var docA = baseDoc()
        var docB = baseDoc()
        val (e1, s1) = makeExpense("exp_1", "Coffee", 4000L)
        docA = docA.copy(expenses = listOf(e1), splits = s1, updatedAtEpochMs = 2000L)

        val (mergedA, okA) = syncPhone(docA, phoneA, bridgeA)
        docA = mergedA
        assertEquals(true, okA)
        val writesAfterA = server.writeCount
        assertTrue(writesAfterA > 0)

        server.resetWriteCount()
        val (mergedB, okB) = syncPhone(docB, phoneB, bridgeB)
        docB = mergedB
        assertEquals(true, okB)
        assertEquals(0, server.writeCount)
        assertEquals(listOf("exp_1"), docB.expenses.map { it.expenseId })
    }

    @Test
    fun `BR_02 five additional sync rounds across both phones cause zero writes`() = runBlocking {
        var docA = baseDoc()
        var docB = baseDoc()
        val (e1, s1) = makeExpense("exp_1", "Lunch", 8000L)
        docA = docA.copy(expenses = listOf(e1), splits = s1, updatedAtEpochMs = 2000L)
        docA = syncPhone(docA, phoneA, bridgeA).first
        docB = syncPhone(docB, phoneB, bridgeB).first

        server.resetWriteCount()
        repeat(5) {
            clockMs += 120_000L
            docA = syncPhone(docA, phoneA, bridgeA).first
            docB = syncPhone(docB, phoneB, bridgeB).first
        }
        assertEquals(0, server.writeCount)
    }

    @Test
    fun `BR_03 offline device gets null snapshot null push and uploads once online`() = runBlocking {
        var docA = baseDoc()
        val (e1, s1) = makeExpense("exp_off", "Toll", 3000L)
        docA = docA.copy(expenses = listOf(e1), splits = s1, updatedAtEpochMs = 2000L)

        gatewayA.online = false
        assertNull(bridgeA.snapshot(groupId))
        val (mergedOffline, okOffline) = syncPhone(docA, phoneA, bridgeA)
        docA = mergedOffline
        assertNull(okOffline)
        assertEquals(0, server.writeCount)

        gatewayA.online = true
        val (mergedOnline, okOnline) = syncPhone(docA, phoneA, bridgeA)
        docA = mergedOnline
        assertEquals(true, okOnline)
        assertTrue(server.records(groupId).containsKey("expenses/exp_off"))
    }

    @Test
    fun `BR_04 concurrent offline expenses on A and B converge on both and cloud`() = runBlocking {
        val (e1, s1) = makeExpense("exp_a", "Fuel", 12000L, payer = "m_a")
        val (e2, s2) = makeExpense("exp_b", "Snacks", 6000L, payer = "m_b")
        var docA = baseDoc().copy(expenses = listOf(e1), splits = s1, updatedAtEpochMs = 2000L)
        var docB = baseDoc().copy(expenses = listOf(e2), splits = s2, updatedAtEpochMs = 2500L)

        docA = syncPhone(docA, phoneA, bridgeA).first
        docB = syncPhone(docB, phoneB, bridgeB).first
        docA = syncPhone(docA, phoneA, bridgeA).first

        assertEquals(setOf("exp_a", "exp_b"), docA.expenses.map { it.expenseId }.toSet())
        assertEquals(setOf("exp_a", "exp_b"), docB.expenses.map { it.expenseId }.toSet())
        assertTrue(server.records(groupId).containsKey("expenses/exp_a"))
        assertTrue(server.records(groupId).containsKey("expenses/exp_b"))
    }

    @Test
    fun `BR_05 higher rowVersion wins merge and rejected lower-version push returns false without throwing`() = runBlocking {
        val (eHigh, sHigh) = makeExpense("exp_v", "Stay", 20000L, rowVersion = 5L)
        val (eLow, sLow) = makeExpense("exp_v", "Stay", 15000L, rowVersion = 2L)
        var docA = baseDoc().copy(expenses = listOf(eHigh), splits = sHigh, updatedAtEpochMs = 3000L)
        var docB = baseDoc().copy(expenses = listOf(eLow), splits = sLow, updatedAtEpochMs = 2000L)

        docA = syncPhone(docA, phoneA, bridgeA).first
        docB = syncPhone(docB, phoneB, bridgeB).first
        assertEquals(20000L, docB.expenses.single().totalAmountCents)
        assertEquals(5L, docB.expenses.single().rowVersion)

        // Direct push of a stale lower version against stored v5 must be rejected gracefully (false, no throw).
        val baseWithV5 = bridgeB.snapshot(groupId)
        val staleDoc = docB.copy(expenses = listOf(eLow), splits = sLow)
        val pushStale = bridgeB.push(groupId, baseWithV5, staleDoc)
        assertEquals(false, pushStale)
    }

    @Test
    fun `BR_06 delete on A and edit on B converges to tombstone everywhere`() = runBlocking {
        val (e1, s1) = makeExpense("exp_del", "Tickets", 10000L, rowVersion = 1L)
        var docA = baseDoc().copy(expenses = listOf(e1), splits = s1, updatedAtEpochMs = 2000L)
        var docB = docA
        docA = syncPhone(docA, phoneA, bridgeA).first
        docB = syncPhone(docB, phoneB, bridgeB).first

        docA = docA.copy(
            expenses = emptyList(),
            splits = emptyList(),
            deletedExpenseIds = mapOf("exp_del" to 4000L),
            updatedAtEpochMs = 4000L
        )
        val (eEdited, sEdited) = makeExpense("exp_del", "Tickets Edited", 14000L, rowVersion = 2L)
        docB = docB.copy(expenses = listOf(eEdited), splits = sEdited, updatedAtEpochMs = 4500L)

        docA = syncPhone(docA, phoneA, bridgeA).first
        docB = syncPhone(docB, phoneB, bridgeB).first

        assertTrue(docA.expenses.isEmpty())
        assertTrue(docB.expenses.isEmpty())
        assertTrue("exp_del" in docB.deletedExpenseIds)
        val serverRec = server.records(groupId)["expenses/exp_del"]
        assertNotNull(serverRec)
        assertEquals(true, serverRec!!.fields["deleted"])
    }

    @Test
    fun `BR_07 repeat guard suppresses identical re-push within 60s and allows after`() = runBlocking {
        val (e1, s1) = makeExpense("exp_rep", "Tea", 1000L)
        val doc = baseDoc().copy(expenses = listOf(e1), splits = s1, updatedAtEpochMs = 2000L)
        val base1 = bridgeA.snapshot(groupId)!!
        clockMs = 100_000L
        assertEquals(true, bridgeA.push(groupId, base1, doc))

        // Simulate another phone overwriting exp_rep while keeping meta identical.
        val (eChanged, sChanged) = makeExpense("exp_rep", "Tea", 2500L)
        val otherSplit = LedgerRecordCodec.split(
            doc.copy(expenses = listOf(eChanged), splits = sChanged)
        )
        server.write(groupId, listOf(otherSplit.records.getValue("expenses/exp_rep")))
        server.resetWriteCount()

        clockMs = 130_000L
        val midBase = bridgeA.snapshot(groupId)!!
        assertEquals(true, bridgeA.push(groupId, midBase, doc))
        assertEquals(0, server.writeCount)

        // Past the 60s window, the identical content push is allowed and restores 1000L.
        clockMs = 170_000L
        val lateBase = bridgeA.snapshot(groupId)!!
        assertEquals(true, bridgeA.push(groupId, lateBase, doc))
        assertEquals(setOf("expenses/exp_rep", LedgerRecordCodec.META_PATH).size, server.writeCount)
        assertEquals(
            1000L,
            (server.records(groupId).getValue("expenses/exp_rep").fields["totalAmountCents"] as Number).toLong()
        )
    }

    @Test
    fun `BR_09 members with a blank upiId are normalised once and then stay quiet`() = runBlocking {
        val blankDoc = baseDoc().let { d ->
            val (e1, s1) = makeExpense("exp_blank_upi", "Snacks", 3000L)
            d.copy(
                members = d.members.map { it.copy(upiId = "") },
                expenses = listOf(e1),
                splits = s1,
                updatedAtEpochMs = 2000L
            )
        }
        var docA = blankDoc
        var docB = blankDoc.copy(expenses = emptyList(), splits = emptyList())

        docA = syncPhone(docA, phoneA, bridgeA).first
        docB = syncPhone(docB, phoneB, bridgeB).first
        docA = syncPhone(docA, phoneA, bridgeA).first

        server.resetWriteCount()
        repeat(3) {
            docA = syncPhone(docA, phoneA, bridgeA).first
            docB = syncPhone(docB, phoneB, bridgeB).first
        }
        assertEquals(0, server.writeCount)
    }

    @Test
    fun `BR_08 failing path returns false and succeeds on retry`() = runBlocking {
        val (e1, s1) = makeExpense("exp_fail", "Cab", 5000L)
        val doc = baseDoc().copy(expenses = listOf(e1), splits = s1, updatedAtEpochMs = 2000L)
        val base = bridgeA.snapshot(groupId)

        server.failingPaths.add("expenses/exp_fail")
        assertEquals(false, bridgeA.push(groupId, base, doc))
        assertFalse(server.records(groupId).containsKey("expenses/exp_fail"))

        server.failingPaths.clear()
        val retryBase = bridgeA.snapshot(groupId)
        assertEquals(true, bridgeA.push(groupId, retryBase, doc))
        assertTrue(server.records(groupId).containsKey("expenses/exp_fail"))
    }
}
