package com.splitmate.app.data.cloud

import android.content.Context
import kotlinx.coroutines.flow.StateFlow

data class AccountSession(
    val uid: String,
    val displayName: String,
    val email: String
)

sealed interface SignInResult {
    data class Success(val session: AccountSession) : SignInResult
    data object Cancelled : SignInResult
    data object NoGoogleAccount : SignInResult
    data object Network : SignInResult
    data class Failed(val reason: String) : SignInResult
}

interface AuthGateway {
    val session: StateFlow<AccountSession?>
    suspend fun signInWithGoogle(activityContext: Context): SignInResult
    suspend fun signOut()
}
