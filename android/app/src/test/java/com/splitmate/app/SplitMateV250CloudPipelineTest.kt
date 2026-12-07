package com.splitmate.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.splitmate.app.data.CloudGroupSyncRepository
import com.splitmate.app.data.ExpenseEntity
import com.splitmate.app.data.ExpenseGroupEntity
import com.splitmate.app.data.ExpenseSplitEntity
import com.splitmate.app.data.GroupMemberEntity
import com.splitmate.app.data.SplitMateDao
import com.splitmate.app.data.SplitMateRoomDatabase
import com.splitmate.app.data.cloud.CloudLedgerBridge
import com.splitmate.app.data.cloud.LedgerRecordCodec
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Full [CloudGroupSyncRepository.syncGroupWithCloud] pipeline tests with in-memory Room and
 * [FakeCloudLedgerGateway].
 *
 * Note: Both in-memory DBs share the process-wide [CloudGroupSyncRepository] tombstone/prefs state;
 * delete propagation across independent phones is covered by [SplitMateV250CloudLedgerBridgeTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SplitMateV250CloudPipelineTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val groupId = "grp_pipeline_1"
    private val phoneA = "9876543210"
    private val phoneB = "9876543211"

    private val openDbs = mutableListOf<SplitMateRoomDatabase>()
    private lateinit var server: FakeCloudServer
    private lateinit var gateway: FakeCloudLedgerGateway

    @Before
    fun setup() {
        CloudGroupSyncRepository.resetInMemoryStateForTests()
        CloudGroupSyncRepository.init(context)
        server = FakeCloudServer()
        gateway = FakeCloudLedgerGateway(server)
    }

    @After
    fun tearDown() {
        CloudGroupSyncRepository.resetInMemoryStateForTests()
        openDbs.forEach { it.close() }
        openDbs.clear()
    }

    private fun newDb(): SplitMateDao {
        val db = Room.inMemoryDatabaseBuilder(context, SplitMateRoomDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        openDbs.add(db)
        return db.dao()
    }

    private suspend fun seedGroupAndMembers(dao: SplitMateDao, withPendingExpense: Boolean) {
        dao.insertGroup(ExpenseGroupEntity(groupId, "Manali", "INR", "Terrain", false, 1000L))
        dao.insertMembers(
            listOf(
                GroupMemberEntity("m_a", groupId, "Alice", "a", isCurrentUser = true, upiId = "${phoneA}@upi", userPhone = phoneA),
                GroupMemberEntity("m_b", groupId, "Bob", "b", isCurrentUser = false, upiId = "${phoneB}@upi", userPhone = phoneB)
            )
        )
        if (withPendingExpense) {
            val exp = ExpenseEntity(
                expenseId = "exp_pipe_1",
                groupId = groupId,
                title = "Cab",
                payerId = "m_a",
                baseSubtotalCents = 6000L,
                taxCents = 0L,
                tipCents = 0L,
                totalAmountCents = 6000L,
                lockedMultiplier = 1.0,
                unassignedBaseCents = 0L,
                currencyCode = "INR",
                lockedExchangeRate = 1.0,
                syncStatus = "PENDING",
                createdAt = 2000L
            )
            val splits = listOf(
                ExpenseSplitEntity("sp_1", "exp_pipe_1", "m_a", 3000L, 3000L),
                ExpenseSplitEntity("sp_2", "exp_pipe_1", "m_b", 3000L, 3000L)
            )
            dao.insertExpenseWithSplits(exp, splits)
        }
    }

    @Test
    fun `PL_01 cloudLedger null preserves existing behaviour and leaves PENDING expense PENDING`() = runBlocking {
        val dao = newDb()
        seedGroupAndMembers(dao, withPendingExpense = true)
        CloudGroupSyncRepository.cloudLedger = null

        val doc = CloudGroupSyncRepository.syncGroupWithCloud(
            context = context,
            dao = dao,
            groupId = groupId,
            localUserPhone10 = phoneA,
            localUserName = "Alice",
            isLocalMutation = true
        )
        assertNotNull(doc)
        assertEquals("PENDING", dao.getExpensesForGroup(groupId).single().syncStatus)
        assertEquals(0, server.writeCount)
    }

    @Test
    fun `PL_02 online sync uploads PENDING expense and meta and marks row SYNCED`() = runBlocking {
        val dao = newDb()
        seedGroupAndMembers(dao, withPendingExpense = true)
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gateway)

        val doc = CloudGroupSyncRepository.syncGroupWithCloud(
            context = context,
            dao = dao,
            groupId = groupId,
            localUserPhone10 = phoneA,
            localUserName = "Alice",
            isLocalMutation = true
        )
        assertNotNull(doc)
        val cloud = server.records(groupId)
        assertTrue(cloud.containsKey("expenses/exp_pipe_1"))
        assertTrue(cloud.containsKey(LedgerRecordCodec.META_PATH))
        assertEquals("SYNCED", dao.getExpensesForGroup(groupId).single().syncStatus)
    }

    @Test
    fun `PL_03 second in-memory DB pulls expense and splits from shared server`() = runBlocking {
        val daoA = newDb()
        seedGroupAndMembers(daoA, withPendingExpense = true)
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gateway)
        CloudGroupSyncRepository.syncGroupWithCloud(
            context = context,
            dao = daoA,
            groupId = groupId,
            localUserPhone10 = phoneA,
            localUserName = "Alice",
            isLocalMutation = true
        )

        val daoB = newDb()
        seedGroupAndMembers(daoB, withPendingExpense = false)
        val docB = CloudGroupSyncRepository.syncGroupWithCloud(
            context = context,
            dao = daoB,
            groupId = groupId,
            localUserPhone10 = phoneB,
            localUserName = "Bob",
            isLocalMutation = false
        )
        assertNotNull(docB)
        assertEquals(listOf("exp_pipe_1"), daoB.getExpensesForGroup(groupId).map { it.expenseId })
        assertEquals(2, daoB.getSplitsForGroup(groupId).size)
    }

    @Test
    fun `PL_04 offline gateway leaves PENDING row queued then uploads once online`() = runBlocking {
        val dao = newDb()
        seedGroupAndMembers(dao, withPendingExpense = true)
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gateway)
        gateway.online = false

        CloudGroupSyncRepository.syncGroupWithCloud(
            context = context,
            dao = dao,
            groupId = groupId,
            localUserPhone10 = phoneA,
            localUserName = "Alice",
            isLocalMutation = true
        )
        assertEquals(0, server.writeCount)
        assertEquals("PENDING", dao.getExpensesForGroup(groupId).single().syncStatus)

        gateway.online = true
        CloudGroupSyncRepository.syncGroupWithCloud(
            context = context,
            dao = dao,
            groupId = groupId,
            localUserPhone10 = phoneA,
            localUserName = "Alice",
            isLocalMutation = false
        )
        assertTrue(server.records(groupId).containsKey("expenses/exp_pipe_1"))
        assertEquals("SYNCED", dao.getExpensesForGroup(groupId).single().syncStatus)
    }

    @Test
    fun `PL_05 repeat passive sync writes zero records`() = runBlocking {
        val dao = newDb()
        seedGroupAndMembers(dao, withPendingExpense = true)
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gateway)

        CloudGroupSyncRepository.syncGroupWithCloud(
            context = context,
            dao = dao,
            groupId = groupId,
            localUserPhone10 = phoneA,
            localUserName = "Alice",
            isLocalMutation = true
        )
        server.resetWriteCount()

        CloudGroupSyncRepository.syncGroupWithCloud(
            context = context,
            dao = dao,
            groupId = groupId,
            localUserPhone10 = phoneA,
            localUserName = "Alice",
            isLocalMutation = false
        )
        assertEquals(0, server.writeCount)
    }

    // ---- rc34: Firebase is the only sync ---------------------------------------------------------

    @Test
    fun `PL_06 a change stays marked as waiting while signed out and is cleared once Firebase accepts it`() = runBlocking {
        val dao = newDb()
        seedGroupAndMembers(dao, withPendingExpense = true)
        CloudGroupSyncRepository.cloudLedger = null
        CloudGroupSyncRepository.syncGroupWithCloud(
            context = context, dao = dao, groupId = groupId,
            localUserPhone10 = phoneA, localUserName = "Alice", isLocalMutation = true
        )
        assertTrue(CloudGroupSyncRepository.isGroupPendingCloudPush(context, groupId), "Nothing was uploaded, so it must stay waiting")
        assertEquals(0L, CloudGroupSyncRepository.lastConfirmedInSyncEpoch(groupId))

        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gateway)
        CloudGroupSyncRepository.syncGroupWithCloud(
            context = context, dao = dao, groupId = groupId,
            localUserPhone10 = phoneA, localUserName = "Alice", isLocalMutation = false
        )
        assertFalse(CloudGroupSyncRepository.isGroupPendingCloudPush(context, groupId))
        assertEquals("SYNCED", dao.getExpensesForGroup(groupId).single().syncStatus)
        assertTrue(CloudGroupSyncRepository.lastConfirmedInSyncEpoch(groupId) > 0L)
    }

    @Test
    fun `PL_07 the old sync server, the PIN and the sign-in code are gone from the app code`() {
        val root = java.io.File("src/main")
        val banned = listOf("ntfy.sh", "splitmate_v2_grp_", "splitmate_v2_idx_", "splitmate_v2_u_", "splitmate_v2_otp", "PhoneOtpAuthManager", "verifyPinAndRestoreCloud", "isMemberOnline")
        val hits = root.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "xml") }
            .flatMap { f -> banned.filter { f.readText().contains(it) }.map { "${f.name}: $it" } }
            .toList()
        assertTrue(hits.isEmpty(), "Still present: $hits")
    }
}
