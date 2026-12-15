package steps.notifer.app

import android.content.Context
import android.util.Log
import java.util.UUID
import kotlinx.coroutines.withTimeoutOrNull
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import java.time.LocalDate
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

abstract class StepCheckWorker(context: Context, params: WorkerParameters, private val isRetry: Boolean) :
    CoroutineWorker(context, params) {
    private val checkType get() = if (isRetry) "retry" else "main"

    final override suspend fun doWork(): Result = try {
        runCheck()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // DataStore or WorkManager commit failed. Never acknowledge a lost handoff.
        Log.e("StepCheck", "Could not complete schedule transition", e)
        applicationContext.logReminderEvent("worker_retry", "$checkType transition_error=${e.javaClass.simpleName}")
        Result.retry()
    }

    private suspend fun runCheck(): Result {
        val ctx = applicationContext
        val session = inputData.getString(WorkScheduler.KEY_SESSION)
        val epoch = inputData.getLong(WorkScheduler.KEY_DAY, Long.MIN_VALUE)
        ctx.logReminderEvent("worker_start", "$checkType attempt=$runAttemptCount")
        if (session == null || epoch == Long.MIN_VALUE) {
            // Work enqueued by a previous app version has no reliable calendar identity.
            ctx.logReminderEvent("worker_skip", "$checkType missing_schedule_identity")
            WorkScheduler.lock.withLock { WorkScheduler.repairMainLocked(ctx) }
            return Result.success()
        }
        val done = StepCheck(ctx, session, LocalDate.ofEpochDay(epoch), id, isRetry,
            inputData.getBoolean(WorkScheduler.KEY_DEFICIT, false), "wm_$checkType").run()
        return if (done) Result.success() else Result.retry()
    }
}

/** Single-process app: avoid parallel HC reads by the two initial dispatchers. This is
 * deliberately not WorkScheduler.lock: edits and Skip remain responsive during a read.
 * A contender must check persistent disposition *after* getting this gate. */
internal class InitialDeliveryGate {
    private val lock = Mutex()
    suspend fun <T> run(block: suspend () -> T): T = lock.withLock { block() }
}
private val initialDeliveryGate = InitialDeliveryGate()

internal class StepCheck(private val ctx: Context, private val session: String, private val day: LocalDate,
                         private val id: UUID, private val isRetry: Boolean, private val deficit: Boolean,
                         private val checkType: String, private val scheduled: Long? = null) {
    private suspend fun duplicateLocked(): Boolean {
        if (isRetry || !WorkScheduler.initialClosedLocked(ctx, day)) return false
        ctx.logReminderEvent("check_duplicate", "source=$checkType day=$day")
        return true
    }

    suspend fun run(): Boolean = if (isRetry) decide() else initialDeliveryGate.run { decide() }

    private suspend fun decide(): Boolean {
        val readZone = WorkScheduler.lock.withLock {
            if (duplicateLocked()) return true
            val goal = WorkScheduler.currentGoalLocked(ctx, session, day) ?: run {
                ctx.logReminderEvent("worker_skip", "$checkType day=$day stale_skipped_or_no_goal")
                return true
            }
            val now = ZonedDateTime.now()
            val due = ExactDailyPolicy.due(day, goal.time, now.zone)
            if (scheduled != null && scheduled != due) {
                WorkScheduler.repairMainLocked(ctx)
                return true
            }
            ctx.logReminderEvent("check_start", "source=$checkType scheduled=$due actual=${now.toInstant().toEpochMilli()}")
            when (StepSchedule.timing(day, now, goal.time)) {
                StepSchedule.Timing.EARLY -> {
                    ctx.logReminderEvent("worker_retry", "$checkType day=$day early")
                    return false
                }
                StepSchedule.Timing.EXPIRED -> {
                    if (!isRetry) WorkScheduler.repairMainLocked(ctx)
                    reportExpiry(day, goal, now)
                    return true
                }
                StepSchedule.Timing.DUE -> ctx.logReminderEvent("check_due", "$checkType day=$day")
            }
            if (!isRetry) WorkScheduler.armTomorrowLocked(ctx, session, day, goal)
            now.zone
        }

        val effective = try {
            withTimeoutOrNull(3_500L) {
                HealthConnectHelper.getTodaySteps(ctx) + ctx.stepsCorrectionFlow().first()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("StepCheck", "Step count unavailable; retaining daily schedule", e)
            ctx.logReminderEvent("step_read_error", "$checkType ${e.javaClass.simpleName}")
            null // Unknown, not zero and not evidence that the goal was missed.
        }
        WorkScheduler.lock.withLock {
            // The user could have edited or skipped the goal while HC was reading.
            if (duplicateLocked()) return true
            val goal = WorkScheduler.currentGoalLocked(ctx, session, day) ?: run {
                ctx.logReminderEvent("worker_skip", "$checkType day=$day stale_skipped_or_no_goal")
                return true
            }
            val now = ZonedDateTime.now()
            if (day != now.toLocalDate()) {
                reportExpiry(day, goal, now)
                return true
            }
            if (readZone != now.zone || StepSchedule.timing(day, now, goal.time) != StepSchedule.Timing.DUE ||
                (scheduled != null && scheduled != ExactDailyPolicy.due(day, goal.time, now.zone))) return false
            if (effective != null && effective >= goal.steps) {
                WorkScheduler.markMetLocked(ctx, session, day)
                ctx.logReminderEvent("goal_met", "$checkType day=$day")
                NotificationHelper.cancel(ctx)
                return true
            }
            WorkScheduler.deliverLocked(ctx, session, day, id, effective != null, now, initial = !isRetry) { initial ->
                if (effective == null) {
                    NotificationHelper.show(ctx, "Step Check Unavailable",
                        "Could not read steps. Open the app to check Health Connect and background read access.",
                        session = session, day = day)
                } else {
                    val left = (goal.steps.toLong() - effective.coerceAtLeast(0)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    val title = (if (initial) NotificationPhrases.initial else NotificationPhrases.retry).random()
                    NotificationHelper.show(ctx, title, NotificationPhrases.stepsBody(left, NotificationPhrases.stepsToKm(left)),
                        session = session, day = day)
                }
            }
            ctx.logReminderEvent("retry_handoff", "$checkType day=$day")
        }
        return true
    }

    private suspend fun reportExpiry(day: LocalDate, goal: GoalData, now: ZonedDateTime) {
        ctx.logReminderEvent("check_expired", "$checkType day=$day")
        if (isRetry && deficit &&
            StepSchedule.reportExpired(day, now, goal.time)) {
            NotificationHelper.show(ctx, "Goal Not Met", NotificationPhrases.MIDNIGHT_FAILURE, showSkip = false)
        }
    }
}
