package steps.notifer.app

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.feature.ExperimentalFeatureAvailabilityApi
import androidx.health.connect.client.permission.HealthPermission
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.Duration
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private suspend fun debugValue(read: suspend () -> String): String = try {
    read()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    "unavailable (${e.javaClass.simpleName})"
}

internal suspend fun buildReminderReport(snapshot: suspend () -> String, history: suspend () -> String,
                                         health: suspend () -> String) = buildString {
    appendLine("=== Current reminder snapshot ===")
    appendLine(debugValue(snapshot))
    appendLine("\n=== Event history (on-device, up to 7 days; newest first) ===")
    appendLine(debugValue(history))
    appendLine()
    // Keep the legacy report verbatim on success; give its failure its own heading.
    val header = "=== Health Connect Step Debug ==="
    appendLine(header)
    append(debugValue(health).removePrefix("$header\n"))
}

private val localTimeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX")
private fun localTime(millis: Long, zone: ZoneId) = Instant.ofEpochMilli(millis).atZone(zone).format(localTimeFormat)

internal suspend fun Context.reminderDebugReport(): String = withContext(Dispatchers.IO) {
    val zone = ZoneId.systemDefault()
    buildReminderReport({ reminderSnapshot(zone) }, {
        recentReminderEvents().joinToString("\n") {
            "${localTime(it.timestamp, zone)}  ${it.kind} ${it.detail}".trimEnd()
        }.ifEmpty { "No retained events." }
    }, {
        withTimeoutOrNull(30_000) { HealthConnectHelper.getDebugReport(this@reminderDebugReport) }
            ?: "unavailable (timed out)"
    })
}

private suspend fun Context.reminderSnapshot(zone: ZoneId) = buildString {
    val now = System.currentTimeMillis()
    val elapsed = SystemClock.elapsedRealtime()
    appendLine("Local time: ${localTime(now, zone)} ($zone); history uses this zone")
    appendLine("Uptime (including sleep): ${Duration.ofMillis(elapsed)}; estimated boot: ${localTime(now - elapsed, zone)}")
    appendLine("Boot time is estimated from the current clock. A BOOT broadcast records receipt, not proof of a physical reboot.")
    appendLine("Exact alarm access: ${reminderTimingAccess().description}")
    appendLine("Saved goal: " + debugValue {
        goalFlow().first()?.let { "${it.steps} steps at ${it.time}" } ?: "none"
    })
    appendLine("Scheduling intent: " + debugValue {
        // Read only dates/timing, not session IDs or Health Connect data. WorkInfo doesn't expose inputData.
        val prefs = dataStore.data.first()
        fun day(key: String) = prefs[longPreferencesKey(key)]?.let(LocalDate::ofEpochDay)?.toString() ?: "none"
        val retry = prefs[longPreferencesKey("outstanding_retry_due_ms")]?.let { localTime(it, zone) } ?: "none"
        "main day=${day("next_main_epoch_day")}; pending day=${day("outstanding_check_day")}; " +
            "retry due=$retry; skipped day=${day("skipped_epoch_day")}"
    })
    appendLine("Work queue (WM earliest eligible local time, not guaranteed execution):")
    for (tag in listOf(WorkScheduler.MAIN_WORKER_TAG, WorkScheduler.RETRY_WORKER_TAG, WorkScheduler.CORRECTION_WORKER_TAG)) {
        appendLine("  $tag: " + debugValue {
            summarizeWork(WorkManager.getInstance(this@reminderSnapshot).getWorkInfosByTagFlow(tag).first(), zone)
        })
    }
    appendLine("  watcher: " + debugValue {
        summarizeWork(WorkManager.getInstance(this@reminderSnapshot)
            .getWorkInfosForUniqueWorkFlow(WorkScheduler.WATCHER_NAME).first(), zone)
    })
    appendLine("Notifications: " + debugValue {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = nm.getNotificationChannel(NotificationHelper.CHANNEL_ID)
        val post = if (Build.VERSION.SDK_INT < 33) "not required" else if (ContextCompat.checkSelfPermission(
            this@reminderSnapshot, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) "granted" else "denied"
        "POST_NOTIFICATIONS=$post; app enabled=${nm.areNotificationsEnabled()}; " +
            "channel ${NotificationHelper.CHANNEL_ID} importance=${channel?.importance ?: "missing"} (0=blocked)"
    })
    appendLine("Power: " + debugValue {
        val pm = getSystemService(PowerManager::class.java)
        "background restricted=${getSystemService(ActivityManager::class.java).isBackgroundRestricted}; " +
            "Doze idle=${pm.isDeviceIdleMode}; battery optimization exempt=${pm.isIgnoringBatteryOptimizations(packageName)}"
    })
    append("HC background read: " + debugValue {
        withTimeoutOrNull(5_000) { backgroundReadStatus() } ?: "unavailable (timed out)"
    })
}

private fun summarizeWork(work: List<WorkInfo>, zone: ZoneId): String {
    if (work.isEmpty()) return "none"
    val states = work.groupingBy { it.state }.eachCount().entries.joinToString { "${it.key}=${it.value}" }
    val active = work.filterNot { it.state.isFinished }.sortedBy { it.nextScheduleTimeMillis }
    return states + active.take(4).joinToString("") {
        val next = it.nextScheduleTimeMillis.takeUnless { ms -> ms == Long.MAX_VALUE }?.let { ms -> localTime(ms, zone) } ?: "unknown"
        "; ${it.state} eligible=$next attempt=${it.runAttemptCount}"
    } + if (active.size > 4) "; …" else ""
}

@OptIn(ExperimentalFeatureAvailabilityApi::class)
private suspend fun Context.backgroundReadStatus(): String {
    val status = HealthConnectHelper.getSdkStatus(this)
    if (status != HealthConnectHelper.Status.AVAILABLE) return "unavailable ($status)"
    val client = HealthConnectClient.getOrCreate(this)
    if (client.features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND) !=
        HealthConnectFeatures.FEATURE_STATUS_AVAILABLE) return "unsupported"
    return if (HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in client.permissionController.getGrantedPermissions())
        "granted" else "denied"
}
