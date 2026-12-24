package com.paulfruitful.screenguard.accessibility

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.paulfruitful.screenguard.accountability.AccountabilityManager
import com.paulfruitful.screenguard.admin.DeviceAdminController
import com.paulfruitful.screenguard.storage.ActivityLogRecord
import com.paulfruitful.screenguard.storage.LocalStorage

/**
 * Monitors AccessibilityService & Display Over Other Apps connectivity and casts an opaque
 * full-screen Accessibility Connect overlay across every non-Settings app until Accessibility
 * is restored—hiding ONLY while the user is inside Android Settings (via [ForegroundSettingsDetector])
 * and blocking Picture-in-Picture / media playback via [PipAndMediaBlocker].
 */
object AccessibilityDisconnectAlertManager {

    private const val URGENT_CHANNEL_ID = "screenguard_urgent_accessibility_alert_v2"
    private const val LEGACY_URGENT_CHANNEL_ID = "screenguard_urgent_accessibility_alert"
    const val URGENT_NOTIFICATION_ID = 4109
    private const val MIN_ALERT_INTERVAL_MS = 20_000L

    const val EXTRA_AUTO_OPEN_SETTINGS = "extra_auto_open_settings"
    const val EXTRA_FAULT_KIND = "extra_fault_kind"

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var snoozedUntilMs: Long = 0L

    @Volatile
    private var pendingSettingsLaunchUntilMs: Long = 0L

    @Volatile
    private var lastAlertShownMs: Long = 0L

    @Volatile
    private var lastNotificationPostedMs: Long = 0L

    @Volatile
    private var lastNotificationFaultKind: AlertFaultKind = AlertFaultKind.NONE

    @Volatile
    private var lastJobScheduledMs: Long = 0L

    @Volatile
    private var attachedWindowManager: WindowManager? = null

    @Volatile
    private var alertOverlayView: FrameLayout? = null

    @Volatile
    private var isOverlayShowing: Boolean = false

    @Volatile
    private var currentOverlayFaultKind: AlertFaultKind = AlertFaultKind.NONE

    @Volatile
    private var currentOverlayAllowSnooze: Boolean = true

    @Volatile
    private var currentOverlayUsageAccess: Boolean = false

    @Volatile
    var activeAlertActivity: AccessibilityAlertActivity? = null

    /**
     * Evaluates Accessibility + Display Over Other Apps health and raises urgent alerts,
     * Settings-aware full-screen overlay casting, PiP/media blocking, and `lockNow()` on
     * locked permission revocations.
     */
    fun checkAndAlertIfDisconnected(
        context: Context,
        forceImmediate: Boolean = false
    ): Boolean {
        val appCtx = context.applicationContext
        try {
            LocalStorage.init(appCtx)
            AccountabilityManager.init(appCtx)
        } catch (_: Exception) {
            return false
        }

        val prefs = try {
            LocalStorage.getPreferences(appCtx)
        } catch (_: Exception) {
            return false
        }

        val isConnected = ScreenGuardAccessibilityService.isServiceConnected()
        val isEnabledInSettings =
            ScreenGuardAccessibilityService.isAccessibilityServiceEnabledInSettings(appCtx)
        val overlayGranted = canDrawSystemOverlay(appCtx)
        val lockActive = AccountabilityManager.isLockActive(appCtx)
        val adminActive = DeviceAdminController.isAdminActive(appCtx)

        if (isConnected || isEnabledInSettings) {
            LocalStorage.markProtectionSetupCompleted(appCtx)
        }

        val usageAccessGranted = ForegroundSettingsDetector.hasUsageStatsPermission(appCtx)
        val inAllowedSettingsOrSelf = if (usageAccessGranted) {
            ForegroundSettingsDetector.isCurrentlyInSettingsOrSelf(appCtx)
        } else {
            false
        }

        val now = System.currentTimeMillis()
        val decision = AccessibilityAlertPolicy.evaluate(
            AlertPolicyInput(
                protectionEnabled = prefs.protectionEnabled,
                lockActive = lockActive,
                hasCompletedSetup = LocalStorage.hasCompletedProtectionSetup(appCtx),
                accessibilityEnabledInSettings = isEnabledInSettings,
                serviceConnected = isConnected,
                overlayGranted = overlayGranted,
                deviceAdminActive = adminActive,
                nowMs = now,
                graceUntilMs = LocalStorage.getAlertGraceUntilMs(appCtx),
                snoozedUntilMs = snoozedUntilMs,
                lastAlertShownMs = lastAlertShownMs,
                isOverlayShowing = isOverlayShowing,
                tamperLockTriggered = LocalStorage.isTamperLockTriggered(appCtx),
                forceImmediate = forceImmediate,
                minAlertIntervalMs = MIN_ALERT_INTERVAL_MS,
                usageAccessGranted = usageAccessGranted,
                inAllowedSettingsOrSelfScreen = inAllowedSettingsOrSelf,
                pendingSettingsLaunchUntilMs = pendingSettingsLaunchUntilMs
            )
        )

        if (decision.clearTamperLockFlag) {
            LocalStorage.setTamperLockTriggered(appCtx, false)
        }
        if (decision.clearGracePeriod) {
            LocalStorage.setAlertGraceUntilMs(appCtx, 0L)
        }

        if (decision.shouldDismissAll) {
            dismissAllAlerts(appCtx)
            PipAndMediaBlocker.releaseAudioFocus(appCtx)
            ProtectionRecoveryService.stop(appCtx)
            ProtectionHealthJobService.cancelRecoveryChecks(appCtx)
            return false
        }

        if (!decision.shouldAlert) {
            return false
        }

        if (decision.shouldTriggerDeviceLockNow) {
            LocalStorage.setTamperLockTriggered(appCtx, true)
            LocalStorage.appendActivityLog(
                appCtx,
                ActivityLogRecord(
                    type = "ACCOUNTABILITY",
                    title = "Protection Lock: Screen Locked on Permission Change",
                    detail = "Fault detected (${decision.faultKind}) while Protection Lock and Device Admin were active. DevicePolicyManager.lockNow() triggered.",
                    packageName = appCtx.packageName
                )
            )
            DeviceAdminController.lockNow(appCtx)
        }

        if (decision.shouldBlockPipAndMedia) {
            PipAndMediaBlocker.enforceBlockedWhileDisconnected(
                context = appCtx,
                killRecentApps = forceImmediate
            )
            ProtectionRecoveryService.startIfNeeded(appCtx)
        }

        if (decision.shouldPostNotification) {
            val notifDue = (now - lastNotificationPostedMs) >= 15_000L ||
                decision.faultKind != lastNotificationFaultKind ||
                forceImmediate
            if (notifDue) {
                lastNotificationPostedMs = now
                lastNotificationFaultKind = decision.faultKind
                postUrgentNotification(appCtx, decision.faultKind, lockActive)
            }
        }

        if (decision.shouldHideOverlayNow) {
            hideUrgentShieldOverlay()
        } else if (decision.shouldShowOverlay) {
            lastAlertShownMs = now
            showUrgentShieldOverlay(
                context = appCtx,
                faultKind = decision.faultKind,
                allowSnoozeButton = decision.allowSnoozeButton,
                usageAccessGranted = usageAccessGranted
            )
        }

        val nextCheckDelay = if (usageAccessGranted) {
            5_000L
        } else {
            val graceUntil = LocalStorage.getAlertGraceUntilMs(appCtx)
            if (now < graceUntil) {
                (graceUntil - now + 1_000L).coerceIn(5_000L, 62_000L)
            } else {
                MIN_ALERT_INTERVAL_MS
            }
        }
        if ((now - lastJobScheduledMs) >= 4_000L || forceImmediate) {
            lastJobScheduledMs = now
            ProtectionHealthJobService.scheduleRecoveryCheck(appCtx, delayMs = nextCheckDelay)
        }
        return true
    }

    /**
     * Called when [ScreenGuardAccessibilityService.onServiceConnected] fires.
     * Clears alerts and stops recovery foreground monitoring once permissions are healthy.
     */
    fun onServiceReconnected(context: Context) {
        val appCtx = context.applicationContext
        snoozedUntilMs = 0L
        pendingSettingsLaunchUntilMs = 0L
        LocalStorage.init(appCtx)
        LocalStorage.markProtectionSetupCompleted(appCtx)
        if (canDrawSystemOverlay(appCtx)) {
            LocalStorage.setTamperLockTriggered(appCtx, false)
            LocalStorage.setAlertGraceUntilMs(appCtx, 0L)
            dismissAllAlerts(appCtx)
            PipAndMediaBlocker.releaseAudioFocus(appCtx)
            ProtectionRecoveryService.stop(appCtx)
            ProtectionHealthJobService.cancelRecoveryChecks(appCtx)
        } else {
            checkAndAlertIfDisconnected(appCtx, forceImmediate = true)
        }
    }

    fun snoozeOverlay(context: Context) {
        val appCtx = context.applicationContext
        AccountabilityManager.init(appCtx)
        if (AccountabilityManager.isLockActive(appCtx) ||
            ForegroundSettingsDetector.hasUsageStatsPermission(appCtx)
        ) {
            return
        }
        snoozedUntilMs = System.currentTimeMillis() + AccessibilityAlertPolicy.UNLOCKED_SNOOZE_DURATION_MS
        hideUrgentShieldOverlay()
        activeAlertActivity?.finish()
        activeAlertActivity = null
    }

    fun dismissAllAlerts(context: Context) {
        hideUrgentShieldOverlay()
        mainHandler.post {
            try {
                activeAlertActivity?.finish()
            } catch (_: Exception) {
            }
            activeAlertActivity = null
        }
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(URGENT_NOTIFICATION_ID)
        } catch (_: Exception) {
        }
    }

    /**
     * Starts the Settings repair transition (and 1-minute fallback grace if Usage Access is not
     * yet granted). When Usage Access IS granted, the overlay stays hidden only while inside
     * Android Settings and immediately casts across every other app if the user leaves Settings.
     */
    fun beginResetGracePeriod(context: Context) {
        val appCtx = context.applicationContext
        LocalStorage.init(appCtx)
        val now = System.currentTimeMillis()
        val graceUntil = now + AccessibilityAlertPolicy.LOCKED_RESET_GRACE_PERIOD_MS
        pendingSettingsLaunchUntilMs = now + AccessibilityAlertPolicy.SETTINGS_TRANSITION_WINDOW_MS
        LocalStorage.setAlertGraceUntilMs(appCtx, graceUntil)
        if (!ForegroundSettingsDetector.hasUsageStatsPermission(appCtx)) {
            snoozedUntilMs = graceUntil
        }
        hideUrgentShieldOverlay()
        val checkDelay = if (ForegroundSettingsDetector.hasUsageStatsPermission(appCtx)) {
            AccessibilityAlertPolicy.SETTINGS_TRANSITION_WINDOW_MS + 300L
        } else {
            AccessibilityAlertPolicy.LOCKED_RESET_GRACE_PERIOD_MS + 1_000L
        }
        ProtectionHealthJobService.scheduleRecoveryCheck(appCtx, delayMs = checkDelay)
    }

    fun openAccessibilitySettings(context: Context) {
        val appCtx = context.applicationContext
        beginResetGracePeriod(appCtx)
        try {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            appCtx.startActivity(intent)
        } catch (_: Exception) {
        }
    }

    fun openOverlaySettings(context: Context) {
        val appCtx = context.applicationContext
        beginResetGracePeriod(appCtx)
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${appCtx.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            } else {
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${appCtx.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            }
            appCtx.startActivity(intent)
        } catch (_: Exception) {
            try {
                val fallback = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                appCtx.startActivity(fallback)
            } catch (_: Exception) {
            }
        }
    }

    fun openRepairSettings(context: Context, faultKind: AlertFaultKind) {
        if (faultKind == AlertFaultKind.OVERLAY_DISABLED) {
            openOverlaySettings(context)
        } else {
            openAccessibilitySettings(context)
        }
    }

    fun resolveCurrentFaultKind(context: Context): AlertFaultKind {
        val appCtx = context.applicationContext
        val a11yEnabled = ScreenGuardAccessibilityService.isAccessibilityServiceEnabledInSettings(appCtx)
        val connected = ScreenGuardAccessibilityService.isServiceConnected()
        val overlayGranted = canDrawSystemOverlay(appCtx)
        return when {
            !a11yEnabled && !overlayGranted -> AlertFaultKind.BOTH_DISABLED
            !a11yEnabled -> AlertFaultKind.ACCESSIBILITY_DISABLED
            !connected && !overlayGranted -> AlertFaultKind.BOTH_DISABLED
            !connected -> AlertFaultKind.SERVICE_CRASHED_OR_STOPPED
            !overlayGranted -> AlertFaultKind.OVERLAY_DISABLED
            else -> AlertFaultKind.NONE
        }
    }

    private fun canDrawSystemOverlay(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    }

    private fun ensureUrgentChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            try {
                nm.deleteNotificationChannel(LEGACY_URGENT_CHANNEL_ID)
            } catch (_: Exception) {
            }
            if (nm.getNotificationChannel(URGENT_CHANNEL_ID) == null) {
                val alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                val audioAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val channel = NotificationChannel(
                    URGENT_CHANNEL_ID,
                    "Urgent Protection Alerts",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Alerts you immediately if Screen Guard Accessibility or Display Over Apps is stopped"
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0L, 350L, 200L, 350L)
                    setSound(alarmSound, audioAttrs)
                    setShowBadge(true)
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    fun buildUrgentNotification(
        context: Context,
        faultKind: AlertFaultKind = AlertFaultKind.SERVICE_CRASHED_OR_STOPPED,
        lockActive: Boolean = false
    ): Notification {
        ensureUrgentChannel(context)
        val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

        val shieldActivityIntent = Intent(context, AccessibilityAlertActivity::class.java).apply {
            putExtra(EXTRA_FAULT_KIND, faultKind.name)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }
        val fullScreenPi = PendingIntent.getActivity(
            context,
            4109,
            shieldActivityIntent,
            pendingFlags
        )

        val actionActivityIntent = Intent(context, AccessibilityAlertActivity::class.java).apply {
            putExtra(EXTRA_FAULT_KIND, faultKind.name)
            putExtra(EXTRA_AUTO_OPEN_SETTINGS, true)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }
        val settingsActionPi = PendingIntent.getActivity(
            context,
            4110,
            actionActivityIntent,
            pendingFlags
        )

        val title = when (faultKind) {
            AlertFaultKind.OVERLAY_DISABLED ->
                "URGENT: Display Over Other Apps Turned Off"
            AlertFaultKind.BOTH_DISABLED ->
                "URGENT: Screen Guard Permissions Turned Off"
            AlertFaultKind.ACCESSIBILITY_DISABLED ->
                if (lockActive) {
                    "URGENT: Accessibility Turned Off (Locked)"
                } else {
                    "URGENT: Screen Guard Accessibility Disabled"
                }
            else -> "URGENT: Screen Guard Protection Stopped"
        }
        val body = when (faultKind) {
            AlertFaultKind.OVERLAY_DISABLED ->
                "Display Over Other Apps was turned off. Tap to restore it in Settings."
            AlertFaultKind.BOTH_DISABLED ->
                "Accessibility and Display Over Other Apps are off. Tap to restore protection."
            AlertFaultKind.ACCESSIBILITY_DISABLED ->
                "All other apps and PiP playback are blocked until you turn Screen Guard Accessibility back ON."
            else ->
                "Your phone stopped Screen Guard in the background. All other apps and PiP playback are blocked until Accessibility is reset."
        }
        val actionLabel = if (faultKind == AlertFaultKind.OVERLAY_DISABLED) {
            "Restore Display Over Apps"
        } else {
            "Reset Accessibility Now"
        }

        val alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

        return NotificationCompat.Builder(context, URGENT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setSound(alarmSound)
            .setVibrate(longArrayOf(0L, 350L, 200L, 350L))
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setContentIntent(fullScreenPi)
            .setFullScreenIntent(fullScreenPi, true)
            .addAction(
                android.R.drawable.ic_menu_manage,
                actionLabel,
                settingsActionPi
            )
            .build()
    }

    fun postUrgentNotification(
        context: Context,
        faultKind: AlertFaultKind = AlertFaultKind.SERVICE_CRASHED_OR_STOPPED,
        lockActive: Boolean = false
    ) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val notification = buildUrgentNotification(context, faultKind, lockActive)
            nm.notify(URGENT_NOTIFICATION_ID, notification)
        } catch (_: Exception) {
        }
    }

    fun showUrgentShieldOverlay(
        context: Context,
        faultKind: AlertFaultKind = AlertFaultKind.SERVICE_CRASHED_OR_STOPPED,
        allowSnoozeButton: Boolean = true,
        usageAccessGranted: Boolean = false
    ) {
        val appCtx = context.applicationContext
        if (!canDrawSystemOverlay(appCtx)) return
        mainHandler.post {
            val needsRebuild = isOverlayShowing &&
                alertOverlayView != null &&
                (currentOverlayFaultKind != faultKind ||
                    currentOverlayAllowSnooze != allowSnoozeButton ||
                    currentOverlayUsageAccess != usageAccessGranted)
            if (isOverlayShowing && alertOverlayView != null && !needsRebuild) return@post

            if (needsRebuild) {
                val oldView = alertOverlayView
                val oldWm = attachedWindowManager
                if (oldView != null && oldWm != null) {
                    try {
                        oldWm.removeViewImmediate(oldView)
                    } catch (_: Exception) {
                    }
                }
                alertOverlayView = null
                isOverlayShowing = false
            }

            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
            val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                windowType,
                flags,
                PixelFormat.OPAQUE
            ).apply {
                gravity = Gravity.CENTER
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }

            val view = buildShieldAlertView(
                context = appCtx,
                faultKind = faultKind,
                allowSnoozeButton = allowSnoozeButton,
                usageAccessGranted = usageAccessGranted,
                onResetClicked = { openRepairSettings(appCtx, faultKind) },
                onSnoozeClicked = { snoozeOverlay(appCtx) }
            )
            try {
                if (view.parent != null) {
                    (view.parent as? ViewGroup)?.removeView(view)
                }
                view.alpha = 1f
                wm.addView(view, params)
                alertOverlayView = view
                attachedWindowManager = wm
                currentOverlayFaultKind = faultKind
                currentOverlayAllowSnooze = allowSnoozeButton
                currentOverlayUsageAccess = usageAccessGranted
                isOverlayShowing = true
            } catch (_: Exception) {
                isOverlayShowing = false
            }
        }
    }

    fun hideUrgentShieldOverlay() {
        mainHandler.post {
            val view = alertOverlayView
            val wm = attachedWindowManager
            if (view != null && wm != null && isOverlayShowing) {
                try {
                    wm.removeViewImmediate(view)
                } catch (_: Exception) {
                    try {
                        wm.removeView(view)
                    } catch (_: Exception) {
                    }
                }
            }
            alertOverlayView = null
            attachedWindowManager = null
            isOverlayShowing = false
            currentOverlayFaultKind = AlertFaultKind.NONE
        }
    }

    /**
     * Builds the opaque Protective-Shield-styled urgent reconnect view shared by both the
     * system-wide overlay and [AccessibilityAlertActivity].
     */
    fun buildShieldAlertView(
        context: Context,
        faultKind: AlertFaultKind = AlertFaultKind.SERVICE_CRASHED_OR_STOPPED,
        allowSnoozeButton: Boolean = true,
        usageAccessGranted: Boolean = false,
        onResetClicked: () -> Unit,
        onSnoozeClicked: () -> Unit
    ): FrameLayout {
        val root = object : FrameLayout(context) {
            override fun onInterceptTouchEvent(ev: MotionEvent?): Boolean = false
        }.apply {
            setBackgroundColor(Color.parseColor("#FF0A1D4E"))
            isClickable = true
            isFocusable = false
            setOnTouchListener { _, _ -> true }
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 24f)
                setColor(Color.parseColor("#FFFFFF"))
                setStroke(dpInt(context, 1.5f), Color.parseColor("#F5B82E"))
            }
            val padH = dpInt(context, 24f)
            val padV = dpInt(context, 26f)
            setPadding(padH, padV, padH, padV)
        }

        // 1. Brand Shield-with-Cross Emblem
        val shieldLogo = AlertShieldEmblemView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dpInt(context, 68f), dpInt(context, 68f)).apply {
                bottomMargin = dpInt(context, 14f)
            }
        }
        card.addView(shieldLogo)

        // 2. Urgent Alert Pill
        val badgeText = if (!allowSnoozeButton) {
            "!  Apps Blocked Until Accessibility Restored"
        } else {
            "!  Protection Interrupted"
        }
        val badge = TextView(context).apply {
            text = badgeText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(Color.parseColor("#FFFFFF"))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 999f)
                setColor(Color.parseColor("#DC2626"))
            }
            setPadding(dpInt(context, 14f), dpInt(context, 6f), dpInt(context, 14f), dpInt(context, 6f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dpInt(context, 14f)
            }
        }
        card.addView(badge)

        // 3. Heading
        val headingText = when (faultKind) {
            AlertFaultKind.OVERLAY_DISABLED -> "Restore Display Over Other Apps"
            AlertFaultKind.ACCESSIBILITY_DISABLED -> "Re-enable Screen Guard Accessibility"
            AlertFaultKind.BOTH_DISABLED -> "Restore Screen Guard Permissions"
            else -> "Reconnect Screen Guard Protection"
        }
        val heading = TextView(context).apply {
            text = headingText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20.5f)
            setTextColor(Color.parseColor("#0F1F4B"))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dpInt(context, 8f)
            }
        }
        card.addView(heading)

        // 4. Supporting Subtitle
        val subtitleText = when {
            faultKind == AlertFaultKind.OVERLAY_DISABLED ->
                "Display Over Other Apps was turned off. Screen Guard requires this permission to block unsafe apps and Picture-in-Picture."
            usageAccessGranted ->
                "Screen Guard hides this screen only while you are in Android Settings, and blocks every other app and Picture-in-Picture until Accessibility is back ON."
            else ->
                "Screen Guard Accessibility is disconnected. Reset the switch to resume protection across all apps and Picture-in-Picture."
        }
        val subtitle = TextView(context).apply {
            text = subtitleText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#5B6B8C"))
            gravity = Gravity.CENTER
            setLineSpacing(dp(context, 3f), 1.0f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dpInt(context, 16f)
            }
        }
        card.addView(subtitle)

        // 5. 3-Step Reset Card
        val stepsBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 16f)
                setColor(Color.parseColor("#F8FAFF"))
                setStroke(dpInt(context, 1f), Color.parseColor("#DCE6F7"))
            }
            val padH = dpInt(context, 16f)
            val padV = dpInt(context, 14f)
            setPadding(padH, padV, padH, padV)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dpInt(context, 18f)
            }
        }

        val stepsBody = when (faultKind) {
            AlertFaultKind.OVERLAY_DISABLED ->
                "1. Tap \"Restore Display Over Apps\" below\n2. Find Screen Guard in the list\n3. Toggle \"Allow display over other apps\" ON"
            AlertFaultKind.ACCESSIBILITY_DISABLED ->
                "1. Tap \"Reset Accessibility Now\" below\n2. Open Downloaded Apps -> Screen Guard\n3. Toggle Screen Guard ON to unblock apps"
            else ->
                "1. Tap \"Reset Accessibility Now\" below\n2. Open Downloaded Apps -> Screen Guard\n3. Toggle Screen Guard OFF, then back ON"
        }
        val stepsText = TextView(context).apply {
            text = stepsBody
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.parseColor("#0F1F4B"))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setLineSpacing(dp(context, 5f), 1.0f)
        }
        stepsBox.addView(stepsText)
        card.addView(stepsBox)

        // 6. Primary Gold Pill CTA Button
        val ctaText = if (faultKind == AlertFaultKind.OVERLAY_DISABLED) {
            "Restore Display Over Apps"
        } else {
            "Reset Accessibility Now"
        }
        val resetBtn = TextView(context).apply {
            text = ctaText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTextColor(Color.parseColor("#0A1D4E"))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 999f)
                setColor(Color.parseColor("#F5B82E"))
            }
            setPadding(dpInt(context, 20f), dpInt(context, 15f), dpInt(context, 20f), dpInt(context, 15f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (allowSnoozeButton) {
                    bottomMargin = dpInt(context, 10f)
                }
            }
            setOnClickListener { onResetClicked() }
        }
        card.addView(resetBtn)

        // 7. Secondary Snooze Button (omitted when Protection Lock or Usage Access enforcement is active)
        if (allowSnoozeButton) {
            val snoozeBtn = TextView(context).apply {
                text = "Remind Me in 5 Minutes"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(Color.parseColor("#5B6B8C"))
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(context, 999f)
                    setColor(Color.parseColor("#F4F7FC"))
                    setStroke(dpInt(context, 1f), Color.parseColor("#E2E8F4"))
                }
                setPadding(dpInt(context, 16f), dpInt(context, 12f), dpInt(context, 16f), dpInt(context, 12f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                setOnClickListener { onSnoozeClicked() }
            }
            card.addView(snoozeBtn)
        }

        val cardParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ).apply {
            val marginH = dpInt(context, 24f)
            setMargins(marginH, marginH, marginH, marginH)
        }
        root.addView(card, cardParams)
        return root
    }

    private fun dp(context: Context, value: Float): Float {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            context.resources.displayMetrics
        )
    }

    private fun dpInt(context: Context, value: Float): Int = dp(context, value).toInt()

    private class AlertShieldEmblemView(context: Context) : View(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#0C2D84")
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 7f
            strokeJoin = Paint.Join.ROUND
            color = Color.parseColor("#F5B82E")
        }
        private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 10f
            strokeCap = Paint.Cap.ROUND
            color = Color.parseColor("#FFFFFF")
        }
        private val shieldPath = Path()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            shieldPath.reset()
            shieldPath.moveTo(w * 0.50f, h * 0.08f)
            shieldPath.lineTo(w * 0.85f, h * 0.21f)
            shieldPath.lineTo(w * 0.85f, h * 0.50f)
            shieldPath.quadTo(w * 0.85f, h * 0.78f, w * 0.50f, h * 0.93f)
            shieldPath.quadTo(w * 0.15f, h * 0.78f, w * 0.15f, h * 0.50f)
            shieldPath.lineTo(w * 0.15f, h * 0.21f)
            shieldPath.close()

            canvas.drawPath(shieldPath, fillPaint)
            canvas.drawPath(shieldPath, strokePaint)

            val cx = w * 0.50f
            val cy = h * 0.49f
            val arm = w * 0.16f
            canvas.drawLine(cx, cy - arm, cx, cy + arm, crossPaint)
            canvas.drawLine(cx - arm, cy, cx + arm, cy, crossPaint)
        }
    }
}
