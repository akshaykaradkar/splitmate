package com.splitmate.app.screenshots

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.github.takahirom.roborazzi.captureRoboImage
import com.splitmate.app.SplitMateApp
import com.splitmate.app.data.cloud.AccountSession
import com.splitmate.app.data.cloud.AuthGateway
import com.splitmate.app.data.cloud.SignInResult
import com.splitmate.app.ui.SplitMateMaterial3ExpressiveTheme
import com.splitmate.app.ui.SplitMateThemeMode
import com.splitmate.app.ui.SplitMateViewModel
import com.splitmate.app.ui.account.AccountUiState
import com.splitmate.app.ui.account.GoogleSyncSetupScreen
import com.splitmate.app.ui.account.LiveSyncPromptBanner
import com.splitmate.app.ui.account.PendingSyncCaption
import com.splitmate.app.ui.components.LocalReducedMotion
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
 * Opt-in visual screenshots of Step 3 sync-status & sign-in surfaces across all 3 themes.
 * Run with `-Psplitmate.screenshots=true -Psplitmate.screenshots.dir=<dir>`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-xxhdpi")
class SyncStatusScreenshotTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val outDir: String = System.getProperty("splitmate.screenshots.dir") ?: "build/screenshots/sync_status_shots"

    private class FakeSignedOutAuth : AuthGateway {
        override val session: StateFlow<AccountSession?> = MutableStateFlow(null).asStateFlow()
        override suspend fun signInWithGoogle(activityContext: Context): SignInResult = SignInResult.Cancelled
        override suspend fun signOut() = Unit
    }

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
    fun renderSetupScreenAcrossAllThemes() {
        var activeMode by mutableStateOf(SplitMateThemeMode.SUNLIT_BUCKWHEAT)
        var screenState by mutableStateOf<AccountUiState>(AccountUiState.SignedOut)
        compose.setContent {
            CompositionLocalProvider(LocalReducedMotion provides true) {
                SplitMateMaterial3ExpressiveTheme(themeMode = activeMode, darkTheme = activeMode.isDark) {
                    GoogleSyncSetupScreen(
                        state = screenState,
                        liveSyncLine = "Live sync is on for 6 trips.",
                        onSignIn = {},
                        onSignOut = {},
                        onContinue = {},
                        onLater = {}
                    )
                }
            }
        }
        SplitMateThemeMode.entries.forEach { mode ->
            activeMode = mode
            listOf(
                "signed_out" to AccountUiState.SignedOut,
                "signed_in" to AccountUiState.SignedIn("Akshay Karadkar", "akshay@example.com")
            ).forEach { (stateName, st) ->
                screenState = st
                compose.waitForIdle()
                compose.mainClock.advanceTimeBy(1000L)
                compose.waitForIdle()
                compose.onRoot().captureRoboImage("$outDir/setup_${themeSlug(mode)}_${stateName}.png")
            }
        }
    }

    @Test
    fun renderBannerAndCaptionsAcrossAllThemes() {
        var activeMode by mutableStateOf(SplitMateThemeMode.SUNLIT_BUCKWHEAT)
        var bannerState by mutableStateOf<AccountUiState>(AccountUiState.SignedOut)
        var captionCount by mutableIntStateOf(1)
        compose.setContent {
            CompositionLocalProvider(LocalReducedMotion provides true) {
                SplitMateMaterial3ExpressiveTheme(themeMode = activeMode, darkTheme = activeMode.isDark) {
                    Column {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.testTag("banner_shot")
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp)
                            ) {
                                LiveSyncPromptBanner(state = bannerState, onSignIn = {})
                            }
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.testTag("caption_shot")
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp)
                            ) {
                                PendingSyncCaption(pendingCount = captionCount, isOffline = true)
                            }
                        }
                    }
                }
            }
        }

        SplitMateThemeMode.entries.forEach { mode ->
            activeMode = mode
            listOf(
                "signed_out" to AccountUiState.SignedOut,
                "error" to AccountUiState.Error("No internet. Sign-in needs a connection once. Everything else works offline.")
            ).forEach { (name, st) ->
                bannerState = st
                compose.waitForIdle()
                compose.mainClock.advanceTimeBy(800L)
                compose.waitForIdle()
                compose.onNodeWithTag("banner_shot").captureRoboImage("$outDir/banner_${themeSlug(mode)}_${name}.png")
            }

            listOf("one" to 1, "three" to 3).forEach { (label, count) ->
                captionCount = count
                compose.waitForIdle()
                compose.mainClock.advanceTimeBy(500L)
                compose.waitForIdle()
                compose.onNodeWithTag("caption_shot").captureRoboImage("$outDir/caption_${themeSlug(mode)}_${label}.png")
            }
        }
    }

    private fun captureHomeBanner(mode: SplitMateThemeMode) {
        val vm = SplitMateViewModel(authGateway = FakeSignedOutAuth())
        vm.setExpressiveThemeMode(mode, compose.activity)
        compose.setContent {
            val ui by vm.uiState.collectAsStateWithLifecycle()
            CompositionLocalProvider(LocalReducedMotion provides true) {
                SplitMateMaterial3ExpressiveTheme(themeMode = ui.activeThemeMode, darkTheme = ui.isDarkTheme) {
                    SplitMateApp(vm)
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(1500L)
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("$outDir/home_${themeSlug(mode)}_banner.png")
    }

    @Test
    fun renderHomeBannerBuckwheat() = captureHomeBanner(SplitMateThemeMode.SUNLIT_BUCKWHEAT)

    @Test
    fun renderHomeBannerEspresso() = captureHomeBanner(SplitMateThemeMode.WARM_ESPRESSO_NIGHT)

    @Test
    fun renderHomeBannerMatcha() = captureHomeBanner(SplitMateThemeMode.KYOTO_MATCHA_YUZU)
}
