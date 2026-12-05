package com.splitmate.app.ui.account

import com.splitmate.app.data.cloud.LiveSyncStatus

/**
 * UI state for the "Account & sync" card in Settings.
 */
sealed interface AccountUiState {
    data object SignedOut : AccountUiState
    data object SigningIn : AccountUiState
    data class SignedIn(val displayName: String, val email: String) : AccountUiState
    data class Error(val message: String) : AccountUiState
}

fun liveSyncLine(status: LiveSyncStatus): String? = when (status) {
    LiveSyncStatus.SignedOut -> null
    is LiveSyncStatus.Active -> when {
        status.totalGroups == 0 -> "Live sync is on. New trips will sync here."
        status.readyGroups == status.totalGroups ->
            if (status.totalGroups == 1) {
                "Live sync is on for 1 trip."
            } else {
                "Live sync is on for ${status.totalGroups} trips."
            }
        else -> "Connecting live sync… ${status.readyGroups} of ${status.totalGroups} trips ready."
    }
}
