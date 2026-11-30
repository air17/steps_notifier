package steps.notifer.app

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class ReminderDiagnosticsTest {
    @get:Rule val folder = TemporaryFolder()
    private val file get() = File(folder.root, "reminders.tsv")
    private val now = 1_800_000_000_000L

    @Test fun reopenedFileKeepsOnlyTheLastSevenDaysEvenWithoutAnotherAppend() {
        val journal = ReminderJournal(file)
        journal.append(now - ReminderJournal.WINDOW - 1, "expired", "")
        journal.append(now - ReminderJournal.WINDOW, "boundary", "")
        journal.append(now, "now", "")
        assertEquals(listOf("now", "boundary"), ReminderJournal(file).recent(now).map { it.kind })
        assertTrue(ReminderJournal(file).recent(now + ReminderJournal.WINDOW + 1).isEmpty())
        assertEquals(0L, file.length())
    }

    @Test fun countAndEncodedByteLimitsKeepNewestAndSanitizeMultilineInput() {
        val journal = ReminderJournal(file)
        repeat(300) { journal.append(now, "event", "$it") }
        assertEquals(ReminderJournal.MAX_EVENTS, journal.recent(now).size)
        repeat(150) { journal.append(now, "event", "$it\n\t" + "界".repeat(300)) }
        val events = journal.recent(now)
        assertTrue(events.size in 1 until ReminderJournal.MAX_EVENTS)
        assertTrue(file.length() <= ReminderJournal.MAX_BYTES)
        assertTrue(events.first().detail.startsWith("149"))
        assertFalse(events.any { '\n' in it.detail || '\t' in it.detail })
    }

    @Test fun garbageFutureDatesAndOversizeFileDoNotPreventNewEvents() {
        val journal = ReminderJournal(file)
        file.writeText("not a row\n${now + 1}\tfuture\t\n$now\tkept\tmain\n")
        assertEquals(listOf("kept"), journal.recent(now).map { it.kind })
        file.writeText("x".repeat(ReminderJournal.MAX_BYTES + 1))
        journal.append(now, "due", "main")
        assertEquals("due", journal.recent(now).single().kind)
        assertTrue(file.length() <= ReminderJournal.MAX_BYTES)
    }

    @Test fun optionalWriteDoesNotBreakSchedulerButPreservesCancellation() = runBlocking {
        bestEffortReminderWrite { throw IOException("disk full") }
        val cancelled = CancellationException("stopped")
        assertSame(cancelled, assertFailsWith<CancellationException> {
            bestEffortReminderWrite { throw cancelled }
        })
    }

    @Test fun notificationOutcomesAreDistinctAndDoNotIncludeNotificationOrExceptionText() = runBlocking {
        val events = mutableListOf<Pair<String, String>>()
        val log: suspend (String, String) -> Unit = { kind, detail -> events.add(kind to detail) }
        NotificationHelper.recordNotificationAttempt(log) { null }
        NotificationHelper.recordNotificationAttempt(log) { "channel_disabled" }
        NotificationHelper.recordNotificationAttempt(log) { throw SecurityException("private text") }
        assertFailsWith<IllegalStateException> {
            NotificationHelper.recordNotificationAttempt(log) { error("private text") }
        }
        assertFailsWith<CancellationException> {
            NotificationHelper.recordNotificationAttempt(log) { throw CancellationException() }
        }
        assertEquals(listOf("notification_posted" to "", "notification_blocked" to "channel_disabled",
            "notification_blocked" to "security", "notification_failed" to "IllegalStateException"), events)
    }

    @Test fun reportKeepsSectionsInOrderWhenSourcesFail() = runBlocking {
        val report = buildReminderReport({ "queue snapshot" }, { error("journal") }, { error("HC") })
        assertTrue(report.indexOf("queue snapshot") in 0 until report.indexOf("Event history"))
        assertTrue(report.substringAfter("Event history").substringBefore("Health Connect Step Debug").contains("unavailable"))
        assertTrue(report.substringAfter("Health Connect Step Debug").contains("unavailable"))
        assertTrue(buildReminderReport({ error("snapshot") }, { "retained event" }, { "old data" })
            .endsWith("old data"))
        assertFailsWith<CancellationException> {
            buildReminderReport({ "ok" }, { throw CancellationException() }, { "not reached" })
        }
        Unit
    }
}
