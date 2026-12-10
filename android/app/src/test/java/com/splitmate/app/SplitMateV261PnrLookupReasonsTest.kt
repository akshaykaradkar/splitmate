package com.splitmate.app

import com.splitmate.app.data.PnrLookupFailureText
import com.splitmate.app.data.PnrNetworkRepository
import com.splitmate.app.ui.PnrLookupFailure
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.ZoneId
import java.time.ZonedDateTime

@DisplayName("rc39: PNR lookups say why they failed, and are tried during the maintenance hour")
class SplitMateV261PnrLookupReasonsTest {

    private val ist = ZoneId.of("Asia/Kolkata")
    private fun istMs(hour: Int, minute: Int, day: Int = 10) =
        ZonedDateTime.of(2026, 12, day, hour, minute, 0, 0, ist).toInstant().toEpochMilli()

    private var nowMs = 0L
    private val calls = mutableListOf<String>()

    /** A live (not cancelled, not all-confirmed) ticket; the shape of a real answer, with no names. */
    private val liveTicketJson = """
        {"data":{"pnrResponse":{"pnr":"3001007642","trainNo":"11139","trainName":"CSMT HPT EXP","doj":"23-12-2026",
        "quota":"GN","destinationDoj":"24-12-2026","from":"CSMT","to":"MRB","reservationUpto":"MRB","boardingPoint":"CSMT",
        "class":"3A","chartPrepared":false,"passengerCount":2,"passengerStatus":[
        {"number":1,"coach":"","berth":14,"bookingStatus":"GNWL  9","currentStatus":"RAC  14"},
        {"number":2,"coach":"","berth":1,"bookingStatus":"GNWL  12","currentStatus":"GNWL  1"}],
        "cacheTime":"0001-01-01T00:00:00","error":null,"errorCode":0,"departureTime":"21:20","arrivalTime":"11:55",
        "bookingFare":"4980","ticketFare":"4980","duration":"14:35"}}}
    """.trimIndent()

    private val sourceErrorJson = """{"data":{"pnrResponse":{"error":"Unable to fetch PNR right now","errorCode":0}}}"""

    private fun answerWith(body: (String) -> PnrNetworkRepository.PnrHttpResponse) {
        PnrNetworkRepository.httpTransportOverride = PnrNetworkRepository.PnrHttpTransport { req ->
            calls += req.url
            body(req.url)
        }
    }

    private fun sourceAnswers(json: String) = answerWith { url ->
        if (url.contains("confirmtkt")) PnrNetworkRepository.PnrHttpResponse(200, json) else PnrNetworkRepository.PnrHttpResponse(503, "")
    }

    private fun nothingAnswers() = answerWith { throw IOException("no answer") }

    private fun lookup(pnr: String = "3001007642", force: Boolean = false) = runBlocking {
        PnrNetworkRepository.fetchLivePnrStatus(pnr = pnr, forceManualRefresh = force, context = null)
    }

    @BeforeEach
    fun setUp() {
        PnrNetworkRepository.clearAllCaches(null)
        PnrNetworkRepository.bypassCrisNightBlackoutForTest = false
        PnrNetworkRepository.clockMsProvider = { nowMs }
        calls.clear()
    }

    @AfterEach
    fun tearDown() {
        PnrNetworkRepository.httpTransportOverride = null
        PnrNetworkRepository.clockMsProvider = { System.currentTimeMillis() }
        PnrNetworkRepository.clearAllCaches(null)
    }

    @Test
    fun `LR_01 during the maintenance hour the lookup is tried, and a ticket that comes back is shown`() {
        nowMs = istMs(23, 45)
        assertTrue(PnrNetworkRepository.isWithinCrisNightlyMaintenance(nowMs))
        sourceAnswers(liveTicketJson)
        val snap = lookup()
        assertEquals(1, calls.size, "the lookup must be tried")
        assertTrue(snap.isLiveVerified)
        assertEquals("11139", snap.trainNo)
        assertEquals(PnrLookupFailure.NONE, snap.lookupFailure)
    }

    @Test
    fun `LR_02 a lookup that fails during the maintenance hour says so, with the times and when to retry`() {
        nowMs = istMs(0, 10, day = 11)
        nothingAnswers()
        val snap = lookup()
        assertTrue(calls.isNotEmpty())
        assertFalse(snap.isLiveVerified)
        assertEquals(PnrLookupFailure.MAINTENANCE_HOUR, snap.lookupFailure)
        assertEquals(
            "The railway's PNR service is down for maintenance every night from 11:30 PM to 12:30 AM. " +
                "Try again after 12:30 AM, or enter the ticket details below.",
            PnrLookupFailureText.message(snap.lookupFailure, snap.cooldownRemainingSeconds, zone = ist, nowMs = nowMs)
        )
    }

    @Test
    fun `LR_03 an error from the source during the maintenance hour is not remembered as a PNR that does not exist`() {
        nowMs = istMs(23, 50)
        sourceAnswers(sourceErrorJson)
        val during = lookup()
        assertFalse(during.isInvalidOrFlushedPnr, "must not be reported as a removed PNR")
        assertEquals(PnrLookupFailure.MAINTENANCE_HOUR, during.lookupFailure)

        // After the hour the same PNR is looked up again and found (no 30-minute "invalid" memory).
        nowMs = istMs(0, 40, day = 11)
        calls.clear()
        sourceAnswers(liveTicketJson)
        val after = lookup()
        assertTrue(calls.isNotEmpty(), "must be asked again after the hour")
        assertTrue(after.isLiveVerified)

        // Outside the hour the same error IS a removed PNR (unchanged behaviour).
        PnrNetworkRepository.clearAllCaches(null)
        nowMs = istMs(15, 0)
        sourceAnswers(sourceErrorJson)
        assertTrue(lookup("3001309130").isInvalidOrFlushedPnr)
    }

    @Test
    fun `LR_04 outside the maintenance hour a failed lookup says the service did not answer, then asks to wait`() {
        nowMs = istMs(15, 0)
        nothingAnswers()
        val first = lookup()
        assertEquals(PnrLookupFailure.SOURCE_UNREACHABLE, first.lookupFailure)
        assertTrue(PnrLookupFailureText.message(first.lookupFailure).startsWith("The PNR service didn't answer."))

        calls.clear()
        nowMs += 2_000L
        val second = lookup()
        assertTrue(calls.isEmpty(), "no new attempt while waiting")
        assertEquals(PnrLookupFailure.RETRY_WAIT, second.lookupFailure)
        assertTrue(second.cooldownRemainingSeconds in 1..15, "wait was ${second.cooldownRemainingSeconds}")
        assertEquals(
            "The last lookup of this PNR failed. Try again in ${second.cooldownRemainingSeconds} seconds, or enter the ticket details below.",
            PnrLookupFailureText.message(second.lookupFailure, second.cooldownRemainingSeconds)
        )
    }

    @Test
    fun `LR_05 too many lookups in a minute is reported as that, with the wait`() {
        nowMs = istMs(15, 0)
        nothingAnswers()
        val reasons = listOf("1111111111", "2222222222", "3333333333", "4444444444").map { lookup(it) }
        assertEquals(List(3) { PnrLookupFailure.SOURCE_UNREACHABLE }, reasons.take(3).map { it.lookupFailure })
        val blocked = reasons.last()
        assertEquals(PnrLookupFailure.TOO_MANY_LOOKUPS, blocked.lookupFailure)
        assertTrue(blocked.cooldownRemainingSeconds in 1..60)
        assertTrue(PnrLookupFailureText.message(blocked.lookupFailure, blocked.cooldownRemainingSeconds).startsWith("Too many PNR lookups in a short time. Try again in "))
    }

    @Test
    fun `LR_06 a ticket already saved on the phone is shown without using the network during the maintenance hour, unless Refresh is tapped`() {
        nowMs = istMs(15, 0)
        sourceAnswers(liveTicketJson)
        assertTrue(lookup().isLiveVerified)

        nowMs = istMs(23, 45) // more than 6 hours later, so the saved copy is due for a refresh
        calls.clear()
        val shown = lookup(force = false)
        assertTrue(calls.isEmpty(), "must not use the network: $calls")
        assertEquals("11139", shown.trainNo)
        assertTrue(shown.sourceLabel.contains("maintenance hour"), shown.sourceLabel)

        val refreshed = lookup(force = true)
        assertEquals(1, calls.size, "Refresh must try")
        assertTrue(refreshed.isLiveVerified)
    }

    @Test
    fun `LR_07 the maintenance times are shown in the phone's own time zone, and every reason has its own message`() {
        val winter = istMs(12, 0)
        assertEquals("11:30 PM" to "12:30 AM", PnrLookupFailureText.maintenanceWindowIn(ist, winter))
        assertEquals("6:00 PM" to "7:00 PM", PnrLookupFailureText.maintenanceWindowIn(ZoneId.of("Europe/London"), winter))
        assertEquals("10:00 PM" to "11:00 PM", PnrLookupFailureText.maintenanceWindowIn(ZoneId.of("Asia/Dubai"), winter))

        assertEquals("No internet connection. Connect and tap Refresh, or enter the ticket details below.", PnrLookupFailureText.message(PnrLookupFailure.NO_INTERNET))
        assertTrue(PnrLookupFailureText.message(PnrLookupFailure.TOO_MANY_LOOKUPS, 400).contains("in 7 minutes"))
        assertTrue(PnrLookupFailureText.message(PnrLookupFailure.RETRY_WAIT, 1).contains("in a moment"))
        val all = PnrLookupFailure.values().map { PnrLookupFailureText.message(it, 30, ist, winter) }
        assertEquals(all.size, all.toSet().size, "each reason needs its own wording")
        assertTrue(all.none { it.contains("CRIS") || it.contains("rate-limited") }, "plain words only")
    }
}
