package com.paulfruitful.screenguard.accessibility

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.paulfruitful.screenguard.accountability.AccountabilityManager
import com.paulfruitful.screenguard.storage.LocalStorage
import java.util.concurrent.Executors

/**
 * Play-Protect-safe, process-death-resilient background watchdog powered by Android's
 * system [JobScheduler].
 *
 * Unlike an in-process timer or optional VPN-only thread, this job survives task removal
 * ("Clear All" in Recents) and runs even when the DNS Filter VPN is turned off.
 */
class ProtectionHealthJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        val appCtx = applicationContext
        executor.execute {
            try {
                LocalStorage.init(appCtx)
                AccountabilityManager.init(appCtx)
                val faultDetected = AccessibilityDisconnectAlertManager.checkAndAlertIfDisconnected(
                    context = appCtx,
                    forceImmediate = false
                )
                if (faultDetected) {
                    val now = System.currentTimeMillis()
                    val graceUntil = LocalStorage.getAlertGraceUntilMs(appCtx)
                    val nextDelayMs = if (now < graceUntil) {
                        (graceUntil - now + 1_000L).coerceIn(5_000L, 62_000L)
                    } else {
                        RECOVERY_POLL_INTERVAL_MS
                    }
                    scheduleRecoveryCheck(appCtx, delayMs = nextDelayMs)
                }
            } catch (_: Exception) {
            } finally {
                Handler(Looper.getMainLooper()).post {
                    try {
                        jobFinished(params, false)
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        return true
    }

    companion object {
        private const val JOB_ID_PERIODIC_HEALTH = 4201
        private const val JOB_ID_RECOVERY_CHECK = 4202
        private const val PERIODIC_INTERVAL_MS = 15 * 60 * 1000L
        private const val RECOVERY_POLL_INTERVAL_MS = 20_000L

        private val executor = Executors.newSingleThreadExecutor()

        /**
         * Ensures the 15-minute persisted periodic health check is scheduled whenever
         * protection or Protection Lock is enabled, and cancels it when protection is off.
         */
        fun ensurePeriodicScheduled(context: Context) {
            val appCtx = context.applicationContext
            try {
                LocalStorage.init(appCtx)
                AccountabilityManager.init(appCtx)
                val prefs = LocalStorage.getPreferences(appCtx)
                val shouldMonitor = prefs.protectionEnabled || AccountabilityManager.isLockActive(appCtx)
                val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                    ?: return
                if (!shouldMonitor) {
                    scheduler.cancel(JOB_ID_PERIODIC_HEALTH)
                    scheduler.cancel(JOB_ID_RECOVERY_CHECK)
                    return
                }

                val alreadyScheduled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    scheduler.getPendingJob(JOB_ID_PERIODIC_HEALTH) != null
                } else {
                    scheduler.allPendingJobs.any { it.id == JOB_ID_PERIODIC_HEALTH }
                }
                if (alreadyScheduled) return

                val component = ComponentName(appCtx, ProtectionHealthJobService::class.java)
                val info = JobInfo.Builder(JOB_ID_PERIODIC_HEALTH, component)
                    .setPeriodic(PERIODIC_INTERVAL_MS)
                    .setPersisted(true)
                    .build()
                scheduler.schedule(info)
            } catch (_: Exception) {
            }
        }

        /**
         * Schedules a short-latency recovery verification job (survives process kill / Recents swipe).
         */
        fun scheduleRecoveryCheck(context: Context, delayMs: Long = 2_000L) {
            val appCtx = context.applicationContext
            try {
                LocalStorage.init(appCtx)
                AccountabilityManager.init(appCtx)
                val prefs = LocalStorage.getPreferences(appCtx)
                if (!prefs.protectionEnabled && !AccountabilityManager.isLockActive(appCtx)) {
                    return
                }
                val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                    ?: return
                val safeDelay = delayMs.coerceIn(1_000L, 120_000L)
                val component = ComponentName(appCtx, ProtectionHealthJobService::class.java)
                val info = JobInfo.Builder(JOB_ID_RECOVERY_CHECK, component)
                    .setMinimumLatency(safeDelay)
                    .setOverrideDeadline(safeDelay + 5_000L)
                    .build()
                scheduler.schedule(info)
            } catch (_: Exception) {
            }
        }

        fun cancelRecoveryChecks(context: Context) {
            try {
                val scheduler = context.applicationContext
                    .getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                    ?: return
                scheduler.cancel(JOB_ID_RECOVERY_CHECK)
            } catch (_: Exception) {
            }
        }
    }
}
