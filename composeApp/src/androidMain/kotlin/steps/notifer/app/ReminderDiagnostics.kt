package steps.notifer.app

import android.content.Context
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// Single-process app. Never acquire scheduler locks from a journal operation.
private val journalLock = Mutex()
private val Context.reminderJournal get() = ReminderJournal(File(noBackupFilesDir, "reminder-events.tsv"))

/** Use short operational labels/dates only. Never pass health values, IDs, notification text or exception messages. */
suspend fun Context.logReminderEvent(kind: String, detail: String = "") {
    bestEffortReminderWrite {
        withContext(Dispatchers.IO) {
            journalLock.withLock { reminderJournal.append(System.currentTimeMillis(), kind, detail) }
        }
    }
}

internal suspend fun bestEffortReminderWrite(write: suspend () -> Unit) {
    try {
        write()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // A full disk or unreadable journal must not change a reminder/schedule outcome.
    }
}

internal suspend fun Context.recentReminderEvents() = withContext(Dispatchers.IO) {
    journalLock.withLock { reminderJournal.recent(System.currentTimeMillis()) }
}
