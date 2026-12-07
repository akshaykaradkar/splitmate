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

/**
 * rc34: [syncOn] is true only with a phone number and Google sign-in. Without both nothing leaves
 * this phone, so the pill says so instead of counting changes that are not going anywhere.
 */
fun SyncStatusSummary.pillLabel(
    syncOn: Boolean
): String = when (this) {
    SyncStatusSummary.Syncing -> "Syncing"
    is SyncStatusSummary.Offline -> if (waiting > 0 && syncOn) "$waiting waiting" else "Offline"
    is SyncStatusSummary.Waiting -> if (syncOn) "$count waiting" else "Works offline"
    SyncStatusSummary.Synced -> if (syncOn) "Synced" else "Works offline"
}

fun routeAfterOnboarding(
    signInAvailable: Boolean,
    account: AccountUiState
): String = if (signInAvailable && account !is AccountUiState.SignedIn) {
    "google_setup"
} else {
    "dashboard"
}
