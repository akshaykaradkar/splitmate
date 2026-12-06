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

fun liveSyncLine(status: LiveSyncStatus, notUploaded: Int = 0, phoneTaken: Boolean = false): String? {
    val base = when (status) {
        LiveSyncStatus.SignedOut -> return null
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
    val uploadSuffix = when {
        notUploaded <= 0 -> ""
        notUploaded == 1 -> " 1 record not uploaded yet."
        else -> " $notUploaded records not uploaded yet."
    }
    val phoneSuffix = if (phoneTaken) {
        " Your phone number is linked to another Google account, so invites by number will not arrive here."
    } else {
        ""
    }
    return base + uploadSuffix + phoneSuffix
}
