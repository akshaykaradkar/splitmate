package com.splitmate.app

import androidx.activity.ComponentActivity
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import com.splitmate.app.data.ExpenseEntity
import com.splitmate.app.data.ExpenseGroupEntity
import com.splitmate.app.data.SettlementEntity
import com.splitmate.app.ui.SplitMateMaterial3ExpressiveTheme
import com.splitmate.app.ui.SplitMateThemeMode
import com.splitmate.app.ui.account.AccountUiState
import com.splitmate.app.ui.account.GoogleSyncSetupScreen
import com.splitmate.app.ui.account.LiveSyncPromptBanner
import com.splitmate.app.ui.account.PendingSyncCaption
import com.splitmate.app.ui.account.SyncStatusSummary
import com.splitmate.app.ui.account.heroLabel
import com.splitmate.app.ui.account.pendingSyncCount
import com.splitmate.app.ui.account.pillLabel
import com.splitmate.app.ui.account.routeAfterOnboarding
import com.splitmate.app.ui.account.syncStatusSummary
import com.splitmate.app.ui.components.CategoryBatchData
import com.splitmate.app.ui.components.FoodDiningData
import com.splitmate.app.ui.components.LocalReducedMotion
import com.splitmate.app.ui.components.MoneyExpenseItem
import com.splitmate.app.ui.components.pendingSyncCount
import com.splitmate.app.ui.theme.ExpenseCardKind
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h780dp")
class SplitMateV250SyncStatusUiTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @After
    fun resetClock() {
        compose.mainClock.autoAdvance = true
    }

    private fun exp(
        id: String,
        groupId: String = "g1",
        syncStatus: String = "SYNCED"
    ) = ExpenseEntity(
        expenseId = id,
        groupId = groupId,
        title = id,
        payerId = "m1",
        baseSubtotalCents = 1000L,
        taxCents = 0L,
        tipCents = 0L,
        totalAmountCents = 1000L,
        lockedMultiplier = 1.0,
        unassignedBaseCents = 0L,
        currencyCode = "INR",
        lockedExchangeRate = 1.0,
        syncStatus = syncStatus
    )

    private fun settle(
        id: String,
        groupId: String = "g1",
        syncStatus: String = "SYNCED"
    ) = SettlementEntity(
        settlementId = id,
        groupId = groupId,
        fromMemberId = "m2",
        fromMemberName = "Bob",
        toMemberId = "m1",
        toMemberName = "Alice",
        amountCents = 1000L,
        currencyCode = "INR",
        lockedExchangeRate = 1.0,
        syncStatus = syncStatus
    )

    @Test
    fun `SS_01 syncStatusSummary priority order`() {
        assertEquals(SyncStatusSummary.Offline(4), syncStatusSummary(isOffline = true, isSyncing = true, pendingCount = 4))
        assertEquals(SyncStatusSummary.Offline(0), syncStatusSummary(isOffline = true, isSyncing = false, pendingCount = -2))
        assertEquals(SyncStatusSummary.Syncing, syncStatusSummary(isOffline = false, isSyncing = true, pendingCount = 3))
        assertEquals(SyncStatusSummary.Waiting(2), syncStatusSummary(isOffline = false, isSyncing = false, pendingCount = 2))
        assertEquals(SyncStatusSummary.Synced, syncStatusSummary(isOffline = false, isSyncing = false, pendingCount = 0))
    }

    @Test
    fun `SS_02 heroLabel and pillLabel for every variant`() {
        assertEquals("Syncing…", SyncStatusSummary.Syncing.heroLabel())
        assertEquals("Offline", SyncStatusSummary.Offline(0).heroLabel())
        assertEquals("Offline · 3 waiting", SyncStatusSummary.Offline(3).heroLabel())
        assertEquals("1 change waiting", SyncStatusSummary.Waiting(1).heroLabel())
        assertEquals("5 changes waiting", SyncStatusSummary.Waiting(5).heroLabel())
        assertEquals("All synced", SyncStatusSummary.Synced.heroLabel())

        assertEquals("Syncing", SyncStatusSummary.Syncing.pillLabel(syncOn = true))
        assertEquals("Offline", SyncStatusSummary.Offline(0).pillLabel(syncOn = true))
        assertEquals("2 waiting", SyncStatusSummary.Offline(2).pillLabel(syncOn = true))
        assertEquals("4 waiting", SyncStatusSummary.Waiting(4).pillLabel(syncOn = true))
        assertEquals("Synced", SyncStatusSummary.Synced.pillLabel(syncOn = true))
        // rc34: without a phone number and Google sign-in nothing leaves the phone.
        assertEquals("Works offline", SyncStatusSummary.Synced.pillLabel(syncOn = false))
        assertEquals("Works offline", SyncStatusSummary.Waiting(4).pillLabel(syncOn = false))
        assertEquals("Offline", SyncStatusSummary.Offline(2).pillLabel(syncOn = false))
    }

    @Test
    fun `SS_03 pendingSyncCount counts PENDING expenses and payments and ignores SYNCED and demo groups`() {
        val groups = listOf(
            ExpenseGroupEntity("g_real", "Goa", isDemoSeed = false),
            ExpenseGroupEntity("g_demo", "Demo", isDemoSeed = true)
        )
        val expenses = listOf(
            exp("e1", "g_real", "PENDING"),
            exp("e2", "g_real", "pending"),
            exp("e3", "g_real", "SYNCED"),
            exp("e4", "g_demo", "PENDING")
        )
        val settlements = listOf(
            settle("s1", "g_real", "PENDING"),
            settle("s2", "g_real", "SYNCED"),
            settle("s3", "g_demo", "PENDING")
        )
        assertEquals(3, pendingSyncCount(groups, expenses, settlements))
    }

    @Test
    fun `SS_04 routeAfterOnboarding routes only when available and not signed in`() {
        assertEquals("google_setup", routeAfterOnboarding(true, AccountUiState.SignedOut))
        assertEquals("google_setup", routeAfterOnboarding(true, AccountUiState.SigningIn))
        assertEquals("google_setup", routeAfterOnboarding(true, AccountUiState.Error("No internet")))
        assertEquals("dashboard", routeAfterOnboarding(true, AccountUiState.SignedIn("Akshay", "a@b.com")))
        assertEquals("dashboard", routeAfterOnboarding(false, AccountUiState.SignedOut))
    }

    @Test
    fun `SS_05 MoneyExpenseItem pendingSyncCount works for single expense and batch`() {
        val singlePending = MoneyExpenseItem.Food(
            key = "f1",
            data = FoodDiningData(
                id = "e1",
                restaurantName = "Dinner",
                mealType = "Dinner",
                locationName = null,
                payerName = "Alice",
                totalAmountFormatted = "₹10",
                perPersonFormatted = "₹5 / person",
                splitCount = 2,
                isEqualSplit = true,
                dateLabel = "12 Nov"
            ),
            expense = exp("e1", syncStatus = "PENDING")
        )
        val singleSynced = MoneyExpenseItem.Food(
            key = "f2",
            data = FoodDiningData(
                id = "e2",
                restaurantName = "Coffee",
                mealType = "Coffee",
                locationName = null,
                payerName = "Alice",
                totalAmountFormatted = "₹10",
                perPersonFormatted = "₹5 / person",
                splitCount = 2,
                isEqualSplit = true,
                dateLabel = "12 Nov"
            ),
            expense = exp("e2", syncStatus = "SYNCED")
        )
        val batch = MoneyExpenseItem.Batch(
            key = "b1",
            data = CategoryBatchData(
                id = "batch_food",
                kind = ExpenseCardKind.FOOD,
                title = "Food",
                subtitle = "3 meals",
                payerName = "Alice",
                totalAmountFormatted = "₹30",
                count = 3,
                unitSingular = "meal",
                unitPlural = "meals",
                rows = emptyList()
            ),
            expenses = listOf(
                exp("e1", syncStatus = "PENDING"),
                exp("e2", syncStatus = "SYNCED"),
                exp("e3", syncStatus = "PENDING")
            )
        )
        assertEquals(1, singlePending.pendingSyncCount())
        assertEquals(0, singleSynced.pendingSyncCount())
        assertEquals(2, batch.pendingSyncCount())
    }

    @Test
    fun `SS_06 LiveSyncPromptBanner shows title and button and hides when SignedIn`() {
        var state by mutableStateOf<AccountUiState>(AccountUiState.SignedOut)
        var clicks = 0
        compose.setContent {
            SplitMateMaterial3ExpressiveTheme {
                LiveSyncPromptBanner(state = state, onSignIn = { clicks++ })
            }
        }
        compose.onNodeWithText("Live sync is off").assertIsDisplayed()
        compose.onNodeWithText("Continue with Google").performClick()
        compose.waitForIdle()
        assertEquals(1, clicks)

        state = AccountUiState.SignedIn("Akshay", "akshay@example.com")
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithText("Live sync is off").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `SS_07 LiveSyncPromptBanner handles SigningIn and Error states`() {
        var state by mutableStateOf<AccountUiState>(AccountUiState.SigningIn)
        compose.setContent {
            SplitMateMaterial3ExpressiveTheme {
                LiveSyncPromptBanner(state = state, onSignIn = {})
            }
        }
        compose.onNodeWithText("Signing in…").assertIsDisplayed()
        assertTrue(compose.onAllNodesWithText("Continue with Google").fetchSemanticsNodes().isEmpty())

        state = AccountUiState.Error("No internet right now.")
        compose.waitForIdle()
        compose.onNodeWithText("No internet right now.").assertIsDisplayed()
        compose.onNodeWithText("Continue with Google").assertIsDisplayed()
    }

    @Test
    fun `SS_08 interactive targets meet 48dp minimum touch height on banner and setup screen`() {
        var screen by mutableStateOf("banner")
        var setupState by mutableStateOf<AccountUiState>(AccountUiState.SignedOut)
        compose.setContent {
            SplitMateMaterial3ExpressiveTheme {
                if (screen == "banner") {
                    LiveSyncPromptBanner(state = AccountUiState.SignedOut, onSignIn = {})
                } else {
                    GoogleSyncSetupScreen(
                        state = setupState,
                        liveSyncLine = null,
                        onSignIn = {},
                        onSignOut = {},
                        onContinue = {},
                        onLater = {}
                    )
                }
            }
        }
        assertTrue(compose.onNodeWithText("Continue with Google").getUnclippedBoundsInRoot().height >= 48.dp)

        screen = "setup"
        compose.waitForIdle()
        assertTrue(compose.onNodeWithText("Continue with Google").getUnclippedBoundsInRoot().height >= 48.dp)
        assertTrue(compose.onNodeWithText("Do this later").getUnclippedBoundsInRoot().height >= 48.dp)

        setupState = AccountUiState.SignedIn("Akshay", "akshay@example.com")
        compose.waitForIdle()
        assertTrue(compose.onNodeWithText("Continue").getUnclippedBoundsInRoot().height >= 48.dp)
    }

    @Test
    fun `SS_09 GoogleSyncSetupScreen flows SignedOut and SignedIn and marks headline heading`() {
        var state by mutableStateOf<AccountUiState>(AccountUiState.SignedOut)
        var laterCalls = 0
        var continueCalls = 0
        compose.setContent {
            SplitMateMaterial3ExpressiveTheme {
                GoogleSyncSetupScreen(
                    state = state,
                    liveSyncLine = "Live sync is on for 2 trips.",
                    onSignIn = {},
                    onSignOut = {},
                    onContinue = { continueCalls++ },
                    onLater = { laterCalls++ }
                )
            }
        }
        val headingNode = compose.onNode(
            hasText("One last step") and
                SemanticsMatcher("isHeading") { it.config.getOrNull(SemanticsProperties.Heading) != null }
        )
        headingNode.assertIsDisplayed()
        compose.onNodeWithText("Do this later").performClick()
        assertEquals(1, laterCalls)

        state = AccountUiState.SignedIn("Akshay", "akshay@example.com")
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithText("Do this later").fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("Continue").performClick()
        assertEquals(1, continueCalls)
    }

    @Test
    fun `SS_10 PendingSyncCaption respects 2500ms online delay and shows immediately offline`() {
        var count by mutableIntStateOf(1)
        var offline by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalReducedMotion provides true) {
                SplitMateMaterial3ExpressiveTheme {
                    PendingSyncCaption(pendingCount = count, isOffline = offline)
                }
            }
        }
        compose.mainClock.advanceTimeBy(2_000L)
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithText("Waiting to sync").fetchSemanticsNodes().isEmpty())

        compose.mainClock.advanceTimeBy(600L)
        compose.waitForIdle()
        compose.onNodeWithText("Waiting to sync").assertIsDisplayed()

        // Offline shows immediately without waiting 2.5s
        count = 0
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(100L)
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithText("Waiting to sync").fetchSemanticsNodes().isEmpty())

        offline = true
        count = 3
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(100L)
        compose.waitForIdle()
        compose.onNodeWithText("3 expenses waiting to sync").assertIsDisplayed()

        count = 0
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(100L)
        compose.waitForIdle()
        assertFalse(
            compose.onAllNodesWithText("3 expenses waiting to sync").fetchSemanticsNodes().isNotEmpty()
        )
    }

    @Test
    fun `SS_11 banner, setup screen and caption meet WCAG contrast in every theme`() {
        fun linear(c: Float): Double =
            if (c <= 0.03928f) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

        fun luminance(color: Color): Double =
            0.2126 * linear(color.red) + 0.7152 * linear(color.green) + 0.0722 * linear(color.blue)

        fun contrast(fg: Color, bg: Color): Double {
            val l1 = luminance(fg)
            val l2 = luminance(bg)
            return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
        }

        var activeMode by mutableStateOf(SplitMateThemeMode.SUNLIT_BUCKWHEAT)
        var capturedScheme: ColorScheme? = null
        compose.setContent {
            CompositionLocalProvider(LocalReducedMotion provides true) {
                SplitMateMaterial3ExpressiveTheme(themeMode = activeMode, darkTheme = activeMode.isDark) {
                    capturedScheme = MaterialTheme.colorScheme
                }
            }
        }

        SplitMateThemeMode.entries.forEach { mode ->
            activeMode = mode
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(1500L)
            compose.waitForIdle()
            val cs = capturedScheme!!
            assertTrue(contrast(cs.onSurface, cs.surfaceContainerLowest) >= 4.5, "$mode banner title on card")
            assertTrue(contrast(cs.onSurfaceVariant, cs.surfaceContainerLowest) >= 4.5, "$mode banner body on card")
            assertTrue(contrast(cs.onSurface, cs.surfaceContainerLow) >= 4.5, "$mode setup headline on canvas")
            assertTrue(contrast(cs.onSurfaceVariant, cs.surfaceContainerLow) >= 4.5, "$mode setup/caption on canvas")
            assertTrue(contrast(cs.onTertiaryContainer, cs.tertiaryContainer) >= 3.0, "$mode banner icon")
            assertTrue(contrast(cs.onSecondaryContainer, cs.secondaryContainer) >= 3.0, "$mode setup benefit icon")
        }
    }
}
