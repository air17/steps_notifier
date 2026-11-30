package steps.notifer.app

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException

/** Checks durable schedule intent only. No Health Connect read, notification, or alarm. */
class ReminderWatcher(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        WorkScheduler.repair(applicationContext, WorkScheduler.Trigger.WATCHER)
        Result.success()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        Result.retry()
    }
}
