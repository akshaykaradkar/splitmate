package com.splitmate.app

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.splitmate.app.data.CloudGroupSyncRepository
import com.splitmate.app.data.ExpenseGroupEntity
import com.splitmate.app.data.SplitMateRoomDatabase
import com.splitmate.app.data.cloud.AccountSession
import com.splitmate.app.data.cloud.AuthGateway
import com.splitmate.app.data.cloud.LiveSyncStatus
import com.splitmate.app.data.cloud.SignInResult
import com.splitmate.app.ui.SplitMateMaterial3ExpressiveTheme
import com.splitmate.app.ui.SplitMateViewModel
import com.splitmate.app.ui.account.AccountSyncCard
import com.splitmate.app.ui.account.AccountUiState
import com.splitmate.app.ui.account.liveSyncLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h780dp")
class SplitMateV250LiveSyncViewModelTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val testDispatcher = StandardTestDispatcher()
    private val openDbs = mutableListOf<SplitMateRoomDatabase>()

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
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        CloudGroupSyncRepository.resetInMemoryStateForTests()
        openDbs.forEach { it.close() }
        openDbs.clear()
    }

    private fun newDb(): SplitMateRoomDatabase =
        Room.inMemoryDatabaseBuilder(context, SplitMateRoomDatabase::class.java)
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .allowMainThreadQueries()
            .build()
            .also { openDbs.add(it) }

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
    fun `LVM_01 liveSyncLine formats all four status states`() {
        assertNull(liveSyncLine(LiveSyncStatus.SignedOut))
        assertEquals(
            "Live sync is on. New trips will sync here.",
            liveSyncLine(LiveSyncStatus.Active(readyGroups = 0, totalGroups = 0))
        )
        assertEquals(
            "Live sync is on for 1 trip.",
            liveSyncLine(LiveSyncStatus.Active(readyGroups = 1, totalGroups = 1))
        )
        assertEquals(
            "Live sync is on for 3 trips.",
            liveSyncLine(LiveSyncStatus.Active(readyGroups = 3, totalGroups = 3))
        )
        assertEquals(
            "Connecting live sync… 1 of 3 trips ready.",
            liveSyncLine(LiveSyncStatus.Active(readyGroups = 1, totalGroups = 3))
        )
        assertNull(liveSyncLine(LiveSyncStatus.SignedOut, notUploaded = 2))
        assertEquals(
            "Live sync is on for 2 trips. 1 record not uploaded yet.",
            liveSyncLine(LiveSyncStatus.Active(readyGroups = 2, totalGroups = 2), notUploaded = 1)
        )
        assertEquals(
            "Live sync is on for 2 trips. 3 records not uploaded yet.",
            liveSyncLine(LiveSyncStatus.Active(readyGroups = 2, totalGroups = 2), notUploaded = 3)
        )
    }

    @Test
    fun `LVM_02 ViewModel forwards non-demo groups on sign-in, excludes demo, clears on sign-out, updates liveSyncLine`() =
        runTest(testDispatcher) {
            val db = newDb()
            val dao = db.dao()
            dao.insertGroup(ExpenseGroupEntity("grp_real", "Spiti", "INR", "Terrain", isDemoSeed = false, createdAt = 100L))
            dao.insertGroup(ExpenseGroupEntity("grp_demo", "Demo Trip", "INR", "Flight", isDemoSeed = true, createdAt = 90L))

            val auth = FakeAuth(AccountSession("uid_1", "Akshay", "akshay@example.com"))
            val gateway = FakeCloudLedgerGateway(FakeCloudServer())
            val vm = SplitMateViewModel(
                dao = dao,
                ioDispatcher = testDispatcher,
                appContext = context,
                authGateway = auth,
                cloudLedgerGateway = gateway
            )
            advanceUntilIdle()

            assertNotNull(CloudGroupSyncRepository.cloudLedger)
            awaitUntil("Expected setGroups call for uid_1 with non-demo group grp_real") {
                gateway.setGroupsCalls.any { it.first == "uid_1" && it.second.isNotEmpty() }
            }
            val nonEmptyCall = gateway.setGroupsCalls.last { it.first == "uid_1" && it.second.isNotEmpty() }
            assertEquals(listOf("grp_real"), nonEmptyCall.second.map { it.groupId })

            gateway.emitStatus(LiveSyncStatus.Active(readyGroups = 1, totalGroups = 1))
            awaitUntil("Expected liveSyncLine to update to Active(1, 1)") {
                vm.uiState.value.liveSyncLine == "Live sync is on for 1 trip."
            }
            assertEquals("Live sync is on for 1 trip.", vm.uiState.value.liveSyncLine)

            vm.signOutOfGoogle()
            awaitUntil("Expected sign-out setGroups(null, emptyList()) call") {
                val last = gateway.setGroupsCalls.lastOrNull()
                last != null && last.first == null && last.second.isEmpty()
            }
            val signOutCall = gateway.setGroupsCalls.last()
            assertNull(signOutCall.first)
            assertTrue(signOutCall.second.isEmpty())

            gateway.emitStatus(LiveSyncStatus.SignedOut)
            awaitUntil("Expected liveSyncLine to clear after SignedOut status") {
                vm.uiState.value.liveSyncLine == null
            }
            assertNull(vm.uiState.value.liveSyncLine)
        }

    @Test
    fun `LVM_03 no-arg ViewModel leaves cloudLedger null`() = runTest(testDispatcher) {
        CloudGroupSyncRepository.cloudLedger = null
        SplitMateViewModel()
        assertNull(CloudGroupSyncRepository.cloudLedger)
    }

    @Test
    fun `LVM_04 SignedIn AccountSyncCard renders custom liveSyncLine`() {
        compose.setContent {
            SplitMateMaterial3ExpressiveTheme {
                AccountSyncCard(
                    state = AccountUiState.SignedIn("Akshay Karadkar", "akshay@example.com"),
                    onSignIn = {},
                    onSignOut = {},
                    liveSyncLine = "Live sync is on for 2 trips."
                )
            }
        }
        compose.onNodeWithText("Live sync is on for 2 trips.").assertIsDisplayed()
    }
}
