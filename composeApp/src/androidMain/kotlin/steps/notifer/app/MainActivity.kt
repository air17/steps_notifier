package steps.notifer.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.StepsRecord
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var step = OpeningStep.Notifications
    private var foreground = false
    private val offers by lazy { getSharedPreferences("permission_offers", MODE_PRIVATE) }
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            step = OpeningStep.Exact
            if (!granted) message("Reminders are blocked. Enable notifications in app settings.")
            advanceOpening()
        }
    private val healthPermissionLauncher = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        step = OpeningStep.Done
        if (HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND !in granted) {
            message("Without background step access, scheduled checks may not read your steps.")
        }
    }

    private val exactLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Settings result codes don't report access. App's resume hook rechecks and repairs.
        finishExact()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        step = restoredOpeningStep(savedInstanceState?.getString("opening_step"))
        NotificationHelper.createChannel(this)
        setContent { App(onRequestHealthPermissions = {
            if (foreground && step == OpeningStep.Done) requestHealthConnectPermissions()
        }, onRequestExactAccess = {
            if (foreground && step == OpeningStep.Done && reminderTimingAccess() == ReminderTimingAccess.Denied)
                launchExact(manual = true)
        }) }
    }

    override fun onPostResume() {
        super.onPostResume()
        foreground = true
        advanceOpening()
    }

    override fun onPause() {
        foreground = false
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("opening_step", step.name)
        super.onSaveInstanceState(outState)
    }

    private fun advanceOpening() {
        if (!foreground) return
        if (step == OpeningStep.Notifications) {
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this,
                    Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                step = OpeningStep.WaitNotifications
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
            step = OpeningStep.Exact
        }
        if (step == OpeningStep.Exact) {
            if (shouldOfferExact(reminderTimingAccess(), offers.getBoolean("exact", false))) {
                offers.edit().putBoolean("exact", true).apply()
                launchExact(manual = false)
                return
            }
            step = OpeningStep.Health
        }
        if (step == OpeningStep.Health) requestHealthConnectPermissions()
    }

    private fun launchExact(manual: Boolean) {
        step = if (manual) OpeningStep.WaitManualExact else OpeningStep.WaitExact
        try {
            exactLauncher.launch(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                Uri.fromParts("package", packageName, null)))
            return
        } catch (e: ActivityNotFoundException) {
            Log.w("ExactAccess", "No exact alarm settings activity", e)
        } catch (e: SecurityException) {
            Log.w("ExactAccess", "Exact alarm settings unavailable", e)
        }
        message("Could not open Android settings. Reminders can still run without exact alarms.")
        finishExact()
    }

    private fun finishExact() {
        step = if (step == OpeningStep.WaitExact) OpeningStep.Health else OpeningStep.Done
        advanceOpening()
    }

    @OptIn(androidx.health.connect.client.feature.ExperimentalFeatureAvailabilityApi::class)
    private fun requestHealthConnectPermissions() {
        step = OpeningStep.CheckingHealth
        lifecycleScope.launch {
            try {
                if (HealthConnectClient.getSdkStatus(this@MainActivity) != HealthConnectClient.SDK_AVAILABLE) {
                    step = OpeningStep.Done
                    return@launch
                }
                val client = HealthConnectClient.getOrCreate(this@MainActivity)
                val supportsBackground = client.features.getFeatureStatus(
                    HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND
                ) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
                val required = buildSet {
                    add(HealthPermission.getReadPermission(StepsRecord::class))
                    if (supportsBackground) add(HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)
                }
                val granted = client.permissionController.getGrantedPermissions()
                if (!supportsBackground) message("Health Connect on this device does not support background step access.")
                if (!granted.containsAll(required)) {
                    if (foreground) {
                        step = OpeningStep.WaitHealth
                        healthPermissionLauncher.launch(required)
                    } else step = OpeningStep.Health // Probe again when it is safe to show UI.
                }
                else step = OpeningStep.Done
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                step = OpeningStep.Done
                Log.w("HealthConnect", "Could not request step permissions", e)
                message("Could not request step access. Check Health Connect settings.")
            }
        }
    }

    private fun message(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}
