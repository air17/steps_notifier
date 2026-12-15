package steps.notifer.app

import android.content.Context
import androidx.concurrent.futures.await
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.work.*
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object WorkScheduler {
    const val MAIN_WORKER_TAG = "main_worker"
    const val RETRY_WORKER_TAG = "retry_worker"
    const val CORRECTION_WORKER_TAG = "correction_worker"
    const val KEY_DAY = "scheduled_epoch_day"
    internal const val KEY_SESSION = "goal_session"
    internal const val KEY_DEFICIT = "last_read_below_goal"
    private const val CORRECTION_CHECK_NAME = "correction_check"
    private const val CORRECTION_FOLLOWUP_NAME = "correction_followup"
    const val WATCHER_NAME = "reminder_schedule_watch"
    internal enum class Trigger { LAUNCH, BOOT, PACKAGE_REPLACED, WATCHER, CLOCK, UNLOCK, EXACT_GRANTED }
    private val pendingDay = longPreferencesKey("outstanding_check_day")
    private val retryParent = stringPreferencesKey("outstanding_retry_parent")
    private val retryDue = longPreferencesKey("outstanding_retry_due_ms")
    private val retryDeficit = booleanPreferencesKey("outstanding_retry_deficit")
    private val pendingInitial = booleanPreferencesKey("outstanding_initial_delivery")
    private val generation = stringPreferencesKey(KEY_SESSION)
    private val nextMain = longPreferencesKey("next_main_epoch_day")
    private val dispositions = stringSetPreferencesKey("initial_check_dispositions")
    private val metDay = longPreferencesKey("goal_met_epoch_day")
    private val skipped = longPreferencesKey("skipped_epoch_day")

    // Single-process app. Serialize short scheduling/notification transitions, never HC reads.
    internal val lock = Mutex()

    suspend fun saveAndSchedule(context: Context, goal: GoalData): Unit = lock.withLock {
        ensureWatcher(context) // Install an independent repair path before changing the intent.
        val now = ZonedDateTime.now()
        val date = StepSchedule.nextDay(now, goal.time)
        val session = UUID.randomUUID().toString()
        // Commit the goal and the desired schedule together. Repair can replay the intent
        // even if the process dies before WorkManager commits the new request.
        context.dataStore.edit {
            it[PrefsKeys.TARGET_HOUR] = goal.hour
            it[PrefsKeys.TARGET_MINUTE] = goal.minute
            it.saveThreshold(LocalDate.now(), goal.steps)
            it[generation] = session
            it[nextMain] = date.toEpochDay()
            it.remove(dispositions)
            it.remove(skipped)
            it.remove(metDay)
            it.clearPending()
        }
        val wm = WorkManager.getInstance(context)
        wm.cancelAllWorkByTag(RETRY_WORKER_TAG).await()
        wm.cancelAllWorkByTag(MAIN_WORKER_TAG).await()
        NotificationHelper.cancel(context)
        ensureMain(context, session, date, goal.time)
    }

    private suspend fun ensureWatcher(context: Context) {
        val request = PeriodicWorkRequestBuilder<ReminderWatcher>(1, TimeUnit.HOURS)
            .setInitialDelay(1, TimeUnit.HOURS).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(WATCHER_NAME,
            ExistingPeriodicWorkPolicy.KEEP, request).await()
    }

    internal suspend fun repair(context: Context, trigger: Trigger = Trigger.LAUNCH) {
        context.logReminderEvent("repair_trigger", trigger.name)
        try {
            if (trigger != Trigger.WATCHER) ensureWatcher(context)
            lock.withLock {
                repairMainLocked(context, clockChanged = trigger == Trigger.CLOCK)
                repairCorrection(context)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            context.logReminderEvent("repair_failed", trigger.name)
            throw e
        }
    }

    internal suspend fun repairMainLocked(context: Context, clockChanged: Boolean = false) {
        val goal = context.goalFlow().first() ?: run {
            context.logReminderEvent("repair_main", "no_goal")
            return
        }
        val prefs = context.dataStore.data.first()
        val now = ZonedDateTime.now()
        val session = prefs[generation] ?: UUID.randomUUID().toString()
        // During migration preserve a legacy main already scheduled for tomorrow (e.g.
        // after Skip). Undated legacy retries cannot safely be interpreted after Doze.
        val planned = prefs[nextMain]?.let(LocalDate::ofEpochDay) ?: run {
            val oldMain = WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(MAIN_WORKER_TAG)
                .first().firstOrNull { it.state == WorkInfo.State.ENQUEUED }
            oldMain?.nextScheduleTimeMillis?.takeIf { it != Long.MAX_VALUE }?.let {
                java.time.Instant.ofEpochMilli(it).atZone(now.zone).toLocalDate()
            } ?: now.toLocalDate()
        }
        val today = now.toLocalDate()
        val closedDay = if (ExactDailyPolicy.closed(prefs[dispositions].orEmpty(), today.toEpochDay())) today.toEpochDay()
            else if (prefs[metDay] == today.toEpochDay()) prefs[metDay] else prefs[skipped]
        val date = if (clockChanged) ExactDailyPolicy.repairAfterClockChange(planned, now, goal.time, closedDay)
            else StepSchedule.repairDay(planned, today, closedDay)
        if (prefs[generation] != session || prefs[nextMain] != date.toEpochDay()) {
            context.dataStore.edit { it[generation] = session; it[nextMain] = date.toEpochDay() }
        }
        val mainDecision = ensureMain(context, session, date, goal.time, resetDelay = clockChanged)
        context.logReminderEvent("repair_main", mainDecision.name)
        if (mainDecision == CheckRepair.COMPLETED && date == now.toLocalDate()) {
            val tomorrow = date.plusDays(1)
            context.dataStore.edit { it[nextMain] = tomorrow.toEpochDay() }
            ensureMain(context, session, tomorrow, goal.time)
        }

        // Tomorrow is armed before today's HC read. The outstanding handoff, not the
        // existence of tomorrow's request, tells us whether today still needs attention.
        val pending = prefs[pendingDay] ?: return
        val pendingDate = LocalDate.ofEpochDay(pending)
        val parent = prefs[retryParent]
        // Only a retry whose last read actually established a deficit can still have a
        // meaningful expiry notification the next morning. Never recreate an old HC read.
        val relevant = pendingDate == today || (parent != null && prefs[retryDeficit] == true &&
            StepSchedule.reportExpired(pendingDate, now, goal.time))
        if (!relevant || pending == prefs[skipped] || pending == prefs[metDay]) {
            context.dataStore.edit { it.clearPending() }
            context.logReminderEvent("repair_pending", "expired_or_skipped")
            return
        }
        val decision = if (parent != null) {
            ensureRetry(context, session, pendingDate, parent,
                prefs[retryDeficit] ?: false, prefs[retryDue] ?: now.toInstant().toEpochMilli())
        } else {
            ensureMain(context, session, now.toLocalDate(), goal.time, armExact = false)
        }
        if (pendingDate == today && initialPending(prefs, pendingDate)) {
            // A retry reservation is not a completed initial check. Restore both paths;
            // even a SUCCEEDED work record cannot establish that the goal was met.
            ensureMain(context, session, today, goal.time, armExact = false)
        } else if (decision == CheckRepair.COMPLETED) {
            // A successful current-day leaf with no successor represents goal met. A
            // deficit/unknown outcome would have replaced the pointer before success.
            if (pendingDate == today) markMetLocked(context, session, today)
            else context.dataStore.edit { it.clearPending() }
        }
        context.logReminderEvent("repair_pending", decision.name)
    }

    private suspend fun ensureMain(context: Context, session: String, date: LocalDate, time: LocalTime,
                                   armExact: Boolean = true, resetDelay: Boolean = false): CheckRepair {
        val due = ExactDailyPolicy.due(date, time, ZonedDateTime.now().zone)
        val decision = ensureCheck(context, "$MAIN_WORKER_TAG:$session:$date", due,
            OneTimeWorkRequestBuilder<MainStepWorker>().addTag(MAIN_WORKER_TAG)
                .setInputData(workDataOf(KEY_SESSION to session, KEY_DAY to date.toEpochDay())), resetDelay)
        if (armExact && decision != CheckRepair.COMPLETED) ExactAlarmScheduler.arm(context, session, date, due)
        return decision
    }

    private suspend fun ensureCheck(context: Context, name: String, due: Long,
                                    builder: OneTimeWorkRequest.Builder, resetDelay: Boolean = false): CheckRepair {
        val wm = WorkManager.getInstance(context)
        val infos = wm.getWorkInfosForUniqueWorkFlow(name).first()
        val active = infos.firstOrNull { !it.state.isFinished }
        val now = System.currentTimeMillis()
        builder.setInitialDelay((due - now).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .keepResultsForAtLeast(2, TimeUnit.DAYS)
        val state = active?.state ?: infos.firstOrNull { it.state == WorkInfo.State.SUCCEEDED }?.state
        if (resetDelay && active?.state == WorkInfo.State.ENQUEUED && active.runAttemptCount == 0) {
            wm.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, builder.build()).await()
            return if (due > now) CheckRepair.ENQUEUE_FUTURE else CheckRepair.ENQUEUE_DUE
        }
        val decision = CheckRepair.decide(state, now, due, active?.nextScheduleTimeMillis ?: 0L,
            active?.runAttemptCount ?: 0, active?.generation ?: 0)
        when (decision) {
            CheckRepair.NUDGE -> // Same id, no cancellation of a worker racing into RUNNING.
                wm.updateWork(builder.setId(checkNotNull(active).id).build()).await()
            CheckRepair.ENQUEUE_DUE, CheckRepair.ENQUEUE_FUTURE ->
                wm.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, builder.build()).await()
            else -> Unit
        }
        return decision
    }

    internal suspend fun armTomorrowLocked(context: Context, session: String, day: LocalDate, goal: GoalData) {
        val tomorrow = day.plusDays(1)
        context.dataStore.edit {
            it[nextMain] = tomorrow.toEpochDay()
            if (it[pendingDay] != day.toEpochDay()) {
                it.clearPending()
                it[pendingDay] = day.toEpochDay()
            }
        }
        ensureMain(context, session, tomorrow, goal.time)
    }

    internal suspend fun currentGoalLocked(context: Context, session: String, day: LocalDate): GoalData? {
        val prefs = context.dataStore.data.first()
        if (prefs[metDay] == day.toEpochDay() ||
            !StepSchedule.accepts(session, prefs[generation], day, prefs[skipped])) return null
        return context.goalFlow().first()
    }

    /** Call from the worker's locked, revalidated goal-met branch before returning success. */
    internal suspend fun markMetLocked(context: Context, session: String, day: LocalDate) {
        context.dataStore.edit {
            if (it[generation] == session) {
                it.recordDisposition(day, "met")
                it[metDay] = day.toEpochDay()
                if (it[pendingDay] == day.toEpochDay()) it.clearPending()
            }
        }
    }

    internal suspend fun deliverLocked(context: Context, session: String, day: LocalDate, parent: UUID,
                                       deficit: Boolean, now: ZonedDateTime, initial: Boolean,
                                       post: suspend (Boolean) -> Unit) {
        handoffAndPost(day, parent.toString(), deficit, now, initial,
            edit = { update -> context.dataStore.edit { update(it) } },
            enqueue = { key, due -> ensureRetry(context, session, day, key, deficit, due) },
            post = post)
    }

    internal suspend fun handoffAndPost(day: LocalDate, parent: String, deficit: Boolean,
                                       now: ZonedDateTime, initial: Boolean,
                                       edit: suspend ((MutablePreferences) -> Unit) -> Preferences,
                                       enqueue: suspend (String, Long) -> Unit,
                                       post: suspend (Boolean) -> Unit) {
        val reserved = edit { prefs ->
            // An interrupted enqueue may already have reached WM. The backup must use
            // that same unique work name and deadline, not its own dispatcher UUID.
            val key = if (initial && initialPending(prefs, day)) checkNotNull(prefs[retryParent]) else parent
            val existingDue = if (prefs[retryParent] == key) prefs[retryDue] else null
            prefs[pendingInitial] = initial || initialPending(prefs, day)
            prefs[pendingDay] = day.toEpochDay()
            prefs[retryParent] = key
            prefs[retryDue] = StepSchedule.retryDue(now, existingDue)
            prefs[retryDeficit] = deficit
        }
        enqueue(checkNotNull(reserved[retryParent]), checkNotNull(reserved[retryDue]))
        // Only shield the final disposition and immediate post, not the WM wait.
        // If a retry runs before the backup, it can also finish a pending initial.
        val deliverInitial = initialPending(reserved, day)
        withContext(NonCancellable) {
            if (deliverInitial) edit {
                it.recordDisposition(day, if (deficit) "below" else "unknown")
                it.remove(pendingInitial)
            }
            post(deliverInitial)
        }
    }

    private suspend fun ensureRetry(context: Context, session: String, day: LocalDate, parent: String,
                                    deficit: Boolean, due: Long): CheckRepair =
        ensureCheck(context, "$RETRY_WORKER_TAG:$parent", due,
            OneTimeWorkRequestBuilder<RetryStepWorker>().addTag(RETRY_WORKER_TAG)
                .setInputData(workDataOf(KEY_SESSION to session, KEY_DAY to day.toEpochDay(), KEY_DEFICIT to deficit)))

    internal suspend fun initialClosedLocked(context: Context, day: LocalDate): Boolean =
        initialClosed(context.dataStore.data.first(), day)

    internal fun initialPending(prefs: Preferences, day: LocalDate): Boolean =
        prefs[pendingDay] == day.toEpochDay() && prefs[pendingInitial] == true

    internal fun initialClosed(prefs: Preferences, day: LocalDate): Boolean {
        // Legacy pointers without a pending marker still represent completed delivery.
        return ExactDailyPolicy.closed(prefs[dispositions].orEmpty(), day.toEpochDay()) ||
            (prefs[pendingDay] == day.toEpochDay() && prefs[retryParent] != null && !initialPending(prefs, day))
    }

    private fun MutablePreferences.recordDisposition(day: LocalDate, outcome: String) {
        this[dispositions] = ExactDailyPolicy.record(this[dispositions].orEmpty(), day.toEpochDay(), outcome)
    }

    private fun MutablePreferences.clearPending() {
        remove(pendingDay); remove(retryParent); remove(retryDue); remove(retryDeficit); remove(pendingInitial)
    }

    internal suspend fun skip(context: Context, session: String?, day: Long) = lock.withLock {
        if (session == null || context.dataStore.data.first()[generation] != session ||
            day != LocalDate.now().toEpochDay()) return@withLock
        context.dataStore.edit { it.recordDisposition(LocalDate.ofEpochDay(day), "skip"); it[skipped] = day; it.clearPending() }
        WorkManager.getInstance(context).cancelAllWorkByTag(RETRY_WORKER_TAG).await()
        NotificationHelper.cancel(context)
        // Tomorrow is already armed before any actionable notification is posted.
    }

    private suspend fun repairCorrection(context: Context) {
        val now = ZonedDateTime.now()
        val wm = WorkManager.getInstance(context)
        val today = now.stepDay()
        val active = wm.getWorkInfosByTagFlow(CORRECTION_WORKER_TAG).first().filterNot { it.state.isFinished }
        // An overdue phase already catches up on the execution day; never race its read,
        // including when it is backing off. Tomorrow's phase 1 alone is not today's handoff.
        if (active.any { it.state == WorkInfo.State.RUNNING || it.nextScheduleTimeMillis < today.end.toEpochMilli() }) {
            context.logReminderEvent("repair_correction", "kept")
            return
        }
        val prefs = context.dataStore.data.first()
        val followupDone = wm.getWorkInfosForUniqueWorkFlow("$CORRECTION_FOLLOWUP_NAME:${today.date}")
            .first().any { it.state == WorkInfo.State.SUCCEEDED }
        if (now.toLocalTime() >= LocalTime.of(2, 0) && !followupDone &&
            (prefs.correction(today) == null || prefs.previousDayToRead(today) != null)) {
            enqueueCorrectionFollowup(context, today.date).await()
            context.logReminderEvent("repair_correction", "restored_followup")
        } else {
            enqueueCorrectionCheckWorker(context).await()
            context.logReminderEvent("repair_correction", "ensured_next_check")
        }
    }

    /** Non-suspend API for CorrectionWorker. Callers can await the returned commit. */
    fun enqueueCorrectionCheckWorker(context: Context): Operation {
        val now = ZonedDateTime.now()
        val time = LocalTime.of(2, 0)
        val date = StepSchedule.nextDay(now, time)
        return enqueueCorrection(context, date, time, 1, CORRECTION_CHECK_NAME, now)
    }

    fun enqueueCorrectionFollowup(context: Context, date: LocalDate = LocalDate.now()): Operation =
        enqueueCorrection(context, date, LocalTime.of(3, 30), 2, CORRECTION_FOLLOWUP_NAME, ZonedDateTime.now())

    private fun enqueueCorrection(context: Context, date: LocalDate, time: LocalTime, phase: Int,
                                  name: String, now: ZonedDateTime): Operation {
        val request = OneTimeWorkRequestBuilder<CorrectionWorker>()
            .setInitialDelay(StepSchedule.delay(now, date, time).toMillis(), TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(CorrectionWorker.KEY_PHASE to phase, KEY_DAY to date.toEpochDay()))
            .addTag(CORRECTION_WORKER_TAG).build()
        // An overdue phase 1 and its immediate phase 2 can briefly overlap. A
        // date-specific name lets phase 2 arm tomorrow even if phase 1 is still RUNNING.
        return WorkManager.getInstance(context).enqueueUniqueWork("$name:$date", ExistingWorkPolicy.KEEP, request)
    }

    suspend fun isCorrectionWorkerScheduled(context: Context): Boolean = WorkManager.getInstance(context)
        .getWorkInfosByTagFlow(CORRECTION_WORKER_TAG).first().any { !it.state.isFinished }
}

internal enum class CheckRepair {
    KEEP, KEEP_DUE, COMPLETED, NUDGE, ENQUEUE_DUE, ENQUEUE_FUTURE;

    companion object {
        fun decide(state: WorkInfo.State?, now: Long, due: Long, eligible: Long,
                   attempts: Int, generation: Int): CheckRepair = when {
            state == WorkInfo.State.SUCCEEDED -> COMPLETED
            state == null || state.isFinished -> if (due <= now) ENQUEUE_DUE else ENQUEUE_FUTURE
            state == WorkInfo.State.ENQUEUED && StepSchedule.staleDelay(now, due, eligible, attempts, generation) -> NUDGE
            due <= now -> KEEP_DUE
            else -> KEEP
        }
    }
}

internal val GoalData.time: LocalTime get() = LocalTime.of(hour, minute)
