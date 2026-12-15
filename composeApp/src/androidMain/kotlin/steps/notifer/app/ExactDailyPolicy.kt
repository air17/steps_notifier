package steps.notifer.app

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

internal object ExactDailyPolicy {
    // atZone shifts through a spring gap and chooses the first offset in a fall overlap.
    fun due(date: LocalDate, time: LocalTime, zone: ZoneId): Long =
        date.atTime(time).atZone(zone).toInstant().toEpochMilli()

    /** Traveling west / setting the clock back can put today’s target in the future again.
     * Preserve an already-decided day, but don’t strand an unhandled check until tomorrow. */
    fun repairAfterClockChange(planned: LocalDate, now: java.time.ZonedDateTime, time: LocalTime,
                               closedDay: Long?): LocalDate {
        val today = now.toLocalDate()
        return if (closedDay != today.toEpochDay() && due(today, time, now.zone) > now.toInstant().toEpochMilli())
            today else StepSchedule.repairDay(planned, today, closedDay)
    }

    fun closed(history: Set<String>, day: Long) = history.any { it.startsWith("$day:") }

    // The set belongs to one generation and is cleared atomically on a goal edit.
    fun record(history: Set<String>, day: Long, outcome: String): Set<String> =
        (history.filterNot { it.startsWith("$day:") }.sortedBy { it.substringBefore(':').toLongOrNull() }
            .takeLast(31) + "$day:$outcome").toSet()
}
