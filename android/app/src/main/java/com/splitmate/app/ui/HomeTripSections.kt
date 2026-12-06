package com.splitmate.app.ui

/**
 * rc31: the Home trip list split into trips still running and trips the organizer wrapped up.
 * Ended trips stay out of the list until the person opens "Ended trips".
 */
data class HomeTripSections<T>(
    val active: List<T>,
    val ended: List<T>
) {
    /** Trips to draw: active ones first, ended ones after them only when [showEnded]. */
    fun listed(showEnded: Boolean): List<T> = if (showEnded) active + ended else active

    /** Label of the expand / collapse row, or null when no trip has ended (the row is not shown). */
    fun endedToggleLabel(showEnded: Boolean): String? = when {
        ended.isEmpty() -> null
        showEnded -> "Hide ended trips"
        ended.size == 1 -> "Ended trips (1)"
        else -> "Ended trips (${ended.size})"
    }

    /** Line under the total balance; the balance counts every trip, ended or not. */
    fun balanceScopeLabel(): String {
        val total = active.size + ended.size
        return when {
            ended.isEmpty() && total == 1 -> "1 active group"
            ended.isEmpty() -> "Across $total active groups"
            total == 1 -> "1 trip (ended)"
            else -> "Across $total trips (${ended.size} ended)"
        }
    }
}

/** Splits [groups] by [isEnded], keeping the original order inside each part. */
fun <T> homeTripSections(
    groups: List<T>,
    idOf: (T) -> String,
    isEnded: (String) -> Boolean
): HomeTripSections<T> {
    val (ended, active) = groups.partition { isEnded(idOf(it)) }
    return HomeTripSections(active = active, ended = ended)
}
