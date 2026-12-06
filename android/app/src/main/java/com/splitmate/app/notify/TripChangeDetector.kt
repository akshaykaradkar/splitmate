package com.splitmate.app.notify

import com.splitmate.app.SplitMateMathEngine
import com.splitmate.app.data.ExpenseEntity
import com.splitmate.app.data.ExpenseGroupEntity
import com.splitmate.app.data.ExpenseSplitEntity
import com.splitmate.app.data.GroupMemberEntity
import com.splitmate.app.data.PhoneIdentityValidator
import com.splitmate.app.data.SettlementEntity

/** Everything the phone holds for one trip at the moment of a check. */
data class TripSnapshot(
    val group: ExpenseGroupEntity,
    val members: List<GroupMemberEntity>,
    val expenses: List<ExpenseEntity>,
    val splits: List<ExpenseSplitEntity>,
    val settlements: List<SettlementEntity>,
    val ended: Boolean = false,
    val endedByPhone: String = ""
)

/** What the person has already seen (or been told about), per trip. */
data class SeenState(
    val groupIds: Set<String> = emptySet(),
    val expenseIds: Map<String, Set<String>> = emptyMap(),
    val settlementIds: Map<String, Set<String>> = emptyMap(),
    val endedGroupIds: Set<String> = emptySet()
)

/** One notification per trip; [lines] are joined for the expanded text. */
data class TripNotification(
    val groupId: String,
    val title: String,
    val lines: List<String>
) {
    val text: String get() = lines.joinToString("\n")
}

/**
 * Step 5: works out what to tell the person about, from what is on the phone now and what they
 * have already seen. Pure (no Android), so the wording and the rules are unit-tested.
 *
 * Rules: never the person's own changes; a new expense; a payment to or from them; an invite to
 * a new trip; a trip being wrapped up. Edits and deletions are not announced.
 */
object TripChangeDetector {

    fun seenStateOf(trips: List<TripSnapshot>): SeenState = SeenState(
        groupIds = trips.mapTo(LinkedHashSet()) { it.group.groupId },
        expenseIds = trips.associate { t -> t.group.groupId to t.expenses.mapTo(LinkedHashSet()) { it.expenseId } },
        settlementIds = trips.associate { t -> t.group.groupId to t.settlements.mapTo(LinkedHashSet()) { it.settlementId } },
        endedGroupIds = trips.filter { it.ended }.mapTo(LinkedHashSet()) { it.group.groupId }
    )

    /** [seen] is null on the very first check: everything is taken as seen and nothing is announced. */
    fun detect(trips: List<TripSnapshot>, seen: SeenState?, myPhone10: String): List<TripNotification> {
        if (seen == null) return emptyList()
        val myPhone = PhoneIdentityValidator.normalizeIndianPhone10(myPhone10)
        val out = ArrayList<TripNotification>()
        for (trip in trips) {
            if (trip.group.isDemoSeed) continue
            val gid = trip.group.groupId
            val me = trip.members.firstOrNull {
                myPhone.length == 10 && PhoneIdentityValidator.extractMemberPhone10(it.userPhone, it.upiId) == myPhone
            } ?: trip.members.firstOrNull { it.isCurrentUser }
            val symbol = currencySymbol(trip.group.currencyCode)
            fun money(cents: Long) = SplitMateMathEngine.formatCurrencyCents(cents, symbol)

            if (gid !in seen.groupIds) {
                // A trip that was not on the phone before: only an invite is announced, not a restore.
                if (me?.inviteStatus.equals("PENDING", ignoreCase = true)) {
                    out.add(TripNotification(gid, trip.group.name, listOf("You were added to this trip. Open the app to accept.")))
                }
                continue
            }

            val lines = ArrayList<String>()

            val seenExpenses = seen.expenseIds[gid].orEmpty()
            val newExpenses = trip.expenses.filter { it.expenseId !in seenExpenses && !isMine(it, me, myPhone) }
            if (newExpenses.isNotEmpty()) {
                val newIds = newExpenses.mapTo(HashSet()) { it.expenseId }
                val myShare = if (me == null) 0L else trip.splits
                    .filter { it.expenseId in newIds && it.memberId == me.memberId }
                    .sumOf { it.finalOwedCents }
                val shareSuffix = if (myShare > 0L) " · your share ${money(myShare)}" else ""
                lines += if (newExpenses.size == 1) {
                    val e = newExpenses.single()
                    "New expense: ${cleanTitle(e.title)} · ${money(e.totalAmountCents)}$shareSuffix"
                } else {
                    "${newExpenses.size} new expenses · ${money(newExpenses.sumOf { it.totalAmountCents })}$shareSuffix"
                }
            }

            val seenSettlements = seen.settlementIds[gid].orEmpty()
            if (me != null) {
                val newPayments = trip.settlements.filter {
                    it.settlementId !in seenSettlements &&
                        !it.settlementId.startsWith("advance_") &&
                        (it.fromMemberId == me.memberId || it.toMemberId == me.memberId)
                }
                val paymentLines = newPayments.map { s ->
                    if (s.toMemberId == me.memberId) {
                        "${nameOf(trip, s.fromMemberId, s.fromMemberName)} paid you ${money(s.amountCents)}"
                    } else {
                        "Your payment of ${money(s.amountCents)} to ${nameOf(trip, s.toMemberId, s.toMemberName)} was recorded"
                    }
                }
                lines += paymentLines.take(2)
                if (paymentLines.size > 2) lines += "and ${paymentLines.size - 2} more payments"
            }

            if (trip.ended && gid !in seen.endedGroupIds) {
                val endedBy = PhoneIdentityValidator.normalizeIndianPhone10(trip.endedByPhone)
                val endedByMe = endedBy.length == 10 && endedBy == myPhone
                if (!endedByMe) {
                    val who = trip.members.firstOrNull {
                        endedBy.length == 10 && PhoneIdentityValidator.extractMemberPhone10(it.userPhone, it.upiId) == endedBy
                    }?.name
                    lines += if (who.isNullOrBlank()) "This trip was wrapped up" else "$who wrapped up this trip"
                }
            }

            if (lines.isNotEmpty()) out.add(TripNotification(gid, trip.group.name, lines))
        }
        return out
    }

    private fun isMine(expense: ExpenseEntity, me: GroupMemberEntity?, myPhone: String): Boolean {
        val createdBy = PhoneIdentityValidator.normalizeIndianPhone10(expense.createdByPhone.orEmpty())
        if (createdBy.length == 10 && myPhone.length == 10) return createdBy == myPhone
        return me != null && expense.payerId == me.memberId
    }

    private fun nameOf(trip: TripSnapshot, memberId: String, fallback: String): String =
        trip.members.firstOrNull { it.memberId == memberId }?.name?.takeIf { it.isNotBlank() }
            ?: fallback.ifBlank { "Someone" }

    /** Drops machine tags such as "[PNR:ABC123]" from a title. */
    private fun cleanTitle(title: String): String =
        title.replace(Regex("\\[[A-Za-z]+:[^\\]]*\\]"), "").replace(Regex("\\s+"), " ").trim().ifBlank { "Expense" }

    private fun currencySymbol(code: String): String = when (code.uppercase()) {
        "", "INR" -> "₹"
        "USD" -> "$"
        "EUR" -> "€"
        "GBP" -> "£"
        else -> "${code.uppercase()} "
    }
}
