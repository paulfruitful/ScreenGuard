package com.paulfruitful.screenguard.accessibility

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings

/**
 * Determines whether the user is currently inside Android/OEM Settings (or Screen Guard itself)
 * while the AccessibilityService is disconnected, using `UsageStatsManager` (`PACKAGE_USAGE_STATS`).
 *
 * This lets Screen Guard cast the urgent Accessibility Connect overlay across EVERY other app
 * (browsers, social apps, launchers, video players, PiP) until Accessibility is restored, while
 * hiding the overlay as long as the user stays on the Settings page.
 */
object ForegroundSettingsDetector {

    private val DEFAULT_SETTINGS_PACKAGES = setOf(
        "com.android.settings",
        "com.android.settings.intelligence",
        "com.miui.securitycenter",
        "com.xiaomi.misettings",
        "com.samsung.android.settings",
        "com.oplus.settings",
        "com.coloros.settings",
        "com.coloros.safecenter",
        "com.oplus.safecenter",
        "com.vivo.settings",
        "com.vivo.permissionmanager",
        "com.iqoo.secure",
        "com.huawei.systemmanager",
        "com.google.android.permissioncontroller",
        "com.android.permissioncontroller"
    )

    private val cacheLock = Any()

    @Volatile
    private var cachedDynamicSettingsPackages: Set<String> = emptySet()

    @Volatile
    private var dynamicCacheComputed: Boolean = false

    @Volatile
    private var lastKnownForegroundPackage: String? = null

    @Volatile
    private var lastEventTimestampMs: Long = 0L

    fun hasUsageStatsPermission(context: Context): Boolean {
        return try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
                ?: return false
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) {
            false
        }
    }

    fun getDynamicSettingsPackages(context: Context): Set<String> {
        if (dynamicCacheComputed) return cachedDynamicSettingsPackages
        synchronized(cacheLock) {
            if (dynamicCacheComputed) return cachedDynamicSettingsPackages
            val resolved = mutableSetOf<String>()
            val intents = listOf(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                Intent(Settings.ACTION_SETTINGS),
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                )
            )
            val pm = context.packageManager
            for (intent in intents) {
                try {
                    val info = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                    val pkg = info?.activityInfo?.packageName?.trim()?.lowercase()
                    if (!pkg.isNullOrEmpty()) {
                        resolved.add(pkg)
                    }
                } catch (_: Exception) {
                }
            }
            cachedDynamicSettingsPackages = resolved
            dynamicCacheComputed = true
            return resolved
        }
    }

    fun queryCurrentForegroundPackage(context: Context): String? {
        if (!hasUsageStatsPermission(context)) return null
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return lastKnownForegroundPackage
        val now = System.currentTimeMillis()
        val lookbackStart = if (lastEventTimestampMs > 0L) {
            (lastEventTimestampMs - 2_000L).coerceAtLeast(now - 60 * 60 * 1000L)
        } else {
            now - 60 * 60 * 1000L
        }

        try {
            val events = usm.queryEvents(lookbackStart, now) ?: return lastKnownForegroundPackage
            val event = UsageEvents.Event()
            var latestPkg = lastKnownForegroundPackage
            var latestTs = lastEventTimestampMs
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val isForeground = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
                } else {
                    @Suppress("DEPRECATION")
                    event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                }
                if (isForeground) {
                    val pkg = event.packageName?.trim()
                    if (!pkg.isNullOrEmpty() &&
                        pkg != "com.android.systemui" &&
                        event.timeStamp >= latestTs
                    ) {
                        latestTs = event.timeStamp
                        latestPkg = pkg
                    }
                }
            }
            lastKnownForegroundPackage = latestPkg
            lastEventTimestampMs = latestTs
            return latestPkg
        } catch (_: Exception) {
            return lastKnownForegroundPackage
        }
    }

    fun resetCachedForegroundState() {
        lastKnownForegroundPackage = null
        lastEventTimestampMs = 0L
    }

    /**
     * Pure decision helper: returns true only when [foregroundPackage] is an Android/OEM
     * Settings screen or Screen Guard itself (so the user can repair Accessibility or
     * unlock via the Protect tab), and false for every other app (browsers, social apps,
     * launchers, video players).
     */
    fun isAllowedDuringReconnect(
        foregroundPackage: String?,
        dynamicSettingsPackages: Set<String> = emptySet(),
        selfPackage: String = "com.paulfruitful.screenguard"
    ): Boolean {
        val pkg = foregroundPackage?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty() || pkg == "none") return false
        if (pkg == selfPackage.lowercase()) return true
        if (pkg in DEFAULT_SETTINGS_PACKAGES) return true
        if (pkg in dynamicSettingsPackages) return true
        return false
    }

    fun isCurrentlyInSettingsOrSelf(context: Context): Boolean {
        val fg = queryCurrentForegroundPackage(context)
        return isAllowedDuringReconnect(
            foregroundPackage = fg,
            dynamicSettingsPackages = getDynamicSettingsPackages(context),
            selfPackage = context.packageName
        )
    }
}
