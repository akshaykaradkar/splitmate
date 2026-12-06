package com.splitmate.app.screenshots

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.github.takahirom.roborazzi.captureRoboImage
import com.splitmate.app.SplitMateApp
import com.splitmate.app.data.GroupLedgerExtrasStore
import com.splitmate.app.data.TripLifecycleResolver
import com.splitmate.app.ui.SplitMateMaterial3ExpressiveTheme
import com.splitmate.app.ui.SplitMateThemeMode
import com.splitmate.app.ui.SplitMateViewModel
import com.splitmate.app.ui.components.LocalReducedMotion
import org.junit.After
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
 * Opt-in screenshots of Home with one wrapped-up trip: collapsed ("Ended trips (1)") and expanded.
 * Run with `-Psplitmate.screenshots=true -Psplitmate.screenshots.dir=<dir>`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w412dp-h1500dp-xxhdpi")
class HomeEndedTripsScreenshotTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val outDir: String = System.getProperty("splitmate.screenshots.dir") ?: "build/screenshots/home_ended_shots"

    @Before
    fun optIn() {
        assumeTrue(System.getProperty("splitmate.screenshots") == "true")
        File(outDir).mkdirs()
        GroupLedgerExtrasStore.resetForTests()
    }

    @After
    fun tearDown() {
        GroupLedgerExtrasStore.resetForTests()
    }

    private fun settle() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(1500L)
        compose.waitForIdle()
    }

    private fun capture(mode: SplitMateThemeMode, slug: String) {
        GroupLedgerExtrasStore.setTripLifecycle(
            null,
            "g_mission",
            TripLifecycleResolver.buildWrapUpRecord(existing = null, nowEpochMs = System.currentTimeMillis(), endedByPhone = "")
        )
        val vm = SplitMateViewModel()
        vm.setExpressiveThemeMode(mode, compose.activity)
        compose.setContent {
            val ui by vm.uiState.collectAsStateWithLifecycle()
            CompositionLocalProvider(LocalReducedMotion provides true) {
                SplitMateMaterial3ExpressiveTheme(themeMode = ui.activeThemeMode, darkTheme = ui.isDarkTheme) {
                    SplitMateApp(vm)
                }
            }
        }
        settle()
        compose.onRoot().captureRoboImage("$outDir/home_${slug}_ended_collapsed.png")
        compose.onNodeWithText("Ended trips (1)").performClick()
        settle()
        compose.onRoot().captureRoboImage("$outDir/home_${slug}_ended_expanded.png")
    }

    @Test
    fun renderBuckwheat() = capture(SplitMateThemeMode.SUNLIT_BUCKWHEAT, "buckwheat")

    @Test
    fun renderEspresso() = capture(SplitMateThemeMode.WARM_ESPRESSO_NIGHT, "espresso")

    @Test
    fun renderMatcha() = capture(SplitMateThemeMode.KYOTO_MATCHA_YUZU, "matcha")
}
