package com.splitmate.app.ui.account

import com.splitmate.app.data.ExpenseEntity
import com.splitmate.app.data.ExpenseGroupEntity
import com.splitmate.app.data.SettlementEntity

/**
 * High-level sync status shown in the Home top bar pill and balance hero card.
 */
sealed interface SyncStatusSummary {
    data object Syncing : SyncStatusSummary
    data class Offline(val waiting: Int) : SyncStatusSummary
    data class Waiting(val count: Int) : SyncStatusSummary
    data object Synced : SyncStatusSummary
}

fun syncStatusSummary(
    isOffline: Boolean,
    isSyncing: Boolean,
    pendingCount: Int
): SyncStatusSummary {
    val waiting = pendingCount.coerceAtLeast(0)
    return when {
        isOffline -> SyncStatusSummary.Offline(waiting)
        isSyncing -> SyncStatusSummary.Syncing
        waiting > 0 -> SyncStatusSummary.Waiting(waiting)
        else -> SyncStatusSummary.Synced
    }
}

fun pendingSyncCount(
    groups: List<ExpenseGroupEntity>,
    expenses: List<ExpenseEntity>,
    settlements: List<SettlementEntity>
): Int {
    val activeGroupIds = groups.asSequence()
        .filter { !it.isDemoSeed }
        .map { it.groupId }
        .toSet()
    val pendingExpenses = expenses.count {
        it.groupId in activeGroupIds && it.syncStatus.equals("PENDING", ignoreCase = true)
    }
    val pendingSettlements = settlements.count {
        it.groupId in activeGroupIds && it.syncStatus.equals("PENDING", ignoreCase = true)
    }
    return pendingExpenses + pendingSettlements
}

fun SyncStatusSummary.heroLabel(): String = when (this) {
    SyncStatusSummary.Syncing -> "Syncing…"
    is SyncStatusSummary.Offline -> if (waiting > 0) "Offline · $waiting waiting" else "Offline"
    is SyncStatusSummary.Waiting -> if (count == 1) "1 change waiting" else "$count changes waiting"
    SyncStatusSummary.Synced -> "All synced"
}

fun SyncStatusSummary.pillLabel(
    onlineFriends: Int,
    hasCloudPhone: Boolean
): String = when (this) {
    SyncStatusSummary.Syncing -> "Syncing"
    is SyncStatusSummary.Offline -> if (waiting > 0) "$waiting waiting" else "Offline"
    is SyncStatusSummary.Waiting -> "$count waiting"
    SyncStatusSummary.Synced -> when {
        onlineFriends > 0 -> "$onlineFriends online"
        hasCloudPhone -> "Synced"
        else -> "Works offline"
    }
}

fun routeAfterOnboarding(
    signInAvailable: Boolean,
    account: AccountUiState
): String = if (signInAvailable && account !is AccountUiState.SignedIn) {
    "google_setup"
} else {
    "dashboard"
}
