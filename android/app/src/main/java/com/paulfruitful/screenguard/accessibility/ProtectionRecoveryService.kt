package com.paulfruitful.screenguard.accessibility

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.content.ContextCompat
import com.paulfruitful.screenguard.accountability.AccountabilityManager
import com.paulfruitful.screenguard.storage.LocalStorage

/**
 * Short-lived foreground monitor that runs ONLY while Accessibility (or Display Over Other Apps)
 * is disconnected/revoked while protection or Protection Lock is enabled.
 *
 * Responsibilities while active:
 * 1. Polls [ForegroundSettingsDetector] every 400 ms so the opaque Accessibility Connect overlay
 *    stays hidden ONLY while the user is in Android Settings (or Screen Guard), and immediately
 *    casts across every other app until Accessibility is back on.
 * 2. Enforces [PipAndMediaBlocker] so porn playing in Picture-in-Picture is paused/blocked until
 *    Accessibility reconnects.
 * 3. Automatically stops itself (`stopSelf()`) as soon as protection is healthy again.
 */
class ProtectionRecoveryService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private var tickCount = 0

    private val monitorRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            tickCount++
            val appCtx = applicationContext
            try {
                val stillFaulted = AccessibilityDisconnectAlertManager.checkAndAlertIfDisconnected(
                    context = appCtx,
                    forceImmediate = false
                )
                if (!stillFaulted) {
                    stopRecoveryService()
                    return
                }
                val fgPkg = ForegroundSettingsDetector.queryCurrentForegroundPackage(appCtx)
                PipAndMediaBlocker.enforceBlockedWhileDisconnected(
                    context = appCtx,
                    activeForegroundPkg = fgPkg,
                    killRecentApps = (tickCount == 1 || tickCount % 5 == 0)
                )
            } catch (_: Exception) {
            }
            if (running) {
                handler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        LocalStorage.init(applicationContext)
        AccountabilityManager.init(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRecoveryService()
            return START_NOT_STICKY
        }

        val appCtx = applicationContext
        val faultKind = AccessibilityDisconnectAlertManager.resolveCurrentFaultKind(appCtx)
        val lockActive = AccountabilityManager.isLockActive(appCtx)
        val notification = AccessibilityDisconnectAlertManager.buildUrgentNotification(
            context = appCtx,
            faultKind = if (faultKind == AlertFaultKind.NONE) {
                AlertFaultKind.SERVICE_CRASHED_OR_STOPPED
            } else {
                faultKind
            },
            lockActive = lockActive
        )

        try {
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
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!running) {
            running = true
            tickCount = 0
            handler.post(monitorRunnable)
        }
        return START_STICKY
    }

    private fun stopRecoveryService() {
        running = false
        handler.removeCallbacks(monitorRunnable)
        PipAndMediaBlocker.releaseAudioFocus(applicationContext)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {
        }
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacks(monitorRunnable)
        super.onDestroy()
    }

    companion object {
        private const val POLL_INTERVAL_MS = 400L
        private const val ACTION_START = "com.paulfruitful.screenguard.action.START_RECOVERY_MONITOR"
        private const val ACTION_STOP = "com.paulfruitful.screenguard.action.STOP_RECOVERY_MONITOR"

        fun startIfNeeded(context: Context) {
            val appCtx = context.applicationContext
            try {
                val intent = Intent(appCtx, ProtectionRecoveryService::class.java).apply {
                    action = ACTION_START
                }
                ContextCompat.startForegroundService(appCtx, intent)
            } catch (_: Exception) {
                // Background FGS start may be blocked if user hasn't granted battery/overlay exemptions yet;
                // ProtectionHealthJobService continues polling in that case.
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            try {
                appCtx.stopService(Intent(appCtx, ProtectionRecoveryService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
