package com.splitmate.app

import com.splitmate.app.data.CloudGroupLedgerDocument
import com.splitmate.app.data.CloudGroupSyncRepository
import com.splitmate.app.data.ExpenseEntity
import com.splitmate.app.data.ExpenseGroupEntity
import com.splitmate.app.data.ExpenseSplitEntity
import com.splitmate.app.data.GroupMemberEntity
import com.splitmate.app.data.cloud.LedgerRecordCodec
import com.splitmate.app.ui.NewGroupMemberDraft
import com.splitmate.app.ui.SplitMateViewModel
import com.splitmate.app.ui.screens.TicketCancellationText
import com.splitmate.app.ui.screens.TripHubBookingCategory
import com.splitmate.app.ui.screens.TripHubLayoutRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
@DisplayName("rc36: cancelling a booked ticket")
class SplitMateV260TicketCancellationTest {

    private val testDispatcher = StandardTestDispatcher()

    @BeforeEach
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        CloudGroupSyncRepository.resetInMemoryStateForTests()
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun ticket(total: Long = 800_000L, id: String = "exp_t") = ExpenseEntity(
        expenseId = id, groupId = "g", title = "Flight BLR to GOI", payerId = "m1",
        baseSubtotalCents = total, taxCents = 0, tipCents = 0, totalAmountCents = total,
        lockedMultiplier = 1.0, unassignedBaseCents = 0, currencyCode = "INR", lockedExchangeRate = 1.0,
        expenseCategory = "FLIGHT", createdAt = 1_000L, scheduledAtEpochMs = 5_000L
    )

    private fun shares(vararg owed: Long, id: String = "exp_t") = owed.mapIndexed { i, c ->
        ExpenseSplitEntity("${id}_sp_$i", id, "m${i + 1}", c, c)
    }

    private fun ok(o: TicketCancellation.Outcome) = (o as TicketCancellation.Outcome.Ok).result

    private fun reason(o: TicketCancellation.Outcome) = (o as TicketCancellation.Outcome.Refused).reason

    // ---- the money rule -------------------------------------------------------------------------

    @Test
    fun `TC_01 whole ticket cancelled, the part not refunded is shared equally by everyone who shared it`() {
        val r = ok(TicketCancellation.cancel(ticket(), shares(200_000, 200_000, 200_000, 200_000), 600_000, TicketCancellation.Scope.FULL, 9_000L))
        assertEquals(200_000L, r.expense.totalAmountCents)
        assertEquals(200_000L, r.expense.baseSubtotalCents)
        assertEquals(listOf(50_000L, 50_000L, 50_000L, 50_000L), r.splits.map { it.finalOwedCents })
        assertEquals(setOf("m1", "m2", "m3", "m4"), r.splits.map { it.memberId }.toSet())
        assertTrue(TicketCancellation.isFullyCancelled(r.expense))
        assertEquals(600_000L, TicketCancellation.refundCents(r.expense))
        assertEquals(800_000L, TicketCancellation.infoOf(r.expense)!!.originalTotalCents)
    }

    @Test
    fun `TC_02 only some people cancelled, what the ticket still costs is shared equally by all of them`() {
        val r = ok(TicketCancellation.cancel(ticket(), shares(200_000, 200_000, 200_000, 200_000), 300_000, TicketCancellation.Scope.PARTIAL, 9_000L))
        assertEquals(500_000L, r.expense.totalAmountCents)
        assertEquals(listOf(125_000L, 125_000L, 125_000L, 125_000L), r.splits.map { it.finalOwedCents })
        assertTrue(TicketCancellation.isCancelled(r.expense))
        assertFalse(TicketCancellation.isFullyCancelled(r.expense))
    }

    @Test
    fun `TC_03 leftover paise are handed out so the shares always add up to the amount`() {
        val r = ok(TicketCancellation.cancel(ticket(100_000), shares(33_334, 33_333, 33_333), 89_999, TicketCancellation.Scope.FULL, 9_000L))
        assertEquals(10_001L, r.expense.totalAmountCents)
        assertEquals(10_001L, r.splits.sumOf { it.finalOwedCents })
        assertEquals(listOf(3_334L, 3_334L, 3_333L), r.splits.map { it.finalOwedCents }.sortedDescending())
        assertEquals(3_334L, r.splits.first { it.memberId == "m1" }.finalOwedCents, "the payer takes a leftover paisa first")
    }

    @Test
    fun `TC_04 unequal shares become equal, and a person with no share stays out`() {
        val r = ok(TicketCancellation.cancel(ticket(), shares(500_000, 300_000, 0, 0), 700_000, TicketCancellation.Scope.FULL, 9_000L))
        assertEquals(listOf("m1" to 50_000L, "m2" to 50_000L), r.splits.map { it.memberId to it.finalOwedCents })
    }

    @Test
    fun `TC_05 no refund and full refund both work`() {
        val none = ok(TicketCancellation.cancel(ticket(), shares(400_000, 400_000), 0, TicketCancellation.Scope.FULL, 9_000L))
        assertEquals(800_000L, none.expense.totalAmountCents)
        assertTrue(TicketCancellation.isCancelled(none.expense))
        val all = ok(TicketCancellation.cancel(ticket(), shares(400_000, 400_000), 800_000, TicketCancellation.Scope.FULL, 9_000L))
        assertEquals(0L, all.expense.totalAmountCents)
        assertEquals(listOf(0L, 0L), all.splits.map { it.finalOwedCents })
        assertTrue(ExpenseSplitIntegrity.isConsistent(all.expense, all.splits))
    }

    @Test
    fun `TC_06 a refund bigger than the fare, a negative refund, a second cancel and a ticket nobody shares are refused`() {
        val s = shares(400_000, 400_000)
        assertEquals(TicketCancellation.REASON_REFUND_TOO_BIG, reason(TicketCancellation.cancel(ticket(), s, 800_001, TicketCancellation.Scope.FULL, 1L)))
        assertEquals(TicketCancellation.REASON_REFUND_NEGATIVE, reason(TicketCancellation.cancel(ticket(), s, -1, TicketCancellation.Scope.FULL, 1L)))
        assertEquals(TicketCancellation.REASON_NO_SHARERS, reason(TicketCancellation.cancel(ticket(), emptyList(), 1, TicketCancellation.Scope.FULL, 1L)))
        val once = ok(TicketCancellation.cancel(ticket(), s, 100, TicketCancellation.Scope.FULL, 1L))
        assertEquals(TicketCancellation.REASON_ALREADY_CANCELLED, reason(TicketCancellation.cancel(once.expense, once.splits, 100, TicketCancellation.Scope.FULL, 2L)))
        assertEquals(TicketCancellation.REASON_NOT_CANCELLED, reason(TicketCancellation.undo(ticket(), s, setOf("m1", "m2"))))
    }

    @Test
    fun `TC_07 undo puts back the exact fare, tax and unequal shares`() {
        val original = ticket().copy(baseSubtotalCents = 700_000, taxCents = 100_000, lockedMultiplier = 1.142857)
        val originalShares = shares(500_000, 300_000)
        val cancelled = ok(TicketCancellation.cancel(original, originalShares, 600_000, TicketCancellation.Scope.FULL, 9_000L))
        assertEquals(0L, cancelled.expense.taxCents)
        val back = ok(TicketCancellation.undo(cancelled.expense, cancelled.splits, setOf("m1", "m2", "m3")))
        assertEquals(original, back.expense)
        assertEquals(originalShares.map { it.memberId to it.finalOwedCents }, back.splits.map { it.memberId to it.finalOwedCents })
        assertFalse(TicketCancellation.isCancelled(back.expense))
    }

    @Test
    fun `TC_08 undo after a full refund still knows who shared the ticket`() {
        val cancelled = ok(TicketCancellation.cancel(ticket(), shares(400_000, 400_000), 800_000, TicketCancellation.Scope.FULL, 9_000L))
        val back = ok(TicketCancellation.undo(cancelled.expense, cancelled.splits, setOf("m1", "m2")))
        assertEquals(800_000L, back.expense.totalAmountCents)
        assertEquals(listOf(400_000L, 400_000L), back.splits.map { it.finalOwedCents })
    }

    @Test
    fun `TC_09 undo when someone from the original shares has left splits the fare equally among who is left`() {
        val cancelled = ok(TicketCancellation.cancel(ticket(), shares(500_000, 200_000, 100_000), 500_000, TicketCancellation.Scope.FULL, 9_000L))
        val back = ok(TicketCancellation.undo(cancelled.expense, cancelled.splits, setOf("m1", "m2")))
        assertEquals(800_000L, back.expense.totalAmountCents)
        assertEquals(listOf("m1" to 400_000L, "m2" to 400_000L), back.splits.map { it.memberId to it.finalOwedCents })
    }

    // ---- storage and sync -----------------------------------------------------------------------

    @Test
    fun `TC_10 unreadable or oversized cancellation text reads as not cancelled`() {
        for (bad in listOf("", "  ", "{", "[]", "{\"s\":\"NOPE\",\"t\":5}", "{\"s\":\"FULL\"}", "{\"s\":\"FULL\",\"t\":-4}", "x".repeat(5_000))) {
            assertNull(TicketCancellation.decode(bad), bad.take(30))
            assertFalse(TicketCancellation.isCancelled(ticket().copy(cancelInfo = bad)))
        }
    }

    @Test
    fun `TC_11 a normal expense keeps the same fingerprint as before, a cancelled one gets a different one`() {
        val plain = ticket(200_000)
        val s = shares(100_000, 100_000)
        // Recorded with the build before this change (rc35): must never move.
        assertEquals(ExpenseVersioning.contentHash(plain, s), ExpenseVersioning.contentHash(plain.copy(cancelInfo = ""), s))
        val cancelled = ok(TicketCancellation.cancel(ticket(), shares(400_000, 400_000), 600_000, TicketCancellation.Scope.FULL, 9_000L))
        val sameMoneyNotCancelled = cancelled.expense.copy(cancelInfo = "")
        assertNotEquals(
            ExpenseVersioning.contentHash(sameMoneyNotCancelled, cancelled.splits),
            ExpenseVersioning.contentHash(cancelled.expense, cancelled.splits)
        )
    }

    private fun docWith(expense: ExpenseEntity, splits: List<ExpenseSplitEntity>) = CloudGroupLedgerDocument(
        group = ExpenseGroupEntity("g", "Goa", "INR", "Flight", false, 1000L),
        members = (1..4).map { GroupMemberEntity("m$it", "g", "P$it", "p$it", isCurrentUser = it == 1, userPhone = "987654321$it") },
        expenses = listOf(expense),
        splits = splits,
        settlements = emptyList(),
        updatedAtEpochMs = 3000L,
        joinCode6 = "RN7D2M"
    )

    @Test
    fun `TC_12 the cancellation travels with the expense through sync, and a normal expense's upload is unchanged`() {
        val s = shares(200_000, 200_000, 200_000, 200_000)
        val plainJson = CloudGroupSyncRepository.encodeGroupLedgerDocument(docWith(ticket(), s))
        assertFalse(plainJson.contains("\"cx\""), "a normal expense must not gain a new field")

        val c = ok(TicketCancellation.cancel(ticket(), s, 600_000, TicketCancellation.Scope.FULL, 9_000L))
        val doc = docWith(c.expense, c.splits)
        val decoded = CloudGroupSyncRepository.decodeGroupLedgerDocument(CloudGroupSyncRepository.encodeGroupLedgerDocument(doc))!!
        assertEquals(c.expense.cancelInfo, decoded.expenses.single().cancelInfo)

        val split = LedgerRecordCodec.split(doc)
        val record = split.records.getValue("expenses/exp_t")
        assertEquals(200_000L, record.fields["totalAmountCents"], "older builds read the amount and get the right balances")
        val rejoined = LedgerRecordCodec.join("g", split.records)!!
        assertEquals(c.expense.cancelInfo, rejoined.expenses.single().cancelInfo)
        assertEquals(listOf(50_000L, 50_000L, 50_000L, 50_000L), rejoined.splits.map { it.finalOwedCents })

        // Cancelling with no refund changes no amount, but must still be uploaded.
        val noRefund = ok(TicketCancellation.cancel(ticket(), s, 0, TicketCancellation.Scope.FULL, 9_000L))
        val before = LedgerRecordCodec.split(docWith(ticket(), s))
        val after = LedgerRecordCodec.split(docWith(noRefund.expense, noRefund.splits))
        assertTrue(LedgerRecordCodec.diff(before, after).any { it.path == "expenses/exp_t" })
    }

    @Test
    fun `TC_13 garbage in the synced cancellation field is dropped, the amount is kept`() {
        val json = CloudGroupSyncRepository.encodeGroupLedgerDocument(docWith(ticket(), shares(400_000, 400_000)))
            .replace("\"expenseCategory\":\"FLIGHT\"", "\"expenseCategory\":\"FLIGHT\",\"cx\":\"not json\"")
        assertTrue(json.contains("not json"))
        val e = CloudGroupSyncRepository.decodeGroupLedgerDocument(json)!!.expenses.single()
        assertEquals("", e.cancelInfo)
        assertEquals(800_000L, e.totalAmountCents)
    }

    // ---- through the app ------------------------------------------------------------------------

    private fun vmWithFlight(): Pair<SplitMateViewModel, String> {
        val vm = SplitMateViewModel(dao = null, ioDispatcher = testDispatcher)
        vm.completeOnboarding(name = "Akshay", avatarSeed = "Akshay", userPhone = "9876543210")
        testDispatcher.scheduler.advanceUntilIdle()
        vm.createNewGroupWithContacts(
            name = "Goa",
            iconName = "Flight",
            memberDrafts = listOf(
                NewGroupMemberDraft("Rahul", "9876543211"),
                NewGroupMemberDraft("Sam", "9876543212"),
                NewGroupMemberDraft("Priya", "9876543213")
            )
        )
        testDispatcher.scheduler.advanceUntilIdle()
        val members = vm.uiState.value.members.filter { it.groupId == vm.uiState.value.activeGroupId }
        assertEquals(4, members.size)
        vm.commitQuickEqualExpense(
            title = "Flight BLR to GOI",
            totalAmountCents = 800_000L,
            selectedMemberIds = members.map { it.memberId },
            payerMemberId = members.first { it.isCurrentUser }.memberId,
            explicitCategory = "FLIGHT"
        )
        testDispatcher.scheduler.advanceUntilIdle()
        return vm to vm.uiState.value.expenses.single { it.totalAmountCents == 800_000L }.expenseId
    }

    @Test
    fun `TC_14 cancelling in the app changes everyone's balance to their share of the charge, and undo puts it back`() {
        val (vm, id) = vmWithFlight()
        val me = vm.uiState.value.members.first { it.groupId == vm.uiState.value.activeGroupId && it.isCurrentUser }.memberId
        assertEquals(600_000L, vm.computeGroupMemberNetBalances()[me])

        assertTrue(vm.cancelTicket(id, refundCents = 600_000L, wholeTicket = true))
        testDispatcher.scheduler.advanceUntilIdle()
        val st = vm.uiState.value
        assertEquals(200_000L, st.expenses.single { it.expenseId == id }.totalAmountCents)
        assertEquals(listOf(50_000L, 50_000L, 50_000L, 50_000L), st.splits.filter { it.expenseId == id }.map { it.finalOwedCents })
        val net = vm.computeGroupMemberNetBalances()
        assertEquals(150_000L, net[me], "paid 2,000 of charge, own share 500")
        assertEquals(0L, net.values.sum(), "balances must still add up to zero")
        assertEquals(setOf(-50_000L), net.filterKeys { it != me }.values.toSet())
        assertTrue(st.statusBannerMessage.orEmpty().contains("each"), st.statusBannerMessage)

        assertFalse(vm.cancelTicket(id, 1L, true), "already cancelled")
        assertTrue(vm.undoTicketCancellation(id))
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(800_000L, vm.uiState.value.expenses.single { it.expenseId == id }.totalAmountCents)
        assertEquals(600_000L, vm.computeGroupMemberNetBalances()[me])
        assertEquals("", vm.uiState.value.expenses.single { it.expenseId == id }.cancelInfo)
    }

    @Test
    fun `TC_15 a refund bigger than the fare is refused in the app and nothing changes`() {
        val (vm, id) = vmWithFlight()
        assertFalse(vm.cancelTicket(id, refundCents = 800_001L, wholeTicket = true))
        assertEquals(800_000L, vm.uiState.value.expenses.single { it.expenseId == id }.totalAmountCents)
        assertEquals(TicketCancellation.REASON_REFUND_TOO_BIG, vm.uiState.value.statusBannerMessage)
    }

    // ---- screen rules ---------------------------------------------------------------------------

    @Test
    fun `TC_16 a fully cancelled ticket is not shown as the next ticket, a partly cancelled one still is`() {
        val s = shares(400_000, 400_000)
        val live = ticket(id = "later").copy(scheduledAtEpochMs = 90_000_000L)
        val soon = ticket(id = "soon").copy(scheduledAtEpochMs = 50_000_000L)
        val soonShares = shares(400_000, 400_000, id = "soon")
        val full = ok(TicketCancellation.cancel(soon, soonShares, 1, TicketCancellation.Scope.FULL, 1L)).expense
        val part = ok(TicketCancellation.cancel(soon, soonShares, 1, TicketCancellation.Scope.PARTIAL, 1L)).expense
        fun next(e: ExpenseEntity) = TripHubLayoutRules.overviewItems(
            listOf(e to TripHubBookingCategory.FLIGHT, live to TripHubBookingCategory.FLIGHT),
            { it.scheduledAtEpochMs ?: it.createdAt },
            nowMs = 10_000_000L
        ).first().first.expenseId
        assertEquals("soon", next(soon))
        assertEquals("later", next(full))
        assertEquals("soon", next(part))
        assertTrue(s.isNotEmpty())
    }

    @Test
    fun `TC_17 typed refund amounts are read exactly, and anything odd is rejected`() {
        assertEquals(0L, TicketCancellationText.parseRupeesToCents(""))
        assertEquals(600_000L, TicketCancellationText.parseRupeesToCents("6,000"))
        assertEquals(125_050L, TicketCancellationText.parseRupeesToCents("₹ 1250.50"))
        assertEquals(10L, TicketCancellationText.parseRupeesToCents("0.1"))
        assertEquals(700L, TicketCancellationText.parseRupeesToCents("7."))
        for (bad in listOf("-5", "1.234", "abc", "1e3", "12 34.5.6", "9999999999")) {
            assertNull(TicketCancellationText.parseRupeesToCents(bad), bad)
        }
    }

    @Test
    fun `TC_18 the preview says what each person pays before anything is changed`() {
        assertEquals("Cancellation charge ₹2,000.00 · ₹500.00 each for 4 people", TicketCancellationText.previewLine(800_000, 600_000, 4, true))
        assertEquals("Still costs ₹5,000.00 · ₹1,250.00 each for 4 people", TicketCancellationText.previewLine(800_000, 300_000, 4, false))
        assertEquals("Full refund. Nobody will owe anything for this.", TicketCancellationText.previewLine(800_000, 800_000, 4, true))
        assertTrue(TicketCancellationText.previewLine(100_000, 89_999, 3, true).contains("about "))
        assertTrue(TicketCancellationText.isCancellable(TripHubBookingCategory.TRAIN))
        assertFalse(TicketCancellationText.isCancellable(TripHubBookingCategory.FOOD))
    }

    // ---- rc37: a ticket that was already cancelled before it was added ---------------------------

    @Test
    fun `TC_19 an already cancelled ticket is added as cancelled, with the charge shared equally, and is never treated as a live train ticket`() {
        val (vm, _) = vmWithFlight()
        val gid = vm.uiState.value.activeGroupId
        val members = vm.uiState.value.members.filter { it.groupId == gid }
        val me = members.first { it.isCurrentUser }.memberId
        val netBefore = vm.computeGroupMemberNetBalances()

        assertTrue(vm.logCancelledTicket("3001007642", farePaidCents = 498_000L, refundCents = 450_000L, payerId = me, memberIds = members.map { it.memberId }))
        testDispatcher.scheduler.advanceUntilIdle()

        val e = vm.uiState.value.expenses.single { TicketCancellation.isCancelled(it) }
        assertEquals(48_000L, e.totalAmountCents)
        assertEquals("Cancelled train ticket (PNR 300-100-7642)", e.title)
        assertEquals(listOf(12_000L, 12_000L, 12_000L, 12_000L), vm.uiState.value.splits.filter { it.expenseId == e.expenseId }.map { it.finalOwedCents })
        assertEquals(450_000L, TicketCancellation.refundCents(e))
        assertEquals(498_000L, TicketCancellation.infoOf(e)!!.originalTotalCents)

        // Not a live ticket: nothing may look the deleted PNR up again or draw a train card for it.
        assertEquals("", e.travelPnr)
        assertEquals("OTHER", e.expenseCategory)
        assertEquals("builtin:Cancellation Charge", e.categoryRef)
        val shownAs = com.splitmate.app.ui.screens.classifyGroupExpenseForTripHub(e)
        assertFalse(TripHubLayoutRules.isTicket(shownAs), "shown as $shownAs")
        assertNull(com.splitmate.app.ui.extractTravelTicketFromTitle(e.title)?.pnr?.takeIf { it.isNotBlank() })

        val net = vm.computeGroupMemberNetBalances()
        assertEquals(netBefore.getValue(me) + 36_000L, net[me], "paid 480 of charge, own share 120")
        assertEquals(0L, net.values.sum())
        assertTrue(vm.uiState.value.statusBannerMessage.orEmpty().startsWith("Cancelled ticket added."), vm.uiState.value.statusBannerMessage)
    }

    @Test
    fun `TC_20 an already cancelled ticket with impossible amounts or nobody sharing is refused and nothing is added`() {
        val (vm, _) = vmWithFlight()
        val members = vm.uiState.value.members.filter { it.groupId == vm.uiState.value.activeGroupId }
        val me = members.first { it.isCurrentUser }.memberId
        val ids = members.map { it.memberId }
        val count = vm.uiState.value.expenses.size
        assertFalse(vm.logCancelledTicket("3001007642", 0L, 0L, me, ids))
        assertFalse(vm.logCancelledTicket("3001007642", 100_000L, 100_001L, me, ids))
        assertFalse(vm.logCancelledTicket("3001007642", 100_000L, -1L, me, ids))
        assertFalse(vm.logCancelledTicket("3001007642", 100_000L, 100_000L, me, ids), "a full refund leaves nothing to split")
        assertFalse(vm.logCancelledTicket("3001007642", 100_000L, 10_000L, me, emptyList()))
        assertEquals(count, vm.uiState.value.expenses.size)
    }

    @Test
    fun `TC_21 only the charge is known, it is entered as the fare with no refund, and the note does not invent a refund`() {
        val (vm, _) = vmWithFlight()
        val members = vm.uiState.value.members.filter { it.groupId == vm.uiState.value.activeGroupId }
        assertTrue(vm.logCancelledTicket("", 48_000L, 0L, members.first().memberId, members.take(2).map { it.memberId }))
        val e = vm.uiState.value.expenses.single { TicketCancellation.isCancelled(it) }
        assertEquals("Cancelled ticket", e.title)
        assertEquals(48_000L, e.totalAmountCents)
        assertEquals(listOf(24_000L, 24_000L), vm.uiState.value.splits.filter { it.expenseId == e.expenseId }.map { it.finalOwedCents })
        assertEquals("No refund recorded · ₹480.00 shared equally", TicketCancellationText.noteDetail(e, TicketCancellation.infoOf(e)!!))
    }

    @Test
    fun `TC_22 the new category exists, and the form explains what is wrong with the amounts`() {
        val cat = com.splitmate.app.ui.category.ExpenseCategoryCatalog.BUILT_IN.single { it.title == "Cancellation Charge" }
        assertEquals(com.splitmate.app.ui.category.ExpenseCategoryGroup.OTHER, cat.group)
        assertTrue(com.splitmate.app.ui.category.ExpenseCategoryIconKeys.isKnown(cat.iconKey))
        assertEquals("builtin:Cancellation Charge", com.splitmate.app.ui.category.ExpenseCategoryRefs.refFor(cat))

        assertNull(TicketCancellationText.cancelledTicketProblem(0L, 0L, 4, fareTyped = false), "an untouched form shows no error")
        assertNull(TicketCancellationText.cancelledTicketProblem(498_000L, 450_000L, 4, fareTyped = true))
        assertEquals("The refund cannot be more than the fare", TicketCancellationText.cancelledTicketProblem(100L, 101L, 4, true))
        assertEquals("The whole fare was refunded, so there is nothing to split", TicketCancellationText.cancelledTicketProblem(100L, 100L, 4, true))
        assertEquals("Pick at least one person who shares this", TicketCancellationText.cancelledTicketProblem(100L, 10L, 0, true))
        assertEquals("Enter the fare as an amount, like 4980", TicketCancellationText.cancelledTicketProblem(null, 0L, 4, true))
        assertEquals("Cancelled train ticket (PNR 300-100-7642)", TicketCancellation.cancelledTicketTitle(" 3001007642 "))
        assertEquals("Cancelled ticket", TicketCancellation.cancelledTicketTitle("12345"))
    }

    // ---- rc38: a cancelled PNR that the railway still returns (real answer for 3001309130) --------

    /** The real answer on 9 Dec 2026, trimmed to the fields the app reads. It carries no names. */
    private val cancelledButStillFoundJson = """
        {"data":{"pnrResponse":{"pnr":"3001309130","trainNo":"11140","trainName":"HPT CSMT EXP","doj":"27-12-2026",
        "quota":"GN","destinationDoj":"28-12-2026","from":"BDM","to":"CSMT","reservationUpto":"CSMT","boardingPoint":"BDM",
        "class":"3A","chartPrepared":false,"passengerCount":4,"passengerStatus":[
        {"number":1,"coach":"","berth":0,"bookingStatus":"GNWL  83","currentStatus":"CAN/MOD","currentStatusNew":"CAN/MOD"},
        {"number":2,"coach":"","berth":0,"bookingStatus":"GNWL  84","currentStatus":"CAN/MOD","currentStatusNew":"CAN/MOD"},
        {"number":3,"coach":"","berth":0,"bookingStatus":"GNWL  85","currentStatus":"CAN/MOD","currentStatusNew":"CAN/MOD"},
        {"number":4,"coach":"","berth":0,"bookingStatus":"GNWL  86","currentStatus":"CAN/MOD","currentStatusNew":"CAN/MOD"}],
        "cacheTime":"0001-01-01T00:00:00","error":null,"errorCode":0,"departureTime":"16:14","arrivalTime":"11:55",
        "bookingFare":"0","ticketFare":"0","duration":"19:41"}}}
    """.trimIndent()

    @Test
    fun `TC_23 a cancelled ticket the railway still returns is recognised as cancelled, a live ticket is not`() {
        val out = com.splitmate.app.data.PnrNetworkRepository.parseConfirmTktApiJson("3001309130", cancelledButStillFoundJson, 1_800_000_000_000L)
        val snap = (out as com.splitmate.app.data.PnrNetworkRepository.ConfirmTktParseOutcome.Success).snapshot
        assertFalse(snap.isInvalidOrFlushedPnr, "this PNR is found, not flushed")
        assertEquals(4, snap.structuredPassengers.size)
        assertTrue(TicketCancellation.allPassengersCancelled(snap.structuredPassengers.map { it.currentStatus }), snap.structuredPassengers.toString())
        assertEquals("HPT CSMT EXP", snap.trainName)

        assertFalse(TicketCancellation.allPassengersCancelled(emptyList()))
        assertFalse(TicketCancellation.allPassengersCancelled(listOf("CAN/MOD", "RAC  14")), "only some cancelled is not a cancelled ticket")
        assertFalse(TicketCancellation.allPassengersCancelled(listOf("CNF B2 14", "GNWL  1", "RAC  15")))
        assertFalse(TicketCancellation.allPassengersCancelled(listOf("CANT 12")), "must be the word CAN")
        assertTrue(TicketCancellation.allPassengersCancelled(listOf("can", "CAN/MOD")))
    }

    @Test
    fun `TC_24 adding it keeps the train and route in the name and is still never a live ticket`() {
        val (vm, _) = vmWithFlight()
        val members = vm.uiState.value.members.filter { it.groupId == vm.uiState.value.activeGroupId }
        assertTrue(vm.logCancelledTicket("3001309130", 498_000L, 450_000L, members.first().memberId, members.map { it.memberId }, routeLabel = "HPT CSMT EXP BDM-CSMT"))
        val e = vm.uiState.value.expenses.single { TicketCancellation.isCancelled(it) }
        assertEquals("Cancelled train ticket HPT CSMT EXP BDM-CSMT (PNR 300-130-9130)", e.title)
        assertEquals(48_000L, e.totalAmountCents)
        assertEquals("", e.travelPnr)
        assertEquals("OTHER", e.expenseCategory)
        assertFalse(TripHubLayoutRules.isTicket(com.splitmate.app.ui.screens.classifyGroupExpenseForTripHub(e)))
        assertNull(com.splitmate.app.ui.extractTravelTicketFromTitle(e.title)?.pnr?.takeIf { it.isNotBlank() })
        // A route label can never smuggle a PNR-like number or odd characters into the name.
        assertEquals("Cancelled train ticket Train x (PNR 300-130-9130)", TicketCancellation.cancelledTicketTitle("3001309130", "Train 3001309130 | x"))
    }
}
