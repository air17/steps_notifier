package steps.notifer.app

import androidx.datastore.preferences.core.mutablePreferencesOf
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.*

class DayJournalTest {
    private val day = StepDay(LocalDate.parse("2026-03-08"), ZoneId.of("America/New_York"))
    private val next = day.copy(date = day.date.plusDays(1))
    private val prefs = mutablePreferencesOf()

    @Test fun manualFirstRolloverAndRacingWorkerUseDistinctOffsets() {
        prefs.install(day, -10, manual = false)
        prefs.install(day, -20, manual = true)
        val past = prefs.previousDayToRead(next)!!
        prefs.finishDay(past, 1000)
        prefs.install(next, 33, manual = true)
        prefs.install(next, -500, manual = false)
        prefs.finishDay(past, 2000) // a duplicate worker with a newer HC snapshot
        assertEquals(listOf(DaySteps(day.date, 980)), prefs.history())
        assertEquals(33L, prefs.correction(next))
        assertNull(prefs.previousDayToRead(next))
    }

    @Test fun missingPastReadingCanBeRetriedAfterInstallingManualCorrection() {
        prefs.install(day, -60, manual = true)
        prefs.install(next, -800, manual = true)
        assertTrue(prefs.history().isEmpty())
        prefs.finishDay(prefs.previousDayToRead(next)!!, 900)
        assertEquals(840L, prefs.history().single().steps)
    }

    @Test fun expiredCorrectionIsNotUsedOnMissedDayOrInOtherZone() {
        prefs.install(day, -100, manual = true)
        val later = next.copy(date = next.date.plusDays(1))
        assertNull(prefs.correction(day.copy(zone = ZoneId.of("UTC"))))
        assertNull(prefs.correction(next))
        prefs.finishDay(prefs.previousDayToRead(later)!!, 410)
        prefs.finishDay(prefs.previousDayToRead(next)!!, 200)
        assertEquals(listOf(DaySteps(next.date, 410), DaySteps(day.date, 100)), prefs.history())
    }

    @Test fun legacyOffsetHasNoKnownDayAndRetryMustNotGuess() {
        prefs[PrefsKeys.STEPS_CORRECTION] = -500
        assertNull(prefs.correction(day))
        assertNull(prefs.previousDayToRead(day))
        prefs.install(day, 0, manual = true)
        assertNull(prefs.previousDayToRead(day))
        assertEquals(day, prefs.previousDayToRead(next))
    }

    @Test fun travelReadsYesterdaysOriginalWindowAndOffset() {
        prefs.install(day, -45, manual = true)
        val target = next.copy(zone = ZoneId.of("Europe/Paris"))
        val past = prefs.previousDayToRead(target)!!
        assertEquals(day, past)
        assertEquals(23L, Duration.between(past.start, past.end).toHours())
        prefs.finishDay(past, 80)
        assertEquals(35L, prefs.history().single().steps)
    }

    @Test fun delayedCloseUsesLastGoalOfCompletedDayNotTodaysGoal() {
        prefs.saveThreshold(day.date.minusDays(2), 80)
        prefs.saveThreshold(day.date, 95)
        prefs.saveThreshold(day.date, 100)
        prefs.saveThreshold(next.date, 200)
        prefs.install(day, -20, manual = true)
        prefs.finishDay(day, 120)
        val row = prefs.history().single()
        assertEquals(100, row.goal)
        assertEquals(true, row.goalMet)
        prefs.saveThreshold(next.date, 50)
        assertEquals(row, prefs.history().single())
    }

    @Test fun mondaySaveAfterRollbackSupersedesTuesdayWithoutRewritingClosedDays() {
        val monday = next
        val tuesday = day.copy(date = monday.date.plusDays(1))
        prefs.saveThreshold(monday.date, 9500)
        prefs.finishDay(monday, 9000)
        prefs.saveThreshold(tuesday.date, 10000)
        prefs.saveThreshold(monday.date, 8000)
        prefs.finishDay(tuesday, 9000)
        assertEquals(listOf(DaySteps(tuesday.date, 9000, 8000), DaySteps(monday.date, 9000, 9500)),
            prefs.history())
    }

    @Test fun unchangedGoalCarriesAcrossDaysAndUsesCorrectedTotal() {
        prefs.saveThreshold(day.date.minusDays(2), 100)
        prefs.install(day, -1, manual = true)
        prefs.finishDay(day, 100)
        prefs.finishDay(next, 101)
        assertEquals(listOf(true, false), prefs.history().map { it.goalMet })
    }

    @Test fun legacyTotalDoesNotAcquireAHistoricalGoal() {
        prefs[androidx.datastore.preferences.core.longPreferencesKey("journal.total.${day.date.toEpochDay()}")] = 110
        prefs.saveThreshold(next.date, 100)
        prefs.finishDay(day, 999)
        val row = prefs.history().single()
        assertNull(row.goal)
        assertNull(row.goalMet)
    }

    @Test fun noLiveRunningTotalIsSampledAtLunch() {
        assertTrue(canSampleBaseline(LocalTime.of(3, 30)))
        assertFalse(canSampleBaseline(LocalTime.NOON))
        assertFalse(canSampleBaseline(LocalTime.of(23, 59)))
    }
}
