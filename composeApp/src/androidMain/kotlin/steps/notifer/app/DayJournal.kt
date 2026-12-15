package steps.notifer.app

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

data class DaySteps(val date: LocalDate, val steps: Long, val goal: Int? = null) {
    val goalMet: Boolean? get() = goal?.let { steps >= it }
}

internal data class StepDay(val date: LocalDate, val zone: ZoneId) {
    val start get() = date.atStartOfDay(zone).toInstant()
    val end get() = date.plusDays(1).atStartOfDay(zone).toInstant()
}

internal fun ZonedDateTime.stepDay() = StepDay(toLocalDate(), zone)

// A late job cannot reconstruct a 03:30 Samsung running summary from its current count.
// Give WorkManager a small delivery window; otherwise leave legitimate activity untouched.
internal fun canSampleBaseline(time: LocalTime): Boolean =
    time >= LocalTime.of(3, 30) && time < LocalTime.of(3, 45)

private const val HISTORY = "journal.total."
private const val GOAL_FROM = "journal.goal_from."
private fun closedGoalKey(date: LocalDate) = intPreferencesKey("journal.closed_goal.${date.toEpochDay()}")

// The last save on a local date applies to that day and carries forward until changed.
private fun Preferences.goalOn(date: LocalDate): Int? = asMap().asSequence().mapNotNull { (key, value) ->
    if (!key.name.startsWith(GOAL_FROM) || value !is Int) return@mapNotNull null
    val from = key.name.removePrefix(GOAL_FROM).toLong()
    if (from <= date.toEpochDay()) from to value else null
}.maxByOrNull { it.first }?.second

internal fun MutablePreferences.saveThreshold(date: LocalDate, steps: Int) {
    // After a local date rollback, later saves from the old timeline no longer apply.
    // Closed days have their own snapshots, independent of these effective dates.
    asMap().keys.filter { key ->
        key.name.startsWith(GOAL_FROM) && key.name.removePrefix(GOAL_FROM).toLong() > date.toEpochDay()
    }.forEach { remove(it) }
    this[PrefsKeys.STEP_THRESHOLD] = steps
    this[intPreferencesKey(GOAL_FROM + date.toEpochDay())] = steps
}

private val firstKnownDay = longPreferencesKey("journal.first_known_day")
private fun offsetPrefix(date: LocalDate) = "journal.offset.${date.toEpochDay()}:"
private val StepDay.offsetKey get() = longPreferencesKey(offsetPrefix(date) + zone.id)
private fun historyKey(date: LocalDate) = longPreferencesKey(HISTORY + date.toEpochDay())

internal fun Preferences.correction(day: StepDay): Long? = this[day.offsetKey]

internal fun MutablePreferences.install(day: StepDay, offset: Long, manual: Boolean) {
    // v1.0.1 did not record a date, zone or source. The old offset might be weeks old.
    if (this[PrefsKeys.STEPS_CORRECTION] != null) {
        remove(PrefsKeys.STEPS_CORRECTION)
        this[firstKnownDay] = day.date.toEpochDay()
    }
    // An undated pre-upgrade setting is known from observation today, not retroactively.
    if (asMap().keys.none { it.name.startsWith(GOAL_FROM) }) {
        this[PrefsKeys.STEP_THRESHOLD]?.let { saveThreshold(day.date, it) }
    }
    if (manual || correction(day) == null) this[day.offsetKey] = offset
}

internal fun Preferences.previousDayToRead(today: StepDay): StepDay? {
    val date = today.date.minusDays(1)
    if (this[historyKey(date)] != null || this[PrefsKeys.STEPS_CORRECTION] != null ||
        date.toEpochDay() < (this[firstKnownDay] ?: Long.MIN_VALUE)) return null

    val local = StepDay(date, today.zone)
    if (correction(local) != null) return local
    // After travel prefer the original day's boundaries. Do not guess between several
    // foreign zones. On a missed day no correction was installed: the effective offset was 0.
    val prefix = offsetPrefix(date)
    val zones = asMap().keys.map { it.name }.filter { it.startsWith(prefix) }
    return when (zones.size) {
        0 -> local
        1 -> StepDay(date, ZoneId.of(zones.single().removePrefix(prefix)))
        else -> null
    }
}

internal fun MutablePreferences.finishDay(day: StepDay, raw: Long) {
    val key = historyKey(day.date)
    if (this[key] != null) return
    goalOn(day.date)?.let { this[closedGoalKey(day.date)] = it }
    val offset = correction(day) ?: 0L
    this[key] = if (offset > 0 && raw > Long.MAX_VALUE - offset) Long.MAX_VALUE
        else (raw + offset).coerceAtLeast(0L)
}

internal fun Preferences.history(): List<DaySteps> = asMap().mapNotNull { (key, value) ->
    if (!key.name.startsWith(HISTORY) || value !is Long) return@mapNotNull null
    val date = LocalDate.ofEpochDay(key.name.removePrefix(HISTORY).toLong())
    DaySteps(date, value, this[closedGoalKey(date)])
}.sortedByDescending { it.date }
