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
import com.splitmate.app.data.cloud.CloudRecord
import com.splitmate.app.data.SplitMateRoomDatabase
import com.splitmate.app.data.UserProfileEntity
import com.splitmate.app.data.cloud.AccountSession
import com.splitmate.app.data.cloud.AuthGateway
import com.splitmate.app.data.cloud.CloudGroupRef
import com.splitmate.app.data.cloud.CloudLedgerBridge
import com.splitmate.app.data.cloud.LedgerRecordCodec
import com.splitmate.app.data.cloud.LiveSyncStatus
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
 * Step 4 tests: restore via Firebase discover/join, join by code fallback, leave/removal closure,
 * offline leave retry, pendingUploadCount tracking, and liveSyncLine failure suffix.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SplitMateV250CloudRestoreJoinLeaveTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val phoneA = "9876543210"
    private val phoneB = "9876543211"
    private val openDbs = mutableListOf<SplitMateRoomDatabase>()
    private val testDispatcher = StandardTestDispatcher()

    private lateinit var server: FakeCloudServer
    private lateinit var gateway: FakeCloudLedgerGateway

    private class FakeAuth(initial: AccountSession? = null) : AuthGateway {
        private val _session = MutableStateFlow(initial)
        override val session: StateFlow<AccountSession?> = _session.asStateFlow()
        override suspend fun signInWithGoogle(activityContext: Context): SignInResult = SignInResult.Cancelled
        override suspend fun signOut() {
            _session.value = null
        }

        fun emit(session: AccountSession?) {
            _session.value = session
        }
    }

    @Before
    fun setup() {
        CloudGroupSyncRepository.resetInMemoryStateForTests()
        CloudGroupSyncRepository.init(context)
        server = FakeCloudServer()
        gateway = FakeCloudLedgerGateway(server)
    }

    @After
    fun tearDown() {
        CloudGroupSyncRepository.cloudLedger = null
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

    private fun sampleLedgerDoc(
        groupId: String,
        groupName: String,
        joinCode6: String,
        expenseId: String = "exp_$groupId"
    ): CloudGroupLedgerDocument {
        val group = ExpenseGroupEntity(groupId, groupName, "INR", "Terrain", false, 1000L)
        val members = listOf(
            GroupMemberEntity("m_a_$groupId", groupId, "Alice", "a", isCurrentUser = true, upiId = "${phoneA}@upi", userPhone = phoneA),
            GroupMemberEntity("m_b_$groupId", groupId, "Bob", "b", isCurrentUser = false, upiId = "${phoneB}@upi", userPhone = phoneB)
        )
        val exp = ExpenseEntity(
            expenseId = expenseId,
            groupId = groupId,
            title = "Stay",
            payerId = "m_a_$groupId",
            baseSubtotalCents = 8000L,
            taxCents = 0L,
            tipCents = 0L,
            totalAmountCents = 8000L,
            lockedMultiplier = 1.0,
            unassignedBaseCents = 0L,
            currencyCode = "INR",
            lockedExchangeRate = 1.0,
            syncStatus = "SYNCED",
            createdAt = 2000L
        )
        val splits = listOf(
            ExpenseSplitEntity("sp_1_$groupId", expenseId, "m_a_$groupId", 4000L, 4000L),
            ExpenseSplitEntity("sp_2_$groupId", expenseId, "m_b_$groupId", 4000L, 4000L)
        )
        return CloudGroupLedgerDocument(
            group = group,
            members = members,
            expenses = listOf(exp),
            splits = splits,
            settlements = emptyList(),
            updatedAtEpochMs = 3000L,
            joinCode6 = joinCode6
        )
    }

    private fun seedTripOnServer(
        groupId: String,
        groupName: String,
        joinCode6: String,
        memberUids: List<String>,
        organizerUids: List<String> = listOf(memberUids.first()),
        closed: Boolean = false
    ) {
        server.seedGroupDoc(
            groupId = groupId,
            name = groupName,
            currencyCode = "INR",
            joinCode6 = joinCode6,
            memberUids = memberUids,
            organizerUids = organizerUids,
            closed = closed,
            publishJoinCode = true
        )
        val split = LedgerRecordCodec.split(sampleLedgerDoc(groupId, groupName, joinCode6))
        server.write(groupId, split.records.values.toList())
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
    fun `RJ_01 second phone with empty DB restores a trip via discover and marks current user by phone`() = runBlocking {
        seedTripOnServer(
            groupId = "grp_restore_1",
            groupName = "Spiti Valley",
            joinCode6 = "AB34CD",
            memberUids = listOf("uid_a", "uid_b")
        )
        gateway.uid = "uid_b"
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gateway)

        val phoneBDao = newDb()
        val summary = CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(
            context = context,
            dao = phoneBDao,
            phone10 = phoneB
        )

        assertEquals(1, summary.cloudRestoredGroupsCount)
        assertEquals(1, summary.restoredJoinedGroupsCount)

        val restoredGroup = phoneBDao.getGroupById("grp_restore_1")
        assertNotNull(restoredGroup)
        assertEquals("Spiti Valley", restoredGroup!!.name)

        val members = phoneBDao.getMembersForGroup("grp_restore_1")
        assertEquals(2, members.size)
        val bob = members.first { it.userPhone == phoneB }
        val alice = members.first { it.userPhone == phoneA }
        assertTrue(bob.isCurrentUser)
        assertFalse(alice.isCurrentUser)

        val expenses = phoneBDao.getExpensesForGroup("grp_restore_1")
        assertEquals(1, expenses.size)
        assertEquals(8000L, expenses.single().totalAmountCents)
        assertEquals(2, phoneBDao.getSplitsForGroup("grp_restore_1").size)
    }

    @Test
    fun `RJ_02 closed trips and pending-leave trips are not restored`() = runBlocking {
        seedTripOnServer(
            groupId = "grp_closed",
            groupName = "Closed Trip",
            joinCode6 = "CD56EF",
            memberUids = listOf("uid_b"),
            closed = true
        )
        seedTripOnServer(
            groupId = "grp_leaving",
            groupName = "Leaving Trip",
            joinCode6 = "EF78GH",
            memberUids = listOf("uid_a", "uid_b")
        )
        seedTripOnServer(
            groupId = "grp_active",
            groupName = "Active Trip",
            joinCode6 = "GH92JK",
            memberUids = listOf("uid_a", "uid_b")
        )
        gateway.uid = "uid_b"
        gateway.pendingLeaveGroupIds.add("grp_leaving")
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gateway)

        val dao = newDb()
        val summary = CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(
            context = context,
            dao = dao,
            phone10 = phoneB
        )

        assertEquals(1, summary.cloudRestoredGroupsCount)
        assertNull(dao.getGroupById("grp_closed"))
        assertNull(dao.getGroupById("grp_leaving"))
        assertNotNull(dao.getGroupById("grp_active"))
    }

    @Test
    fun `RJ_03 a trip this phone remembers leaving is not restored and is not left again from the restore path`() = runBlocking {
        seedTripOnServer(
            groupId = "grp_removed",
            groupName = "Removed Trip",
            joinCode6 = "JK23MN",
            memberUids = listOf("uid_a", "uid_b")
        )
        CloudGroupSyncRepository.recordLocalTombstones(
            context = context,
            groupId = "grp_removed",
            removedMemberPhones = mapOf(phoneB to 5000L)
        )
        gateway.uid = "uid_b"
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gateway)

        val dao = newDb()
        val summary = CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(
            context = context,
            dao = dao,
            phone10 = phoneB
        )

        assertEquals(0, summary.cloudRestoredGroupsCount)
        assertNull(dao.getGroupById("grp_removed"))
        // rc31 (bug hunt finding 3): a stale "I left" note on an old phone must not remove the
        // account from a trip that was re-joined on another phone.
        assertTrue(gateway.leaveGroupCalls.isEmpty(), "Restore must not call leave: ${gateway.leaveGroupCalls}")
        assertEquals(listOf("uid_a", "uid_b"), server.groupDoc("grp_removed")?.memberUids)
    }

    @Test
    fun `RJ_04 join by code with no ntfy pointer resolves through joinCodes map and pulls ledger`() = runBlocking {
        seedTripOnServer(
            groupId = "grp_code_1",
            groupName = "Coorg",
            joinCode6 = "MN45PQ",
            memberUids = listOf("uid_a")
        )
        gateway.uid = "uid_c"
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gateway)

        val dao = newDb()
        val phoneC = "9876543212"
        val doc = CloudGroupSyncRepository.joinGroupByCodeFromCloud(
            context = context,
            dao = dao,
            rawCode6 = "mn45-pq",
            localUserPhone10 = phoneC,
            localUserName = "Charlie"
        )

        assertNotNull(doc)
        assertEquals("grp_code_1", doc!!.group.groupId)
        assertEquals(listOf("uid_a", "uid_c"), server.groupDoc("grp_code_1")?.memberUids)
        assertNotNull(dao.getGroupById("grp_code_1"))
        assertEquals(1, dao.getExpensesForGroup("grp_code_1").size)
        assertTrue(dao.getMembersForGroup("grp_code_1").any { it.userPhone == phoneC && it.isCurrentUser })
    }

    @Test
    fun `RJ_05 join with wrong code or unknown gid creates no group on server and returns null`() = runBlocking {
        seedTripOnServer(
            groupId = "grp_real",
            groupName = "Goa",
            joinCode6 = "PQ67RS",
            memberUids = listOf("uid_a")
        )
        gateway.uid = "uid_c"
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gateway)
        val dao = newDb()

        val unknownCode = CloudGroupSyncRepository.joinGroupByCodeFromCloud(
            context = context,
            dao = dao,
            rawCode6 = "ZZ99ZZ",
            localUserPhone10 = "9876543212",
            localUserName = "Charlie"
        )
        assertNull(unknownCode)

        val wrongCodeExplicit = CloudGroupSyncRepository.joinGroupByCodeFromCloud(
            context = context,
            dao = dao,
            rawCode6 = "WR23NG",
            explicitGroupId = "grp_missing",
            localUserPhone10 = "9876543212",
            localUserName = "Charlie"
        )
        assertNull(wrongCodeExplicit)
        assertNull(server.groupDoc("grp_missing"))
        assertTrue(server.records("grp_missing").isEmpty())
    }

    @Test
    fun `RJ_06 leave removes non-organizer, promotes remaining when sole organizer leaves, and marks a solo trip as left`() =
        runBlocking {
            // 1. Non-organizer leaves
            server.seedGroupDoc(
                groupId = "grp_l1",
                joinCode6 = "RS89TV",
                memberUids = listOf("uid_a", "uid_b"),
                organizerUids = listOf("uid_a")
            )
            gateway.uid = "uid_b"
            assertTrue(gateway.leaveGroup("grp_l1"))
            val doc1 = server.groupDoc("grp_l1")!!
            assertEquals(listOf("uid_a"), doc1.memberUids)
            assertEquals(listOf("uid_a"), doc1.organizerUids)
            assertFalse(doc1.closed)

            // 2. Sole organizer leaves -> remaining members promoted so organizerUids stays non-empty
            server.seedGroupDoc(
                groupId = "grp_l2",
                joinCode6 = "TV23WX",
                memberUids = listOf("uid_a", "uid_b", "uid_c"),
                organizerUids = listOf("uid_a")
            )
            gateway.uid = "uid_a"
            assertTrue(gateway.leaveGroup("grp_l2"))
            val doc2 = server.groupDoc("grp_l2")!!
            assertEquals(listOf("uid_b", "uid_c"), doc2.memberUids)
            assertEquals(listOf("uid_b", "uid_c"), doc2.organizerUids)
            assertFalse(doc2.closed)

            // 3. Sole member leaves -> marked as left by that person only (not closed for everyone)
            server.seedGroupDoc(
                groupId = "grp_l3",
                joinCode6 = "WX45YZ",
                memberUids = listOf("uid_a"),
                organizerUids = listOf("uid_a")
            )
            gateway.uid = "uid_a"
            assertTrue(gateway.leaveGroup("grp_l3"))
            val doc3 = server.groupDoc("grp_l3")!!
            assertTrue("uid_a" in doc3.leftUids)
            assertFalse(doc3.closed)
            assertTrue(gateway.discoverGroups().orEmpty().none { it.groupId == "grp_l3" }, "The leaver must not get it back")

            // 4. Someone else joins that trip later: they can find and restore it; the leaver still cannot.
            val joiner = FakeCloudLedgerGateway(server, uid = "uid_z")
            assertTrue(joiner.joinGroup(CloudGroupRef("grp_l3", "WX45YZ", "", "")))
            assertTrue(joiner.discoverGroups().orEmpty().any { it.groupId == "grp_l3" })
            assertTrue(gateway.discoverGroups().orEmpty().none { it.groupId == "grp_l3" })

            // 5. The leaver joining again with the code clears their own "left" mark.
            assertTrue(gateway.joinGroup(CloudGroupRef("grp_l3", "WX45YZ", "", "")))
            assertTrue(gateway.discoverGroups().orEmpty().any { it.groupId == "grp_l3" })
        }

    @Test
    fun `RJ_07 leave while offline stays pending and completes on retry`() = runBlocking {
        server.seedGroupDoc(
            groupId = "grp_offline_leave",
            joinCode6 = "YZ67AB",
            memberUids = listOf("uid_a", "uid_b"),
            organizerUids = listOf("uid_a")
        )
        gateway.uid = "uid_b"
        gateway.online = false

        assertFalse(gateway.leaveGroup("grp_offline_leave"))
        assertTrue("grp_offline_leave" in gateway.pendingLeaveGroupIds)
        assertEquals(listOf("uid_a", "uid_b"), server.groupDoc("grp_offline_leave")?.memberUids)

        gateway.online = true
        gateway.setGroups("uid_b", emptyList())

        assertFalse("grp_offline_leave" in gateway.pendingLeaveGroupIds)
        assertEquals(listOf("uid_a"), server.groupDoc("grp_offline_leave")?.memberUids)
    }

    @Test
    fun `RJ_08 removed-user branch pushes removal to server and calls leave`() = runBlocking {
        val dao = newDb()
        val gid = "grp_remove_push"
        dao.insertGroup(ExpenseGroupEntity(gid, "Goa", "INR", "Flight", false, 1000L))
        dao.insertMembers(
            listOf(
                GroupMemberEntity("m_a", gid, "Alice", "a", isCurrentUser = false, upiId = "${phoneA}@upi", userPhone = phoneA),
                GroupMemberEntity("m_b", gid, "Bob", "b", isCurrentUser = true, upiId = "${phoneB}@upi", userPhone = phoneB)
            )
        )
        server.seedGroupDoc(
            groupId = gid,
            joinCode6 = CloudGroupSyncRepository.deriveGroupJoinCode6(gid),
            memberUids = listOf("uid_a", "uid_b"),
            organizerUids = listOf("uid_a")
        )
        gateway.uid = "uid_b"
        val bridge = CloudLedgerBridge(gateway)
        CloudGroupSyncRepository.cloudLedger = bridge

        // Initial online sync puts members and meta on server cleanly
        CloudGroupSyncRepository.syncGroupWithCloud(
            context = context,
            dao = dao,
            groupId = gid,
            localUserPhone10 = phoneB,
            localUserName = "Bob",
            isLocalMutation = true
        )
        assertTrue("members/m_b" in server.records(gid))

        // Bob leaves
        val res = CloudGroupSyncRepository.syncGroupWithCloud(
            context = context,
            dao = dao,
            groupId = gid,
            localUserPhone10 = phoneB,
            localUserName = "Bob",
            additionalDeletedMemberIds = mapOf("m_b" to 9000L),
            additionalRemovedMemberPhones = mapOf(phoneB to 9000L),
            isLocalMutation = true
        )

        assertNull(res)
        assertTrue(gid in gateway.leaveGroupCalls)
        assertEquals(listOf("uid_a"), server.groupDoc(gid)?.memberUids)
        val serverDocAfterLeave = LedgerRecordCodec.join(gid, server.records(gid))
        assertNotNull(serverDocAfterLeave)
        assertTrue(phoneB in serverDocAfterLeave!!.removedMemberPhones)
        assertTrue("m_b" in serverDocAfterLeave.deletedMemberIds)
        assertNull(dao.getGroupById(gid))
    }

    @Test
    fun `RJ_09 pendingUploadCount tracks failed writes, clears on success, and drops on leave`() = runBlocking {
        val gid = "grp_fail_track"
        server.seedGroupDoc(gid, joinCode6 = "BC34DE", memberUids = listOf("uid_a"))
        val doc = sampleLedgerDoc(gid, "Hampi", "BC34DE")
        val bridge = CloudLedgerBridge(gateway)
        gateway.uid = "uid_a"

        server.failingPaths.add("expenses/exp_$gid")
        server.failingPaths.add("members/m_b_$gid")
        val base = bridge.snapshot(gid)
        val okFirst = bridge.push(gid, base, doc)
        assertEquals(false, okFirst)
        assertEquals(2, bridge.pendingUploadCount.value)

        // Fixing one failure leaves 1 failing
        server.failingPaths.remove("members/m_b_$gid")
        bridge.push(gid, bridge.snapshot(gid), doc)
        assertEquals(1, bridge.pendingUploadCount.value)

        // Fixing remaining failure returns count to 0
        server.failingPaths.clear()
        val okRecovered = bridge.push(gid, bridge.snapshot(gid), doc)
        assertEquals(true, okRecovered)
        assertEquals(0, bridge.pendingUploadCount.value)

        // New failure is cleared when leaving the group
        val docEdited = doc.copy(group = doc.group.copy(name = "Hampi Updated"), updatedAtEpochMs = 4000L)
        server.failingPaths.add("extras/meta")
        bridge.push(gid, bridge.snapshot(gid), docEdited)
        assertEquals(1, bridge.pendingUploadCount.value)
        bridge.leave(gid)
        assertEquals(0, bridge.pendingUploadCount.value)
    }

    @Test
    fun `RJ_10 liveSyncLine formats failure suffix cleanly and ViewModel auto-restores on sign-in`() {
        assertEquals(
            "Live sync is on for 1 trip.",
            liveSyncLine(LiveSyncStatus.Active(1, 1), notUploaded = 0)
        )
        assertEquals(
            "Live sync is on for 1 trip. 1 record not uploaded yet.",
            liveSyncLine(LiveSyncStatus.Active(1, 1), notUploaded = 1)
        )
        assertEquals(
            "Connecting live sync… 1 of 2 trips ready. 4 records not uploaded yet.",
            liveSyncLine(LiveSyncStatus.Active(1, 2), notUploaded = 4)
        )
        assertNull(liveSyncLine(LiveSyncStatus.SignedOut, notUploaded = 3))

        Dispatchers.setMain(testDispatcher)
        try {
            runTest(testDispatcher) {
                seedTripOnServer(
                    groupId = "grp_vm_restore",
                    groupName = "Ladakh",
                    joinCode6 = "DE56FG",
                    memberUids = listOf("uid_a", "uid_b")
                )
                val dao = newDb()
                dao.upsertUserProfile(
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
                val auth = FakeAuth(null)
                val vm = SplitMateViewModel(
                    dao = dao,
                    ioDispatcher = testDispatcher,
                    appContext = context,
                    authGateway = auth,
                    cloudLedgerGateway = gateway
                )
                advanceUntilIdle()
                assertTrue(vm.uiState.value.groups.none { it.groupId == "grp_vm_restore" })

                auth.emit(AccountSession("uid_b", "Bob", "bob@example.com"))
                awaitUntil("Expected ViewModel to auto-restore Ladakh on Google sign-in") {
                    vm.uiState.value.groups.any { it.groupId == "grp_vm_restore" } &&
                        vm.uiState.value.statusBannerMessage == "Restored 1 trip from your Google account"
                }
                assertEquals(
                    "Restored 1 trip from your Google account",
                    vm.uiState.value.statusBannerMessage
                )
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `RJ_12 the background sync asks Firebase for the trip list once and then waits, a forced sync asks again`() =
        runBlocking {
            seedTripOnServer(
                groupId = "grp_throttle",
                groupName = "Kochi",
                joinCode6 = "HJ23KM",
                memberUids = listOf("uid_a", "uid_b")
            )
            gateway.uid = "uid_b"
            CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gateway)
            val dao = newDb()

            CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(context = context, dao = dao, phone10 = phoneB)
            assertEquals(1, gateway.discoverCalls)
            assertNotNull(dao.getGroupById("grp_throttle"))

            repeat(3) {
                CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(context = context, dao = dao, phone10 = phoneB)
            }
            assertEquals(1, gateway.discoverCalls, "Background syncs inside the interval must not query again")

            CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(
                context = context,
                dao = dao,
                phone10 = phoneB,
                forceCloudDiscovery = true
            )
            assertEquals(2, gateway.discoverCalls, "Sign-in, manual sync and new invites force a query")
        }

    @Test
    fun `RJ_13 removing a person also retires a second member record with the same phone number, but a merged duplicate is left alone`() =
        runBlocking {
            val gid = "grp_dup_member"
            val phoneC = "9876543212"
            server.seedGroupDoc(gid, joinCode6 = "KM45NP", memberUids = listOf("uid_a"))
            gateway.uid = "uid_a"
            val bridge = CloudLedgerBridge(gateway)
            val group = ExpenseGroupEntity(gid, "Pune", "INR", "Terrain", false, 1000L)
            fun member(id: String, name: String, phone: String) =
                GroupMemberEntity(id, gid, name, name, isCurrentUser = false, upiId = "$phone@upi", userPhone = phone)

            // Firestore holds Bob twice (two member ids, one phone) and Chitra twice.
            val before = CloudGroupLedgerDocument(
                group = group,
                members = listOf(
                    member("m_a", "Alice", phoneA),
                    member("m_b", "Bob", phoneB),
                    member("m_b_other", "Bob", phoneB),
                    member("m_c", "Chitra", phoneC),
                    member("m_c_other", "Chitra", phoneC)
                ),
                expenses = emptyList(),
                splits = emptyList(),
                settlements = emptyList(),
                updatedAtEpochMs = 3000L,
                // A real merged trip always carries its organizer's number.
                organizerPhone10 = phoneA,
                joinCode6 = "KM45NP"
            )
            server.write(gid, LedgerRecordCodec.split(before).records.values.toList())

            // Alice removes Bob (one id + his phone). Chitra's two ids were only merged into one.
            val after = before.copy(
                members = listOf(member("m_a", "Alice", phoneA), member("m_c", "Chitra", phoneC)),
                deletedMemberIds = mapOf("m_b" to 5000L),
                removedMemberPhones = mapOf(phoneB to 5000L),
                updatedAtEpochMs = 5000L
            )
            assertEquals(true, bridge.push(gid, bridge.snapshot(gid), after))

            assertEquals(true, server.records(gid)["members/m_b"]?.fields?.get("deleted"))
            assertEquals(true, server.records(gid)["members/m_b_other"]?.fields?.get("deleted"))
            assertEquals(false, server.records(gid)["members/m_c_other"]?.fields?.get("deleted"), "A merged duplicate must not be retired")

            val serverCopy = LedgerRecordCodec.join(gid, server.records(gid))!!
            assertTrue(serverCopy.members.none { it.userPhone == phoneB }, "No live record may bring Bob back")

            // Nothing is rewritten on the next sync.
            server.resetWriteCount()
            val recordsBefore = server.records(gid)
            assertEquals(true, bridge.push(gid, bridge.snapshot(gid), after))
            val rewritten = server.records(gid).filter { (path, rec) -> recordsBefore[path] !== rec }.keys
            assertEquals(0, server.writeCount, "Rewritten on the second sync: $rewritten")
        }

    @Test
    fun `RJ_14 a phone set up without a number takes it from the Google account and then restores the trips`() {
        Dispatchers.setMain(testDispatcher)
        try {
            runTest(testDispatcher) {
                seedTripOnServer(
                    groupId = "grp_acct_phone",
                    groupName = "Munnar",
                    joinCode6 = "NP67QR",
                    memberUids = listOf("uid_a", "uid_b")
                )
                server.setAccountPhone("uid_b", phoneB)
                val dao = newDb()
                dao.upsertUserProfile(
                    UserProfileEntity(
                        name = "Bob",
                        avatarSeed = "Bob|Neutral|open-peeps|Buckwheat",
                        countryName = "India",
                        currencyCode = "INR",
                        currencySymbol = "₹",
                        upiId = "",
                        userPhone = ""
                    )
                )
                val auth = FakeAuth(null)
                val vm = SplitMateViewModel(
                    dao = dao,
                    ioDispatcher = testDispatcher,
                    appContext = context,
                    authGateway = auth,
                    cloudLedgerGateway = gateway
                )
                advanceUntilIdle()

                auth.emit(AccountSession("uid_b", "Bob", "bob@example.com"))
                awaitUntil("The trip must come back once the number is taken from the account") {
                    vm.uiState.value.groups.any { it.groupId == "grp_acct_phone" }
                }
                assertEquals(phoneB, dao.getUserProfile()?.userPhone)
                assertTrue(dao.getMembersForGroup("grp_acct_phone").any { it.userPhone == phoneB && it.isCurrentUser })
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `RJ_15 with no number on the phone or on the Google account nothing is restored and the app says what to do`() {
        Dispatchers.setMain(testDispatcher)
        try {
            runTest(testDispatcher) {
                seedTripOnServer(
                    groupId = "grp_no_phone",
                    groupName = "Ooty",
                    joinCode6 = "QR89ST",
                    memberUids = listOf("uid_a", "uid_b")
                )
                val dao = newDb()
                dao.upsertUserProfile(
                    UserProfileEntity(
                        name = "Bob",
                        avatarSeed = "Bob|Neutral|open-peeps|Buckwheat",
                        countryName = "India",
                        currencyCode = "INR",
                        currencySymbol = "₹",
                        upiId = "",
                        userPhone = ""
                    )
                )
                val auth = FakeAuth(null)
                val vm = SplitMateViewModel(
                    dao = dao,
                    ioDispatcher = testDispatcher,
                    appContext = context,
                    authGateway = auth,
                    cloudLedgerGateway = gateway
                )
                advanceUntilIdle()

                auth.emit(AccountSession("uid_b", "Bob", "bob@example.com"))
                awaitUntil("The app must explain that a phone number is needed") {
                    vm.uiState.value.statusBannerMessage == "Add your phone number in Settings to bring back your trips"
                }
                assertTrue(vm.uiState.value.groups.none { it.groupId == "grp_no_phone" })
                assertEquals("", dao.getUserProfile()?.userPhone)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    // ---- rc33: plan record and own profile on the Google account ---------------------------------

    @Test
    fun `RJ_16 the money sync ignores the plan record and never rewrites or deletes it`() = runTest(testDispatcher) {
        val doc = sampleLedgerDoc("grp_plan", "Hampi", "PL12AN")
        val split = LedgerRecordCodec.split(doc)
        val plan = CloudRecord("extras/plan", mapOf("j" to "{\"v\":1}"))
        val withPlan = split.records + ("extras/plan" to plan)

        val plain = LedgerRecordCodec.join("grp_plan", split.records)
        val joined = LedgerRecordCodec.join("grp_plan", withPlan)
        assertEquals(plain, joined)
        val rewritten = LedgerRecordCodec.diff(split, LedgerRecordCodec.split(joined!!)).map { it.path }
        assertTrue("extras/plan" !in rewritten, "Rewritten: $rewritten")
    }

    private fun profileRow(name: String, phone: String) = UserProfileEntity(
        name = name,
        avatarSeed = "$name|Neutral|open-peeps|Buckwheat",
        countryName = "India",
        currencyCode = "INR",
        currencySymbol = "₹",
        upiId = "",
        userPhone = phone
    )

    private fun runProfileTest(block: suspend TestScope.() -> Unit) {
        Dispatchers.setMain(testDispatcher)
        try {
            runTest(testDispatcher) { block() }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun newVm(dao: SplitMateDao, auth: FakeAuth) = SplitMateViewModel(
        dao = dao,
        ioDispatcher = testDispatcher,
        appContext = context,
        authGateway = auth,
        cloudLedgerGateway = gateway
    )

    @Test
    fun `RJ_17 the name and avatar typed on this phone are saved on the Google account`() = runProfileTest {
        val dao = newDb()
        dao.upsertUserProfile(profileRow("Bob", phoneB))
        val auth = FakeAuth(null)
        newVm(dao, auth)
        advanceUntilIdle()
        assertEquals(null, server.accountName("uid_b"), "Nothing is saved while signed out")

        auth.emit(AccountSession("uid_b", "Bob", "bob@example.com"))
        awaitUntil("The name must be saved on the account") { server.accountName("uid_b") != null }
        assertEquals("Bob" to "Bob|Neutral|open-peeps|Buckwheat", server.accountName("uid_b"))
        advanceUntilIdle()
        assertEquals(1, server.accountProfileWriteCount, "Saved once, not on every change of the screen")
    }

    @Test
    fun `RJ_18 a phone with no name of its own takes name, avatar and number from the Google account`() = runProfileTest {
        server.setAccountPhone("uid_b", phoneB)
        server.setAccountName("uid_b", "Bob K", "Bob K|Feminine|open-peeps|Matcha")
        val dao = newDb()
        dao.upsertUserProfile(profileRow(com.splitmate.app.ui.DEFAULT_USER_NAME, ""))
        val auth = FakeAuth(null)
        val vm = newVm(dao, auth)
        advanceUntilIdle()

        auth.emit(AccountSession("uid_b", "Bob", "bob@example.com"))
        awaitUntil("The name must come back from the account") { vm.uiState.value.currentUserName == "Bob K" }
        val row = dao.getUserProfile()!!
        assertEquals("Bob K", row.name)
        assertEquals("Bob K|Feminine|open-peeps|Matcha", row.avatarSeed)
        assertEquals(phoneB, row.userPhone)
    }

    @Test
    fun `RJ_19 a name typed on this phone is never replaced by the one on the Google account`() = runProfileTest {
        server.setAccountPhone("uid_b", phoneB)
        server.setAccountName("uid_b", "Robert", "Robert|Neutral|open-peeps|Buckwheat")
        val dao = newDb()
        dao.upsertUserProfile(profileRow("Bobby", phoneB))
        val auth = FakeAuth(null)
        val vm = newVm(dao, auth)
        advanceUntilIdle()

        auth.emit(AccountSession("uid_b", "Bob", "bob@example.com"))
        awaitUntil("The account must take the name typed here") { server.accountName("uid_b")?.first == "Bobby" }
        assertEquals("Bobby", dao.getUserProfile()?.name)
        assertEquals("Bobby", vm.uiState.value.currentUserName)
        assertEquals(0, gateway.accountProfileReads, "Nothing is missing on this phone, so the account is not read")
    }

    @Test
    fun `RJ_20 the placeholder name is never saved on the Google account`() = runProfileTest {
        val dao = newDb()
        dao.upsertUserProfile(profileRow(com.splitmate.app.ui.DEFAULT_USER_NAME, phoneB))
        val auth = FakeAuth(null)
        newVm(dao, auth)
        advanceUntilIdle()

        auth.emit(AccountSession("uid_b", "Bob", "bob@example.com"))
        repeat(5) {
            advanceUntilIdle()
            Thread.sleep(20L)
        }
        assertEquals(null, server.accountName("uid_b"))
    }

    // ---- rc34: live delivery with no timer -------------------------------------------------------

    @Test
    fun `RJ_21 an expense added on another phone shows up here as soon as Firebase reports it, with no timed sync`() = runProfileTest {
        val gid = "grp_live"
        seedTripOnServer(groupId = gid, groupName = "Coorg", joinCode6 = "LV12ZX", memberUids = listOf("uid_a", "uid_b"))
        val dao = newDb()
        dao.upsertUserProfile(profileRow("Bob", phoneB))
        val auth = FakeAuth(null)
        val vm = newVm(dao, auth)
        advanceUntilIdle()
        auth.emit(AccountSession("uid_b", "Bob", "bob@example.com"))
        awaitUntil("The trip must be restored first") { vm.uiState.value.groups.any { it.groupId == gid } }

        // The other phone uploads a new expense.
        val base = sampleLedgerDoc(gid, "Coorg", "LV12ZX")
        val live = base.expenses.single().copy(expenseId = "exp_live", title = "Live dinner", createdAt = 5000L)
        val withLive = base.copy(
            expenses = base.expenses + live,
            splits = base.splits + base.splits.map { it.copy(splitId = "live_${it.splitId}", expenseId = "exp_live") },
            updatedAtEpochMs = System.currentTimeMillis()
        )
        server.write(gid, LedgerRecordCodec.split(withLive).records.values.toList())

        // Nothing in the ViewModel runs on a timer: until Firebase reports the change it is not here.
        repeat(3) {
            advanceUntilIdle()
            Thread.sleep(20L)
        }
        assertTrue(vm.uiState.value.expenses.none { it.expenseId == "exp_live" }, "Must not appear before Firebase reports it")

        server.resetWriteCount()
        gateway.emitRemoteChange(gid)
        awaitUntil("The new expense must appear after Firebase reports the change") {
            vm.uiState.value.expenses.any { it.expenseId == "exp_live" }
        }
        assertEquals(2, dao.getSplitsForGroup(gid).count { it.expenseId == "exp_live" })
        assertEquals(0, server.writeCount, "Receiving a change must not upload anything back")
    }

    // ---- Android restored an old backup of the app, then Firebase has newer data ------------------

    /** A phone that holds the trip as it was when the backup was taken. */
    private suspend fun phoneCopy(): SplitMateDao {
        val dao = newDb()
        CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(context, dao, phoneB, forceCloudDiscovery = true)
        return dao
    }

    /** Reinstall: nothing in memory, the app's saved notes are the old ones (none about later changes). */
    private fun reinstallFromOldBackup() {
        CloudGroupSyncRepository.resetInMemoryStateForTests()
        listOf("splitmate_v2_tombstones", "splitmate_v2_sync_meta").forEach {
            context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
        }
        CloudGroupSyncRepository.init(context)
        gateway = FakeCloudLedgerGateway(server, "uid_b")
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gateway)
    }

    private fun startAsBob() {
        gateway.uid = "uid_b"
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gateway)
    }

    private suspend fun editTotal(dao: SplitMateDao, gid: String, totalCents: Long) {
        val exp = dao.getExpensesForGroup(gid).single()
        val splits = dao.getSplitsForGroup(gid).filter { it.expenseId == exp.expenseId }
        dao.insertExpenseWithSplits(
            exp.copy(baseSubtotalCents = totalCents, totalAmountCents = totalCents, syncStatus = "PENDING"),
            splits.map { it.copy(baseClaimedCents = totalCents / 2, finalOwedCents = totalCents / 2) }
        )
    }

    private fun serverTotal(gid: String): Long? =
        (server.records(gid)["expenses/exp_$gid"]?.fields?.get("totalAmountCents") as? Number)?.toLong()

    @Test
    fun `RJ_22 old backup, a trip left after the backup does not come back and the person is not re-added`() = runBlocking {
        val gid = "grp_bk_left"
        seedTripOnServer(groupId = gid, groupName = "Pondy", joinCode6 = "BK12LF", memberUids = listOf("uid_a", "uid_b"))
        startAsBob()
        val live = phoneCopy()
        val backup = phoneCopy()
        assertNotNull(backup.getGroupById(gid))

        val leftAt = System.currentTimeMillis()
        CloudGroupSyncRepository.syncGroupWithCloud(
            context = context, dao = live, groupId = gid, localUserPhone10 = phoneB, localUserName = "Bob",
            additionalDeletedMemberIds = mapOf("m_b_$gid" to leftAt),
            additionalRemovedMemberPhones = mapOf(phoneB to leftAt),
            isLocalMutation = true
        )
        assertEquals(listOf("uid_a"), server.groupDoc(gid)?.memberUids)

        reinstallFromOldBackup()
        assertNotNull(backup.getGroupById(gid), "The old backup still holds the trip")
        CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(context, backup, phoneB, forceCloudDiscovery = true)

        assertNull(backup.getGroupById(gid), "The trip left after the backup must be removed from the phone")
        assertEquals(listOf("uid_a"), server.groupDoc(gid)?.memberUids)
        val onServer = LedgerRecordCodec.join(gid, server.records(gid))!!
        assertTrue(phoneB in onServer.removedMemberPhones)
        assertTrue(onServer.members.none { it.userPhone == phoneB }, "Bob must not be re-added: ${onServer.members.map { it.name }}")
    }

    @Test
    fun `RJ_23 old backup, an expense deleted after the backup stays deleted`() = runBlocking {
        val gid = "grp_bk_del"
        seedTripOnServer(groupId = gid, groupName = "Hampi", joinCode6 = "BK34DL", memberUids = listOf("uid_a", "uid_b"))
        startAsBob()
        val live = phoneCopy()
        val backup = phoneCopy()

        live.deleteExpense("exp_$gid")
        CloudGroupSyncRepository.syncGroupWithCloud(
            context = context, dao = live, groupId = gid, localUserPhone10 = phoneB, localUserName = "Bob",
            additionalTombstones = mapOf("exp_$gid" to System.currentTimeMillis()),
            isLocalMutation = true
        )
        assertEquals(true, server.records(gid)["expenses/exp_$gid"]?.fields?.get("deleted"))

        reinstallFromOldBackup()
        assertEquals(1, backup.getExpensesForGroup(gid).size, "The old backup still holds the expense")
        CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(context, backup, phoneB, forceCloudDiscovery = true)

        assertTrue(backup.getExpensesForGroup(gid).isEmpty(), "The deleted expense must not stay on the phone")
        assertEquals(true, server.records(gid)["expenses/exp_$gid"]?.fields?.get("deleted"), "And must not be brought back on the server")
    }

    @Test
    fun `RJ_24 old backup, an edit that was waiting to upload does not overwrite a newer edit`() = runBlocking {
        val gid = "grp_bk_edit"
        seedTripOnServer(groupId = gid, groupName = "Gokarna", joinCode6 = "BK56ED", memberUids = listOf("uid_a", "uid_b"))
        startAsBob()
        val live = phoneCopy()
        val backup = phoneCopy()

        // The backup is taken while a 9,000 edit is still waiting to upload.
        editTotal(live, gid, 9_000L)
        editTotal(backup, gid, 9_000L)
        // The phone then uploads it and later changes the amount again to 10,000.
        suspend fun syncLive() = CloudGroupSyncRepository.syncGroupWithCloud(
            context = context, dao = live, groupId = gid, localUserPhone10 = phoneB, localUserName = "Bob", isLocalMutation = true
        )
        syncLive()
        assertEquals(9_000L, serverTotal(gid))
        editTotal(live, gid, 10_000L)
        syncLive()
        assertEquals(10_000L, serverTotal(gid))

        reinstallFromOldBackup()
        CloudGroupSyncRepository.setGroupPendingCloudPush(context, gid, true)
        assertEquals(9_000L, backup.getExpensesForGroup(gid).single().totalAmountCents)
        CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(context, backup, phoneB, forceCloudDiscovery = true)

        assertEquals(10_000L, serverTotal(gid), "The newer amount must stay on the server")
        val row = backup.getExpensesForGroup(gid).single()
        assertEquals(10_000L, row.totalAmountCents, "The phone must take the newer amount")
        assertEquals(10_000L, backup.getSplitsForGroup(gid).sumOf { it.finalOwedCents })
    }

    // ---- rc35: random join codes ------------------------------------------------------------------

    @Test
    fun `RJ_25 a new trip gets a random code that is not in its ID and cannot be worked out from it`() = runProfileTest {
        val dao = newDb()
        dao.upsertUserProfile(profileRow("Bob", phoneB))
        val vm = newVm(dao, FakeAuth(null))
        advanceUntilIdle()

        val codes = LinkedHashSet<String>()
        repeat(5) { i ->
            Thread.sleep(900L) // the app ignores a second "create" within 800 ms
            vm.createNewGroupWithContacts(name = "Trip $i", iconName = "Flight", memberDrafts = emptyList())
            advanceUntilIdle()
            val gid = vm.uiState.value.activeGroupId
            val code = vm.getGroupJoinCode(gid)
            assertTrue(Regex("^[2-9A-HJ-NP-Z]{6}$").matches(code), "Bad code: $code")
            assertTrue(!gid.contains(code), "The code must not be part of the trip ID: $gid / $code")
            assertTrue(code != CloudGroupSyncRepository.deriveGroupJoinCode6(gid), "The code must not be the one worked out from the ID")
            assertEquals(code, vm.getGroupJoinCode(gid), "The code must stay the same once made")
            codes += code
        }
        assertEquals(5, codes.size, "Five trips must get five different codes: $codes")
    }

    private fun storedCode(gid: String) = CloudGroupSyncRepository.loadLocalTombstones(context, gid).joinCode6

    private fun serverMetaCode(gid: String) = LedgerRecordCodec.join(gid, server.records(gid))!!.joinCode6

    @Test
    fun `RJ_26 a phone that holds no code for a trip takes the server's random code and never overwrites it with a guess`() = runBlocking {
        val gid = "g_random_code_trip"
        seedTripOnServer(groupId = gid, groupName = "Varkala", joinCode6 = "RN7D2M", memberUids = listOf("uid_a", "uid_b"))
        startAsBob()
        val phone = phoneCopy()
        assertEquals("RN7D2M", storedCode(gid))

        reinstallFromOldBackup() // the trip is on the phone, but the phone no longer remembers its code
        assertEquals("", storedCode(gid))
        assertTrue(CloudGroupSyncRepository.deriveGroupJoinCode6(gid) != "RN7D2M")
        CloudGroupSyncRepository.syncGroupWithCloud(
            context = context, dao = phone, groupId = gid, localUserPhone10 = phoneB, localUserName = "Bob", isLocalMutation = true
        )

        assertEquals("RN7D2M", serverMetaCode(gid), "The server's code must not be replaced by one worked out from the ID")
        assertEquals("RN7D2M", storedCode(gid), "The phone must learn the real code")
    }

    @Test
    fun `RJ_27 a wrong code remembered on the phone is corrected from the server's trip record`() = runBlocking {
        val gid = "g_wrong_code_trip"
        seedTripOnServer(groupId = gid, groupName = "Alleppey", joinCode6 = "RN8E3P", memberUids = listOf("uid_a", "uid_b"))
        startAsBob()
        val phone = phoneCopy()
        CloudGroupSyncRepository.recordLocalTombstones(context = context, groupId = gid, joinCode6 = "WR2G22")
        assertEquals("WR2G22", storedCode(gid))

        CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(context, phone, phoneB, forceCloudDiscovery = true)

        assertEquals("RN8E3P", storedCode(gid))
        assertEquals("RN8E3P", serverMetaCode(gid), "The wrong code must not reach the other phones")
    }

    // ---- rc36: cancelling a ticket, across two phones ---------------------------------------------

    @Test
    fun `RJ_28 a ticket cancelled on one phone shows as cancelled with the same amounts on the other, and so does the undo`() = runBlocking {
        val gid = "g_cancel_two_phones"
        seedTripOnServer(groupId = gid, groupName = "Goa", joinCode6 = "CN7D2M", memberUids = listOf("uid_a", "uid_b"))
        startAsBob()
        val phone1 = phoneCopy()
        val phone2 = phoneCopy()
        val expId = "exp_$gid"
        suspend fun sync(dao: SplitMateDao, changedHere: Boolean) = CloudGroupSyncRepository.syncGroupWithCloud(
            context = context, dao = dao, groupId = gid, localUserPhone10 = phoneB, localUserName = "Bob", isLocalMutation = changedHere
        )
        suspend fun write(dao: SplitMateDao, outcome: com.splitmate.app.TicketCancellation.Outcome) {
            val r = (outcome as com.splitmate.app.TicketCancellation.Outcome.Ok).result
            dao.insertExpenseWithSplits(r.expense.copy(syncStatus = "PENDING"), r.splits)
        }
        fun serverTotal() = (server.records(gid)["expenses/$expId"]?.fields?.get("totalAmountCents") as? Number)?.toLong()

        // Phone 1 cancels the 8,000 ticket; 6,000 came back.
        write(
            phone1,
            com.splitmate.app.TicketCancellation.cancel(
                phone1.getExpensesForGroup(gid).single(), phone1.getSplitsForGroup(gid), 6_000L,
                com.splitmate.app.TicketCancellation.Scope.FULL, System.currentTimeMillis()
            )
        )
        sync(phone1, changedHere = true)
        assertEquals(2_000L, serverTotal())

        sync(phone2, changedHere = false)
        val on2 = phone2.getExpensesForGroup(gid).single()
        assertEquals(2_000L, on2.totalAmountCents)
        assertTrue(com.splitmate.app.TicketCancellation.isFullyCancelled(on2), "phone 2 must see it as cancelled")
        assertEquals(6_000L, com.splitmate.app.TicketCancellation.refundCents(on2))
        assertEquals(listOf(1_000L, 1_000L), phone2.getSplitsForGroup(gid).map { it.finalOwedCents })

        // Receiving it must not make phone 2 upload anything back.
        server.resetWriteCount()
        sync(phone2, changedHere = false)
        assertEquals(0, server.writeCount)

        // Phone 2 undoes it; phone 1 gets the original ticket back.
        val members2 = phone2.getMembersForGroup(gid).mapTo(HashSet()) { it.memberId }
        write(phone2, com.splitmate.app.TicketCancellation.undo(on2, phone2.getSplitsForGroup(gid), members2))
        sync(phone2, changedHere = true)
        assertEquals(8_000L, serverTotal())
        sync(phone1, changedHere = false)
        val back = phone1.getExpensesForGroup(gid).single()
        assertEquals(8_000L, back.totalAmountCents)
        assertEquals("", back.cancelInfo)
        assertEquals(listOf(4_000L, 4_000L), phone1.getSplitsForGroup(gid).map { it.finalOwedCents })
    }
}
