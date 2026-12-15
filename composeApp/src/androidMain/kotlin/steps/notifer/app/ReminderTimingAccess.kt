package steps.notifer.app

import android.app.AlarmManager
import android.content.Context
import android.os.Build

internal enum class ReminderTimingAccess(val description: String) {
    NotRequired("No special access is needed on this Android version."),
    Allowed("Exact alarms are allowed for the daily check."),
    Denied("Exact alarms are not allowed. WorkManager can still run the daily check, but it may be late."),
    Unknown("Could not check exact alarm access. WorkManager is the fallback for the daily check.")
}

internal fun reminderTimingAccess(api: Int, canSchedule: () -> Boolean?): ReminderTimingAccess {
    if (api < Build.VERSION_CODES.S) return ReminderTimingAccess.NotRequired
    return try {
        when (canSchedule()) {
            true -> ReminderTimingAccess.Allowed
            false -> ReminderTimingAccess.Denied
            null -> ReminderTimingAccess.Unknown
        }
    } catch (e: RuntimeException) {
        ReminderTimingAccess.Unknown
    }
}

internal fun Context.reminderTimingAccess() = reminderTimingAccess(Build.VERSION.SDK_INT) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() else null
}
