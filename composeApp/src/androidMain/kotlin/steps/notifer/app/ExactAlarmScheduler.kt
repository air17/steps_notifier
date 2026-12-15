package steps.notifer.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.time.LocalDate
import java.util.UUID

object ExactAlarmScheduler {
    internal const val FIRE = "steps.notifer.app.EXACT_DAILY_CHECK"
    internal const val DUE = "scheduled_at_ms"

    fun canScheduleExactAlarms(context: Context): Boolean = when (context.reminderTimingAccess()) {
        ReminderTimingAccess.Allowed, ReminderTimingAccess.NotRequired -> true
        else -> false
    }

    /** Called under WorkScheduler.lock only after committing the same day's WM backup. */
    internal suspend fun arm(context: Context, session: String, date: LocalDate, due: Long) {
        val detail = "source=exact scheduled=$due"
        if (!canScheduleExactAlarms(context)) {
            context.logReminderEvent("alarm_denied", "$detail fallback=wm")
            return
        }
        val intent = Intent(context, ExactDailyReceiver::class.java).setAction(FIRE)
            .putExtra(WorkScheduler.KEY_SESSION, session).putExtra(WorkScheduler.KEY_DAY, date.toEpochDay())
            .putExtra(DUE, due)
        val delivery = PendingIntent.getBroadcast(context, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        try {
            context.getSystemService(AlarmManager::class.java).setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP, due, delivery)
        } catch (_: SecurityException) { // Special access can change after the probe.
            context.logReminderEvent("alarm_denied", "$detail security fallback=wm")
            return
        }
        context.logReminderEvent("alarm_armed", detail)
    }
}

class ExactDailyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ExactAlarmScheduler.FIRE) return
        val session = intent.getStringExtra(WorkScheduler.KEY_SESSION) ?: return
        val epoch = intent.getLongExtra(WorkScheduler.KEY_DAY, Long.MIN_VALUE)
        val day = runCatching { LocalDate.ofEpochDay(epoch) }.getOrNull() ?: return
        val due = intent.getLongExtra(ExactAlarmScheduler.DUE, Long.MIN_VALUE)
        if (due == Long.MIN_VALUE) return
        val actual = System.currentTimeMillis()
        val ctx = context.applicationContext
        runPending {
            ctx.logReminderEvent("alarm_fire", "source=exact scheduled=$due actual=$actual")
            StepCheck(ctx, session, day, UUID.randomUUID(), false, false, "exact", due).run()
        }
    }
}
