package com.splitmate.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.splitmate.app.data.CloudGroupLedgerDocument
import com.splitmate.app.data.CloudGroupSyncRepository
import com.splitmate.app.data.ExpenseEntity
import com.splitmate.app.data.ExpenseGroupEntity
import com.splitmate.app.data.ExpenseSplitEntity
import com.splitmate.app.data.GroupMemberEntity
import com.splitmate.app.data.SplitMateDao
import com.splitmate.app.data.SplitMateRoomDatabase
import com.splitmate.app.data.UserProfileEntity
import com.splitmate.app.data.cloud.AccountSession
import com.splitmate.app.data.cloud.AuthGateway
import com.splitmate.app.data.cloud.CloudGroupRef
import com.splitmate.app.data.cloud.CloudLedgerBridge
import com.splitmate.app.data.cloud.LedgerRecordCodec
import com.splitmate.app.data.cloud.LiveSyncStatus
import com.splitmate.app.data.cloud.PhoneClaimState
import com.splitmate.app.data.cloud.SignInResult
import com.splitmate.app.ui.SplitMateViewModel
import com.splitmate.app.ui.account.liveSyncLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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

/**
 * Phone-number invites through Firebase: the inviter's phone writes one invite per member with a
 * phone number; the invitee's phone claims its number, picks the invite up and joins the trip.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SplitMateV250CloudPhoneInviteTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val phoneA = "9876543210"
    private val phoneB = "9876543211"
    private val phoneC = "9876543212"
    private val phoneE = "9876543214"
    private val openDbs = mutableListOf<SplitMateRoomDatabase>()
    private val testDispatcher = StandardTestDispatcher()

    private lateinit var server: FakeCloudServer
    private lateinit var gatewayA: FakeCloudLedgerGateway
    private lateinit var gatewayB: FakeCloudLedgerGateway

    private class FakeAuth(initial: AccountSession? = null) : AuthGateway {
        private val _session = MutableStateFlow(initial)
        override val session: StateFlow<AccountSession?> = _session.asStateFlow()
        override suspend fun signInWithGoogle(activityContext: Context): SignInResult = SignInResult.Cancelled
        override suspend fun signOut() {
            _session.value = null
        }
    }

    @Before
    fun setup() {
        CloudGroupSyncRepository.resetInMemoryStateForTests()
        CloudGroupSyncRepository.ntfyDisabledForTests = true
        CloudGroupSyncRepository.init(context)
        server = FakeCloudServer()
        gatewayA = FakeCloudLedgerGateway(server, uid = "uid_a")
        gatewayB = FakeCloudLedgerGateway(server, uid = "uid_b")
    }

    @After
    fun tearDown() {
        CloudGroupSyncRepository.cloudLedger = null
        CloudGroupSyncRepository.ntfyDisabledForTests = false
        CloudGroupSyncRepository.resetInMemoryStateForTests()
        openDbs.forEach { it.close() }
        openDbs.clear()
    }

    private fun newDb(): SplitMateDao {
        val db = Room.inMemoryDatabaseBuilder(context, SplitMateRoomDatabase::class.java)
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .allowMainThreadQueries()
            .build()
        openDbs.add(db)
        return db.dao()
    }

    private fun codeFor(gid: String): String = CloudGroupSyncRepository.deriveGroupJoinCode6(gid)

    private fun members(gid: String): List<GroupMemberEntity> = listOf(
        GroupMemberEntity("m_a", gid, "Alice", "a", isCurrentUser = true, upiId = "${phoneA}@upi", userPhone = phoneA, inviteStatus = "JOINED"),
        GroupMemberEntity("m_b", gid, "Bob", "b", isCurrentUser = false, upiId = "${phoneB}@upi", userPhone = phoneB, inviteStatus = "PENDING"),
        GroupMemberEntity("m_c", gid, "Chitra", "c", isCurrentUser = false, upiId = "${phoneC}@upi", userPhone = phoneC, inviteStatus = "DECLINED"),
        GroupMemberEntity("m_d", gid, "Dev", "d", isCurrentUser = false, upiId = "", userPhone = "", inviteStatus = "JOINED"),
        GroupMemberEntity("m_e", gid, "Esha", "e", isCurrentUser = false, upiId = "${phoneE}@upi", userPhone = phoneE, inviteStatus = "JOINED")
    )

    private fun expense(gid: String) = ExpenseEntity(
        expenseId = "exp_$gid",
        groupId = gid,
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

    private fun splits(gid: String) = listOf(
        ExpenseSplitEntity("sp_1_$gid", "exp_$gid", "m_a", 3000L, 3000L),
        ExpenseSplitEntity("sp_2_$gid", "exp_$gid", "m_b", 3000L, 3000L)
    )

    /** Alice's phone: a trip with Bob invited by number, synced to the fake server as uid_a. */
    private suspend fun aliceCreatesAndSyncs(gid: String): SplitMateDao {
        val dao = newDb()
        dao.insertGroup(ExpenseGroupEntity(gid, "Goa", "INR", "Flight", false, 1000L))
        dao.insertMembers(members(gid))
        dao.insertExpenseWithSplits(expense(gid), splits(gid))
        server.seedGroupDoc(
            groupId = gid,
            name = "Goa",
            joinCode6 = codeFor(gid),
            memberUids = listOf("uid_a"),
            organizerUids = listOf("uid_a")
        )
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gatewayA)
        val doc = CloudGroupSyncRepository.syncGroupWithCloud(
            context = context,
            dao = dao,
            groupId = gid,
            localUserPhone10 = phoneA,
            localUserName = "Alice",
            isLocalMutation = true
        )
        assertNotNull(doc)
        return dao
    }

    private fun TestScope.awaitUntil(message: String, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            advanceUntilIdle()
            if (predicate()) return
            Thread.sleep(20L)
        }
        advanceUntilIdle()
        assertTrue(predicate(), message)
    }

    @Test
    fun `PI_01 inviter sync writes one invite per pending member with a phone, skips self, joined, declined and no-phone, and writes it only once`() =
        runBlocking {
            val gid = "grp_inv_1"
            val dao = aliceCreatesAndSyncs(gid)

            assertTrue(server.inviteExists(phoneB, gid))
            assertFalse(server.inviteExists(phoneA, gid), "No invite for the inviter's own number")
            assertFalse(server.inviteExists(phoneC, gid), "No invite for a member who declined")
            assertFalse(server.inviteExists(phoneE, gid), "No invite for a member who already joined")
            assertEquals(1, server.inviteWriteCount)

            repeat(2) {
                CloudGroupSyncRepository.syncGroupWithCloud(
                    context = context,
                    dao = dao,
                    groupId = gid,
                    localUserPhone10 = phoneA,
                    localUserName = "Alice",
                    isLocalMutation = false
                )
            }
            assertEquals(1, server.inviteWriteCount, "Repeat syncs must not rewrite the invite")
        }

    @Test
    fun `PI_02 invitee with an empty phone claims the number, receives the trip as a pending invite and uses up the invite`() =
        runBlocking {
            val gid = "grp_inv_2"
            aliceCreatesAndSyncs(gid)

            CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gatewayB)
            val bobDao = newDb()
            val summary = CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(
                context = context,
                dao = bobDao,
                phone10 = phoneB
            )

            assertEquals("uid_b", server.phoneOwner(phoneB))
            assertEquals(PhoneClaimState.OWNED, gatewayB.phoneClaim.value)
            assertEquals(1, summary.cloudInvitedGroupsCount)
            assertEquals(0, summary.cloudRestoredGroupsCount, "An invite is not a restore")
            assertEquals(1, summary.discoveredPendingInvitesCount)

            assertNotNull(bobDao.getGroupById(gid))
            val bob = bobDao.getMembersForGroup(gid).first { it.userPhone == phoneB }
            assertTrue(bob.isCurrentUser)
            assertEquals("PENDING", bob.inviteStatus.uppercase())
            assertEquals(1, bobDao.getExpensesForGroup(gid).size)
            assertEquals(2, bobDao.getSplitsForGroup(gid).size)

            assertEquals(listOf("uid_a", "uid_b"), server.groupDoc(gid)?.memberUids)
            assertFalse(server.inviteExists(phoneB, gid), "The invite is deleted once the trip is joined")
        }

    @Test
    fun `PI_03 number already claimed by another account gets no invites and Settings says so`() = runBlocking {
        val gid = "grp_inv_3"
        aliceCreatesAndSyncs(gid)
        server.claimPhone("uid_other", phoneB)

        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gatewayB)
        val bobDao = newDb()
        val summary = CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(
            context = context,
            dao = bobDao,
            phone10 = phoneB
        )

        assertEquals(PhoneClaimState.TAKEN, gatewayB.phoneClaim.value)
        assertEquals(0, summary.cloudInvitedGroupsCount)
        assertNull(bobDao.getGroupById(gid))
        assertEquals(listOf("uid_a"), server.groupDoc(gid)?.memberUids)
        assertTrue(server.inviteExists(phoneB, gid))

        assertEquals(
            "Live sync is on for 1 trip. Your phone number is linked to another Google account, so invites by number will not arrive here.",
            liveSyncLine(LiveSyncStatus.Active(1, 1), notUploaded = 0, phoneTaken = true)
        )
        assertEquals(
            "Live sync is on for 1 trip. 2 records not uploaded yet. Your phone number is linked to another Google account, so invites by number will not arrive here.",
            liveSyncLine(LiveSyncStatus.Active(1, 1), notUploaded = 2, phoneTaken = true)
        )
        assertNull(liveSyncLine(LiveSyncStatus.SignedOut, notUploaded = 0, phoneTaken = true))
    }

    @Test
    fun `PI_04 removing a member withdraws the invite`() = runBlocking {
        val gid = "grp_inv_4"
        val dao = aliceCreatesAndSyncs(gid)
        assertTrue(server.inviteExists(phoneB, gid))

        dao.deleteMemberById("m_b")
        val doc = CloudGroupSyncRepository.syncGroupWithCloud(
            context = context,
            dao = dao,
            groupId = gid,
            localUserPhone10 = phoneA,
            localUserName = "Alice",
            additionalDeletedMemberIds = mapOf("m_b" to System.currentTimeMillis()),
            additionalRemovedMemberPhones = mapOf(phoneB to System.currentTimeMillis()),
            isLocalMutation = true
        )
        assertNotNull(doc)
        assertFalse(server.inviteExists(phoneB, gid), "A removed member's invite must be withdrawn")

        // Bob's phone must not get the trip any more.
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gatewayB)
        val bobDao = newDb()
        CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(context = context, dao = bobDao, phone10 = phoneB)
        assertNull(bobDao.getGroupById(gid))
        assertEquals(listOf("uid_a"), server.groupDoc(gid)?.memberUids)
    }

    @Test
    fun `PI_05 an invite to a trip this phone left is ignored, and a non-member cannot publish invites`() = runBlocking {
        val gid = "grp_inv_5"
        aliceCreatesAndSyncs(gid)

        // A non-member (uid_b before joining) cannot write an invite, even with the right code.
        assertFalse(
            gatewayB.publishInvite(phoneC, CloudGroupRef(gid, codeFor(gid), "Goa", "INR"), "Bob"),
            "Only members of the trip may invite"
        )
        // A member cannot write one with a wrong code either.
        assertFalse(gatewayA.publishInvite(phoneC, CloudGroupRef(gid, "ZZ99ZZ", "Goa", "INR"), "Alice"))
        assertFalse(server.inviteExists(phoneC, gid))

        // Bob's phone remembers that he left this trip.
        CloudGroupSyncRepository.recordLocalTombstones(
            context = context,
            groupId = gid,
            removedMemberPhones = mapOf(phoneB to System.currentTimeMillis())
        )
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gatewayB)
        val bobDao = newDb()
        val summary = CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(
            context = context,
            dao = bobDao,
            phone10 = phoneB
        )
        assertEquals(0, summary.cloudInvitedGroupsCount)
        assertNull(bobDao.getGroupById(gid))
        assertEquals(listOf("uid_a"), server.groupDoc(gid)?.memberUids)
    }

    @Test
    fun `PI_06 an invite that arrives while the app is open is picked up by the ViewModel`() {
        Dispatchers.setMain(testDispatcher)
        try {
            runTest(testDispatcher) {
                val gid = "grp_inv_6"
                val bobDao = newDb()
                bobDao.upsertUserProfile(
                    UserProfileEntity(
                        name = "Bob",
                        avatarSeed = "Bob|Neutral|open-peeps|Buckwheat",
                        countryName = "India",
                        currencyCode = "INR",
                        currencySymbol = "₹",
                        upiId = "${phoneB}@upi",
                        userPhone = phoneB,
                        isPhoneVerified = true
                    )
                )
                val vm = SplitMateViewModel(
                    dao = bobDao,
                    ioDispatcher = testDispatcher,
                    appContext = context,
                    authGateway = FakeAuth(AccountSession("uid_b", "Bob", "bob@example.com")),
                    cloudLedgerGateway = gatewayB
                )
                awaitUntil("Bob's phone should claim its number after sign-in") {
                    gatewayB.phoneClaim.value == PhoneClaimState.OWNED
                }
                assertTrue(vm.uiState.value.groups.none { it.groupId == gid })

                // Alice invites Bob: the trip, its ledger and the invite appear on the server.
                server.seedGroupDoc(
                    groupId = gid,
                    name = "Goa",
                    joinCode6 = codeFor(gid),
                    memberUids = listOf("uid_a"),
                    organizerUids = listOf("uid_a")
                )
                val ledger = CloudGroupLedgerDocument(
                    group = ExpenseGroupEntity(gid, "Goa", "INR", "Flight", false, 1000L),
                    members = members(gid).map { it.copy(isCurrentUser = false) },
                    expenses = listOf(expense(gid).copy(syncStatus = "SYNCED")),
                    splits = splits(gid),
                    settlements = emptyList(),
                    updatedAtEpochMs = 3000L,
                    joinCode6 = codeFor(gid)
                )
                server.write(gid, LedgerRecordCodec.split(ledger).records.values.toList())
                assertTrue(server.publishInvite("uid_a", phoneB, CloudGroupRef(gid, codeFor(gid), "Goa", "INR")))

                gatewayB.emitInviteChange()
                awaitUntil("The invited trip should appear on Bob's phone") {
                    vm.uiState.value.groups.any { it.groupId == gid }
                }
                val bob = bobDao.getMembersForGroup(gid).first { it.userPhone == phoneB }
                assertEquals("PENDING", bob.inviteStatus.uppercase())
                assertTrue("uid_b" in server.groupDoc(gid)!!.memberUids)
                assertFalse(server.inviteExists(phoneB, gid))
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}
