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
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performTextInput
import com.splitmate.app.SplitMateCloudOtpOnboardingScreen

/**
 * Opt-in screenshots of the screens rc34 changed: setup without the PIN field (empty and filled),
 * Home without online dots, and a trip's People tab without online dots.
 * Run with `-Psplitmate.screenshots=true -Psplitmate.screenshots.dir=<dir>`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w412dp-h1300dp-xxhdpi")
class Rc34ScreensScreenshotTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val outDir: String = System.getProperty("splitmate.screenshots.dir") ?: "build/screenshots/rc34_shots"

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

    private fun show(mode: SplitMateThemeMode, setup: Boolean): SplitMateViewModel {
        val vm = SplitMateViewModel()
        vm.setExpressiveThemeMode(mode, compose.activity)
        compose.setContent {
            val ui by vm.uiState.collectAsStateWithLifecycle()
            CompositionLocalProvider(LocalReducedMotion provides true) {
                SplitMateMaterial3ExpressiveTheme(themeMode = ui.activeThemeMode, darkTheme = ui.isDarkTheme) {
                    if (setup) SplitMateCloudOtpOnboardingScreen(viewModel = vm, onCompleteToDashboard = {}) else SplitMateApp(vm)
                }
            }
        }
        settle()
        return vm
    }

    private fun setupShots(mode: SplitMateThemeMode, slug: String) {
        show(mode, setup = true)
        compose.onRoot().captureRoboImage("$outDir/setup_${slug}_empty.png")
        // A fresh install must not offer the placeholder name.
        compose.onNodeWithText("Your Travel Identity").assertExists()
        // Setup cannot be skipped without a phone number.
        compose.onNodeWithText("Continue without a phone number").assertDoesNotExist()
        compose.onNodeWithText("Continue").assertIsNotEnabled()
        compose.onNodeWithText("Your Name").performTextInput("Asha Rao")
        compose.onNodeWithText("10-Digit Indian Mobile (+91)").performTextInput("9876543210")
        settle()
        compose.onRoot().captureRoboImage("$outDir/setup_${slug}_filled.png")
    }

    @Test fun setup_buckwheat() = setupShots(SplitMateThemeMode.SUNLIT_BUCKWHEAT, "buckwheat")

    @Test fun setup_espresso() = setupShots(SplitMateThemeMode.WARM_ESPRESSO_NIGHT, "espresso")

    @Test fun setup_matcha() = setupShots(SplitMateThemeMode.KYOTO_MATCHA_YUZU, "matcha")

    @Test fun home_and_people_buckwheat() {
        show(SplitMateThemeMode.SUNLIT_BUCKWHEAT, setup = false)
        compose.onRoot().captureRoboImage("$outDir/home_buckwheat.png")
        compose.onNodeWithText("Lake Tahoe Cabin", substring = true).performClick()
        settle()
        compose.onRoot().captureRoboImage("$outDir/trip_overview_buckwheat.png")
        compose.onNodeWithText("People").performClick()
        settle()
        compose.onRoot().captureRoboImage("$outDir/trip_people_buckwheat.png")
    }

    @Test fun home_espresso() {
        show(SplitMateThemeMode.WARM_ESPRESSO_NIGHT, setup = false)
        compose.onRoot().captureRoboImage("$outDir/home_espresso.png")
    }
}
