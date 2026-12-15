package steps.notifer.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.app.AlarmManager
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val trigger = when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED -> WorkScheduler.Trigger.BOOT
            Intent.ACTION_MY_PACKAGE_REPLACED -> WorkScheduler.Trigger.PACKAGE_REPLACED
            Intent.ACTION_USER_UNLOCKED -> WorkScheduler.Trigger.UNLOCK
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> WorkScheduler.Trigger.CLOCK
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> WorkScheduler.Trigger.EXACT_GRANTED
            else -> return
        }
        val ctx = context.applicationContext
        runPending { WorkScheduler.repair(ctx, trigger) }
    }
}

internal fun BroadcastReceiver.runPending(block: suspend () -> Unit) {
    val pending = goAsync()
    val handler = Handler(Looper.getMainLooper())
    val finished = AtomicBoolean(false)
    fun finishOnce() { if (finished.compareAndSet(false, true)) pending.finish() }
    val job = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.LAZY) {
        try { block() } catch (e: Exception) {
            Log.e("StepSchedule", "Receiver could not complete schedule transition")
        }
    }
    // Independent of cooperative HC/binder cancellation, and includes IO dispatcher queue time.
    val deadline = Runnable { finishOnce(); job.cancel() }
    job.invokeOnCompletion { handler.removeCallbacks(deadline); finishOnce() }
    handler.postDelayed(deadline, 8_000L)
    job.start()
}
