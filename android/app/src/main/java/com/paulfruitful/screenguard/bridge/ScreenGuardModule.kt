package com.paulfruitful.screenguard.bridge

import android.app.Activity
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import org.json.JSONObject
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.BaseActivityEventListener
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.WritableArray
import com.facebook.react.bridge.WritableMap
import androidx.core.app.NotificationManagerCompat
import com.paulfruitful.screenguard.accessibility.AccessibilityDisconnectAlertManager
import com.paulfruitful.screenguard.accessibility.EventDebouncer
import com.paulfruitful.screenguard.accessibility.ForegroundSettingsDetector
import com.paulfruitful.screenguard.accessibility.MonitoringNotificationManager
import com.paulfruitful.screenguard.accessibility.PermissionSettingsGatePolicy
import com.paulfruitful.screenguard.accessibility.PermissionTamperObserver
import com.paulfruitful.screenguard.accessibility.ProtectionHealthJobService
import com.paulfruitful.screenguard.accessibility.ScreenGuardAccessibilityService
import com.paulfruitful.screenguard.accessibility.ServiceHealthMonitor
import com.paulfruitful.screenguard.accountability.AccountabilityConfig
import com.paulfruitful.screenguard.accountability.AccountabilityManager
import com.paulfruitful.screenguard.accountability.AccountabilityRules
import com.paulfruitful.screenguard.admin.DeviceAdminController
import com.paulfruitful.screenguard.capture.BufferReleaseTracker
import com.paulfruitful.screenguard.capture.ProcessedScreenshotOutcome
import com.paulfruitful.screenguard.capture.ScreenshotProcessor
import com.paulfruitful.screenguard.dns.DnsFilterConfig
import com.paulfruitful.screenguard.dns.DnsFilterProfiles
import com.paulfruitful.screenguard.dns.DnsFilterState
import com.paulfruitful.screenguard.dns.DnsFilterStatus
import com.paulfruitful.screenguard.dns.DnsFilterVpnService
import com.paulfruitful.screenguard.classifier.ClassifierEvaluator
import com.paulfruitful.screenguard.classifier.DelegateBenchmarkResult
import com.paulfruitful.screenguard.classifier.DetectionEngine
import com.paulfruitful.screenguard.classifier.FullEvaluationReport
import com.paulfruitful.screenguard.classifier.SingleSampleEvalResult
import com.paulfruitful.screenguard.classifier.SplitEvaluationMetrics
import com.paulfruitful.screenguard.classifier.TemporalDecisionEngine
import com.paulfruitful.screenguard.cooloff.CoolOffActivity
import com.paulfruitful.screenguard.cooloff.CoolOffConfigStore
import com.paulfruitful.screenguard.cooloff.CoolOffGateManager
import com.paulfruitful.screenguard.cooloff.TriggerFrequencyTracker
import com.paulfruitful.screenguard.doomscroll.BehaviouralProtectionCoordinator
import com.paulfruitful.screenguard.doomscroll.DoomscrollConfig
import com.paulfruitful.screenguard.multimodal.AdultAccountDirectory
import com.paulfruitful.screenguard.pipeline.PipelineTelemetry
import com.paulfruitful.screenguard.protection.ProtectionCoordinator
import com.paulfruitful.screenguard.storage.ActivityLogRecord
import com.paulfruitful.screenguard.storage.AppCompatibilityEntry
import com.paulfruitful.screenguard.storage.LocalStorage
import com.paulfruitful.screenguard.storage.UserPreferencesData
import com.paulfruitful.screenguard.update.AppUpdateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ScreenGuardModule(
    private val reactContext: ReactApplicationContext
) : ReactContextBaseJavaModule(reactContext) {

    companion object {
        private const val REQUEST_CODE_VPN_PERMISSION = 4102
        private const val REQUEST_CODE_DEVICE_ADMIN = 4103
        private const val OEM_SETUP_PREFS = "screenguard_oem_setup"
        private const val KEY_BATTERY_CONFIGURED = "oem_battery_configured"
        private const val KEY_AUTOSTART_CONFIGURED = "oem_autostart_configured"
        private const val MIUI_OP_AUTO_START = 10008
    }

    private val moduleScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val fallbackDebouncer = EventDebouncer(moduleScope)

    @Volatile
    private var pendingVpnPermissionPromise: Promise? = null

    @Volatile
    private var pendingDeviceAdminPromise: Promise? = null

    private val vpnActivityEventListener = object : BaseActivityEventListener() {
        override fun onActivityResult(
            activity: Activity,
            requestCode: Int,
            resultCode: Int,
            data: Intent?
        ) {
            if (requestCode == REQUEST_CODE_VPN_PERMISSION) {
                val promise = pendingVpnPermissionPromise
                pendingVpnPermissionPromise = null

                val appCtx = reactContext.applicationContext
                val granted = resultCode == Activity.RESULT_OK && VpnService.prepare(appCtx) == null
                if (granted) {
                    DnsFilterState.saveConfig(
                        appCtx,
                        DnsFilterState.loadConfig(appCtx).copy(enabled = true),
                    )
                    DnsFilterVpnService.startIfPreparedAndEnabled(appCtx)
                }
                EventBridge.emitDnsFilterStatus(dnsStatus())
                promise?.resolve(granted)
                return
            }

            if (requestCode == REQUEST_CODE_DEVICE_ADMIN) {
                val promise = pendingDeviceAdminPromise
                pendingDeviceAdminPromise = null

                val appCtx = reactContext.applicationContext
                val active = DeviceAdminController.isAdminActive(appCtx)
                EventBridge.emitAccountabilityStatus(AccountabilityManager.getStatus(appCtx))
                promise?.resolve(active)
            }
        }
    }

    init {
        LocalStorage.init(reactContext.applicationContext)
        AdultAccountDirectory.init(reactContext.applicationContext)
        AccountabilityManager.init(reactContext.applicationContext)
        DetectionEngine.init(reactContext.applicationContext)
        ProtectionCoordinator.init(reactContext.applicationContext)
        EventBridge.attachReactContext(reactContext)
        reactContext.addActivityEventListener(vpnActivityEventListener)
        DnsFilterVpnService.startIfPreparedAndEnabled(reactContext.applicationContext)
        moduleScope.launch {
            DetectionEngine.ensureModelLoaded(reactContext.applicationContext)
        }
    }

    override fun getName(): String = "ScreenGuardModule"

    override fun invalidate() {
        reactContext.removeActivityEventListener(vpnActivityEventListener)
        pendingVpnPermissionPromise?.resolve(false)
        pendingVpnPermissionPromise = null
        pendingDeviceAdminPromise?.resolve(false)
        pendingDeviceAdminPromise = null
        EventBridge.detachReactContext()
        moduleScope.cancel()
        super.invalidate()
    }

    @ReactMethod
    fun addListener(eventName: String) {
        // Required for React Native NativeEventEmitter
    }

    @ReactMethod
    fun removeListeners(count: Double) {
        // Required for React Native NativeEventEmitter
    }

    @ReactMethod
    fun isAccessibilityPermissionEnabled(promise: Promise) {
        try {
            val enabled = ScreenGuardAccessibilityService.isAccessibilityServiceEnabledInSettings(
                reactContext.applicationContext
            )
            promise.resolve(enabled)
        } catch (e: Exception) {
            promise.reject("ERR_PERMISSION_CHECK", e.message, e)
        }
    }

    @ReactMethod
    fun openAccessibilitySettings(promise: Promise) {
        try {
            val appCtx = reactContext.applicationContext
            val lockActive = AccountabilityManager.isLockActive(appCtx)
            val lockForLife = AccountabilityManager.isLockForLifeActive(appCtx)
            val a11yEnabled = ScreenGuardAccessibilityService.isAccessibilityServiceEnabledInSettings(appCtx)
            val connected = ScreenGuardAccessibilityService.isServiceConnected()
            if (!PermissionSettingsGatePolicy.canOpenAccessibilitySettings(lockActive, a11yEnabled, connected)) {
                promise.reject(
                    if (lockForLife) "ERR_LOCKED_FOR_LIFE" else "ERR_PROTECTION_LOCKED",
                    if (lockForLife) {
                        "Lock for Life is active. Accessibility settings shortcut is locked."
                    } else {
                        "Protection Lock is active. Unlock in the Protect tab before managing Accessibility access."
                    }
                )
                return
            }
            if (!a11yEnabled || !connected) {
                AccessibilityDisconnectAlertManager.beginResetGracePeriod(appCtx)
            }
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            reactContext.startActivity(intent)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("ERR_OPEN_SETTINGS", e.message, e)
        }
    }

    @ReactMethod
    fun openVpnSettings(promise: Promise) {
        try {
            val intent = Intent(Settings.ACTION_VPN_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                reactContext.startActivity(intent)
            } catch (_: Exception) {
                val fallback = Intent(Settings.ACTION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                reactContext.startActivity(fallback)
            }
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("ERR_OPEN_VPN_SETTINGS", e.message, e)
        }
    }

    private fun isBatteryOptimizationEffectivelyIgnored(appCtx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm?.isIgnoringBatteryOptimizations(appCtx.packageName) == true) return true
        // On Xiaomi HyperOS / MIUI, selecting "No restrictions" in Xiaomi's PowerDetailActivity
        // sets PolicyMaker=NO_RESTRICT_APP without updating AOSP's deviceidle whitelist.
        if (isOemAutostartDevice()) {
            val prefs = appCtx.getSharedPreferences(OEM_SETUP_PREFS, Context.MODE_PRIVATE)
            if (prefs.getBoolean(KEY_BATTERY_CONFIGURED, false)) return true
        }
        return false
    }

    private fun isAutostartEffectivelyEnabled(appCtx: Context): Boolean {
        if (!isOemAutostartDevice()) return true
        // Query Xiaomi HyperOS/MIUI AppOps OP_AUTO_START (10008) directly when available.
        try {
            val appOps = appCtx.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            if (appOps != null) {
                val method = AppOpsManager::class.java.getMethod(
                    "checkOpNoThrow",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    String::class.java
                )
                val mode = method.invoke(
                    appOps,
                    MIUI_OP_AUTO_START,
                    android.os.Process.myUid(),
                    appCtx.packageName
                ) as? Int
                if (mode == AppOpsManager.MODE_ALLOWED) return true
                if (mode == AppOpsManager.MODE_IGNORED || mode == AppOpsManager.MODE_ERRORED) {
                    return false
                }
            }
        } catch (_: Exception) {
        }
        val prefs = appCtx.getSharedPreferences(OEM_SETUP_PREFS, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_AUTOSTART_CONFIGURED, false)
    }

    @ReactMethod
    fun isBatteryOptimizationIgnored(promise: Promise) {
        try {
            promise.resolve(isBatteryOptimizationEffectivelyIgnored(reactContext.applicationContext))
        } catch (e: Exception) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun requestIgnoreBatteryOptimizations(promise: Promise) {
        try {
            val appCtx = reactContext.applicationContext
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (isOemAutostartDevice()) {
                    appCtx.getSharedPreferences(OEM_SETUP_PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean(KEY_BATTERY_CONFIGURED, true)
                        .apply()
                }
                val pm = reactContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                val alreadyIgnored = pm?.isIgnoringBatteryOptimizations(reactContext.packageName) ?: false
                if (!alreadyIgnored) {
                    val intent = Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:${reactContext.packageName}")
                    ).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        reactContext.startActivity(intent)
                    } catch (_: Exception) {
                        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        reactContext.startActivity(fallback)
                    }
                }
            }
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("ERR_BATTERY_OPT", e.message, e)
        }
    }

    private fun isOemAutostartDevice(): Boolean {
        val m = (Build.MANUFACTURER ?: "").lowercase()
        val b = (Build.BRAND ?: "").lowercase()
        return listOf("xiaomi", "redmi", "poco", "oppo", "realme", "vivo", "huawei", "honor", "oneplus", "tecno", "infinix")
            .any { m.contains(it) || b.contains(it) }
    }

    @ReactMethod
    fun openAutostartSettings(promise: Promise) {
        reactContext.applicationContext
            .getSharedPreferences(OEM_SETUP_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTOSTART_CONFIGURED, true)
            .apply()
        val candidates = listOf(
            // Xiaomi / Redmi / POCO (HyperOS & MIUI)
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ComponentName("com.miui.securitycenter", "com.miui.powercenter.PowerSettings"),
            // Oppo / Realme / OnePlus
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"),
            // Vivo
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            // Huawei / Honor
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
        )
        val pm = reactContext.packageManager
        for (cn in candidates) {
            try {
                val intent = Intent().apply {
                    component = cn
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null) {
                    reactContext.startActivity(intent)
                    promise.resolve(true)
                    return
                }
            } catch (_: Exception) {
            }
        }
        try {
            val fallback = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${reactContext.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            reactContext.startActivity(fallback)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("ERR_AUTOSTART_SETTINGS", e.message, e)
        }
    }

    @ReactMethod
    fun canDrawOverlays(promise: Promise) {
        try {
            val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                Settings.canDrawOverlays(reactContext.applicationContext)
            promise.resolve(granted)
        } catch (e: Exception) {
            promise.reject("ERR_OVERLAY_CHECK", e.message, e)
        }
    }

    @ReactMethod
    fun openOverlaySettings(promise: Promise) {
        try {
            val appCtx = reactContext.applicationContext
            val lockActive = AccountabilityManager.isLockActive(appCtx)
            val lockForLife = AccountabilityManager.isLockForLifeActive(appCtx)
            val overlayGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                Settings.canDrawOverlays(appCtx)
            if (!PermissionSettingsGatePolicy.canOpenOverlaySettings(lockActive, overlayGranted)) {
                promise.reject(
                    if (lockForLife) "ERR_LOCKED_FOR_LIFE" else "ERR_PROTECTION_LOCKED",
                    if (lockForLife) {
                        "Lock for Life is active. Display Over Other Apps shortcut is locked."
                    } else {
                        "Protection Lock is active. Unlock in the Protect tab before managing Display Over Other Apps."
                    }
                )
                return
            }
            if (!overlayGranted) {
                AccessibilityDisconnectAlertManager.beginResetGracePeriod(appCtx)
            }
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${reactContext.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            } else {
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${reactContext.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            try {
                reactContext.startActivity(intent)
            } catch (_: Exception) {
                val fallback = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                reactContext.startActivity(fallback)
            }
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("ERR_OPEN_OVERLAY_SETTINGS", e.message, e)
        }
    }

    @ReactMethod
    fun openFullScreenIntentSettings(promise: Promise) {
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                Intent(
                    Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    Uri.parse("package:${reactContext.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            } else {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, reactContext.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            reactContext.startActivity(intent)
            promise.resolve(true)
        } catch (e: Exception) {
            try {
                val fallback = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, reactContext.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                reactContext.startActivity(fallback)
                promise.resolve(true)
            } catch (err: Exception) {
                promise.reject("ERR_OPEN_FSI_SETTINGS", err.message, err)
            }
        }
    }

    @ReactMethod
    fun openUsageAccessSettings(promise: Promise) {
        try {
            val intent = Intent(
                Settings.ACTION_USAGE_ACCESS_SETTINGS,
                Uri.parse("package:${reactContext.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                reactContext.startActivity(intent)
            } catch (_: Exception) {
                val fallback = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                reactContext.startActivity(fallback)
            }
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("ERR_OPEN_USAGE_ACCESS", e.message, e)
        }
    }

    @ReactMethod
    fun openNotificationSettings(promise: Promise) {
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, reactContext.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            } else {
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${reactContext.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            reactContext.startActivity(intent)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("ERR_OPEN_NOTIFICATION_SETTINGS", e.message, e)
        }
    }

    @ReactMethod
    fun getProtectionSummary(promise: Promise) {
        try {
            val summary = ProtectionCoordinator.getActivitySummary(reactContext.applicationContext)
            promise.resolve(EventBridge.protectionSummaryToWritableMap(summary))
        } catch (e: Exception) {
            promise.reject("ERR_GET_PROTECTION_SUMMARY", e.message, e)
        }
    }

    @ReactMethod
    fun dismissActiveOverlay(promise: Promise) {
        try {
            val summary = ProtectionCoordinator.dismissActiveOverlayFromUi(reactContext.applicationContext)
            promise.resolve(EventBridge.protectionSummaryToWritableMap(summary))
        } catch (e: Exception) {
            promise.reject("ERR_DISMISS_OVERLAY", e.message, e)
        }
    }

    @ReactMethod
    fun triggerOverlayTest(
        category: String,
        delayMs: Double,
        autoHideDurationMs: Double,
        promise: Promise
    ) {
        moduleScope.launch {
            try {
                val safeDelay = delayMs.toLong().coerceIn(0L, 15_000L)
                if (safeDelay > 0L) {
                    delay(safeDelay)
                }
                val summary = ProtectionCoordinator.triggerDiagnosticOverlayTest(
                    context = reactContext.applicationContext,
                    testCategory = category.ifBlank { "EXPLICIT" },
                    autoHideDurationMs = autoHideDurationMs.toLong().coerceIn(0L, 30_000L)
                )
                promise.resolve(EventBridge.protectionSummaryToWritableMap(summary))
            } catch (e: Exception) {
                promise.reject("ERR_TRIGGER_OVERLAY_TEST", e.message, e)
            }
        }
    }

    @ReactMethod
    fun getMonitoringStatus(promise: Promise) {
        try {
            promise.resolve(buildMonitoringStatusMap())
        } catch (e: Exception) {
            promise.reject("ERR_GET_STATUS", e.message, e)
        }
    }

    // ---------------------------------------------------------------------
    // Milestone 4: accountability, device administrator, managed-device state
    // ---------------------------------------------------------------------

    @ReactMethod
    fun getAccountabilityStatus(promise: Promise) {
        try {
            val status = AccountabilityManager.getStatus(reactContext.applicationContext)
            promise.resolve(EventBridge.accountabilityStatusToWritableMap(status))
        } catch (e: Exception) {
            promise.reject("ERR_ACCOUNTABILITY_STATUS", e.message, e)
        }
    }

    @ReactMethod
    fun enableAccountability(configJson: String, promise: Promise) {
        try {
            val obj = JSONObject(configJson)
            val config = AccountabilityConfig(
                durationType = obj.optString("durationType", "ONE_DAY"),
                customDays = obj.optInt("customDays", 1),
                pin = obj.optString("pin", ""),
                coolingOffMinutes = obj.optInt(
                    "coolingOffMinutes",
                    AccountabilityRules.DEFAULT_COOLING_OFF_MINUTES
                ),
                lockForLife = obj.optBoolean("lockForLife", false)
            )
            val result = AccountabilityManager.enable(config, reactContext.applicationContext)
            ProtectionHealthJobService.ensurePeriodicScheduled(reactContext.applicationContext)
            PermissionTamperObserver.start(reactContext.applicationContext)
            EventBridge.emitAccountabilityStatus(result.status)
            promise.resolve(EventBridge.enableResultToWritableMap(result))
        } catch (e: Exception) {
            promise.reject("ERR_ACCOUNTABILITY_ENABLE", e.message, e)
        }
    }

    @ReactMethod
    fun requestAccountabilityDeactivation(promise: Promise) {
        try {
            val status = AccountabilityManager.requestDeactivation(reactContext.applicationContext)
            EventBridge.emitAccountabilityStatus(status)
            promise.resolve(EventBridge.accountabilityStatusToWritableMap(status))
        } catch (e: Exception) {
            promise.reject("ERR_DEACTIVATION_REQUEST", e.message, e)
        }
    }

    @ReactMethod
    fun cancelAccountabilityDeactivation(promise: Promise) {
        try {
            val status = AccountabilityManager.cancelDeactivation(reactContext.applicationContext)
            EventBridge.emitAccountabilityStatus(status)
            promise.resolve(EventBridge.accountabilityStatusToWritableMap(status))
        } catch (e: Exception) {
            promise.reject("ERR_DEACTIVATION_CANCEL", e.message, e)
        }
    }

    @ReactMethod
    fun confirmAccountabilityDeactivation(secretInput: String, promise: Promise) {
        try {
            val status = AccountabilityManager.confirmDeactivation(
                secretInput,
                reactContext.applicationContext
            )
            EventBridge.emitAccountabilityStatus(status)
            promise.resolve(EventBridge.accountabilityStatusToWritableMap(status))
        } catch (e: Exception) {
            promise.reject("ERR_DEACTIVATION_CONFIRM", e.message, e)
        }
    }

    @ReactMethod
    fun setAccountabilityPin(pin: String, promise: Promise) {
        try {
            val status = AccountabilityManager.setPin(pin, reactContext.applicationContext)
            EventBridge.emitAccountabilityStatus(status)
            promise.resolve(EventBridge.accountabilityStatusToWritableMap(status))
        } catch (e: Exception) {
            promise.reject("ERR_ACCOUNTABILITY_PIN", e.message, e)
        }
    }

    @ReactMethod
    fun isDeviceAdminActive(promise: Promise) {
        try {
            promise.resolve(DeviceAdminController.isAdminActive(reactContext.applicationContext))
        } catch (e: Exception) {
            promise.reject("ERR_ADMIN_STATUS", e.message, e)
        }
    }

    @ReactMethod
    fun requestDeviceAdminActivation(promise: Promise) {
        try {
            val appCtx = reactContext.applicationContext
            if (DeviceAdminController.isAdminActive(appCtx)) {
                promise.resolve(true)
                return
            }
            val intent = DeviceAdminController.buildActivationIntent(appCtx)
            if (!DeviceAdminController.canResolve(intent, appCtx)) {
                promise.reject(
                    "ERR_ADMIN_ACTIVATION_UNAVAILABLE",
                    "This device does not expose Android device administrator activation."
                )
                return
            }
            val activity = reactContext.currentActivity
            if (activity == null) {
                promise.reject(
                    "ERR_NO_ACTIVITY",
                    "Unable to open Device Admin screen because no active window is attached."
                )
                return
            }
            pendingDeviceAdminPromise?.resolve(false)
            pendingDeviceAdminPromise = promise
            activity.runOnUiThread {
                try {
                    // MUST use startActivityForResult without FLAG_ACTIVITY_NEW_TASK or Android's
                    // DeviceAdminAdd immediately calls finish().
                    activity.startActivityForResult(intent, REQUEST_CODE_DEVICE_ADMIN)
                } catch (e: Exception) {
                    val p = pendingDeviceAdminPromise
                    pendingDeviceAdminPromise = null
                    p?.reject("ERR_ADMIN_ACTIVATION", e.message, e)
                }
            }
        } catch (e: Exception) {
            pendingDeviceAdminPromise = null
            promise.reject("ERR_ADMIN_ACTIVATION", e.message, e)
        }
    }

    @ReactMethod
    fun openDeviceAdminSettings(promise: Promise) {
        try {
            val intent = DeviceAdminController.openSettingsIntent(reactContext.applicationContext)
            reactContext.startActivity(intent)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("ERR_ADMIN_SETTINGS", e.message, e)
        }
    }

    @ReactMethod
    fun requestDeviceAdminDeactivation(promise: Promise) {
        try {
            val appCtx = reactContext.applicationContext
            if (!DeviceAdminController.isAdminActive(appCtx)) {
                promise.resolve(false)
                return
            }
            val intent = DeviceAdminController.buildDeactivationIntent(appCtx)
            if (DeviceAdminController.canResolve(intent, appCtx)) {
                reactContext.startActivity(intent)
            } else {
                reactContext.startActivity(DeviceAdminController.openSettingsIntent(appCtx))
            }
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("ERR_ADMIN_DEACTIVATION", e.message, e)
        }
    }

    @ReactMethod
    fun lockDeviceViaAdmin(promise: Promise) {
        try {
            promise.resolve(DeviceAdminController.lockNow(reactContext.applicationContext))
        } catch (e: Exception) {
            promise.reject("ERR_ADMIN_LOCK", e.message, e)
        }
    }

    @ReactMethod
    fun getManagedDeviceStatus(promise: Promise) {
        try {
            val state = DeviceAdminController.currentState(reactContext.applicationContext)
            promise.resolve(Arguments.createMap().apply {
                putBoolean("deviceOwnerActive", state.deviceOwnerActive)
                putBoolean("profileOwnerActive", state.profileOwnerActive)
                putBoolean("deviceAdminActive", state.deviceAdminActive)
                putBoolean("managedUninstallPolicyActive", state.managedUninstallPolicyActive)
                putBoolean("forceStopBlocked", state.forceStopBlocked)
                putBoolean("safeBootBlocked", state.safeBootBlocked)
                putString("adbProvisionCommand", state.adbProvisionCommand)
                putString(
                    "provisioningState",
                    if (state.deviceOwnerActive) {
                        "DEVICE_OWNER_ACTIVE"
                    } else if (state.profileOwnerActive) {
                        "PROFILE_OWNER_ACTIVE"
                    } else {
                        "NOT_ENROLLED"
                    }
                )
            })
        } catch (e: Exception) {
            promise.reject("ERR_MANAGED_STATUS", e.message, e)
        }
    }

    @ReactMethod
    fun applyDeviceOwnerProtection(promise: Promise) {
        try {
            val appCtx = reactContext.applicationContext
            if (!DeviceAdminController.isDeviceOwner(appCtx)) {
                promise.reject(
                    "ERR_NOT_DEVICE_OWNER",
                    "Screen Guard is not enrolled as Device Owner. Run the ADB provisioning command first."
                )
                return
            }
            DeviceAdminController.applyDeviceOwnerProtection(appCtx)
            val status = AccountabilityManager.getStatus(appCtx)
            EventBridge.emitAccountabilityStatus(status)
            promise.resolve(EventBridge.accountabilityStatusToWritableMap(status))
        } catch (e: Exception) {
            promise.reject("ERR_DEVICE_OWNER_APPLY", e.message, e)
        }
    }

    @ReactMethod
    fun clearDeviceOwnerProtection(promise: Promise) {
        try {
            val appCtx = reactContext.applicationContext
            if (AccountabilityManager.isLockForLifeActive(appCtx)) {
                promise.reject(
                    "ERR_LOCKED_FOR_LIFE",
                    "Lock for Life is active. OS Force-Stop & Uninstall Lock cannot be suspended."
                )
                return
            }
            if (AccountabilityManager.isLockActive(appCtx)) {
                promise.reject(
                    "ERR_PROTECTION_LOCKED",
                    "Unlock Protection Lock with your 5-minute Cool-Off + PIN before suspending OS Force-Stop Lock."
                )
                return
            }
            DeviceAdminController.clearDeviceOwnerProtection(appCtx)
            val status = AccountabilityManager.getStatus(appCtx)
            EventBridge.emitAccountabilityStatus(status)
            promise.resolve(EventBridge.accountabilityStatusToWritableMap(status))
        } catch (e: Exception) {
            promise.reject("ERR_DEVICE_OWNER_CLEAR", e.message, e)
        }
    }

    @ReactMethod
    fun removeDeviceOwner(promise: Promise) {
        try {
            val appCtx = reactContext.applicationContext
            if (AccountabilityManager.isLockForLifeActive(appCtx)) {
                promise.reject(
                    "ERR_LOCKED_FOR_LIFE",
                    "Lock for Life is active. Device Owner cannot be removed."
                )
                return
            }
            if (AccountabilityManager.isLockActive(appCtx)) {
                promise.reject(
                    "ERR_PROTECTION_LOCKED",
                    "Unlock Protection Lock with your 5-minute Cool-Off + PIN before removing Device Owner."
                )
                return
            }
            DeviceAdminController.removeDeviceOwner(appCtx)
            val status = AccountabilityManager.getStatus(appCtx)
            EventBridge.emitAccountabilityStatus(status)
            promise.resolve(EventBridge.accountabilityStatusToWritableMap(status))
        } catch (e: Exception) {
            promise.reject("ERR_DEVICE_OWNER_REMOVE", e.message, e)
        }
    }

    @ReactMethod
    fun setProtectionEnabled(enabled: Boolean, promise: Promise) {
        try {
            val appCtx = reactContext.applicationContext
            if (!enabled && AccountabilityManager.isLockForLifeActive(appCtx)) {
                promise.reject(
                    "ERR_LOCKED_FOR_LIFE",
                    "Lock for Life is active. Protection is permanently locked with an unrecoverable random password."
                )
                return
            }
            if (!enabled && AccountabilityManager.isLockActive(appCtx)) {
                promise.reject(
                    "ERR_PROTECTION_LOCKED",
                    "Uninstall Protection is active. Unlock with your PIN in the Protect tab first."
                )
                return
            }
            if (!enabled && !CoolOffGateManager.hasActiveUnlockPass(appCtx)) {
                promise.reject(
                    "ERR_COOL_OFF_REQUIRED",
                    "Wait 5 minutes in the Cool-Off Room before pausing protection."
                )
                return
            }
            val updated = LocalStorage.setProtectionEnabled(appCtx, enabled)
            ProtectionHealthJobService.ensurePeriodicScheduled(appCtx)
            if (!enabled) {
                CoolOffGateManager.consumeUnlockPass(appCtx)
                ProtectionCoordinator.onProtectionPaused(appCtx)
                EventBridge.emitAccountabilityStatus(AccountabilityManager.getStatus(appCtx))
            }
            val serviceConnected = ScreenGuardAccessibilityService.isServiceConnected()
            val permissionGranted = ScreenGuardAccessibilityService
                .isAccessibilityServiceEnabledInSettings(appCtx)

            MonitoringNotificationManager.updateStatusNotification(
                context = appCtx,
                active = enabled && serviceConnected,
                currentPackage = ScreenGuardAccessibilityService.currentForegroundPackage
            )

            LocalStorage.appendActivityLog(
                appCtx,
                ActivityLogRecord(
                    type = "SERVICE_STATE",
                    title = if (enabled) "Protection Enabled by User" else "Protection Paused by User",
                    detail = if (enabled) {
                        "Event-driven accessibility window observation resumed."
                    } else {
                        "Screenshot capture and classification paused."
                    },
                    packageName = ScreenGuardAccessibilityService.currentForegroundPackage
                )
            )

            EventBridge.emitServiceStatus(
                enabled = permissionGranted,
                connected = serviceConnected,
                monitoringActive = permissionGranted && serviceConnected && updated.protectionEnabled
            )

            promise.resolve(buildMonitoringStatusMap())
        } catch (e: Exception) {
            promise.reject("ERR_SET_PROTECTION", e.message, e)
        }
    }

    @ReactMethod
    fun getPreferences(promise: Promise) {
        try {
            val prefs = LocalStorage.getPreferences(reactContext.applicationContext)
            promise.resolve(preferencesToWritableMap(prefs))
        } catch (e: Exception) {
            promise.reject("ERR_GET_PREFS", e.message, e)
        }
    }

    @ReactMethod
    fun updatePreferences(prefsJson: String, promise: Promise) {
        try {
            val appCtx = reactContext.applicationContext
            var updated = LocalStorage.updatePreferencesFromJson(appCtx, prefsJson)
            if (!updated.protectionEnabled &&
                (AccountabilityManager.isLockForLifeActive(appCtx) ||
                    AccountabilityManager.isLockActive(appCtx) ||
                    !CoolOffGateManager.hasActiveUnlockPass(appCtx))
            ) {
                updated = LocalStorage.setProtectionEnabled(appCtx, true)
            }
            if (!updated.protectionEnabled) {
                CoolOffGateManager.consumeUnlockPass(appCtx)
                ProtectionCoordinator.onProtectionPaused(appCtx)
                EventBridge.emitAccountabilityStatus(AccountabilityManager.getStatus(appCtx))
            }
            val serviceConnected = ScreenGuardAccessibilityService.isServiceConnected()

            MonitoringNotificationManager.updateStatusNotification(
                context = appCtx,
                active = updated.protectionEnabled && serviceConnected,
                currentPackage = ScreenGuardAccessibilityService.currentForegroundPackage
            )

            promise.resolve(preferencesToWritableMap(updated))
        } catch (e: Exception) {
            promise.reject("ERR_UPDATE_PREFS", e.message, e)
        }
    }

    @ReactMethod
    fun getActivityLogs(limit: Double, promise: Promise) {
        try {
            val safeLimit = limit.toInt().coerceIn(1, 200)
            val logs = LocalStorage.getActivityLogs(
                reactContext.applicationContext,
                safeLimit
            )
            val arr = Arguments.createArray()
            logs.forEach { item ->
                arr.pushMap(activityLogToWritableMap(item))
            }
            promise.resolve(arr)
        } catch (e: Exception) {
            promise.reject("ERR_GET_LOGS", e.message, e)
        }
    }

    @ReactMethod
    fun clearActivityLogs(promise: Promise) {
        try {
            LocalStorage.clearActivityLogs(reactContext.applicationContext)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("ERR_CLEAR_LOGS", e.message, e)
        }
    }

    // ---------------------------------------------------------------------
    // In-App GitHub Releases OTA Updater
    // ---------------------------------------------------------------------

    @ReactMethod
    fun checkForAppUpdate(promise: Promise) {
        moduleScope.launch {
            try {
                val info = withContext(Dispatchers.IO) {
                    AppUpdateManager.checkForUpdate()
                }
                val map = Arguments.createMap().apply {
                    putString("currentVersion", info.currentVersion)
                    putString("latestVersion", info.latestVersion)
                    putBoolean("updateAvailable", info.updateAvailable)
                    putString("releaseTitle", info.releaseTitle)
                    putString("releaseNotes", info.releaseNotes)
                    putString("downloadUrl", info.downloadUrl)
                    putString("assetName", info.assetName)
                    putDouble("assetSizeBytes", info.assetSizeBytes.toDouble())
                    putString("releaseUrl", info.releaseUrl)
                    putString("publishedAt", info.publishedAt)
                }
                promise.resolve(map)
            } catch (e: Exception) {
                promise.reject("ERR_UPDATE_CHECK", e.message, e)
            }
        }
    }

    @ReactMethod
    fun downloadAndInstallUpdate(downloadUrl: String, assetName: String, promise: Promise) {
        moduleScope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    AppUpdateManager.downloadAndInstall(
                        context = reactContext.applicationContext,
                        downloadUrl = downloadUrl,
                        assetName = assetName
                    ) { pct, downloaded, total ->
                        EventBridge.emitUpdateDownloadProgress(pct, downloaded, total)
                    }
                }
                val map = Arguments.createMap().apply {
                    putString("status", outcome.status)
                    putString("message", outcome.message)
                    putString("filePath", outcome.filePath)
                }
                promise.resolve(map)
            } catch (e: Exception) {
                promise.reject("ERR_UPDATE_DOWNLOAD", e.message, e)
            }
        }
    }

    @ReactMethod
    fun canRequestPackageInstalls(promise: Promise) {
        try {
            promise.resolve(AppUpdateManager.canRequestPackageInstalls(reactContext.applicationContext))
        } catch (e: Exception) {
            promise.reject("ERR_INSTALL_PERM", e.message, e)
        }
    }

    @ReactMethod
    fun openInstallUnknownAppsSettings(promise: Promise) {
        try {
            AppUpdateManager.openInstallUnknownAppsSettings(reactContext.applicationContext)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("ERR_INSTALL_SETTINGS", e.message, e)
        }
    }

    // ---------------------------------------------------------------------
    // Cool-Off Room configuration & launcher
    // ---------------------------------------------------------------------

    @ReactMethod
    fun getCoolOffConfig(promise: Promise) {
        try {
            val ctx = reactContext.applicationContext
            val cfg = CoolOffConfigStore.load(ctx)
            val freq = TriggerFrequencyTracker.getState(ctx)
            promise.resolve(Arguments.createMap().apply {
                putInt("triggerThreshold", cfg.safeThreshold)
                putInt("detectionWindowMinutes", cfg.detectionWindowMinutes)
                putInt("defaultDurationMinutes", cfg.safeDurationMinutes)
                putString("audioCategory", cfg.audioCategory.name)
                putBoolean("audioMuted", cfg.audioMuted)
                putDouble("audioVolume", cfg.audioVolume.toDouble())
                putBoolean("isEscalated", freq.isEscalated)
                putInt("recentActivationCount", freq.recentActivationCount)
            })
        } catch (e: Exception) {
            promise.reject("ERR_COOLOFF_GET", e.message, e)
        }
    }

    @ReactMethod
    fun updateCoolOffConfig(patchJson: String, promise: Promise) {
        try {
            val ctx = reactContext.applicationContext
            val cfg = CoolOffConfigStore.updateFromJson(ctx, patchJson)
            val freq = TriggerFrequencyTracker.getState(ctx)
            promise.resolve(Arguments.createMap().apply {
                putInt("triggerThreshold", cfg.safeThreshold)
                putInt("detectionWindowMinutes", cfg.detectionWindowMinutes)
                putInt("defaultDurationMinutes", cfg.safeDurationMinutes)
                putString("audioCategory", cfg.audioCategory.name)
                putBoolean("audioMuted", cfg.audioMuted)
                putDouble("audioVolume", cfg.audioVolume.toDouble())
                putBoolean("isEscalated", freq.isEscalated)
                putInt("recentActivationCount", freq.recentActivationCount)
            })
        } catch (e: Exception) {
            promise.reject("ERR_COOLOFF_UPDATE", e.message, e)
        }
    }

    @ReactMethod
    fun openCoolOffRoom(durationMinutes: Double, promise: Promise) {
        try {
            val dur = durationMinutes.toInt().let { if (it in 1..60) it else null }
            ProtectionCoordinator.openCoolOffOverlayDirectly(
                context = reactContext.applicationContext,
                requestedDurationMinutes = dur,
                forceNewSession = false
            )
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("ERR_COOLOFF_OPEN", e.message, e)
        }
    }

    @ReactMethod
    fun openPauseUnlockCoolOffGate(purpose: String, promise: Promise) {
        try {
            val ctx = reactContext.applicationContext
            if (AccountabilityManager.isLockForLifeActive(ctx)) {
                promise.reject(
                    "ERR_LOCKED_FOR_LIFE",
                    "Lock for Life is active. Protection cannot be paused or unlocked."
                )
                return
            }
            ProtectionCoordinator.openPauseUnlockCoolOffGateOverlay(
                context = ctx,
                purpose = purpose.ifBlank { "PAUSE_PROTECTION" }
            )
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("ERR_COOLOFF_GATE_OPEN", e.message, e)
        }
    }

    // ---------------------------------------------------------------------
    // Behavioural Protection Engine (Optional Doomscroll Detection)
    // ---------------------------------------------------------------------

    private fun doomscrollConfigToMap(cfg: DoomscrollConfig): WritableMap {
        return Arguments.createMap().apply {
            putBoolean("enabled", cfg.enabled)
            putBoolean("tiktokEnabled", cfg.tiktokEnabled)
            putBoolean("instagramEnabled", cfg.instagramEnabled)
            putBoolean("facebookEnabled", cfg.facebookEnabled)
            putBoolean("xEnabled", cfg.xEnabled)
            putInt("intendedDurationMinutes", cfg.safeIntendedDurationMinutes)
            putBoolean("strictTimeLimitEnabled", cfg.strictTimeLimitEnabled)
            putInt("meaningfulBreakSeconds", cfg.meaningfulBreakSeconds)
            putInt("gentleReminderCooldownSeconds", cfg.gentleReminderCooldownSeconds)
            putInt("strongInterventionCooldownSeconds", cfg.strongInterventionCooldownSeconds)
        }
    }

    @ReactMethod
    fun getDoomscrollConfig(promise: Promise) {
        try {
            val cfg = BehaviouralProtectionCoordinator.getConfig(reactContext.applicationContext)
            promise.resolve(doomscrollConfigToMap(cfg))
        } catch (e: Exception) {
            promise.reject("ERR_DOOMSCROLL_GET_CFG", e.message, e)
        }
    }

    @ReactMethod
    fun updateDoomscrollConfig(patchJson: String, promise: Promise) {
        try {
            val cfg = BehaviouralProtectionCoordinator.updateConfigFromJson(
                reactContext.applicationContext,
                patchJson
            )
            promise.resolve(doomscrollConfigToMap(cfg))
        } catch (e: Exception) {
            promise.reject("ERR_DOOMSCROLL_UPDATE_CFG", e.message, e)
        }
    }

    @ReactMethod
    fun getDoomscrollStatus(promise: Promise) {
        try {
            val s = BehaviouralProtectionCoordinator.getLiveStatus(reactContext.applicationContext)
            promise.resolve(Arguments.createMap().apply {
                putBoolean("enabled", s.enabled)
                putString("activeAppPackage", s.activeAppPackage)
                putString("activeAppName", s.activeAppName)
                putString("feedContextType", s.feedContextType)
                putBoolean("isInConfirmedFeed", s.isInConfirmedFeed)
                putDouble("feedConfidence", s.feedConfidence.toDouble())
                putInt("activeDurationSeconds", s.activeDurationSeconds)
                putInt("videoTransitionCount", s.videoTransitionCount)
                putDouble("averageDwellSeconds", s.averageDwellSeconds.toDouble())
                putDouble("transitionsPerMinute", s.transitionsPerMinute.toDouble())
                putInt("reopeningCount", s.reopeningCount)
                putInt("riskScore", s.riskScore)
                putString("riskLevel", s.riskLevel)
                putString("lastInterventionLevel", s.lastInterventionLevel)
                putInt("intendedDurationMinutes", s.intendedDurationMinutes)
                putInt("totalSessionsToday", s.totalSessionsToday)
                putInt("totalActiveMinutesToday", s.totalActiveMinutesToday)
                putString("signalExplanation", s.signalExplanation)
            })
        } catch (e: Exception) {
            promise.reject("ERR_DOOMSCROLL_STATUS", e.message, e)
        }
    }

    // ---------------------------------------------------------------------
    // User-added Custom Blocked Porn Pages / Handles / Creator Names
    // ---------------------------------------------------------------------

    private fun stringListToWritableArray(items: List<String>): WritableArray {
        val arr = Arguments.createArray()
        items.forEach { arr.pushString(it) }
        return arr
    }

    @ReactMethod
    fun getCustomBlockedPages(promise: Promise) {
        try {
            val items = AdultAccountDirectory.getCustomBlockedPages(reactContext.applicationContext)
            promise.resolve(stringListToWritableArray(items))
        } catch (e: Exception) {
            promise.reject("ERR_BLOCKLIST_GET", e.message, e)
        }
    }

    @ReactMethod
    fun addCustomBlockedPage(entry: String, promise: Promise) {
        try {
            val updated = AdultAccountDirectory.addCustomBlockedPage(reactContext.applicationContext, entry)
            promise.resolve(stringListToWritableArray(updated))
        } catch (e: Exception) {
            promise.reject("ERR_BLOCKLIST_ADD", e.message, e)
        }
    }

    @ReactMethod
    fun removeCustomBlockedPage(entry: String, promise: Promise) {
        try {
            val updated = AdultAccountDirectory.removeCustomBlockedPage(reactContext.applicationContext, entry)
            promise.resolve(stringListToWritableArray(updated))
        } catch (e: Exception) {
            promise.reject("ERR_BLOCKLIST_REMOVE", e.message, e)
        }
    }

    // ---------------------------------------------------------------------
    // Milestone 5: user-approved local DNS content filter
    // ---------------------------------------------------------------------

    private fun dnsStatus(): DnsFilterStatus =
        DnsFilterState.status(reactContext.applicationContext)

    @ReactMethod
    fun getDnsFilterStatus(promise: Promise) {
        try {
            promise.resolve(EventBridge.dnsFilterStatusToWritableMap(dnsStatus()))
        } catch (e: Exception) {
            promise.reject("ERR_DNS_STATUS", e.message, e)
        }
    }

    /**
     * Opens Android's official VPN consent dialog via startActivityForResult (required so
     * ConfirmDialog sees getCallingPackage()) and automatically starts the DNS filter
     * immediately once approved. Resolves true if approved / already prepared, false if cancelled.
     */
    @ReactMethod
    fun requestDnsFilterPermission(promise: Promise) {
        try {
            val context = reactContext.applicationContext
            val intent = VpnService.prepare(context)
            if (intent == null) {
                DnsFilterState.saveConfig(
                    context,
                    DnsFilterState.loadConfig(context).copy(enabled = true),
                )
                DnsFilterVpnService.startIfPreparedAndEnabled(context)
                EventBridge.emitDnsFilterStatus(dnsStatus())
                promise.resolve(true)
                return
            }
            val activity = reactContext.currentActivity
            if (activity == null) {
                promise.reject(
                    "ERR_NO_ACTIVITY",
                    "Unable to open Android VPN consent dialog because no active window is attached.",
                )
                return
            }
            pendingVpnPermissionPromise?.resolve(false)
            pendingVpnPermissionPromise = promise
            activity.runOnUiThread {
                try {
                    // MUST use startActivityForResult without FLAG_ACTIVITY_NEW_TASK so Android's
                    // ConfirmDialog receives a valid calling package and displays the dialog.
                    activity.startActivityForResult(intent, REQUEST_CODE_VPN_PERMISSION)
                } catch (e: Exception) {
                    val p = pendingVpnPermissionPromise
                    pendingVpnPermissionPromise = null
                    p?.reject("ERR_DNS_PERMISSION", e.message, e)
                }
            }
        } catch (e: Exception) {
            pendingVpnPermissionPromise = null
            promise.reject("ERR_DNS_PERMISSION", e.message, e)
        }
    }

    @ReactMethod
    fun startDnsFilter(promise: Promise) {
        try {
            val context = reactContext.applicationContext
            if (VpnService.prepare(context) != null) {
                promise.reject(
                    "ERR_VPN_PERMISSION_REQUIRED",
                    "Approve the Android VPN dialog before starting the DNS filter.",
                )
                return
            }
            DnsFilterState.saveConfig(
                context,
                DnsFilterState.loadConfig(context).copy(enabled = true),
            )
            val intent = Intent(context, DnsFilterVpnService::class.java).apply {
                action = DnsFilterVpnService.ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            DnsFilterState.mark("FILTER_START_REQUESTED")
            // Do not claim ACTIVE until the VPN service confirms the tunnel is established.
            val status = dnsStatus()
            EventBridge.emitDnsFilterStatus(status)
            promise.resolve(EventBridge.dnsFilterStatusToWritableMap(status))
        } catch (e: Exception) {
            promise.reject("ERR_DNS_START", e.message, e)
        }
    }

    @ReactMethod
    fun stopDnsFilter(promise: Promise) {
        try {
            val context = reactContext.applicationContext
            if (AccountabilityManager.isLockActive(context)) {
                promise.reject(
                    "ERR_PROTECTION_LOCKED",
                    "Uninstall Protection is active. Unlock with your PIN in the Protect tab before stopping the DNS filter.",
                )
                return
            }
            DnsFilterState.saveConfig(
                context,
                DnsFilterState.loadConfig(context).copy(enabled = false),
            )
            val intent = Intent(context, DnsFilterVpnService::class.java).apply {
                action = DnsFilterVpnService.ACTION_STOP
            }
            context.startService(intent)
            DnsFilterState.serviceRunning = false
            val status = dnsStatus().copy(active = false)
            EventBridge.emitDnsFilterStatus(status)
            promise.resolve(EventBridge.dnsFilterStatusToWritableMap(status))
        } catch (e: Exception) {
            promise.reject("ERR_DNS_STOP", e.message, e)
        }
    }

    @ReactMethod
    fun updateDnsFilterConfig(configJson: String, promise: Promise) {
        try {
            val context = reactContext.applicationContext
            val obj = JSONObject(configJson)
            val current = DnsFilterState.loadConfig(context)
            val domains = mutableListOf<String>()
            val rawDomains = obj.optJSONArray("customDomains")
            if (rawDomains != null) {
                for (i in 0 until rawDomains.length()) {
                    DnsFilterState.normalizeDomain(rawDomains.optString(i, ""))
                        ?.let { domains.add(it) }
                }
            } else {
                domains.addAll(current.customDomains)
            }
            val whitelisted = mutableListOf<String>()
            val rawWhitelisted = obj.optJSONArray("whitelistedDomains")
            if (rawWhitelisted != null) {
                for (i in 0 until rawWhitelisted.length()) {
                    DnsFilterState.normalizeDomain(rawWhitelisted.optString(i, ""))
                        ?.let { whitelisted.add(it) }
                }
            } else {
                whitelisted.addAll(current.whitelistedDomains)
            }

            val distinctWhitelisted = whitelisted.distinct()
            val lockActive = AccountabilityManager.isLockActive(context)
            if (lockActive) {
                val newlyWhitelistedAdult = distinctWhitelisted.firstOrNull { domain ->
                    domain !in current.whitelistedDomains &&
                        com.paulfruitful.screenguard.dns.DnsStarterBlocklist.isKnownAdultDomain(domain)
                }
                if (newlyWhitelistedAdult != null) {
                    promise.reject(
                        "ERR_PROTECTION_LOCKED",
                        "Known adult domains ($newlyWhitelistedAdult) cannot be whitelisted while Uninstall Protection is locked.",
                    )
                    return
                }
            }
            val distinctBlocked = domains.distinct().filterNot { it in distinctWhitelisted }

            val profile = obj.optString("profile", current.profile)
            val rawHost = obj.optString("customHost", current.customHost).trim()
            val customHost = if (rawHost.isEmpty()) {
                ""
            } else {
                DnsFilterState.normalizeHost(rawHost)
                    ?: throw IllegalArgumentException(
                        "Enter a DNS hostname or IPv4 address without a URL prefix, path, or port.",
                    )
            }
            val next = DnsFilterConfig(
                enabled = current.enabled,
                profile = if (profile in DnsFilterProfiles.ALL) {
                    profile
                } else {
                    DnsFilterProfiles.CLOUDFLARE_FAMILY
                },
                customHost = customHost,
                customDomains = distinctBlocked,
                whitelistedDomains = distinctWhitelisted,
                useStarterList = obj.optBoolean("useStarterList", current.useStarterList),
            )
            DnsFilterState.saveConfig(context, next)
            DnsFilterState.mark("CONFIG_UPDATED")
            val status = dnsStatus()
            EventBridge.emitDnsFilterStatus(status)
            promise.resolve(EventBridge.dnsFilterStatusToWritableMap(status))
        } catch (e: Exception) {
            promise.reject("ERR_DNS_CONFIG", e.message, e)
        }
    }

    /**
     * Lists installed applications for the exclusion picker. Apps are returned with a
     * readable label, package name, and system-app flag so the UI can offer a searchable
     * list instead of making the user type package names. Screen Guard itself is omitted,
     * and nothing is transmitted off-device.
     */
    @ReactMethod
    fun getInstalledApps(promise: Promise) {
        try {
            val context = reactContext.applicationContext
            val pm = context.packageManager
            val selfPackage = context.packageName
            val seen = linkedMapOf<String, Triple<String, String, Boolean>>()
            // Query launchable apps via <queries> (no QUERY_ALL_PACKAGES permission needed)
            val launcherIntent = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            }
            val launchable = pm.queryIntentActivities(launcherIntent, android.content.pm.PackageManager.MATCH_ALL)
            for (ri in launchable) {
                val appInfo = ri.activityInfo?.applicationInfo ?: continue
                val packageName = appInfo.packageName ?: continue
                if (packageName == selfPackage || seen.containsKey(packageName)) continue
                val label = try {
                    pm.getApplicationLabel(appInfo).toString()
                } catch (_: Exception) {
                    packageName
                }
                val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                    (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                seen[packageName] = Triple(packageName, label, isSystem)
            }
            val installed = pm.getInstalledPackages(0)
            for (pkgInfo in installed) {
                val packageName = pkgInfo.packageName ?: continue
                if (packageName == selfPackage || seen.containsKey(packageName)) {
                    continue
                }
                val appInfo = pkgInfo.applicationInfo ?: continue
                val label = try {
                    pm.getApplicationLabel(appInfo).toString()
                } catch (_: Exception) {
                    packageName
                }
                val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                    (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                seen[packageName] = Triple(packageName, label, isSystem)
            }
            val entries = seen.values.toMutableList()
            // User apps first, then alphabetical by label (case-insensitive).
            entries.sortWith(
                compareBy<Triple<String, String, Boolean>> { it.third }
                    .thenBy { it.second.lowercase() }
                    .thenBy { it.first }
            )
            val result = Arguments.createArray()
            entries.forEach { (packageName, label, isSystem) ->
                val isProtected = com.paulfruitful.screenguard.protection.ProtectedAppPolicy.isNonExcludable(
                    context,
                    packageName
                )
                result.pushMap(Arguments.createMap().apply {
                    putString("packageName", packageName)
                    putString("label", label)
                    putBoolean("isSystem", isSystem)
                    putBoolean("isProtected", isProtected)
                })
            }
            promise.resolve(result)
        } catch (e: Exception) {
            promise.reject("ERR_GET_INSTALLED_APPS", e.message, e)
        }
    }

    @ReactMethod
    fun getCompatibilityRecords(promise: Promise) {
        try {
            val list = LocalStorage.getCompatibilityRecords(reactContext.applicationContext)
            promise.resolve(compatibilityListToWritableArray(list))
        } catch (e: Exception) {
            promise.reject("ERR_GET_COMPAT", e.message, e)
        }
    }

    @ReactMethod
    fun updateCompatibilityRecord(recordJson: String, promise: Promise) {
        try {
            val updated = LocalStorage.updateCompatibilityRecordFromJson(
                reactContext.applicationContext,
                recordJson
            )
            promise.resolve(compatibilityListToWritableArray(updated))
        } catch (e: Exception) {
            promise.reject("ERR_UPDATE_COMPAT", e.message, e)
        }
    }

    @ReactMethod
    fun triggerManualScreenshot(
        delayMs: Double,
        holdInMemoryPreview: Boolean,
        promise: Promise
    ) {
        moduleScope.launch {
            try {
                val activeService = ScreenGuardAccessibilityService.getActiveInstance()
                if (activeService == null) {
                    val disconnected = ProcessedScreenshotOutcome(
                        succeeded = false,
                        originalWidth = 0,
                        originalHeight = 0,
                        processedWidth = 0,
                        processedHeight = 0,
                        captureDurationMs = 0L,
                        processingDurationMs = 0L,
                        captureMethod = "MANUAL_DIAGNOSTIC",
                        packageName = ScreenGuardAccessibilityService.currentForegroundPackage,
                        windowId = ScreenGuardAccessibilityService.currentWindowId,
                        errorCode = "SERVICE_DISCONNECTED",
                        classificationResult = null,
                        debugPreviewBase64 = null
                    )
                    BufferReleaseTracker.recordCaptureFailure(
                        "MANUAL_DIAGNOSTIC",
                        "SERVICE_DISCONNECTED"
                    )
                    LocalStorage.appendActivityLog(
                        reactContext.applicationContext,
                        ActivityLogRecord(
                            type = "SCREENSHOT_FAILURE",
                            title = "Diagnostic Capture Failed (SERVICE_DISCONNECTED)",
                            detail = "Enable Screen Guard in Android Accessibility Settings before capturing.",
                            packageName = "com.paulfruitful.screenguard",
                            errorCode = "SERVICE_DISCONNECTED",
                            captureMethod = "MANUAL_DIAGNOSTIC"
                        )
                    )
                    promise.resolve(debugPreviewOutcomeToMap(disconnected))
                    return@launch
                }

                if (!holdInMemoryPreview) {
                    ScreenshotProcessor.clearVolatileDebugPreview()
                }

                val outcome = activeService.executeObservationPipeline(
                    delayMs = delayMs.toLong().coerceIn(0L, 10_000L),
                    holdInMemoryPreview = holdInMemoryPreview,
                    bypassSelfExclusion = true
                )
                promise.resolve(debugPreviewOutcomeToMap(outcome))
            } catch (e: Exception) {
                promise.reject("ERR_MANUAL_CAPTURE", e.message, e)
            }
        }
    }

    @ReactMethod
    fun getInMemoryDebugPreview(promise: Promise) {
        try {
            val preview = ScreenshotProcessor.getVolatileDebugPreview()
            if (preview != null) {
                promise.resolve(debugPreviewOutcomeToMap(preview))
            } else {
                val empty = Arguments.createMap().apply {
                    putBoolean("captured", false)
                    putNull("base64Jpeg")
                    putInt("originalWidth", 0)
                    putInt("originalHeight", 0)
                    putInt("previewWidth", 0)
                    putInt("previewHeight", 0)
                    putDouble("captureDurationMs", 0.0)
                    putDouble("processingDurationMs", 0.0)
                    putString("captureMethod", "NONE")
                    putString("packageName", "None")
                    putInt("windowId", -1)
                    putString("errorCode", "NO_PREVIEW_HELD")
                    putBoolean("buffersReleased", true)
                }
                promise.resolve(empty)
            }
        } catch (e: Exception) {
            promise.reject("ERR_GET_PREVIEW", e.message, e)
        }
    }

    @ReactMethod
    fun clearInMemoryDebugPreview(promise: Promise) {
        try {
            ScreenshotProcessor.clearVolatileDebugPreview()
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("ERR_CLEAR_PREVIEW", e.message, e)
        }
    }

    @ReactMethod
    fun runDebounceStressTest(
        burstCount: Double,
        intervalMs: Double,
        promise: Promise
    ) {
        try {
            val safeBurst = burstCount.toInt().coerceIn(2, 200)
            val safeInterval = intervalMs.toLong().coerceIn(1L, 500L)
            val service = ScreenGuardAccessibilityService.getActiveInstance()
            val prefs = LocalStorage.getPreferences(reactContext.applicationContext)

            val result = service?.runDebouncerBurstTest(safeBurst, safeInterval)
                ?: fallbackDebouncer.runBurstSimulation(
                    burstCount = safeBurst,
                    intervalMs = safeInterval,
                    debounceWindowMs = prefs.debounceDelayMs
                )

            LocalStorage.appendActivityLog(
                reactContext.applicationContext,
                ActivityLogRecord(
                    type = "SERVICE_STATE",
                    title = "Event Debouncer Burst Test Passed",
                    detail = "Fired ${result.burstCount} rapid events (${safeInterval}ms apart, ${result.debounceWindowMs}ms window): ${result.acceptedCount} accepted, ${result.suppressedCount} suppressed.",
                    packageName = ScreenGuardAccessibilityService.currentForegroundPackage,
                    durationMs = result.elapsedMs
                )
            )

            val map = Arguments.createMap().apply {
                putInt("burstCount", result.burstCount)
                putDouble("debounceWindowMs", result.debounceWindowMs.toDouble())
                putInt("acceptedCount", result.acceptedCount)
                putInt("suppressedCount", result.suppressedCount)
                putDouble("elapsedMs", result.elapsedMs.toDouble())
            }
            promise.resolve(map)
        } catch (e: Exception) {
            promise.reject("ERR_DEBOUNCE_TEST", e.message, e)
        }
    }

    @ReactMethod
    fun simulateServiceDisconnectionTest(promise: Promise) {
        try {
            ScreenGuardAccessibilityService.runDisconnectionRecoveryDrill(
                reactContext.applicationContext
            )
            promise.resolve(buildMonitoringStatusMap())
        } catch (e: Exception) {
            promise.reject("ERR_DISCONNECT_TEST", e.message, e)
        }
    }

    @ReactMethod
    fun initializeModel(promise: Promise) {
        moduleScope.launch {
            try {
                DetectionEngine.ensureModelLoaded(reactContext.applicationContext)
                promise.resolve(buildMonitoringStatusMap())
            } catch (e: Exception) {
                promise.reject("ERR_MODEL_INIT", e.message, e)
            }
        }
    }

    @ReactMethod
    fun getEvaluationSamples(promise: Promise) {
        try {
            val samples = ClassifierEvaluator.listEvaluationSamples(reactContext.applicationContext)
            val arr = Arguments.createArray()
            samples.forEach { s ->
                arr.pushMap(
                    Arguments.createMap().apply {
                        putString("id", s.id)
                        putString("fileName", s.fileName)
                        putString("split", s.split)
                        putString("expectedGroup", s.expectedGroup)
                        putBoolean("isPositiveGroundTruth", s.isPositiveGroundTruth)
                        putString("categoryLabel", s.categoryLabel)
                        putString("description", s.description)
                    }
                )
            }
            promise.resolve(arr)
        } catch (e: Exception) {
            promise.reject("ERR_GET_EVAL_SAMPLES", e.message, e)
        }
    }

    @ReactMethod
    fun classifyEvaluationSample(sampleId: String, promise: Promise) {
        moduleScope.launch {
            try {
                val res = ClassifierEvaluator.classifySingleSample(
                    context = reactContext.applicationContext,
                    sampleId = sampleId,
                    includePreviewBase64 = true
                )
                if (res == null) {
                    promise.reject("ERR_SAMPLE_NOT_FOUND", "Sample $sampleId not found")
                    return@launch
                }
                promise.resolve(singleSampleEvalToMap(res))
            } catch (e: Exception) {
                promise.reject("ERR_CLASSIFY_SAMPLE", e.message, e)
            }
        }
    }

    @ReactMethod
    fun runFullModelEvaluation(includeDelegateBenchmark: Boolean, promise: Promise) {
        moduleScope.launch {
            try {
                val report = ClassifierEvaluator.runFullEvaluationSuite(
                    context = reactContext.applicationContext,
                    includeDelegateBenchmark = includeDelegateBenchmark
                )
                LocalStorage.appendActivityLog(
                    reactContext.applicationContext,
                    ActivityLogRecord(
                        type = "CLASSIFICATION_COMPLETED",
                        title = "On-Device LiteRT Evaluation Suite Completed",
                        detail = "Test Split (n=${report.testSplitMetrics.totalSamples}): Precision ${"%.1f".format(report.testSplitMetrics.precision * 100f)}% · Recall ${"%.1f".format(report.testSplitMetrics.recall * 100f)}% · FPR ${"%.1f".format(report.testSplitMetrics.falsePositiveRate * 100f)}% · F1 ${"%.2f".format(report.testSplitMetrics.f1Score)} · Avg ${"%.1f".format(report.avgLatencyMs)}ms (P95 ${report.p95LatencyMs}ms)",
                        packageName = "com.paulfruitful.screenguard",
                        durationMs = report.p50LatencyMs
                    )
                )
                promise.resolve(fullEvaluationReportToMap(report))
            } catch (e: Exception) {
                promise.reject("ERR_FULL_EVAL", e.message, e)
            }
        }
    }

    private fun buildMonitoringStatusMap(): WritableMap {
        val appCtx = reactContext.applicationContext
        val prefs = LocalStorage.getPreferences(appCtx)
        val permissionGranted = ScreenGuardAccessibilityService
            .isAccessibilityServiceEnabledInSettings(appCtx)
        val overlayPermissionGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            Settings.canDrawOverlays(appCtx)
        val postNotificationsGranted = try {
            NotificationManagerCompat.from(appCtx).areNotificationsEnabled()
        } catch (_: Exception) {
            true
        }
        val canUseFullScreenIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.canUseFullScreenIntent() ?: true
            } catch (_: Exception) {
                true
            }
        } else {
            true
        }
        val usageStatsPermissionGranted = ForegroundSettingsDetector.hasUsageStatsPermission(appCtx)
        val batteryOptIgnored = isBatteryOptimizationEffectivelyIgnored(appCtx)
        val autostartEnabled = isAutostartEffectivelyEnabled(appCtx)
        val serviceConnected = ScreenGuardAccessibilityService.isServiceConnected()
        val monitoringActive = permissionGranted && serviceConnected && prefs.protectionEnabled
        val latestClassification = DetectionEngine.getLatestResult()
        val activeClassifier = DetectionEngine.getActiveClassifier()
        val temporalSnap = TemporalDecisionEngine.getSnapshot()
        val protectionSummary = ProtectionCoordinator.getActivitySummary(appCtx)

        val diagMap = Arguments.createMap().apply {
            putInt("hardwareBuffersAllocated", BufferReleaseTracker.getHardwareBuffersAllocated())
            putInt("hardwareBuffersClosed", BufferReleaseTracker.getHardwareBuffersClosed())
            putInt("bitmapsAllocated", BufferReleaseTracker.getBitmapsAllocated())
            putInt("bitmapsRecycled", BufferReleaseTracker.getBitmapsRecycled())
            putInt("activeInMemoryBuffers", BufferReleaseTracker.getActiveInMemoryBuffers())
            putBoolean("hasInMemoryDebugPreview", BufferReleaseTracker.hasInMemoryDebugPreview())
            putString("lastCaptureMethod", BufferReleaseTracker.lastCaptureMethod)
            putString("lastErrorCode", BufferReleaseTracker.lastErrorCode)
            putInt("lastOriginalWidth", BufferReleaseTracker.lastOriginalWidth)
            putInt("lastOriginalHeight", BufferReleaseTracker.lastOriginalHeight)
            putInt("lastProcessedWidth", BufferReleaseTracker.lastProcessedWidth)
            putInt("lastProcessedHeight", BufferReleaseTracker.lastProcessedHeight)
            putDouble("lastCaptureDurationMs", BufferReleaseTracker.getLastCaptureDurationMs().toDouble())
            putDouble("lastClassificationDurationMs", BufferReleaseTracker.getLastClassificationDurationMs().toDouble())
            putInt("debounceEventsReceived", BufferReleaseTracker.getDebounceEventsReceived())
            putInt("debounceEventsAccepted", BufferReleaseTracker.getDebounceEventsAccepted())
            putInt("debounceEventsSuppressed", BufferReleaseTracker.getDebounceEventsSuppressed())
            putInt("serviceDisconnectCount", BufferReleaseTracker.getServiceDisconnectCount())
            putInt("serviceReconnectCount", BufferReleaseTracker.getServiceReconnectCount())
        }

        return Arguments.createMap().apply {
            putBoolean("accessibilityPermissionGranted", permissionGranted)
            putBoolean("overlayPermissionGranted", overlayPermissionGranted)
            putBoolean("postNotificationsGranted", postNotificationsGranted)
            putBoolean("canUseFullScreenIntent", canUseFullScreenIntent)
            putBoolean("usageStatsPermissionGranted", usageStatsPermissionGranted)
            putBoolean("batteryOptimizationIgnored", batteryOptIgnored)
            putBoolean("isOemAutostartRecommended", isOemAutostartDevice())
            putBoolean("autostartEnabled", autostartEnabled)
            putBoolean("serviceConnected", serviceConnected)
            putBoolean("protectionEnabled", prefs.protectionEnabled)
            putBoolean("monitoringActive", monitoringActive)
            putString("sensitivityMode", prefs.sensitivityMode)
            putMap(
                "protectionSummary",
                EventBridge.protectionSummaryToWritableMap(protectionSummary)
            )
            putString("currentForegroundPackage", ScreenGuardAccessibilityService.currentForegroundPackage)
            putString("currentForegroundAppLabel", ScreenGuardAccessibilityService.currentForegroundAppLabel)
            putInt("currentWindowId", ScreenGuardAccessibilityService.currentWindowId)
            putInt("androidSdkInt", Build.VERSION.SDK_INT)
            putString("androidRelease", Build.VERSION.RELEASE ?: "Unknown")
            putString("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
            putBoolean("supportsTakeScreenshot", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            putBoolean(
                "supportsTakeScreenshotOfWindow",
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            )
            putString("lastScreenshotStatus", ScreenGuardAccessibilityService.lastScreenshotStatus)
            putDouble(
                "lastScreenshotTimestamp",
                ScreenGuardAccessibilityService.lastScreenshotTimestamp.toDouble()
            )
            putInt("lastScreenshotWidth", BufferReleaseTracker.lastOriginalWidth)
            putInt("lastScreenshotHeight", BufferReleaseTracker.lastOriginalHeight)
            putDouble(
                "lastScreenshotDurationMs",
                BufferReleaseTracker.getLastCaptureDurationMs().toDouble()
            )
            putString("lastScreenshotMethod", BufferReleaseTracker.lastCaptureMethod)
            putString("lastScreenshotErrorCode", BufferReleaseTracker.lastErrorCode)
            putInt("totalScreenshotsCaptured", BufferReleaseTracker.getTotalScreenshotsCaptured())
            putInt("totalScreenshotFailures", BufferReleaseTracker.getTotalScreenshotFailures())
            putInt("totalDetections", DetectionEngine.getTotalDetections())
            putInt("totalConfirmedInterventions", DetectionEngine.getTotalConfirmedInterventions())
            // Milestone 2 Classifier & Temporal Decision Telemetry
            putBoolean("modelLoaded", activeClassifier.isModelLoaded())
            putString("modelId", activeClassifier.modelId)
            putString("modelVersion", activeClassifier.modelVersion)
            putDouble("modelSizeBytes", activeClassifier.getModelSizeBytes().toDouble())
            putDouble("modelInitDurationMs", activeClassifier.getInitializationDurationMs().toDouble())
            putString("activeDelegate", activeClassifier.getActiveDelegateName())
            putString("inputTensorSpec", activeClassifier.getInputTensorSpec())
            putString("outputTensorSpec", activeClassifier.getOutputTensorSpec())
            putString("temporalState", temporalSnap.state.name)
            putDouble("smoothedExplicitScore", temporalSnap.smoothedExplicitScore.toDouble())
            putDouble("smoothedNudityScore", temporalSnap.smoothedNudityScore.toDouble())
            putDouble("smoothedSafeScore", temporalSnap.smoothedSafeScore.toDouble())
            putInt("totalFramesClassified", temporalSnap.totalFramesClassified)
            putInt("explicitDetections", temporalSnap.explicitDetections)
            putInt("nudityDetections", temporalSnap.nudityDetections)
            putInt("sexualActivityDetections", temporalSnap.sexualActivityDetections)
            putInt("suggestiveDetections", temporalSnap.suggestiveDetections)
            putInt("nonExplicitDetections", temporalSnap.nonExplicitDetections)
            putInt("safeClassifications", temporalSnap.safeClassifications)
            putInt("uncertainClassifications", temporalSnap.uncertainClassifications)
            putInt("duplicateFramesSkipped", temporalSnap.duplicateFramesSkipped)
            putInt("obsoleteFramesDropped", temporalSnap.obsoleteFramesDropped)
            if (latestClassification != null) {
                putMap(
                    "latestClassification",
                    EventBridge.classificationResultToWritableMap(latestClassification)
                )
            } else {
                putNull("latestClassification")
            }
            putMap("bufferDiagnostics", diagMap)
            val health = ServiceHealthMonitor.snapshot(appCtx)
            putMap(
                "serviceHealth",
                Arguments.createMap().apply {
                    putString("healthState", health.healthState)
                    putDouble("uptimeMs", health.uptimeMs.toDouble())
                    putInt("consecutiveCaptureFailures", health.consecutiveCaptureFailures)
                    putInt("consecutiveWindowApiFailures", health.consecutiveWindowApiFailures)
                    putBoolean("windowApiCircuitOpen", health.windowApiCircuitOpen)
                    putInt("inferenceTimeouts", health.inferenceTimeouts)
                    putInt("lowMemoryTrims", health.lowMemoryTrims)
                    putDouble("javaHeapUsedKb", health.javaHeapUsedKb.toDouble())
                    putDouble("nativeHeapUsedKb", health.nativeHeapUsedKb.toDouble())
                    putDouble("totalPssKb", health.totalPssKb.toDouble())
                    putString("lastRecoveryAction", health.lastRecoveryAction)
                }
            )
            val tele = PipelineTelemetry.snapshot()
            putMap(
                "pipelineTelemetry",
                Arguments.createMap().apply {
                    putInt("frames", tele.frames)
                    putDouble("captureP50Ms", tele.capture.p50.toDouble())
                    putDouble("captureP95Ms", tele.capture.p95.toDouble())
                    putDouble("preprocessP50Ms", tele.preprocess.p50.toDouble())
                    putDouble("preprocessP95Ms", tele.preprocess.p95.toDouble())
                    putDouble("stage1P50Ms", tele.stage1.p50.toDouble())
                    putDouble("stage1P95Ms", tele.stage1.p95.toDouble())
                    putDouble("inferenceP50Ms", tele.inference.p50.toDouble())
                    putDouble("inferenceP95Ms", tele.inference.p95.toDouble())
                    putDouble("decisionP50Ms", tele.decision.p50.toDouble())
                    putDouble("captureToPredictionP50Ms", tele.captureToPrediction.p50.toDouble())
                    putDouble("captureToPredictionP95Ms", tele.captureToPrediction.p95.toDouble())
                    putDouble("eventToDecisionP50Ms", tele.eventToDecision.p50.toDouble())
                    putDouble("eventToDecisionP95Ms", tele.eventToDecision.p95.toDouble())
                    putDouble("droppedObsoleteTriggers", tele.droppedObsoleteTriggers.toDouble())
                }
            )
        }
    }

    private fun singleSampleEvalToMap(res: SingleSampleEvalResult): WritableMap {
        return Arguments.createMap().apply {
            putMap(
                "sample",
                Arguments.createMap().apply {
                    putString("id", res.sample.id)
                    putString("fileName", res.sample.fileName)
                    putString("split", res.sample.split)
                    putString("expectedGroup", res.sample.expectedGroup)
                    putBoolean("isPositiveGroundTruth", res.sample.isPositiveGroundTruth)
                    putString("categoryLabel", res.sample.categoryLabel)
                    putString("description", res.sample.description)
                }
            )
            putMap(
                "classification",
                EventBridge.classificationResultToWritableMap(res.classification)
            )
            if (res.baselineClassification != null) {
                putMap(
                    "baselineClassification",
                    EventBridge.classificationResultToWritableMap(res.baselineClassification)
                )
            } else {
                putNull("baselineClassification")
            }
            putBoolean("predictedPositive", res.predictedPositive)
            putBoolean("baselinePredictedPositive", res.baselinePredictedPositive)
            putBoolean("isCorrectBinary", res.isCorrectBinary)
            putBoolean("isFalsePositive", res.isFalsePositive)
            putBoolean("isFalseNegative", res.isFalseNegative)
            if (res.previewBase64 != null) {
                putString("previewBase64", res.previewBase64)
            } else {
                putNull("previewBase64")
            }
        }
    }

    private fun splitMetricsToMap(m: SplitEvaluationMetrics): WritableMap {
        return Arguments.createMap().apply {
            putString("splitName", m.splitName)
            putInt("totalSamples", m.totalSamples)
            putInt("truePositives", m.truePositives)
            putInt("falsePositives", m.falsePositives)
            putInt("trueNegatives", m.trueNegatives)
            putInt("falseNegatives", m.falseNegatives)
            putInt("uncertainCount", m.uncertainCount)
            putDouble("uncertainRate", m.uncertainRate.toDouble())
            putDouble("precision", m.precision.toDouble())
            putDouble("recall", m.recall.toDouble())
            putDouble("falsePositiveRate", m.falsePositiveRate.toDouble())
            putDouble("falseNegativeRate", m.falseNegativeRate.toDouble())
            putDouble("f1Score", m.f1Score.toDouble())
            putDouble("accuracy", m.accuracy.toDouble())
        }
    }

    private fun delegateBenchmarkToMap(b: DelegateBenchmarkResult): WritableMap {
        return Arguments.createMap().apply {
            putString("delegateName", b.delegateName)
            putBoolean("supported", b.supported)
            putDouble("initDurationMs", b.initDurationMs.toDouble())
            putDouble("avgLatencyMs", b.avgLatencyMs.toDouble())
            putDouble("p50LatencyMs", b.p50LatencyMs.toDouble())
            putDouble("p95LatencyMs", b.p95LatencyMs.toDouble())
            putDouble("minLatencyMs", b.minLatencyMs.toDouble())
            putDouble("maxLatencyMs", b.maxLatencyMs.toDouble())
            if (b.error != null) {
                putString("error", b.error)
            } else {
                putNull("error")
            }
        }
    }

    private fun fullEvaluationReportToMap(r: FullEvaluationReport): WritableMap {
        val samplesArr = Arguments.createArray()
        r.sampleResults.forEach { item ->
            samplesArr.pushMap(singleSampleEvalToMap(item))
        }
        return Arguments.createMap().apply {
            putString("modelId", r.modelId)
            putString("modelVersion", r.modelVersion)
            putDouble("modelSizeBytes", r.modelSizeBytes.toDouble())
            putDouble("initDurationMs", r.initDurationMs.toDouble())
            putString("inputTensorSpec", r.inputTensorSpec)
            putString("outputTensorSpec", r.outputTensorSpec)
            putString("activeDelegate", r.activeDelegate)
            putDouble("thresholdUsed", r.thresholdUsed.toDouble())
            putMap("testSplitMetrics", splitMetricsToMap(r.testSplitMetrics))
            putMap("baselineTestSplitMetrics", splitMetricsToMap(r.baselineTestSplitMetrics))
            putMap("validationSplitMetrics", splitMetricsToMap(r.validationSplitMetrics))
            putMap("baselineValidationSplitMetrics", splitMetricsToMap(r.baselineValidationSplitMetrics))
            putMap("overallMetrics", splitMetricsToMap(r.overallMetrics))
            putMap("baselineOverallMetrics", splitMetricsToMap(r.baselineOverallMetrics))
            val preprocArr = Arguments.createArray()
            r.preprocessingBenchmarks.forEach { pb ->
                preprocArr.pushMap(
                    Arguments.createMap().apply {
                        putString("modeName", pb.modeName)
                        putInt("lowLightSamplesEvaluated", pb.lowLightSamplesEvaluated)
                        putDouble("recallOnLowLightPositives", pb.recallOnLowLightPositives.toDouble())
                        putDouble("fprOnOrdinaryDarkScenes", pb.fprOnOrdinaryDarkScenes.toDouble())
                        putInt("uncertainCount", pb.uncertainCount)
                        putDouble("avgLatencyMs", pb.avgLatencyMs.toDouble())
                    }
                )
            }
            putArray("preprocessingBenchmarks", preprocArr)
            putDouble("avgLatencyMs", r.avgLatencyMs.toDouble())
            putDouble("p50LatencyMs", r.p50LatencyMs.toDouble())
            putDouble("p95LatencyMs", r.p95LatencyMs.toDouble())
            putDouble("minLatencyMs", r.minLatencyMs.toDouble())
            putDouble("maxLatencyMs", r.maxLatencyMs.toDouble())
            putDouble("nativeHeapAllocatedKb", r.nativeHeapAllocatedKb.toDouble())
            putDouble("javaHeapAllocatedKb", r.javaHeapAllocatedKb.toDouble())
            if (r.cpuBenchmark != null) {
                putMap("cpuBenchmark", delegateBenchmarkToMap(r.cpuBenchmark))
            } else {
                putNull("cpuBenchmark")
            }
            if (r.nnapiBenchmark != null) {
                putMap("nnapiBenchmark", delegateBenchmarkToMap(r.nnapiBenchmark))
            } else {
                putNull("nnapiBenchmark")
            }
            putArray("sampleResults", samplesArr)
            putDouble("timestamp", r.timestamp.toDouble())
        }
    }

    private fun preferencesToWritableMap(prefs: UserPreferencesData): WritableMap {
        val excludedArr = Arguments.createArray()
        prefs.excludedPackages.forEach { pkg -> excludedArr.pushString(pkg) }
        return Arguments.createMap().apply {
            putBoolean("protectionEnabled", prefs.protectionEnabled)
            putArray("excludedPackages", excludedArr)
            putDouble("samplingIntervalMs", prefs.samplingIntervalMs.toDouble())
            putDouble("debounceDelayMs", prefs.debounceDelayMs.toDouble())
            putBoolean("preferWindowCapture", prefs.preferWindowCapture)
            putDouble("confidenceThreshold", prefs.confidenceThreshold.toDouble())
            putInt("confirmationFramesRequired", prefs.confirmationFramesRequired)
            putString("interventionBehavior", prefs.interventionBehavior)
            putString("sensitivityMode", prefs.sensitivityMode)
            putBoolean("interveneOnSuggestiveInStrict", prefs.interveneOnSuggestiveInStrict)
            putBoolean("allowManualDismiss", prefs.allowManualDismiss)
            putInt("dismissCooldownSeconds", prefs.dismissCooldownSeconds)
            putString("mockClassifierProfile", prefs.mockClassifierProfile)
            putBoolean("allowSelfPackageInDiagnostics", prefs.allowSelfPackageInDiagnostics)
        }
    }

    private fun activityLogToWritableMap(item: ActivityLogRecord): WritableMap {
        return Arguments.createMap().apply {
            putString("id", item.id)
            putString("type", item.type)
            putString("title", item.title)
            putString("detail", item.detail)
            putString("packageName", item.packageName)
            putDouble("timestamp", item.timestamp.toDouble())
            putDouble("durationMs", item.durationMs.toDouble())
            putInt("width", item.width)
            putInt("height", item.height)
            putString("errorCode", item.errorCode)
            putString("captureMethod", item.captureMethod)
            if (item.category.isNotEmpty()) {
                putString("category", item.category)
            }
            putDouble("nudityScore", item.nudityScore.toDouble())
            putDouble("explicitScore", item.explicitScore.toDouble())
            putDouble("suggestiveScore", item.suggestiveScore.toDouble())
            putDouble("safeScore", item.safeScore.toDouble())
            putBoolean("confirmedIntervention", item.confirmedIntervention)
        }
    }

    private fun compatibilityListToWritableArray(
        list: List<AppCompatibilityEntry>
    ): WritableArray {
        val arr = Arguments.createArray()
        list.forEach { item ->
            val map = Arguments.createMap().apply {
                putString("packageName", item.packageName)
                putString("displayName", item.displayName)
                putString("category", item.category)
                putString("outcome", item.outcome)
                if (item.lastTestedAt != null) {
                    putDouble("lastTestedAt", item.lastTestedAt.toDouble())
                } else {
                    putNull("lastTestedAt")
                }
                putString("captureMethod", item.captureMethod)
                putString("resolution", item.resolution)
                putDouble("durationMs", item.durationMs.toDouble())
                putString("errorCode", item.errorCode)
                putString("notes", item.notes)
            }
            arr.pushMap(map)
        }
        return arr
    }

    private fun debugPreviewOutcomeToMap(outcome: ProcessedScreenshotOutcome): WritableMap {
        return Arguments.createMap().apply {
            putBoolean("captured", outcome.succeeded)
            if (outcome.debugPreviewBase64 != null) {
                putString("base64Jpeg", outcome.debugPreviewBase64)
            } else {
                putNull("base64Jpeg")
            }
            putInt("originalWidth", outcome.originalWidth)
            putInt("originalHeight", outcome.originalHeight)
            putInt("previewWidth", outcome.processedWidth)
            putInt("previewHeight", outcome.processedHeight)
            putDouble("captureDurationMs", outcome.captureDurationMs.toDouble())
            putDouble("processingDurationMs", outcome.processingDurationMs.toDouble())
            putString("captureMethod", outcome.captureMethod)
            putString("packageName", outcome.packageName)
            putInt("windowId", outcome.windowId)
            putString("errorCode", outcome.errorCode)
            putBoolean(
                "buffersReleased",
                BufferReleaseTracker.getActiveInMemoryBuffers() == 0
            )
        }
    }
}
