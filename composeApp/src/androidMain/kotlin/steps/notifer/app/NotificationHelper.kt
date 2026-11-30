package steps.notifer.app
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.CancellationException
import androidx.core.content.ContextCompat
import java.time.LocalDate
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
object NotificationHelper {
    const val CHANNEL_ID = "step_goal_channel"
    const val NOTIFICATION_ID = 1001
    fun createChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Step Goal Notifications",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Notifications about your daily step goal"
        }
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }
    suspend fun show(context: Context, title: String, body: String, showSkip: Boolean = true,
                     session: String? = null, day: LocalDate? = null) {
        recordNotificationAttempt(context::logReminderEvent) {
            post(context, title, body, showSkip, session, day)
        }
    }

    internal suspend fun recordNotificationAttempt(log: suspend (String, String) -> Unit, post: () -> String?) {
        val blocked = try {
            post()
        } catch (e: CancellationException) {
            throw e
        } catch (_: SecurityException) {
            log("notification_blocked", "security")
            return
        } catch (e: Exception) {
            log("notification_failed", e.javaClass.simpleName)
            throw e // Preserve the worker's existing retry behavior.
        }
        if (blocked == null) log("notification_posted", "") // notify() returned; not proof of display.
        else log("notification_blocked", blocked)
    }

    /** Null means notify() returned normally. Otherwise return the observed blocker. */
    private fun post(context: Context, title: String, body: String, showSkip: Boolean,
                     session: String?, day: LocalDate?): String? {
        createChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return "POST_NOTIFICATIONS"
        if (!nm.areNotificationsEnabled()) return "app_disabled"
        if (nm.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return "channel_disabled"
        // Tapping the notification opens MainActivity.
        // FLAG_IMMUTABLE is required on API 23+; FLAG_UPDATE_CURRENT reuses an existing PendingIntent.
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            context, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            // Attach the tap-to-open intent to the notification body
            .setContentIntent(openPending)
        if (showSkip && session != null && day != null) {
            // Action is part of PendingIntent identity. A stale Skip cannot affect a new goal/day.
            val skipIntent = Intent(context, SkipReceiver::class.java).apply {
                action = "steps.notifer.app.SKIP.$session.$day"
                putExtra(WorkScheduler.KEY_SESSION, session)
                putExtra(WorkScheduler.KEY_DAY, day.toEpochDay())
            }
            val skipPending = PendingIntent.getBroadcast(
                context, 0, skipIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, "Skip", skipPending)
        }
        nm.notify(NOTIFICATION_ID, builder.build())
        return null
    }
    fun cancel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancel(NOTIFICATION_ID)
    }
}
