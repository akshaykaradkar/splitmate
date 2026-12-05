package com.splitmate.app

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import com.splitmate.app.data.cloud.AccountSession
import com.splitmate.app.data.cloud.AuthGateway
import com.splitmate.app.data.cloud.SignInResult
import com.splitmate.app.data.cloud.mapSignInFailure
import com.splitmate.app.ui.SplitMateMaterial3ExpressiveTheme
import com.splitmate.app.ui.SplitMateThemeMode
import com.splitmate.app.ui.SplitMateViewModel
import com.splitmate.app.ui.account.AccountSyncCard
import com.splitmate.app.ui.account.AccountUiState
import com.splitmate.app.ui.components.LocalReducedMotion
import com.splitmate.app.ui.screens.UserSettingsScreen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h780dp")
class SplitMateV250AccountSignInTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val testDispatcher = StandardTestDispatcher()

    private class FakeAuthGateway(initialSession: AccountSession? = null) : AuthGateway {
        private val _session = MutableStateFlow(initialSession)
        override val session: StateFlow<AccountSession?> = _session.asStateFlow()

        var signInCalls = 0
        var signOutCalls = 0
        var nextResult: SignInResult = SignInResult.Cancelled
        var holdGate: CompletableDeferred<SignInResult>? = null

        override suspend fun signInWithGoogle(activityContext: Context): SignInResult {
            signInCalls++
            val gate = holdGate
            val result = if (gate != null) gate.await() else nextResult
            if (result is SignInResult.Success) {
                _session.value = result.session
            }
            return result
        }

        override suspend fun signOut() {
            signOutCalls++
            _session.value = null
        }
    }

    @Before
    fun setMainDispatcher() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun resetMainDispatcher() {
        compose.mainClock.autoAdvance = true
        Dispatchers.resetMain()
    }

    @Test
    fun `ACC_01 no-arg ViewModel hides sign-in and ignores sign-in and sign-out calls`() = runTest(testDispatcher) {
        val vm = SplitMateViewModel()
        assertFalse(vm.uiState.value.accountSignInAvailable)
        assertEquals(AccountUiState.SignedOut, vm.uiState.value.account)
        vm.signInWithGoogle(compose.activity)
        vm.signOutOfGoogle()
        advanceUntilIdle()
        assertFalse(vm.uiState.value.accountSignInAvailable)
        assertEquals(AccountUiState.SignedOut, vm.uiState.value.account)
    }

    @Test
    fun `ACC_02 successful sign-in moves state to SignedIn and exposes accountSignInAvailable`() = runTest(testDispatcher) {
        val fake = FakeAuthGateway().apply {
            nextResult = SignInResult.Success(AccountSession("uid_1", "Akshay K", "akshay@example.com"))
        }
        val vm = SplitMateViewModel(authGateway = fake)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.accountSignInAvailable)

        vm.signInWithGoogle(compose.activity)
        advanceUntilIdle()
        assertEquals(
            AccountUiState.SignedIn("Akshay K", "akshay@example.com"),
            vm.uiState.value.account
        )
    }

    @Test
    fun `ACC_03 cancelled sign-in returns cleanly to SignedOut without error`() = runTest(testDispatcher) {
        val fake = FakeAuthGateway().apply { nextResult = SignInResult.Cancelled }
        val vm = SplitMateViewModel(authGateway = fake)
        advanceUntilIdle()

        vm.signInWithGoogle(compose.activity)
        advanceUntilIdle()
        assertEquals(AccountUiState.SignedOut, vm.uiState.value.account)
    }

    @Test
    fun `ACC_04 sign-in failure states surface exact user-facing error messages`() = runTest(testDispatcher) {
        val fake = FakeAuthGateway()
        val vm = SplitMateViewModel(authGateway = fake)
        advanceUntilIdle()

        fake.nextResult = SignInResult.NoGoogleAccount
        vm.signInWithGoogle(compose.activity)
        advanceUntilIdle()
        assertEquals(
            AccountUiState.Error("No Google account on this phone. Add one in Android Settings, then try again."),
            vm.uiState.value.account
        )

        fake.nextResult = SignInResult.Network
        vm.signInWithGoogle(compose.activity)
        advanceUntilIdle()
        assertEquals(
            AccountUiState.Error("No internet. Sign-in needs a connection once. Everything else works offline."),
            vm.uiState.value.account
        )

        fake.nextResult = SignInResult.Failed("UnknownFailure")
        vm.signInWithGoogle(compose.activity)
        advanceUntilIdle()
        assertEquals(
            AccountUiState.Error("Couldn't sign in. Try again."),
            vm.uiState.value.account
        )
    }

    @Test
    fun `ACC_05 double tap while SigningIn calls the gateway only once`() = runTest(testDispatcher) {
        val gate = CompletableDeferred<SignInResult>()
        val fake = FakeAuthGateway().apply { holdGate = gate }
        val vm = SplitMateViewModel(authGateway = fake)
        advanceUntilIdle()

        vm.signInWithGoogle(compose.activity)
        assertEquals(AccountUiState.SigningIn, vm.uiState.value.account)
        vm.signInWithGoogle(compose.activity)
        advanceUntilIdle()
        assertEquals(1, fake.signInCalls)

        gate.complete(SignInResult.Success(AccountSession("uid_2", "Priya", "priya@example.com")))
        advanceUntilIdle()
        assertEquals(AccountUiState.SignedIn("Priya", "priya@example.com"), vm.uiState.value.account)
    }

    @Test
    fun `ACC_06 sign out clears state and pre-existing session shows SignedIn at startup`() = runTest(testDispatcher) {
        val existing = AccountSession("uid_9", "Sam", "sam@example.com")
        val fake = FakeAuthGateway(initialSession = existing)
        val vm = SplitMateViewModel(authGateway = fake)
        advanceUntilIdle()
        assertEquals(AccountUiState.SignedIn("Sam", "sam@example.com"), vm.uiState.value.account)

        vm.signOutOfGoogle()
        advanceUntilIdle()
        assertEquals(1, fake.signOutCalls)
        assertEquals(AccountUiState.SignedOut, vm.uiState.value.account)
    }

    @Test
    fun `ACC_07 mapSignInFailure maps Credential Manager, network, and generic exceptions`() {
        assertEquals(SignInResult.Cancelled, mapSignInFailure(GetCredentialCancellationException()))
        assertEquals(SignInResult.NoGoogleAccount, mapSignInFailure(NoCredentialException()))
        assertEquals(SignInResult.Network, mapSignInFailure(IOException("offline")))
        assertEquals(SignInResult.Network, mapSignInFailure(RuntimeException("wrapped", IOException("socket"))))
        val firebaseNetCtor = runCatching {
            val clazz = Class.forName("com.google.firebase.FirebaseNetworkException")
            clazz.getConstructor(String::class.java).newInstance("no network") as Throwable
        }.getOrNull()
        if (firebaseNetCtor != null) {
            assertEquals(SignInResult.Network, mapSignInFailure(firebaseNetCtor))
        }
        assertEquals(SignInResult.Failed("IllegalStateException"), mapSignInFailure(IllegalStateException("boom")))
    }

    @Test
    fun `ACC_08 AccountSyncCard SignedOut renders and triggers single click across all 3 themes`() {
        var activeMode by mutableStateOf(SplitMateThemeMode.SUNLIT_BUCKWHEAT)
        var signInClicks = 0
        compose.setContent {
            CompositionLocalProvider(LocalReducedMotion provides true) {
                SplitMateMaterial3ExpressiveTheme(themeMode = activeMode, darkTheme = activeMode.isDark) {
                    AccountSyncCard(
                        state = AccountUiState.SignedOut,
                        onSignIn = { signInClicks++ },
                        onSignOut = {}
                    )
                }
            }
        }
        SplitMateThemeMode.entries.forEachIndexed { idx, mode ->
            activeMode = mode
            signInClicks = 0
            compose.waitForIdle()
            compose.onNodeWithText("Turn on instant sync").assertIsDisplayed()
            compose.onNodeWithText("Free").assertIsDisplayed()
            compose.onNodeWithText("Works offline").assertIsDisplayed()
            compose.onNodeWithText("Only your trip members").assertIsDisplayed()
            val btn = compose.onNodeWithText("Continue with Google")
            btn.assertIsDisplayed()
            val bounds = btn.getUnclippedBoundsInRoot()
            assertTrue(bounds.height >= 48.dp, "[$idx/$mode] button height ${bounds.height}")
            assertTrue(bounds.width > 200.dp, "[$idx/$mode] button width ${bounds.width}")
            btn.performClick()
            assertEquals(1, signInClicks, "$mode SignedOut click count")
        }
    }

    @Test
    fun `ACC_09 AccountSyncCard Error and SigningIn states behave properly across all 3 themes`() {
        var activeMode by mutableStateOf(SplitMateThemeMode.SUNLIT_BUCKWHEAT)
        var cardState by mutableStateOf<AccountUiState>(
            AccountUiState.Error("No internet. Sign-in needs a connection once.")
        )
        var errorClicks = 0
        compose.setContent {
            CompositionLocalProvider(LocalReducedMotion provides true) {
                SplitMateMaterial3ExpressiveTheme(themeMode = activeMode, darkTheme = activeMode.isDark) {
                    AccountSyncCard(
                        state = cardState,
                        onSignIn = { errorClicks++ },
                        onSignOut = {}
                    )
                }
            }
        }

        SplitMateThemeMode.entries.forEach { mode ->
            activeMode = mode
            cardState = AccountUiState.Error("No internet. Sign-in needs a connection once.")
            errorClicks = 0
            compose.waitForIdle()
            compose.onNodeWithText("No internet. Sign-in needs a connection once.").assertIsDisplayed()
            val retryBtn = compose.onNodeWithText("Try again with Google")
            retryBtn.assertIsDisplayed()
            val retryBounds = retryBtn.getUnclippedBoundsInRoot()
            assertTrue(retryBounds.height >= 48.dp)
            assertTrue(retryBounds.width > 200.dp)
            retryBtn.performClick()
            assertEquals(1, errorClicks, "$mode Error retry click")

            compose.mainClock.autoAdvance = false
            cardState = AccountUiState.SigningIn
            compose.mainClock.advanceTimeBy(300L)
            compose.onNodeWithText("Signing in…").assertIsDisplayed()
            assertTrue(compose.onAllNodesWithText("Continue with Google").fetchSemanticsNodes().isEmpty())
            assertTrue(compose.onAllNodesWithText("Try again with Google").fetchSemanticsNodes().isEmpty())
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun `ACC_10 AccountSyncCard SignedIn opens sign-out confirmation dialog across all 3 themes`() {
        var activeMode by mutableStateOf(SplitMateThemeMode.SUNLIT_BUCKWHEAT)
        var signOutClicks = 0
        compose.setContent {
            CompositionLocalProvider(LocalReducedMotion provides true) {
                SplitMateMaterial3ExpressiveTheme(themeMode = activeMode, darkTheme = activeMode.isDark) {
                    AccountSyncCard(
                        state = AccountUiState.SignedIn("Akshay", "akshay@example.com"),
                        onSignIn = {},
                        onSignOut = { signOutClicks++ }
                    )
                }
            }
        }

        SplitMateThemeMode.entries.forEach { mode ->
            activeMode = mode
            signOutClicks = 0
            compose.waitForIdle()
            compose.onNodeWithText("Akshay").assertIsDisplayed()
            compose.onNodeWithText("akshay@example.com").assertIsDisplayed()
            compose.onNodeWithText("Signed in").assertIsDisplayed()
            compose.onNodeWithText("Sign out").performClick()
            compose.waitForIdle()

            compose.onNodeWithText("Sign out of Google?").assertIsDisplayed()
            compose.onNodeWithText("Your trips stay on this phone.").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            compose.waitForIdle()
            assertEquals(0, signOutClicks, "$mode Cancel must not sign out")

            compose.onNodeWithText("Sign out").performClick()
            compose.waitForIdle()
            compose.onNode(hasText("Sign out") and hasAnyAncestor(isDialog())).performClick()
            compose.waitForIdle()
            assertEquals(1, signOutClicks, "$mode Confirm must sign out")
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h780dp")
    fun `ACC_11 SignedOut fits cleanly within 360dp width at fontScale 1_3 without clipping`() {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 1.3f)) {
                SplitMateMaterial3ExpressiveTheme {
                    AccountSyncCard(
                        state = AccountUiState.SignedOut,
                        onSignIn = {},
                        onSignOut = {}
                    )
                }
            }
        }
        compose.waitForIdle()
        listOf(
            "Turn on instant sync",
            "Free",
            "Works offline",
            "Only your trip members",
            "Continue with Google"
        ).forEach { label ->
            compose.onNodeWithText(label).assertIsDisplayed()
        }
        val btnBounds = compose.onNodeWithText("Continue with Google").getUnclippedBoundsInRoot()
        assertTrue(btnBounds.right <= 360.dp, "Button right edge ${btnBounds.right} exceeded 360.dp")
    }

    @Test
    fun `ACC_12 all card color pairs meet WCAG contrast requirements in every theme`() {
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
            assertTrue(contrast(cs.onSurfaceVariant, cs.surfaceContainerLowest) >= 4.5, "$mode body on card")
            assertTrue(contrast(cs.inverseOnSurface, cs.inverseSurface) >= 4.5, "$mode button label")
            assertTrue(contrast(cs.onErrorContainer, cs.errorContainer) >= 4.5, "$mode error text")
            assertTrue(contrast(cs.onSecondaryContainer, cs.secondaryContainer) >= 3.0, "$mode signedOut emblem")
            assertTrue(contrast(cs.onPrimary, cs.primary) >= 3.0, "$mode signedIn icon on emblem")
            assertTrue(contrast(cs.primary, cs.surfaceContainerLowest) >= 3.0, "$mode signedIn emblem on card")
            assertTrue(contrast(cs.onErrorContainer, cs.errorContainer) >= 3.0, "$mode error emblem")
        }
    }

    @Test
    fun `ACC_13 UserSettingsScreen renders Account & sync only when accountSignInAvailable is true`() {
        var available by mutableStateOf(false)
        compose.setContent {
            SplitMateMaterial3ExpressiveTheme {
                UserSettingsScreen(
                    accountSignInAvailable = available,
                    accountState = AccountUiState.SignedOut
                )
            }
        }
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithText("Account & sync").fetchSemanticsNodes().isEmpty())

        available = true
        compose.waitForIdle()
        val verticalScroller = SemanticsMatcher("verticalScroller") {
            it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null
        }
        compose.onNode(verticalScroller).performScrollToNode(hasText("Account & sync"))
        compose.onNode(verticalScroller).performScrollToNode(hasText("Continue with Google"))
        compose.onNodeWithText("Account & sync").assertIsDisplayed()
        compose.onNodeWithText("Turn on instant sync").assertIsDisplayed()
    }
}
