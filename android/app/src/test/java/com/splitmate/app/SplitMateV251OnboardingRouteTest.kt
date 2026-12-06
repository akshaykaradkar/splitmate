package com.splitmate.app

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.splitmate.app.data.CloudGroupSyncRepository
import com.splitmate.app.data.SplitMateRoomDatabase
import com.splitmate.app.data.UserProfileEntity
import com.splitmate.app.data.cloud.AccountSession
import com.splitmate.app.data.cloud.AuthGateway
import com.splitmate.app.data.cloud.SignInResult
import com.splitmate.app.ui.SplitMateMaterial3ExpressiveTheme
import com.splitmate.app.ui.SplitMateViewModel
import com.splitmate.app.ui.components.LocalReducedMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * rc31 (bug hunt finding 1): the real navigation graph, not just the routing function.
 * - Finishing first-time setup while signed out of Google must land on "One last step".
 * - An existing user opening the app must land on Home, never on "One last step".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h3200dp-xxhdpi")
class SplitMateV251OnboardingRouteTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val openDbs = mutableListOf<SplitMateRoomDatabase>()

    private class SignedOutAuth : AuthGateway {
        override val session: StateFlow<AccountSession?> = MutableStateFlow<AccountSession?>(null).asStateFlow()
        override suspend fun signInWithGoogle(activityContext: Context): SignInResult = SignInResult.Cancelled
        override suspend fun signOut() = Unit
    }

    @Before
    fun setup() {
        CloudGroupSyncRepository.resetInMemoryStateForTests()
        CloudGroupSyncRepository.ntfyDisabledForTests = true
    }

    @After
    fun tearDown() {
        CloudGroupSyncRepository.ntfyDisabledForTests = false
        CloudGroupSyncRepository.resetInMemoryStateForTests()
        openDbs.forEach { it.close() }
        openDbs.clear()
    }

    private fun newDb(): SplitMateRoomDatabase =
        Room.inMemoryDatabaseBuilder(context, SplitMateRoomDatabase::class.java)
            .allowMainThreadQueries()
            .build()
            .also { openDbs.add(it) }

    private fun show(vm: SplitMateViewModel) {
        compose.setContent {
            val ui by vm.uiState.collectAsStateWithLifecycle()
            CompositionLocalProvider(LocalReducedMotion provides true) {
                SplitMateMaterial3ExpressiveTheme(themeMode = ui.activeThemeMode, darkTheme = ui.isDarkTheme) {
                    SplitMateApp(vm)
                }
            }
        }
    }

    private fun count(text: String): Int {
        compose.waitForIdle()
        return compose.onAllNodesWithText(text).fetchSemanticsNodes().size
    }

    private fun waitFor(message: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < deadline) {
            compose.mainClock.advanceTimeBy(300L)
            if (runCatching { condition() }.getOrDefault(false)) return
            Thread.sleep(40L)
        }
        assertTrue(condition(), message)
    }

    @Test
    fun `OR_01 finishing setup while signed out of Google lands on One last step and stays there`() {
        val vm = SplitMateViewModel(
            dao = newDb().dao(),
            ioDispatcher = Dispatchers.IO,
            appContext = context,
            authGateway = SignedOutAuth()
        )
        show(vm)
        waitFor("A new install starts without a profile") { !vm.uiState.value.hasRegisteredProfile }
        assertEquals(0, count("One last step"))

        vm.completeOnboarding(
            name = "Bob",
            countryName = "India",
            currencyCode = "INR",
            currencySymbol = "₹",
            avatarSeed = "Bob",
            userPhone = "9876543211"
        )
        waitFor("Setup must end on the Google step") { count("One last step") == 1 }

        // It must still be there after everything has settled (not replaced by Home).
        repeat(10) {
            compose.mainClock.advanceTimeBy(300L)
            Thread.sleep(40L)
        }
        assertEquals(1, count("One last step"), "The Google step was replaced by another screen")
        assertEquals(0, count("Active groups"))
    }

    @Test
    fun `OR_02 an existing signed-out user opening the app lands on Home, not on One last step`() {
        val db = newDb()
        runBlocking {
            db.dao().upsertUserProfile(
                UserProfileEntity(
                    name = "Bob",
                    avatarSeed = "Bob|Neutral|open-peeps|Buckwheat",
                    countryName = "India",
                    currencyCode = "INR",
                    currencySymbol = "₹",
                    upiId = "",
                    userPhone = "9876543211",
                    isPhoneVerified = true
                )
            )
        }
        val vm = SplitMateViewModel(
            dao = db.dao(),
            ioDispatcher = Dispatchers.IO,
            appContext = context,
            authGateway = SignedOutAuth()
        )
        show(vm)
        waitFor("The saved profile must load") { vm.uiState.value.hasRegisteredProfile }
        waitFor("An existing user must see Home") { count("Active groups") == 1 }
        repeat(10) {
            compose.mainClock.advanceTimeBy(300L)
            Thread.sleep(40L)
        }
        assertEquals(0, count("One last step"), "Existing users must not be sent to the setup step on every start")
        assertEquals(1, count("Active groups"))
    }
}
