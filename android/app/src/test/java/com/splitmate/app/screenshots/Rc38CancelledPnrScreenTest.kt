package com.splitmate.app.screenshots

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.github.takahirom.roborazzi.captureRoboImage
import com.splitmate.app.data.PnrNetworkRepository
import com.splitmate.app.ui.SplitMateMaterial3ExpressiveTheme
import com.splitmate.app.ui.SplitMateThemeMode
import com.splitmate.app.ui.SplitMateViewModel
import com.splitmate.app.ui.components.LocalReducedMotion
import com.splitmate.app.ui.screens.PnrExpenseReviewScreen
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.IOException

/**
 * rc38: the real train PNR screen, fed the real answer for a cancelled ticket the railway still
 * returns (every passenger CAN/MOD). Always runs (not opt-in): it checks the cancelled option is
 * actually on the screen. A picture is saved only when a screenshot folder is given.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w412dp-h2600dp-xxhdpi")
class Rc38CancelledPnrScreenTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val shotDir: String? = System.getProperty("splitmate.screenshots.dir")
        ?.takeIf { System.getProperty("splitmate.screenshots") == "true" }

    private val cancelledJson = """
        {"data":{"pnrResponse":{"pnr":"3001309130","trainNo":"11140","trainName":"HPT CSMT EXP","doj":"27-12-2026",
        "quota":"GN","destinationDoj":"28-12-2026","from":"BDM","to":"CSMT","reservationUpto":"CSMT","boardingPoint":"BDM",
        "class":"3A","chartPrepared":false,"passengerCount":4,"passengerStatus":[
        {"number":1,"coach":"","berth":0,"bookingStatus":"GNWL  83","currentStatus":"CAN/MOD","currentStatusNew":"CAN/MOD"},
        {"number":2,"coach":"","berth":0,"bookingStatus":"GNWL  84","currentStatus":"CAN/MOD","currentStatusNew":"CAN/MOD"},
        {"number":3,"coach":"","berth":0,"bookingStatus":"GNWL  85","currentStatus":"CAN/MOD","currentStatusNew":"CAN/MOD"},
        {"number":4,"coach":"","berth":0,"bookingStatus":"GNWL  86","currentStatus":"CAN/MOD","currentStatusNew":"CAN/MOD"}],
        "cacheTime":"0001-01-01T00:00:00","error":null,"errorCode":0,"departureTime":"16:14","arrivalTime":"11:55",
        "bookingFare":"0","ticketFare":"0","duration":"19:41"}}}
    """.trimIndent()

    private val appContext: android.content.Context get() = androidx.test.core.app.ApplicationProvider.getApplicationContext()

    /**
     * The test harness's default network does not claim to reach the internet, which the app reads
     * as "no internet". Give it that capability so lookups are tried, as on a connected phone.
     */
    private fun networkOn() {
        val cm = appContext.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        org.robolectric.Shadows.shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        org.robolectric.Shadows.shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        check(com.splitmate.app.data.CloudGroupSyncRepository.isInternetAvailable(appContext)) { "test setup: network must read as on" }
    }

    @Before
    fun setUp() {
        networkOn()
        PnrNetworkRepository.clearAllCaches(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        PnrNetworkRepository.bypassCrisNightBlackoutForTest = true
    }

    @After
    fun tearDown() {
        PnrNetworkRepository.httpTransportOverride = null
        PnrNetworkRepository.bypassCrisNightBlackoutForTest = false
        PnrNetworkRepository.clearAllCaches(androidx.test.core.app.ApplicationProvider.getApplicationContext())
    }

    private fun openScreenFor(pnr: String) {
        val vm = SplitMateViewModel()
        compose.setContent {
            val ui by vm.uiState.collectAsStateWithLifecycle()
            CompositionLocalProvider(LocalReducedMotion provides true) {
                SplitMateMaterial3ExpressiveTheme(themeMode = SplitMateThemeMode.SUNLIT_BUCKWHEAT, darkTheme = ui.isDarkTheme) {
                    PnrExpenseReviewScreen(viewModel = vm, initialPnr = pnr, onBackClick = {})
                }
            }
        }
    }

    private fun waitForText(text: String) {
        compose.waitUntil(timeoutMillis = 20_000L) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `a cancelled ticket the railway still returns shows the cancelled message and button`() {
        PnrNetworkRepository.httpTransportOverride = PnrNetworkRepository.PnrHttpTransport { req ->
            if (req.url.contains("confirmtkt")) PnrNetworkRepository.PnrHttpResponse(200, cancelledJson)
            else PnrNetworkRepository.PnrHttpResponse(503, "")
        }
        openScreenFor("3001309130")
        runCatching { waitForText("Add as a cancelled ticket") }.onFailure {
            val texts = compose.onAllNodes(androidx.compose.ui.test.hasText("", substring = true)).fetchSemanticsNodes()
                .flatMap { n -> n.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }.map { it.text } }
            println("DBG_TEXTS " + texts.joinToString(" || "))
            shotDir?.let { d -> File(d).mkdirs(); compose.onRoot().captureRoboImage("$d/pnr_cancelled_debug.png") }
            throw it
        }
        compose.onNodeWithText("The railway shows this ticket as cancelled. Add what it cost after the refund and it is shared equally.").assertExists()
        shotDir?.let { File(it).mkdirs(); compose.onRoot().captureRoboImage("$it/pnr_cancelled_found.png") }
    }

    @Test
    fun `a ticket that cannot be looked up at all still offers the cancelled option`() {
        PnrNetworkRepository.httpTransportOverride = PnrNetworkRepository.PnrHttpTransport { throw IOException("no signal") }
        // A different PNR from the other test: a failed lookup makes the app wait before retrying that PNR.
        openScreenFor("2468013579")
        waitForText("This ticket was cancelled")
        // rc39: and the reason shown is "didn't answer", not "no internet".
        compose.onNode(androidx.compose.ui.test.hasText("The PNR service didn't answer.", substring = true)).assertExists()
        shotDir?.let { File(it).mkdirs(); compose.onRoot().captureRoboImage("$it/pnr_unreachable.png") }
    }

    // ---- rc39: the screen says why a lookup failed -------------------------------------------------

    @Test
    fun `with no internet the screen says so and does not try the lookup`() {
        var tried = 0
        PnrNetworkRepository.httpTransportOverride = PnrNetworkRepository.PnrHttpTransport { tried++; throw IOException("should not be called") }
        val cm = compose.activity.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        @Suppress("DEPRECATION") val networkBefore = cm.activeNetworkInfo
        org.robolectric.Shadows.shadowOf(cm).setActiveNetworkInfo(null)
        try {
            check(!com.splitmate.app.data.CloudGroupSyncRepository.isInternetAvailable(appContext)) { "test setup: network must read as off" }
            openScreenFor("1357924680")
            waitForText("No internet connection. Connect and tap Refresh, or enter the ticket details below.")
            compose.onNodeWithText("This ticket was cancelled").assertExists()
            org.junit.Assert.assertEquals("no lookup without internet", 0, tried)
        } finally {
            org.robolectric.Shadows.shadowOf(cm).setActiveNetworkInfo(networkBefore)
            networkOn()
        }
    }

    @Test
    fun `a lookup that fails in the maintenance hour shows the maintenance message on the screen`() {
        PnrNetworkRepository.bypassCrisNightBlackoutForTest = false
        val at2345Ist = java.time.ZonedDateTime.of(2026, 12, 10, 23, 45, 0, 0, java.time.ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli()
        PnrNetworkRepository.clockMsProvider = { at2345Ist }
        try {
            PnrNetworkRepository.httpTransportOverride = PnrNetworkRepository.PnrHttpTransport { throw IOException("down") }
            openScreenFor("9753102468")
            runCatching {
                compose.waitUntil(timeoutMillis = 20_000L) {
                    compose.onAllNodes(androidx.compose.ui.test.hasText("The railway's PNR service is down for maintenance every night", substring = true))
                        .fetchSemanticsNodes().isNotEmpty()
                }
            }.onFailure {
                val texts = compose.onAllNodes(androidx.compose.ui.test.hasText("", substring = true)).fetchSemanticsNodes()
                    .flatMap { n -> n.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }.map { it.text } }
                println("DBG_MAINT " + texts.take(12).joinToString(" || "))
                throw it
            }
            compose.onNodeWithText("This ticket was cancelled").assertExists()
            shotDir?.let { File(it).mkdirs(); compose.onRoot().captureRoboImage("$it/pnr_maintenance_hour.png") }
        } finally {
            PnrNetworkRepository.clockMsProvider = { System.currentTimeMillis() }
        }
    }
}
