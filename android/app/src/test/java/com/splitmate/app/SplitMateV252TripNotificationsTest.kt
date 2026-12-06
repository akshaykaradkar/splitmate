package com.splitmate.app

import android.Manifest
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.splitmate.app.data.CloudGroupSyncRepository
import com.splitmate.app.data.ExpenseEntity
import com.splitmate.app.data.ExpenseGroupEntity
import com.splitmate.app.data.ExpenseSplitEntity
import com.splitmate.app.data.GroupLedgerExtrasStore
import com.splitmate.app.data.GroupMemberEntity
import com.splitmate.app.data.SettlementEntity
import com.splitmate.app.data.SplitMateDao
import com.splitmate.app.data.SplitMateRoomDatabase
import com.splitmate.app.data.TripLifecycleResolver
import com.splitmate.app.data.UserProfileEntity
import com.splitmate.app.data.cloud.CloudLedgerBridge
import com.splitmate.app.notify.SeenState
import com.splitmate.app.notify.TripChangeDetector
import com.splitmate.app.notify.TripNotification
import com.splitmate.app.notify.TripNotificationStore
import com.splitmate.app.notify.TripNotifier
import com.splitmate.app.notify.TripSnapshot
import com.splitmate.app.notify.TripUpdateChecker
import com.splitmate.app.notify.TripUpdateScheduler
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Step 5: notifications while the app is closed. Covers what is announced (and what is not), the
 * background check against the fake server, and the Android plumbing (channel, permission, job).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SplitMateV252TripNotificationsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val phoneA = "9876543210"
    private val phoneB = "9876543211"
    private val gid = "grp_notify_1"
    private val openDbs = mutableListOf<SplitMateRoomDatabase>()

    private lateinit var server: FakeCloudServer
    private lateinit var gatewayA: FakeCloudLedgerGateway
    private lateinit var gatewayB: FakeCloudLedgerGateway
    private lateinit var store: TripNotificationStore

    @Before
    fun setup() {
        CloudGroupSyncRepository.resetInMemoryStateForTests()
        CloudGroupSyncRepository.ntfyDisabledForTests = true
        CloudGroupSyncRepository.init(context)
        server = FakeCloudServer()
        gatewayA = FakeCloudLedgerGateway(server, uid = "uid_a")
        gatewayB = FakeCloudLedgerGateway(server, uid = "uid_b")
        context.getSharedPreferences("splitmate_trip_notifications", Context.MODE_PRIVATE).edit().clear().commit()
        store = TripNotificationStore(context)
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

    // ---------- builders for the pure rules ----------

    private val group = ExpenseGroupEntity(gid, "Goa", "INR", "Flight", false, 1000L)

    private fun members(myStatus: String = "JOINED") = listOf(
        GroupMemberEntity("m_a", gid, "Alice", "a", isCurrentUser = false, upiId = "", userPhone = phoneA, inviteStatus = "JOINED"),
        GroupMemberEntity("m_b", gid, "Bob", "b", isCurrentUser = true, upiId = "", userPhone = phoneB, inviteStatus = myStatus)
    )

    private fun expense(id: String, title: String, totalCents: Long, payer: String, createdBy: String?) = ExpenseEntity(
        expenseId = id,
        groupId = gid,
        title = title,
        payerId = payer,
        baseSubtotalCents = totalCents,
        taxCents = 0L,
        tipCents = 0L,
        totalAmountCents = totalCents,
        lockedMultiplier = 1.0,
        unassignedBaseCents = 0L,
        currencyCode = "INR",
        lockedExchangeRate = 1.0,
        syncStatus = "SYNCED",
        createdAt = 2000L,
        createdByPhone = createdBy
    )

    private fun halves(expenseId: String, totalCents: Long) = listOf(
        ExpenseSplitEntity("sp_a_$expenseId", expenseId, "m_a", totalCents / 2, totalCents / 2),
        ExpenseSplitEntity("sp_b_$expenseId", expenseId, "m_b", totalCents / 2, totalCents / 2)
    )

    private fun payment(id: String, from: String, to: String, cents: Long) = SettlementEntity(
        settlementId = id,
        groupId = gid,
        fromMemberId = from,
        fromMemberName = if (from == "m_a") "Alice" else "Bob",
        toMemberId = to,
        toMemberName = if (to == "m_a") "Alice" else "Bob",
        amountCents = cents,
        currencyCode = "INR",
        lockedExchangeRate = 1.0
    )

    private fun trip(
        expenses: List<ExpenseEntity> = emptyList(),
        splits: List<ExpenseSplitEntity> = emptyList(),
        settlements: List<SettlementEntity> = emptyList(),
        myStatus: String = "JOINED",
        ended: Boolean = false,
        endedByPhone: String = ""
    ) = TripSnapshot(group, members(myStatus), expenses, splits, settlements, ended, endedByPhone)

    private fun seenOf(vararg trips: TripSnapshot) = TripChangeDetector.seenStateOf(trips.toList())

    // ---------- what is announced ----------

    @Test
    fun `NT_01 the first check announces nothing, and neither does an unchanged trip`() {
        val t = trip(listOf(expense("e1", "Cab", 60_000L, "m_a", phoneA)), halves("e1", 60_000L))
        assertTrue(TripChangeDetector.detect(listOf(t), seen = null, myPhone10 = phoneB).isEmpty())
        assertTrue(TripChangeDetector.detect(listOf(t), seenOf(t), phoneB).isEmpty())
    }

    @Test
    fun `NT_02 a new expense from someone else is announced with my share, my own expense is not`() {
        val before = trip()
        val theirs = trip(listOf(expense("e1", "Dinner [PNR:ABC123]", 120_000L, "m_a", phoneA)), halves("e1", 120_000L))
        val n = TripChangeDetector.detect(listOf(theirs), seenOf(before), phoneB).single()
        assertEquals("Goa", n.title)
        assertEquals(listOf("New expense: Dinner · ₹1,200.00 · your share ₹600.00"), n.lines)

        val mine = trip(listOf(expense("e2", "Tea", 4_000L, "m_b", phoneB)), halves("e2", 4_000L))
        assertTrue(TripChangeDetector.detect(listOf(mine), seenOf(before), phoneB).isEmpty())

        // Older rows have no "created by": then the payer decides.
        val legacyMine = trip(listOf(expense("e3", "Tea", 4_000L, "m_b", null)), halves("e3", 4_000L))
        assertTrue(TripChangeDetector.detect(listOf(legacyMine), seenOf(before), phoneB).isEmpty())
    }

    @Test
    fun `NT_03 several changes in one trip become one notification, with payments that involve me`() {
        val before = trip()
        val after = trip(
            expenses = listOf(
                expense("e1", "Cab", 60_000L, "m_a", phoneA),
                expense("e2", "Lunch", 40_000L, "m_a", phoneA)
            ),
            splits = halves("e1", 60_000L) + halves("e2", 40_000L),
            settlements = listOf(
                payment("s1", "m_a", "m_b", 50_000L),
                payment("s2", "m_b", "m_a", 20_000L),
                payment("advance_1", "m_a", "m_b", 99_000L)
            )
        )
        val all = TripChangeDetector.detect(listOf(after), seenOf(before), phoneB)
        assertEquals(1, all.size, "One notification per trip")
        assertEquals(
            listOf(
                "2 new expenses · ₹1,000.00 · your share ₹500.00",
                "Alice paid you ₹500.00",
                "Your payment of ₹200.00 to Alice was recorded"
            ),
            all.single().lines
        )
        assertEquals(3, all.single().text.lines().size)
    }

    @Test
    fun `NT_04 an invite to a new trip is announced, a trip that was merely restored is not`() {
        val invited = trip(myStatus = "PENDING")
        val invite = TripChangeDetector.detect(listOf(invited), SeenState(), phoneB).single()
        assertEquals("Goa", invite.title)
        assertEquals(listOf("You were added to this trip. Open the app to accept."), invite.lines)

        val restored = trip(listOf(expense("e1", "Cab", 60_000L, "m_a", phoneA)), halves("e1", 60_000L))
        assertTrue(TripChangeDetector.detect(listOf(restored), SeenState(), phoneB).isEmpty())
    }

    @Test
    fun `NT_05 a trip wrapped up by someone else is announced once, by me never`() {
        val before = trip()
        val endedByAlice = trip(ended = true, endedByPhone = phoneA)
        assertEquals(
            listOf("Alice wrapped up this trip"),
            TripChangeDetector.detect(listOf(endedByAlice), seenOf(before), phoneB).single().lines
        )
        assertTrue(TripChangeDetector.detect(listOf(endedByAlice), seenOf(endedByAlice), phoneB).isEmpty())
        val endedByMe = trip(ended = true, endedByPhone = phoneB)
        assertTrue(TripChangeDetector.detect(listOf(endedByMe), seenOf(before), phoneB).isEmpty())
    }

    @Test
    fun `NT_06 the seen state survives being saved and loaded`() {
        assertNull(store.seen(), "Nothing is remembered before the first check")
        val t = trip(
            listOf(expense("e1", "Cab", 60_000L, "m_a", phoneA)),
            halves("e1", 60_000L),
            listOf(payment("s1", "m_a", "m_b", 50_000L)),
            ended = true
        )
        store.saveSeen(seenOf(t))
        assertEquals(seenOf(t), TripNotificationStore(context).seen())
        assertTrue(store.enabled, "Notifications are on by default")
        store.setChangeStamp(gid, 7L)
        assertEquals(7L, TripNotificationStore(context).changeStamp(gid))
    }

    // ---------- the background check against the fake server ----------

    private suspend fun aliceSyncs(dao: SplitMateDao) {
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gatewayA)
        assertNotNull(
            CloudGroupSyncRepository.syncGroupWithCloud(
                context = context,
                dao = dao,
                groupId = gid,
                localUserPhone10 = phoneA,
                localUserName = "Alice",
                isLocalMutation = true
            )
        )
    }

    /** Alice has the trip and uploads it; Bob's phone restores it. Returns (aliceDao, bobDao). */
    private suspend fun twoPhones(): Pair<SplitMateDao, SplitMateDao> {
        val aliceDao = newDb()
        aliceDao.insertGroup(group)
        aliceDao.insertMembers(
            listOf(
                GroupMemberEntity("m_a", gid, "Alice", "a", isCurrentUser = true, upiId = "", userPhone = phoneA, inviteStatus = "JOINED"),
                GroupMemberEntity("m_b", gid, "Bob", "b", isCurrentUser = false, upiId = "", userPhone = phoneB, inviteStatus = "JOINED")
            )
        )
        server.seedGroupDoc(
            groupId = gid,
            name = "Goa",
            joinCode6 = CloudGroupSyncRepository.deriveGroupJoinCode6(gid),
            memberUids = listOf("uid_a", "uid_b"),
            organizerUids = listOf("uid_a")
        )
        aliceSyncs(aliceDao)

        val bobDao = newDb()
        bobDao.upsertUserProfile(
            UserProfileEntity(
                name = "Bob",
                avatarSeed = "Bob|Neutral|open-peeps|Buckwheat",
                countryName = "India",
                currencyCode = "INR",
                currencySymbol = "₹",
                upiId = "",
                userPhone = phoneB,
                isPhoneVerified = true
            )
        )
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gatewayB)
        CloudGroupSyncRepository.restoreAndSyncAllForVerifiedPhone(context = context, dao = bobDao, phone10 = phoneB)
        assertNotNull(bobDao.getGroupById(gid))
        return aliceDao to bobDao
    }

    private fun bobChecker(bobDao: SplitMateDao, onScreen: Boolean = false) = TripUpdateChecker(
        context = context,
        dao = bobDao,
        store = store,
        uid = "uid_b",
        gateway = gatewayB,
        isAppOnScreen = { onScreen },
        hasLiveUi = { false }
    )

    private suspend fun aliceAddsExpense(aliceDao: SplitMateDao, id: String, title: String, cents: Long) {
        aliceDao.insertExpenseWithSplits(
            expense(id, title, cents, "m_a", phoneA).copy(syncStatus = "PENDING"),
            halves(id, cents)
        )
        aliceSyncs(aliceDao)
        CloudGroupSyncRepository.cloudLedger = CloudLedgerBridge(gatewayB)
    }

    @Test
    fun `NT_07 with the app closed, a change by someone else is fetched and announced once, and a quiet check costs one read per trip`() =
        runBlocking {
            val (aliceDao, bobDao) = twoPhones()

            // Bob had the app open and closed it: everything so far is seen.
            assertTrue(bobChecker(bobDao, onScreen = true).run().isEmpty())
            // First closed-app check learns the trip's current stamp; nothing new to say.
            assertTrue(bobChecker(bobDao).run().isEmpty())

            aliceAddsExpense(aliceDao, "exp_new_1", "Scooter rent", 80_000L)
            val announced: List<TripNotification> = bobChecker(bobDao).run()
            assertEquals(1, announced.size)
            assertEquals("Goa", announced.single().title)
            assertEquals(listOf("New expense: Scooter rent · ₹800.00 · your share ₹400.00"), announced.single().lines)
            assertEquals(1, bobDao.getExpensesForGroup(gid).size, "The change was synced onto Bob's phone")

            // Nothing changed since: one read for the one trip, no sync, nothing announced.
            val readsBefore = gatewayB.changeStampReads
            val joinsBefore = gatewayB.joinGroupCalls.size
            assertTrue(bobChecker(bobDao).run().isEmpty())
            assertEquals(readsBefore + 1, gatewayB.changeStampReads)
            assertEquals(joinsBefore, gatewayB.joinGroupCalls.size, "A quiet trip must not be synced again")
        }

    @Test
    fun `NT_08 nothing is announced while the app is on screen or when notifications are switched off`() = runBlocking {
        val (aliceDao, bobDao) = twoPhones()
        assertTrue(bobChecker(bobDao, onScreen = true).run().isEmpty())
        assertTrue(bobChecker(bobDao).run().isEmpty())

        // Switched off: no network read at all, and what arrives meanwhile is not announced later.
        store.enabled = false
        aliceAddsExpense(aliceDao, "exp_off_1", "Ferry", 30_000L)
        val readsBefore = gatewayB.changeStampReads
        assertTrue(bobChecker(bobDao).run().isEmpty())
        assertEquals(readsBefore, gatewayB.changeStampReads, "Switched off means no background reads")

        // Switched back on, app on screen: the open app shows changes itself, so nothing is announced.
        store.enabled = true
        assertTrue(bobChecker(bobDao, onScreen = true).run().isEmpty())
        aliceAddsExpense(aliceDao, "exp_on_1", "Coffee", 10_000L)
        // The next closed-app check announces only what Bob has not seen.
        val lines = bobChecker(bobDao).run().single().lines
        assertEquals(1, lines.size)
        assertTrue(lines.single().contains("new expense", ignoreCase = true), lines.toString())
    }

    @Test
    fun `NT_09 a wrapped-up trip is not checked in the background`() = runBlocking {
        val (_, bobDao) = twoPhones()
        assertTrue(bobChecker(bobDao, onScreen = true).run().isEmpty())
        GroupLedgerExtrasStore.setTripLifecycle(
            context,
            gid,
            TripLifecycleResolver.buildWrapUpRecord(existing = null, nowEpochMs = System.currentTimeMillis(), endedByPhone = phoneB)
        )
        val readsBefore = gatewayB.changeStampReads
        assertTrue(bobChecker(bobDao).run().isEmpty())
        assertEquals(readsBefore, gatewayB.changeStampReads, "Ended trips cost no background reads")
    }

    // ---------- Android plumbing ----------

    @Test
    fun `NT_10 notifications are shown only with the Android permission, one per trip, and the job is scheduled every 15 minutes`() {
        val manager = context.getSystemService(NotificationManager::class.java)
        val toShow = listOf(TripNotification(gid, "Goa", listOf("New expense: Cab · ₹600.00", "Alice paid you ₹500.00")))

        assertEquals(0, TripNotifier.post(context, toShow), "Without the permission nothing is shown")
        assertEquals(0, Shadows.shadowOf(manager).allNotifications.size)

        Shadows.shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertEquals(1, TripNotifier.post(context, toShow))
        val shown = Shadows.shadowOf(manager).allNotifications.single()
        assertEquals("Goa", shown.extras.getString("android.title"))
        assertEquals("New expense: Cab · ₹600.00", shown.extras.getCharSequence("android.text").toString())
        assertNotNull(manager.getNotificationChannel(TripNotifier.CHANNEL_ID))

        // A newer notification for the same trip replaces the old one.
        assertEquals(1, TripNotifier.post(context, listOf(TripNotification(gid, "Goa", listOf("2 new expenses · ₹900.00")))))
        assertEquals(1, Shadows.shadowOf(manager).allNotifications.size)

        TripUpdateScheduler.ensureScheduled(context)
        TripUpdateScheduler.ensureScheduled(context)
        val jobs = context.getSystemService(JobScheduler::class.java).allPendingJobs
        assertEquals(1, jobs.size, "Scheduling twice keeps one job")
        assertTrue(jobs.single().isPeriodic)
        assertEquals(TripUpdateScheduler.PERIOD_MS, jobs.single().intervalMillis)
        assertTrue(jobs.single().isPersisted)
    }
}
