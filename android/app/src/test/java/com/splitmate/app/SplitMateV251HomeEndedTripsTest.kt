package com.splitmate.app

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.splitmate.app.data.GroupLedgerExtrasStore
import com.splitmate.app.data.TripLifecycleResolver
import com.splitmate.app.ui.SplitMateMaterial3ExpressiveTheme
import com.splitmate.app.ui.SplitMateViewModel
import com.splitmate.app.ui.components.LocalReducedMotion
import com.splitmate.app.ui.homeTripSections
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * rc31: Home shows the trips still running; trips the organizer wrapped up sit behind an
 * "Ended trips (N)" row. The screen is made very tall so the whole Home list is composed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h3200dp-xxhdpi")
class SplitMateV251HomeEndedTripsTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val endedSubtitle = "Ended · tap to view"
    private val activeSubtitle = "Tap to view expenses and balances"

    @Before
    fun setup() {
        GroupLedgerExtrasStore.resetForTests()
    }

    @After
    fun tearDown() {
        GroupLedgerExtrasStore.resetForTests()
    }

    private fun wrapUp(groupId: String) {
        GroupLedgerExtrasStore.setTripLifecycle(
            null,
            groupId,
            TripLifecycleResolver.buildWrapUpRecord(
                existing = GroupLedgerExtrasStore.tripLifecycle(groupId),
                nowEpochMs = System.currentTimeMillis(),
                endedByPhone = ""
            )
        )
    }

    private fun reopen(groupId: String) {
        GroupLedgerExtrasStore.setTripLifecycle(
            null,
            groupId,
            TripLifecycleResolver.buildReopenRecord(
                existing = GroupLedgerExtrasStore.tripLifecycle(groupId),
                nowEpochMs = System.currentTimeMillis() + 5L
            )
        )
    }

    private fun settle() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(1200L)
        compose.waitForIdle()
    }

    @Test
    fun `HE_01 sections keep order, split by ended state and label the toggle and the balance line`() {
        val all = listOf("a", "b", "c", "d")
        val none = homeTripSections(all, { it }) { false }
        assertEquals(all, none.active)
        assertEquals(emptyList<String>(), none.ended)
        assertNull(none.endedToggleLabel(showEnded = false), "No row when nothing has ended")
        assertEquals("Across 4 active groups", none.balanceScopeLabel())
        assertEquals("1 active group", homeTripSections(listOf("a"), { it }) { false }.balanceScopeLabel())

        val two = homeTripSections(all, { it }) { it == "b" || it == "d" }
        assertEquals(listOf("a", "c"), two.active)
        assertEquals(listOf("b", "d"), two.ended)
        assertEquals(listOf("a", "c"), two.listed(showEnded = false))
        assertEquals(listOf("a", "c", "b", "d"), two.listed(showEnded = true), "Ended trips come after active ones")
        assertEquals("Ended trips (2)", two.endedToggleLabel(showEnded = false))
        assertEquals("Hide ended trips", two.endedToggleLabel(showEnded = true))
        assertEquals("Across 4 trips (2 ended)", two.balanceScopeLabel())

        val one = homeTripSections(all, { it }) { it == "c" }
        assertEquals("Ended trips (1)", one.endedToggleLabel(showEnded = false))

        val onlyEnded = homeTripSections(listOf("a"), { it }) { true }
        assertEquals(emptyList<String>(), onlyEnded.listed(showEnded = false))
        assertEquals("1 trip (ended)", onlyEnded.balanceScopeLabel())
    }

    @Test
    fun `HE_02 Home hides a wrapped-up trip behind Ended trips, shows it on tap, and brings it back when reopened`() {
        val vm = SplitMateViewModel()
        compose.setContent {
            val ui by vm.uiState.collectAsStateWithLifecycle()
            CompositionLocalProvider(LocalReducedMotion provides true) {
                SplitMateMaterial3ExpressiveTheme(themeMode = ui.activeThemeMode, darkTheme = ui.isDarkTheme) {
                    SplitMateApp(vm)
                }
            }
        }
        settle()

        // Two demo trips, both running: both cards, no "Ended trips" row.
        compose.onAllNodesWithText(activeSubtitle).assertCountEquals(2)
        compose.onAllNodesWithText("Ended trips (1)").assertCountEquals(0)
        compose.onAllNodesWithText("Across 2 active groups").assertCountEquals(1)

        // The organizer wraps one up: it leaves the list and the row appears.
        wrapUp("g_mission")
        settle()
        compose.onAllNodesWithText(activeSubtitle).assertCountEquals(1)
        compose.onAllNodesWithText(endedSubtitle).assertCountEquals(0)
        compose.onAllNodesWithText("Across 2 trips (1 ended)").assertCountEquals(1)
        compose.onNodeWithText("Ended trips (1)").assertExists()

        // Tapping the row lists the ended trip below the active one, marked as ended.
        compose.onNodeWithText("Ended trips (1)").performClick()
        settle()
        compose.onAllNodesWithText(activeSubtitle).assertCountEquals(1)
        compose.onAllNodesWithText(endedSubtitle).assertCountEquals(1)
        compose.onNodeWithText("Hide ended trips").assertExists()

        // Tapping again hides it.
        compose.onNodeWithText("Hide ended trips").performClick()
        settle()
        compose.onAllNodesWithText(endedSubtitle).assertCountEquals(0)

        // Reopening the trip puts it back among the active ones and removes the row.
        reopen("g_mission")
        settle()
        compose.onAllNodesWithText(activeSubtitle).assertCountEquals(2)
        compose.onAllNodesWithText("Ended trips (1)").assertCountEquals(0)
        compose.onAllNodesWithText("Hide ended trips").assertCountEquals(0)
    }
}
