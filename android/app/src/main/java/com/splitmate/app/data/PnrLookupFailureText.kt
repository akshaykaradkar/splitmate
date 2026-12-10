package com.splitmate.app.data

import com.splitmate.app.ui.PnrLookupFailure
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * rc39: plain-language reasons for a train PNR lookup that returned no live ticket.
 * Pure text; no Android, no network.
 */
object PnrLookupFailureText {

    private val IST: ZoneId = ZoneId.of("Asia/Kolkata")
    private val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)

    private const val MANUAL_HINT = "or enter the ticket details below"

    /**
     * The railway's nightly maintenance hour (23:30 to 00:30 IST) as clock times in [zone], e.g.
     * "11:30 PM" to "12:30 AM" in India, "6:00 PM" to "7:00 PM" in London in winter.
     */
    fun maintenanceWindowIn(zone: ZoneId, nowMs: Long): Pair<String, String> {
        val istDay = Instant.ofEpochMilli(nowMs).atZone(IST).toLocalDate()
        val start = istDay.atTime(LocalTime.of(23, 30)).atZone(IST).withZoneSameInstant(zone)
        val end = istDay.plusDays(1).atTime(LocalTime.of(0, 30)).atZone(IST).withZoneSameInstant(zone)
        return CLOCK.format(start).uppercase(Locale.ENGLISH) to CLOCK.format(end).uppercase(Locale.ENGLISH)
    }

    private fun waitText(seconds: Int): String = when {
        seconds <= 1 -> "a moment"
        seconds < 90 -> "$seconds seconds"
        else -> "${(seconds + 59) / 60} minutes"
    }

    /** The message for the PNR screen. [waitSeconds] is used by the two "wait" reasons. */
    fun message(
        failure: PnrLookupFailure,
        waitSeconds: Int = 0,
        zone: ZoneId = ZoneId.systemDefault(),
        nowMs: Long = System.currentTimeMillis()
    ): String = when (failure) {
        PnrLookupFailure.NO_INTERNET ->
            "No internet connection. Connect and tap Refresh, $MANUAL_HINT."
        PnrLookupFailure.MAINTENANCE_HOUR -> {
            val (from, to) = maintenanceWindowIn(zone, nowMs)
            "The railway's PNR service is down for maintenance every night from $from to $to. " +
                "Try again after $to, $MANUAL_HINT."
        }
        PnrLookupFailure.TOO_MANY_LOOKUPS ->
            "Too many PNR lookups in a short time. Try again in ${waitText(waitSeconds)}, $MANUAL_HINT."
        PnrLookupFailure.RETRY_WAIT ->
            "The last lookup of this PNR failed. Try again in ${waitText(waitSeconds)}, $MANUAL_HINT."
        PnrLookupFailure.SOURCE_UNREACHABLE ->
            "The PNR service didn't answer. Try again in a few minutes, paste your IRCTC SMS, import the ticket PDF, $MANUAL_HINT."
        PnrLookupFailure.NONE ->
            "Couldn't check this PNR right now. Paste your IRCTC SMS, import the ticket PDF, $MANUAL_HINT."
    }
}
