package steps.notifer.app

import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

/** Calendar days identify checks; elapsed time determines a WorkManager delay. */
internal object StepSchedule {
    fun nextDay(now: ZonedDateTime, time: LocalTime): LocalDate {
        val today = now.toLocalDate()
        return if (today.atTime(time).atZone(now.zone).isAfter(now)) today else today.plusDays(1)
    }

    // A goal can only arm today or tomorrow. Do not strand it weeks ahead after a clock reset.
    fun repairDay(planned: LocalDate, today: LocalDate, skipped: Long? = null): LocalDate = when {
        skipped == today.toEpochDay() || planned == today.plusDays(1) -> today.plusDays(1)
        else -> today
    }

    fun retryDue(now: ZonedDateTime, existing: Long?): Long =
        existing ?: now.plus(retryDelay(now)).toInstant().toEpochMilli()

    // Give OS batching a grace period. WorkInfo.generation increments on updateWork, so
    // even a missing JobScheduler dispatch gets at most one nudge, not one per launch.
    fun staleDelay(now: Long, due: Long, eligible: Long, attempts: Int, generation: Int = 0): Boolean {
        if (attempts != 0 || generation != 0 || due > now) return false
        val cutoff = now - Duration.ofHours(1).toMillis()
        return eligible > now + Duration.ofMinutes(1).toMillis() || (due <= cutoff && eligible <= cutoff)
    }

    fun delay(now: ZonedDateTime, day: LocalDate, time: LocalTime): Duration =
        maxOf(Duration.ZERO, Duration.between(now, day.atTime(time).atZone(now.zone)))

    fun retryDelay(now: ZonedDateTime): Duration = minOf(Duration.ofMinutes(30),
        Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay(now.zone)))

    enum class Timing { EARLY, DUE, EXPIRED }

    fun timing(day: LocalDate, now: ZonedDateTime, time: LocalTime): Timing = when {
        day < now.toLocalDate() -> Timing.EXPIRED
        day > now.toLocalDate() || !delay(now, day, time).isZero -> Timing.EARLY
        else -> Timing.DUE
    }

    fun accepts(session: String, current: String?, day: LocalDate, skipped: Long?): Boolean =
        session == current && day.toEpochDay() != skipped

    fun reportExpired(day: LocalDate, now: ZonedDateTime, time: LocalTime): Boolean =
        now.toLocalDate() == day.plusDays(1) && now.toLocalTime() < time
}
