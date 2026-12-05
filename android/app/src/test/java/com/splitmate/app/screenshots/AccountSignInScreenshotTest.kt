package com.splitmate.app.screenshots

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.splitmate.app.ui.SplitMateMaterial3ExpressiveTheme
import com.splitmate.app.ui.SplitMateThemeMode
import com.splitmate.app.ui.account.AccountSyncCard
import com.splitmate.app.ui.account.AccountUiState
import com.splitmate.app.ui.components.LocalReducedMotion
import com.splitmate.app.ui.screens.UserSettingsScreen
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
 * Opt-in visual screenshots of [AccountSyncCard] (4 states x 3 themes) and [UserSettingsScreen]
 * scrolled to "Account & sync" (3 themes).
 * Run with `-Psplitmate.screenshots=true -Psplitmate.screenshots.dir=<dir>`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-xxhdpi")
class AccountSignInScreenshotTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val outDir: String = System.getProperty("splitmate.screenshots.dir") ?: "build/screenshots/account_shots"

    @Before
    fun optIn() {
        assumeTrue(System.getProperty("splitmate.screenshots") == "true")
        File(outDir).mkdirs()
    }

    private fun themeSlug(mode: SplitMateThemeMode): String = when (mode) {
        SplitMateThemeMode.SUNLIT_BUCKWHEAT -> "buckwheat"
        SplitMateThemeMode.WARM_ESPRESSO_NIGHT -> "espresso"
        SplitMateThemeMode.KYOTO_MATCHA_YUZU -> "matcha"
    }

    @Test
    fun renderAllCardStatesAcrossAllThemes() {
        var activeMode by mutableStateOf(SplitMateThemeMode.SUNLIT_BUCKWHEAT)
        var cardState by mutableStateOf<AccountUiState>(AccountUiState.SignedOut)
        compose.setContent {
            CompositionLocalProvider(LocalReducedMotion provides false) {
                SplitMateMaterial3ExpressiveTheme(themeMode = activeMode, darkTheme = activeMode.isDark) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.testTag("account_card_shot")
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp)
                        ) {
                            AccountSyncCard(
                                state = cardState,
                                onSignIn = {},
                                onSignOut = {},
                                liveSyncLine = if (cardState is AccountUiState.SignedIn) {
                                    "Live sync is on for 3 trips."
                                } else {
                                    null
                                }
                            )
                        }
                    }
                }
            }
        }

        val states = listOf(
            "signed_out" to AccountUiState.SignedOut,
            "signed_in" to AccountUiState.SignedIn("Akshay Karadkar", "akshay@example.com"),
            "error" to AccountUiState.Error("No internet. Sign-in needs a connection once. Everything else works offline.")
        )
        SplitMateThemeMode.entries.forEach { mode ->
            activeMode = mode
            // Let theme color transitions settle on the new theme before capturing non-looping states.
            cardState = AccountUiState.SignedOut
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(1500L)
            compose.waitForIdle()

            states.forEach { (stateName, state) ->
                cardState = state
                compose.waitForIdle()
                compose.mainClock.advanceTimeBy(700L)
                compose.waitForIdle()
                compose.onNodeWithTag("account_card_shot").captureRoboImage("$outDir/card_${themeSlug(mode)}_${stateName}.png")
            }
        }
    }

    private fun captureSigningInDirect(mode: SplitMateThemeMode) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalReducedMotion provides false) {
                SplitMateMaterial3ExpressiveTheme(themeMode = mode, darkTheme = mode.isDark) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.testTag("account_card_shot")
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp)
                        ) {
                            AccountSyncCard(
                                state = AccountUiState.SigningIn,
                                onSignIn = {},
                                onSignOut = {}
                            )
                        }
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(450L)
        compose.onNodeWithTag("account_card_shot").captureRoboImage("$outDir/card_${themeSlug(mode)}_signing_in.png")
        compose.mainClock.autoAdvance = true
    }

    @Test
    fun renderSigningInBuckwheat() = captureSigningInDirect(SplitMateThemeMode.SUNLIT_BUCKWHEAT)

    @Test
    fun renderSigningInEspresso() = captureSigningInDirect(SplitMateThemeMode.WARM_ESPRESSO_NIGHT)

    @Test
    fun renderSigningInMatcha() = captureSigningInDirect(SplitMateThemeMode.KYOTO_MATCHA_YUZU)

    @Test
    fun renderSettingsScreenAcrossAllThemes() {
        var activeMode by mutableStateOf(SplitMateThemeMode.SUNLIT_BUCKWHEAT)
        compose.setContent {
            SplitMateMaterial3ExpressiveTheme(themeMode = activeMode, darkTheme = activeMode.isDark) {
                UserSettingsScreen(
                    activeThemeMode = activeMode,
                    isDarkThemeInitial = activeMode.isDark,
                    accountSignInAvailable = true,
                    accountState = AccountUiState.SignedOut
                )
            }
        }
        val verticalScroller = SemanticsMatcher("verticalScroller") {
            it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null
        }
        SplitMateThemeMode.entries.forEach { mode ->
            activeMode = mode
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(1500L)
            compose.waitForIdle()
            compose.onNode(verticalScroller).performScrollToNode(hasText("Account & sync"))
            compose.onNode(verticalScroller).performScrollToNode(hasText("Continue with Google"))
            compose.waitForIdle()
            compose.onRoot().captureRoboImage("$outDir/settings_${themeSlug(mode)}_account.png")
        }
    }
}
