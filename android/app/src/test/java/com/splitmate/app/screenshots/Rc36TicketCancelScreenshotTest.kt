package com.splitmate.app.screenshots

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.splitmate.app.TicketCancellation
import com.splitmate.app.data.ExpenseEntity
import com.splitmate.app.data.ExpenseSplitEntity
import com.splitmate.app.ui.SplitMateMaterial3ExpressiveTheme
import com.splitmate.app.ui.SplitMateThemeMode
import com.splitmate.app.ui.components.LocalReducedMotion
import com.splitmate.app.ui.screens.CancelTicketDialogBody
import com.splitmate.app.ui.screens.LocalTripHubExpenseActions
import com.splitmate.app.ui.screens.TripHubExpenseActions
import com.splitmate.app.ui.screens.TripHubManageExpenseRow
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Opt-in screenshots for rc36 ticket cancellation: the action row before and after cancelling, and
 * the "Cancel this ticket?" dialog with a refund typed in.
 * Run with `-Psplitmate.screenshots=true -Psplitmate.screenshots.dir=<dir>`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w412dp-h900dp-xxhdpi")
class Rc36TicketCancelScreenshotTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val outDir: String = System.getProperty("splitmate.screenshots.dir") ?: "build/screenshots/rc36_shots"

    @Before
    fun optIn() {
        assumeTrue(System.getProperty("splitmate.screenshots") == "true")
        File(outDir).mkdirs()
    }

    private val flight = ExpenseEntity(
        expenseId = "exp_t", groupId = "g", title = "Flight BLR to GOI", payerId = "m1",
        baseSubtotalCents = 800_000, taxCents = 0, tipCents = 0, totalAmountCents = 800_000,
        lockedMultiplier = 1.0, unassignedBaseCents = 0, currencyCode = "INR", lockedExchangeRate = 1.0,
        expenseCategory = "FLIGHT", createdAt = 1_000L
    )
    private val shares = (1..4).map { ExpenseSplitEntity("exp_t_sp_$it", "exp_t", "m$it", 200_000, 200_000) }

    /**
     * The dialog body is rendered on a plain surface: a stock text box inside a dialog window never
     * reports "idle" in this test harness (checked with a bare OutlinedTextField in an empty AlertDialog).
     */
    private fun themed(mode: SplitMateThemeMode, content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            CompositionLocalProvider(
                LocalReducedMotion provides true,
                LocalTripHubExpenseActions provides TripHubExpenseActions(canModify = { true }, openDetails = {})
            ) {
                SplitMateMaterial3ExpressiveTheme(themeMode = mode, darkTheme = mode == SplitMateThemeMode.WARM_ESPRESSO_NIGHT) {
                    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) { content() }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun rows(mode: SplitMateThemeMode, slug: String) {
        val cancelled = (TicketCancellation.cancel(flight, shares, 600_000, TicketCancellation.Scope.FULL, 9_000L) as TicketCancellation.Outcome.Ok).result.expense
        themed(mode) {
            Column(modifier = Modifier.padding(16.dp)) {
                TripHubManageExpenseRow(expense = flight, onDeleteExpense = {})
                TripHubManageExpenseRow(expense = cancelled, onDeleteExpense = {})
            }
        }
        compose.onNodeWithText("Cancel ticket").assertExists()
        compose.onNodeWithText("Undo cancel").assertExists()
        compose.onNodeWithText("Cancelled").assertExists()
        compose.onRoot().captureRoboImage("$outDir/cancel_rows_$slug.png")
    }

    /** The dialog's content on a plain surface (see [themed] for why not inside the dialog window). */
    private fun dialog(mode: SplitMateThemeMode, slug: String) {
        themed(mode) {
            Column(modifier = Modifier.padding(24.dp)) {
                CancelTicketDialogBody(
                    expense = flight, noun = "ticket", sharerCount = 4,
                    refundText = "6000", onRefundTextChange = {},
                    wholeTicket = true, onWholeTicketChange = {},
                    refund = 600_000L, problem = null
                )
            }
        }
        compose.onNodeWithText("Cancellation charge ₹2,000.00 · ₹500.00 each for 4 people").assertExists()
        compose.onNodeWithText("Whole ticket").assertExists()
        compose.onRoot().captureRoboImage("$outDir/cancel_dialog_$slug.png")
    }

    /** rc37: the "Add a cancelled ticket" form's content. */
    private fun addCancelled(mode: SplitMateThemeMode, slug: String) {
        val people = listOf("You", "Rahul", "Sam", "Priya").mapIndexed { i, n -> com.splitmate.app.ui.screens.CancelledTicketPerson("m${i + 1}", n) }
        themed(mode) {
            Column(modifier = Modifier.padding(24.dp)) {
                com.splitmate.app.ui.screens.LogCancelledTicketBody(
                    people = people,
                    fareText = "4980", onFareTextChange = {},
                    refundText = "4500", onRefundTextChange = {},
                    payerId = "m1", onPayerChange = {},
                    sharerIds = people.map { it.memberId }, onToggleSharer = {},
                    fare = 498_000L, refund = 450_000L, problem = null
                )
            }
        }
        compose.onNodeWithText("Cancellation charge ₹480.00 · ₹120.00 each for 4 people").assertExists()
        compose.onNodeWithText("Who shares it").assertExists()
        compose.onRoot().captureRoboImage("$outDir/add_cancelled_$slug.png")
    }

    @Test fun add_cancelled_buckwheat() = addCancelled(SplitMateThemeMode.SUNLIT_BUCKWHEAT, "buckwheat")

    @Test fun add_cancelled_espresso() = addCancelled(SplitMateThemeMode.WARM_ESPRESSO_NIGHT, "espresso")

    @Test fun rows_buckwheat() = rows(SplitMateThemeMode.SUNLIT_BUCKWHEAT, "buckwheat")

    @Test fun rows_espresso() = rows(SplitMateThemeMode.WARM_ESPRESSO_NIGHT, "espresso")

    @Test fun dialog_buckwheat() = dialog(SplitMateThemeMode.SUNLIT_BUCKWHEAT, "buckwheat")

    @Test fun dialog_espresso() = dialog(SplitMateThemeMode.WARM_ESPRESSO_NIGHT, "espresso")

    @Test fun dialog_matcha() = dialog(SplitMateThemeMode.KYOTO_MATCHA_YUZU, "matcha")
}
