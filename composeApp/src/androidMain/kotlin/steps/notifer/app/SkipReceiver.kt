package steps.notifer.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class SkipReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val ctx = context.applicationContext
        val session = intent?.getStringExtra(WorkScheduler.KEY_SESSION)
        val day = intent?.getLongExtra(WorkScheduler.KEY_DAY, Long.MIN_VALUE) ?: Long.MIN_VALUE
        val date = runCatching { java.time.LocalDate.ofEpochDay(day) }.getOrNull() ?: return
        if (session == null || intent.action != "steps.notifer.app.SKIP.$session.$date") return
        runPending {
            // Receipt is not confirmation: WorkScheduler may reject a stale action.
            ctx.logReminderEvent("skip_action_received")
            WorkScheduler.skip(ctx, session, day)
        }
    }
}
