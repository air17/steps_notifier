package steps.notifer.app

import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.time.*
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking

class ExactDailyPolicyTest {
    private val zone = ZoneId.of("America/New_York")
    @Test fun resolvesGapAndUsesFirstOccurrenceInOverlap() {
        fun due(date: String, time: String) = Instant.ofEpochMilli(ExactDailyPolicy.due(
            LocalDate.parse(date), LocalTime.parse(time), zone))
        assertEquals(Instant.parse("2026-03-08T07:30:00Z"), due("2026-03-08", "02:30"))
        assertEquals(Instant.parse("2026-11-01T05:30:00Z"), due("2026-11-01", "01:30"))
    }

    @Test fun clockRollbackRestoresAnUnhandledFutureTargetButDoesNotReopenToday() {
        val now = ZonedDateTime.parse("2026-03-08T17:59Z")
        val today = now.toLocalDate()
        val tomorrow = today.plusDays(1)
        val time = LocalTime.of(18, 0)
        assertEquals(today, ExactDailyPolicy.repairAfterClockChange(tomorrow, now, time, null))
        assertEquals(tomorrow, ExactDailyPolicy.repairAfterClockChange(tomorrow, now, time, today.toEpochDay()))
    }

    @Test fun workerRacingExactDeliverySeesCommittedDecisionBeforeStartingAnotherRead() = runBlocking {
        val gate = InitialDeliveryGate()
        val finishRead = CompletableDeferred<Unit>()
        var history = emptySet<String>()
        var reads = 0
        suspend fun deliver() = gate.run {
            if (!ExactDailyPolicy.closed(history, 123)) {
                reads++
                finishRead.await()
                history = ExactDailyPolicy.record(history, 123, "unknown")
            }
        }
        val exact = async(start = CoroutineStart.UNDISPATCHED) { deliver() }
        val worker = async(start = CoroutineStart.UNDISPATCHED) { deliver() }
        finishRead.complete(Unit)
        exact.await(); worker.await()
        assertEquals(1, reads)
    }

    @Test fun interruptedReservationIsReusedByBackupForExactlyOneInitialPost() = runBlocking {
        val now = ZonedDateTime.parse("2026-03-08T18:00Z")
        val day = now.toLocalDate()
        for (deficit in listOf(true, false)) {
            val prefs = mutablePreferencesOf()
            val posts = mutableListOf<String>()
            val requests = mutableListOf<Pair<String, Long>>()
            suspend fun dispatch(source: String, time: ZonedDateTime) {
                if (WorkScheduler.initialClosed(prefs, day)) return
                WorkScheduler.handoffAndPost(day, source, deficit, time, initial = true,
                    edit = { update -> prefs.apply { update(this) } },
                    enqueue = { key, due ->
                        requests.add(key to due)
                        if (source == "exact") throw kotlinx.coroutines.CancellationException("timeout")
                    }, post = { initial ->
                        assertTrue(initial)
                        assertTrue(WorkScheduler.initialClosed(prefs, day))
                        posts.add(source)
                    })
            }
            assertFailsWith<kotlinx.coroutines.CancellationException> { dispatch("exact", now) }
            assertFalse(WorkScheduler.initialClosed(prefs, day))
            assertTrue(WorkScheduler.initialPending(prefs, day))
            dispatch("backup", now.plusMinutes(2))
            dispatch("duplicate", now.plusMinutes(3))
            val reservation = "exact" to now.plusMinutes(30).toInstant().toEpochMilli()
            assertEquals(listOf(reservation, reservation), requests)
            assertEquals(listOf("backup"), posts)
            assertFalse(WorkScheduler.initialPending(prefs, day))
        }
    }

    @Test fun cancellationAtCompletedHandoffStillPostsOnceInOrder() = runBlocking {
        val now = ZonedDateTime.parse("2026-03-08T18:00Z")
        val day = now.toLocalDate()
        val prefs = mutablePreferencesOf()
        val events = mutableListOf<String>()
        val receiver = launch {
            WorkScheduler.handoffAndPost(day, "exact", true, now, initial = true,
                edit = { update ->
                    currentCoroutineContext().ensureActive()
                    update(prefs)
                    events.add(if (WorkScheduler.initialClosed(prefs, day)) "closed" else "reserved")
                    prefs
                }, enqueue = { _, _ ->
                    events.add("enqueued")
                    currentCoroutineContext().cancel()
                }, post = {
                    currentCoroutineContext().ensureActive()
                    events.add("posted")
                })
        }
        receiver.join()
        assertTrue(receiver.isCancelled)
        assertEquals(listOf("reserved", "enqueued", "closed", "posted"), events)
    }

    @Test fun delayedBackupDoesNotRepostWhenRetryRecoveredInitialFirst() = runBlocking {
        val now = ZonedDateTime.parse("2026-03-08T18:00Z")
        val day = now.toLocalDate()
        val prefs = mutablePreferencesOf()
        val posts = mutableListOf<Boolean>()
        suspend fun deliver(initial: Boolean) {
            if (initial && WorkScheduler.initialClosed(prefs, day)) return
            WorkScheduler.handoffAndPost(day, if (initial) "exact" else "retry", true,
                if (initial) now else now.plusMinutes(30), initial,
                edit = { update -> update(prefs); prefs },
                enqueue = { key, _ ->
                    if (key == "exact") throw kotlinx.coroutines.CancellationException("lost enqueue result")
                }, post = { posts.add(it) })
        }
        assertFailsWith<kotlinx.coroutines.CancellationException> { deliver(true) }
        deliver(false)
        deliver(true)
        assertEquals(listOf(true), posts)
    }

    @Test fun everyDispositionClosesOnlyItsInitialDay() {
        for (outcome in listOf("met", "below", "unknown", "skip")) {
            val history = ExactDailyPolicy.record(emptySet(), 123L, outcome)
            assertTrue(ExactDailyPolicy.closed(history, 123L))
            assertFalse(ExactDailyPolicy.closed(history, 124L))
            assertTrue(ExactDailyPolicy.closed(ExactDailyPolicy.record(history, 124L, "below"), 123L))
        }
    }
}
