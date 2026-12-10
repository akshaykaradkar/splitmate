package com.splitmate.app

import com.splitmate.app.data.ExpenseEntity
import com.splitmate.app.data.ExpenseSplitEntity
import org.json.JSONArray
import org.json.JSONObject

/**
 * rc36: cancelling a booked ticket.
 *
 * A cancelled ticket stays the same expense. Its amount becomes what the group actually lost
 * (fare paid minus the refund received) and that amount is split equally among the people who
 * shared the ticket. Because the new amount is an ordinary total, balances are right on every phone,
 * including ones running an older build that knows nothing about cancellations.
 *
 * The fare and shares from before the cancellation are kept in [ExpenseEntity.cancelInfo], so the
 * cancellation can be shown ("fare, refund, charge") and undone exactly.
 *
 * Pure logic: no Android, no database. Money is integer paise throughout.
 */
object TicketCancellation {

    /** The whole ticket was cancelled, or only some passengers (the others still travel). */
    enum class Scope { FULL, PARTIAL }

    data class OriginalShare(
        val memberId: String,
        val finalOwedCents: Long,
        val baseClaimedCents: Long,
        val plusOneCent: Boolean
    )

    /** What the ticket looked like before it was cancelled. */
    data class Info(
        val scope: Scope,
        val cancelledAtEpochMs: Long,
        val originalTotalCents: Long,
        val originalBaseSubtotalCents: Long,
        val originalTaxCents: Long,
        val originalTipCents: Long,
        val originalUnassignedBaseCents: Long,
        val originalLockedMultiplier: Double,
        val originalShares: List<OriginalShare>
    )

    data class Result(val expense: ExpenseEntity, val splits: List<ExpenseSplitEntity>)

    sealed interface Outcome {
        data class Ok(val result: Result) : Outcome
        data class Refused(val reason: String) : Outcome
    }

    const val MAX_INFO_CHARS = 4_000

    const val REASON_ALREADY_CANCELLED = "This ticket is already cancelled"
    const val REASON_NOT_CANCELLED = "This ticket is not cancelled"
    const val REASON_REFUND_NEGATIVE = "The refund cannot be less than zero"
    const val REASON_REFUND_TOO_BIG = "The refund cannot be more than the fare paid"
    const val REASON_NO_SHARERS = "Nobody shares this ticket, so there is nothing to split"

    fun isCancelled(expense: ExpenseEntity): Boolean = decode(expense.cancelInfo) != null

    /**
     * rc37: title for a ticket that was already cancelled when it was added. The PNR is written in
     * groups ("300-100-7642") on purpose: a cancelled PNR no longer exists, and an unbroken
     * 10-digit number in a title makes the app treat the expense as a live train ticket.
     */
    fun cancelledTicketTitle(pnr: String, routeLabel: String = ""): String {
        val digits = pnr.filter { it.isDigit() }
        // Letters, digits, spaces and dashes only, and never a run of digits long enough to read as a PNR.
        val route = routeLabel.replace(Regex("[^A-Za-z0-9 -]"), " ").replace(Regex("\\d{6,}"), " ")
            .replace(Regex("\\s+"), " ").trim().take(40)
        val what = if (route.isNotEmpty()) "Cancelled train ticket $route" else "Cancelled train ticket"
        return if (digits.length == 10) {
            "$what (PNR ${digits.substring(0, 3)}-${digits.substring(3, 6)}-${digits.substring(6)})"
        } else if (route.isNotEmpty()) {
            what
        } else {
            "Cancelled ticket"
        }
    }

    /**
     * rc38: true when the railway itself shows every passenger of a looked-up ticket as cancelled
     * (current status "CAN" / "CAN/MOD"). Such a PNR is still found for a while after cancelling.
     */
    fun allPassengersCancelled(currentStatuses: List<String>): Boolean =
        currentStatuses.isNotEmpty() && currentStatuses.all { Regex("""\bCAN\b""").containsMatchIn(it.uppercase()) }

    fun isFullyCancelled(expense: ExpenseEntity): Boolean = decode(expense.cancelInfo)?.scope == Scope.FULL

    fun infoOf(expense: ExpenseEntity): Info? = decode(expense.cancelInfo)

    /** Refund received = fare paid before the cancellation minus what the ticket costs now. */
    fun refundCents(expense: ExpenseEntity): Long {
        val info = decode(expense.cancelInfo) ?: return 0L
        return (info.originalTotalCents - expense.totalAmountCents).coerceAtLeast(0L)
    }

    /**
     * Cancels [expense]. [refundCents] is what came back from the airline / railway; the rest
     * (`total - refund`) is what the ticket costs now and is split equally among everyone who had a
     * share. Leftover paise go to the payer first, the same rule as every other equal split.
     */
    fun cancel(
        expense: ExpenseEntity,
        splits: List<ExpenseSplitEntity>,
        refundCents: Long,
        scope: Scope,
        nowMs: Long,
        currentUserId: String? = null
    ): Outcome {
        if (isCancelled(expense)) return Outcome.Refused(REASON_ALREADY_CANCELLED)
        if (refundCents < 0L) return Outcome.Refused(REASON_REFUND_NEGATIVE)
        if (refundCents > expense.totalAmountCents) return Outcome.Refused(REASON_REFUND_TOO_BIG)
        val own = splits.filter { it.expenseId == expense.expenseId }
        val sharers = own.filter { it.finalOwedCents > 0L }.map { it.memberId }.distinct()
        if (sharers.isEmpty()) return Outcome.Refused(REASON_NO_SHARERS)

        val info = Info(
            scope = scope,
            cancelledAtEpochMs = nowMs,
            originalTotalCents = expense.totalAmountCents,
            originalBaseSubtotalCents = expense.baseSubtotalCents,
            originalTaxCents = expense.taxCents,
            originalTipCents = expense.tipCents,
            originalUnassignedBaseCents = expense.unassignedBaseCents,
            originalLockedMultiplier = expense.lockedMultiplier,
            originalShares = own.map { OriginalShare(it.memberId, it.finalOwedCents, it.baseClaimedCents, it.plusOneCent) }
        )
        val encoded = encode(info)
        if (encoded.length > MAX_INFO_CHARS) return Outcome.Refused("Too many people share this ticket to cancel it here")

        val newTotal = expense.totalAmountCents - refundCents
        val newSplits = equalSplits(expense, sharers, newTotal, currentUserId)
        val updated = expense.copy(
            totalAmountCents = newTotal,
            baseSubtotalCents = newTotal,
            taxCents = 0L,
            tipCents = 0L,
            unassignedBaseCents = 0L,
            lockedMultiplier = 1.0,
            cancelInfo = encoded
        )
        return Outcome.Ok(Result(updated, newSplits))
    }

    /**
     * Puts the ticket back exactly as it was: fare, tax / tip and every person's share. When a
     * person from the original shares is no longer in the trip ([knownMemberIds]), the fare is split
     * equally among the people who share the ticket now instead.
     */
    fun undo(
        expense: ExpenseEntity,
        splits: List<ExpenseSplitEntity>,
        knownMemberIds: Set<String>,
        currentUserId: String? = null
    ): Outcome {
        val info = decode(expense.cancelInfo) ?: return Outcome.Refused(REASON_NOT_CANCELLED)
        val canRestoreExactly = info.originalShares.isNotEmpty() &&
            info.originalShares.all { it.memberId in knownMemberIds } &&
            info.originalShares.sumOf { it.finalOwedCents } == info.originalTotalCents
        if (canRestoreExactly) {
            val restored = expense.copy(
                totalAmountCents = info.originalTotalCents,
                baseSubtotalCents = info.originalBaseSubtotalCents,
                taxCents = info.originalTaxCents,
                tipCents = info.originalTipCents,
                unassignedBaseCents = info.originalUnassignedBaseCents,
                lockedMultiplier = info.originalLockedMultiplier,
                cancelInfo = ""
            )
            val restoredSplits = info.originalShares.mapIndexed { idx, s ->
                ExpenseSplitEntity(
                    splitId = "${expense.expenseId}_sp_$idx",
                    expenseId = expense.expenseId,
                    memberId = s.memberId,
                    baseClaimedCents = s.baseClaimedCents,
                    finalOwedCents = s.finalOwedCents,
                    plusOneCent = s.plusOneCent
                )
            }
            return Outcome.Ok(Result(restored, restoredSplits))
        }
        val sharers = splits.filter { it.expenseId == expense.expenseId }.map { it.memberId }
            .filter { it in knownMemberIds }.distinct()
        if (sharers.isEmpty()) return Outcome.Refused(REASON_NO_SHARERS)
        val restored = expense.copy(
            totalAmountCents = info.originalTotalCents,
            baseSubtotalCents = info.originalTotalCents,
            taxCents = 0L,
            tipCents = 0L,
            unassignedBaseCents = 0L,
            lockedMultiplier = 1.0,
            cancelInfo = ""
        )
        return Outcome.Ok(Result(restored, equalSplits(expense, sharers, info.originalTotalCents, currentUserId)))
    }

    private fun equalSplits(
        expense: ExpenseEntity,
        sharerIds: List<String>,
        totalCents: Long,
        currentUserId: String?
    ): List<ExpenseSplitEntity> =
        SplitMateMathEngine.splitEquallyZeroDrift(
            totalCents = totalCents,
            members = sharerIds.map { it to it },
            payerId = expense.payerId,
            currentUserId = currentUserId
        ).mapIndexed { idx, alloc ->
            ExpenseSplitEntity(
                splitId = "${expense.expenseId}_sp_$idx",
                expenseId = expense.expenseId,
                memberId = alloc.memberId,
                baseClaimedCents = alloc.baseClaimedCents,
                finalOwedCents = alloc.finalCents,
                plusOneCent = alloc.plusOneCent
            )
        }

    // ---- storage format (compact JSON; travels with the expense through sync) -------------------

    fun encode(info: Info): String = JSONObject().apply {
        put("s", info.scope.name)
        put("at", info.cancelledAtEpochMs)
        put("t", info.originalTotalCents)
        put("b", info.originalBaseSubtotalCents)
        put("x", info.originalTaxCents)
        put("p", info.originalTipCents)
        put("u", info.originalUnassignedBaseCents)
        put("m", info.originalLockedMultiplier)
        put("sp", JSONArray().apply {
            info.originalShares.forEach { s ->
                put(JSONArray().put(s.memberId).put(s.finalOwedCents).put(s.baseClaimedCents).put(if (s.plusOneCent) 1 else 0))
            }
        })
    }.toString()

    /** Tolerant: anything malformed, oversized or with impossible amounts reads as "not cancelled". */
    fun decode(raw: String?): Info? {
        if (raw.isNullOrBlank() || raw.length > MAX_INFO_CHARS) return null
        return try {
            val o = JSONObject(raw)
            val scope = Scope.values().firstOrNull { it.name == o.optString("s") } ?: return null
            val total = o.optLong("t", -1L)
            if (total < 0L) return null
            val sharesArr = o.optJSONArray("sp") ?: JSONArray()
            val shares = (0 until sharesArr.length()).mapNotNull { i ->
                val a = sharesArr.optJSONArray(i) ?: return@mapNotNull null
                val id = a.optString(0, "")
                if (id.isBlank()) return@mapNotNull null
                OriginalShare(id, a.optLong(1, 0L), a.optLong(2, 0L), a.optInt(3, 0) == 1)
            }
            Info(
                scope = scope,
                cancelledAtEpochMs = o.optLong("at", 0L),
                originalTotalCents = total,
                originalBaseSubtotalCents = o.optLong("b", total),
                originalTaxCents = o.optLong("x", 0L),
                originalTipCents = o.optLong("p", 0L),
                originalUnassignedBaseCents = o.optLong("u", 0L),
                originalLockedMultiplier = o.optDouble("m", 1.0).takeIf { !it.isNaN() && !it.isInfinite() } ?: 1.0,
                originalShares = shares
            )
        } catch (_: Exception) {
            null
        }
    }
}
