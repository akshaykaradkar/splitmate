package com.splitmate.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.splitmate.app.TicketCancellation
import com.splitmate.app.data.ExpenseEntity
import com.splitmate.app.ui.cleanDisplayExpenseTitle
import com.splitmate.app.ui.components.SymbolIcon
import com.splitmate.app.ui.formatIndianRupeesFromCents
import java.math.BigDecimal

/**
 * rc36: screen parts for cancelling a booked ticket. The money rules live in
 * [TicketCancellation]; nothing here does arithmetic beyond showing the result.
 */
object TicketCancellationText {

    /** Bookings that can be cancelled from their card. */
    fun isCancellable(category: TripHubBookingCategory): Boolean = when (category) {
        TripHubBookingCategory.TRAIN,
        TripHubBookingCategory.FLIGHT,
        TripHubBookingCategory.STAY,
        TripHubBookingCategory.RENTAL,
        TripHubBookingCategory.CAB -> true
        else -> false
    }

    fun noun(category: TripHubBookingCategory): String =
        if (TripHubLayoutRules.isTicket(category)) "ticket" else "booking"

    /**
     * Reads a typed rupee amount ("6,000", "₹ 1250.50") as paise. Null when it is not a plain
     * amount with at most two decimals; an empty box reads as zero (no refund).
     */
    fun parseRupeesToCents(raw: String): Long? {
        val clean = raw.replace(",", "").replace("₹", "").replace(" ", "").trim()
        if (clean.isEmpty()) return 0L
        if (!Regex("""^\d{1,9}(\.\d{0,2})?$""").matches(clean)) return null
        return runCatching { BigDecimal(clean.trimEnd('.')).movePointRight(2).longValueExact() }.getOrNull()
    }

    /** What the group will see after cancelling, e.g. "Cancellation charge ₹2,000 · ₹500 each for 4 people". */
    fun previewLine(fareCents: Long, refundCents: Long, sharers: Int, wholeTicket: Boolean): String {
        val left = (fareCents - refundCents).coerceAtLeast(0L)
        if (left == 0L) return "Full refund. Nobody will owe anything for this."
        val label = if (wholeTicket) "Cancellation charge" else "Still costs"
        val people = sharers.coerceAtLeast(1)
        val each = left / people
        val uneven = left % people != 0L
        val eachText = (if (uneven) "about " else "") + formatIndianRupeesFromCents(each) + " each"
        return "$label ${formatIndianRupeesFromCents(left)} · $eachText for $people " + if (people == 1) "person" else "people"
    }

    /** rc37: why an already-cancelled ticket cannot be added yet, or null when the amounts are fine. */
    fun cancelledTicketProblem(fareCents: Long?, refundCents: Long?, sharers: Int, fareTyped: Boolean): String? = when {
        fareCents == null -> "Enter the fare as an amount, like 4980"
        refundCents == null -> "Enter the refund as an amount, like 4500"
        !fareTyped -> null
        fareCents <= 0L -> "The fare must be more than zero"
        refundCents > fareCents -> "The refund cannot be more than the fare"
        refundCents == fareCents -> "The whole fare was refunded, so there is nothing to split"
        sharers <= 0 -> "Pick at least one person who shares this"
        else -> null
    }

    fun noteTitle(info: TicketCancellation.Info): String =
        if (info.scope == TicketCancellation.Scope.FULL) "Cancelled" else "Partly cancelled"

    /** "Fare ₹8,000 · Refund ₹6,000 · Charge ₹2,000 shared equally". */
    fun noteDetail(expense: ExpenseEntity, info: TicketCancellation.Info): String {
        val refund = TicketCancellation.refundCents(expense)
        if (refund == 0L) return "No refund recorded · ${formatIndianRupeesFromCents(expense.totalAmountCents)} shared equally"
        val last = if (info.scope == TicketCancellation.Scope.FULL) "Charge" else "Now"
        return "Fare ${formatIndianRupeesFromCents(info.originalTotalCents)} · Refund ${formatIndianRupeesFromCents(refund)} · " +
            "$last ${formatIndianRupeesFromCents(expense.totalAmountCents)} shared equally"
    }
}

/** The "Cancelled" note shown under a cancelled ticket. Renders nothing for a normal expense. */
@Composable
fun TicketCancellationNote(expense: ExpenseEntity, modifier: Modifier = Modifier) {
    val info = remember(expense.cancelInfo) { TicketCancellation.infoOf(expense) } ?: return
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = TicketCancellationText.noteTitle(info),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
            Text(
                text = TicketCancellationText.noteDetail(expense, info),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
    }
}

/** "Cancel ticket" (or "Undo cancel" once cancelled) for the manage row of a booking card. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TicketCancelActionButton(
    expense: ExpenseEntity,
    category: TripHubBookingCategory,
    enabled: Boolean,
    onCancelTicket: () -> Unit,
    onUndoCancellation: () -> Unit
) {
    val cancelled = remember(expense.cancelInfo) { TicketCancellation.isCancelled(expense) }
    if (!cancelled && !TicketCancellationText.isCancellable(category)) return
    val tint = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    TextButton(
        onClick = if (cancelled) onUndoCancellation else onCancelTicket,
        shapes = ButtonDefaults.shapes(),
        enabled = enabled,
        modifier = Modifier.defaultMinSize(minHeight = 48.dp)
    ) {
        SymbolIcon(
            imageVector = if (cancelled) Icons.AutoMirrored.Rounded.Undo else Icons.Rounded.Close,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = if (cancelled) "Undo cancel" else "Cancel ${TicketCancellationText.noun(category)}",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color = tint
        )
    }
}

/**
 * Asks how much came back and shows what everyone will pay before anything is changed.
 * [onConfirm] gets the refund in paise and whether the whole ticket was cancelled.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun CancelTicketDialog(
    expense: ExpenseEntity,
    category: TripHubBookingCategory,
    sharerCount: Int,
    onConfirm: (refundCents: Long, wholeTicket: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val noun = TicketCancellationText.noun(category)
    var refundText by rememberSaveable(expense.expenseId) { mutableStateOf("") }
    var wholeTicket by rememberSaveable(expense.expenseId) { mutableStateOf(true) }
    val fare = expense.totalAmountCents
    val refund = TicketCancellationText.parseRupeesToCents(refundText)
    val problem = when {
        refund == null -> "Enter the refund as an amount, like 6000 or 6000.50"
        refund > fare -> "The refund cannot be more than the ${formatIndianRupeesFromCents(fare)} paid"
        else -> null
    }
    val haptic = LocalHapticFeedback.current

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
        title = {
            Text(
                text = "Cancel this $noun?",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { heading() }
            )
        },
        text = {
            CancelTicketDialogBody(
                expense = expense,
                noun = noun,
                sharerCount = sharerCount,
                refundText = refundText,
                onRefundTextChange = { refundText = it.take(14) },
                wholeTicket = wholeTicket,
                onWholeTicketChange = { wholeTicket = it },
                refund = refund,
                problem = problem
            )
        },
        confirmButton = {
            TextButton(
                shapes = ButtonDefaults.shapes(),
                enabled = problem == null && refund != null,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                    onConfirm(refund ?: 0L, wholeTicket)
                }
            ) {
                Text(
                    text = "Cancel $noun",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.ExtraBold,
                    color = if (problem == null) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) {
                Text("Keep $noun", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
            }
        }
    )
}

/** Confirms putting a cancelled ticket back at its original fare and shares. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun UndoTicketCancellationDialog(
    expense: ExpenseEntity,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val info = remember(expense.cancelInfo) { TicketCancellation.infoOf(expense) } ?: return
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
        title = {
            Text(
                text = "Undo the cancellation?",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { heading() }
            )
        },
        text = {
            Text(
                text = "\"${cleanDisplayExpenseTitle(expense.title)}\" goes back to " +
                    "${formatIndianRupeesFromCents(info.originalTotalCents)} with the shares it had before, for everyone in the trip.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm, shapes = ButtonDefaults.shapes()) {
                Text("Undo cancel", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.ExtraBold, color = MaterialTheme.colorScheme.onSurface)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) {
                Text("Keep cancelled", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
            }
        }
    )
}

/** What the cancel dialog shows: the fare, the two choices, the refund box and the live result. */
@Composable
fun CancelTicketDialogBody(
    expense: ExpenseEntity,
    noun: String,
    sharerCount: Int,
    refundText: String,
    onRefundTextChange: (String) -> Unit,
    wholeTicket: Boolean,
    onWholeTicketChange: (Boolean) -> Unit,
    refund: Long?,
    problem: String?
) {
    val fare = expense.totalAmountCents
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = "\"${cleanDisplayExpenseTitle(expense.title)}\" cost ${formatIndianRupeesFromCents(fare)}. " +
                "Whatever is not refunded is shared equally by everyone who shared the $noun.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(
                selected = wholeTicket,
                onClick = { onWholeTicketChange(true) },
                label = { Text("Whole $noun", style = MaterialTheme.typography.labelLarge) }
            )
            FilterChip(
                selected = !wholeTicket,
                onClick = { onWholeTicketChange(false) },
                label = { Text("Only some people", style = MaterialTheme.typography.labelLarge) }
            )
        }
        OutlinedTextField(
            value = refundText,
            onValueChange = onRefundTextChange,
            label = { Text("Refund received (₹)") },
            placeholder = { Text("0 if nothing came back") },
            singleLine = true,
            isError = problem != null,
            supportingText = problem?.let { msg -> { Text(msg) } },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.fillMaxWidth()
        )
        if (problem == null && refund != null) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = TicketCancellationText.previewLine(fare, refund, sharerCount, wholeTicket),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                )
            }
        }
    }
}

/** One person in the "who paid / who shares" pickers of [LogCancelledTicketDialog]. */
data class CancelledTicketPerson(val memberId: String, val name: String)

/**
 * rc37: adds a ticket that was already cancelled (its PNR is gone, so nothing can be looked up).
 * Asks for the fare paid, the refund, who paid and who shares it. [onConfirm] gets paise amounts.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LogCancelledTicketDialog(
    pnr: String,
    people: List<CancelledTicketPerson>,
    defaultPayerId: String,
    onConfirm: (farePaidCents: Long, refundCents: Long, payerId: String, memberIds: List<String>) -> Unit,
    onDismiss: () -> Unit
) {
    var fareText by rememberSaveable(pnr) { mutableStateOf("") }
    var refundText by rememberSaveable(pnr) { mutableStateOf("") }
    var payerId by rememberSaveable(pnr) { mutableStateOf(defaultPayerId) }
    var sharerIds by rememberSaveable(pnr) { mutableStateOf(people.map { it.memberId }) }
    val fare = TicketCancellationText.parseRupeesToCents(fareText)
    val refund = TicketCancellationText.parseRupeesToCents(refundText)
    val problem = TicketCancellationText.cancelledTicketProblem(fare, refund, sharerIds.size, fareTyped = fareText.isNotBlank())
    val ready = problem == null && fare != null && fare > 0L && refund != null
    val haptic = LocalHapticFeedback.current

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
        title = {
            Text(
                text = "Add a cancelled ticket",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { heading() }
            )
        },
        text = {
            LogCancelledTicketBody(
                people = people,
                fareText = fareText,
                onFareTextChange = { fareText = it.take(14) },
                refundText = refundText,
                onRefundTextChange = { refundText = it.take(14) },
                payerId = payerId,
                onPayerChange = { payerId = it },
                sharerIds = sharerIds,
                onToggleSharer = { id -> sharerIds = if (id in sharerIds) sharerIds - id else sharerIds + id },
                fare = fare,
                refund = refund,
                problem = problem
            )
        },
        confirmButton = {
            TextButton(
                shapes = ButtonDefaults.shapes(),
                enabled = ready,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                    onConfirm(fare ?: 0L, refund ?: 0L, payerId, sharerIds)
                }
            ) {
                Text(
                    text = "Add",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.ExtraBold,
                    color = if (ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) {
                Text("Not now", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
            }
        }
    )
}

/** What [LogCancelledTicketDialog] shows inside the dialog window. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun LogCancelledTicketBody(
    people: List<CancelledTicketPerson>,
    fareText: String,
    onFareTextChange: (String) -> Unit,
    refundText: String,
    onRefundTextChange: (String) -> Unit,
    payerId: String,
    onPayerChange: (String) -> Unit,
    sharerIds: List<String>,
    onToggleSharer: (String) -> Unit,
    fare: Long?,
    refund: Long?,
    problem: String?
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())
    ) {
        Text(
            text = "A cancelled ticket can no longer be looked up, so enter the amounts. " +
                "Whatever was not refunded is shared equally.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedTextField(
            value = fareText,
            onValueChange = onFareTextChange,
            label = { Text("Fare paid (₹)") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = refundText,
            onValueChange = onRefundTextChange,
            label = { Text("Refund received (₹)") },
            placeholder = { Text("0 if nothing came back") },
            singleLine = true,
            isError = problem != null,
            supportingText = {
                Text(problem ?: "If you only know the charge, enter it as the fare and leave this empty.")
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.fillMaxWidth()
        )
        Text("Who paid", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            people.forEach { p ->
                FilterChip(
                    selected = p.memberId == payerId,
                    onClick = { onPayerChange(p.memberId) },
                    label = { Text(p.name, style = MaterialTheme.typography.labelLarge) }
                )
            }
        }
        Text("Who shares it", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            people.forEach { p ->
                FilterChip(
                    selected = p.memberId in sharerIds,
                    onClick = { onToggleSharer(p.memberId) },
                    label = { Text(p.name, style = MaterialTheme.typography.labelLarge) }
                )
            }
        }
        if (problem == null && fare != null && fare > 0L && refund != null) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = TicketCancellationText.previewLine(fare, refund, sharerIds.size, wholeTicket = true),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                )
            }
        }
    }
}
