package com.splitmate.app.ui.account

/**
 * UI state for the "Account & sync" card in Settings.
 */
sealed interface AccountUiState {
    data object SignedOut : AccountUiState
    data object SigningIn : AccountUiState
    data class SignedIn(val displayName: String, val email: String) : AccountUiState
    data class Error(val message: String) : AccountUiState
}
