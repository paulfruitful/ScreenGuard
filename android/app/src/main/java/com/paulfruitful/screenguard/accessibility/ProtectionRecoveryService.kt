package com.paulfruitful.screenguard.accessibility

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.paulfruitful.screenguard.accountability.AccountabilityManager
import com.paulfruitful.screenguard.storage.LocalStorage
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Crash-safe recovery monitor that runs while Accessibility (or Display Over Other Apps)
 * is disconnected/revoked while protection or Protection Lock is enabled.
 *
 * CRITICAL ANDROID 14-16 RELIABILITY FIX:
 * Previously, calling `ContextCompat.startForegroundService()` repeatedly from background
 * callbacks/pollers caused `RemoteServiceException$ForegroundServiceDidNotStartInTimeException`
 * crash loops on Android 16 (Xiaomi HyperOS) whenever a start raced with `stopService()` or
 * a background FGS restriction.
 *
 * Polling now runs as a lightweight, deduplicated in-process main-looper monitor (backed by
 * [ProtectionHealthJobService] and [com.paulfruitful.screenguard.dns.DnsFilterVpnService]),
 * NEVER calling `startForegroundService()`. The [Service] subclass remains only as a defensive
 * compatibility stub in case the OS restarts an old sticky service record after an app update.
 */
class ProtectionRecoveryService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Defensive guard in case Android restarts a legacy START_STICKY record from an older
        // build: immediately satisfy startForeground() if possible, then hand off to the
        // crash-safe in-process monitor and stop cleanly without crashing.
        val appCtx = applicationContext
        try {
            LocalStorage.init(appCtx)
            AccountabilityManager.init(appCtx)
            val faultKind = AccessibilityDisconnectAlertManager.resolveCurrentFaultKind(appCtx)
            val notification = AccessibilityDisconnectAlertManager.buildUrgentNotification(
                context = appCtx,
                faultKind = if (faultKind == AlertFaultKind.NONE) {
                    AlertFaultKind.SERVICE_CRASHED_OR_STOPPED
                } else {
                    faultKind
                },
                lockActive = AccountabilityManager.isLockActive(appCtx)
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    AccessibilityDisconnectAlertManager.URGENT_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(
                    AccessibilityDisconnectAlertManager.URGENT_NOTIFICATION_ID,
                    notification
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_DETACH)
            }
        } catch (_: Throwable) {
        }
        startIfNeeded(appCtx)
        stopSelf(startId)
        return START_NOT_STICKY
    }

    companion object {
        private const val POLL_INTERVAL_MS = 650L

        private val mainHandler = Handler(Looper.getMainLooper())
        private val monitoring = AtomicBoolean(false)

        @Volatile
        private var appContextRef: Context? = null

        @Volatile
        private var tickCount: Int = 0

        private val monitorRunnable = object : Runnable {
            override fun run() {
                if (!monitoring.get()) return
                val appCtx = appContextRef ?: run {
                    monitoring.set(false)
                    return
                }
                tickCount++
                try {
                    val stillFaulted = AccessibilityDisconnectAlertManager.checkAndAlertIfDisconnected(
                        context = appCtx,
                        forceImmediate = false
                    )
                    if (!stillFaulted) {
                        stop(appCtx)
                        return
                    }
                    val fgPkg = ForegroundSettingsDetector.queryCurrentForegroundPackage(appCtx)
                    PipAndMediaBlocker.enforceBlockedWhileDisconnected(
                        context = appCtx,
                        activeForegroundPkg = fgPkg,
                        killRecentApps = (tickCount == 1 || tickCount % 5 == 0)
                    )
                } catch (_: Throwable) {
                }
                if (monitoring.get()) {
                    mainHandler.postDelayed(this, POLL_INTERVAL_MS)
                }
            }
        }

        fun startIfNeeded(context: Context) {
            val appCtx = context.applicationContext
            appContextRef = appCtx
            if (monitoring.compareAndSet(false, true)) {
                tickCount = 0
                mainHandler.removeCallbacks(monitorRunnable)
                mainHandler.postDelayed(monitorRunnable, POLL_INTERVAL_MS)
            }
        }

        fun stop(context: Context) {
            monitoring.set(false)
            mainHandler.removeCallbacks(monitorRunnable)
            PipAndMediaBlocker.releaseAudioFocus(context.applicationContext)
        }
    }
}
