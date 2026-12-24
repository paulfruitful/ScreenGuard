package com.paulfruitful.screenguard.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.paulfruitful.screenguard.MainActivity
import com.paulfruitful.screenguard.accountability.AccountabilityManager
import com.paulfruitful.screenguard.storage.ActivityLogRecord
import com.paulfruitful.screenguard.storage.LocalStorage
import java.util.concurrent.atomic.AtomicLong

enum class SettingsTamperKind {
    NONE,
    FORCE_STOP_OR_APP_INFO,
    ACCESSIBILITY_DISABLE,
    DEVICE_ADMIN_DISABLE
}

data class SettingsTamperMatch(
    val shouldBlock: Boolean = false,
    val kind: SettingsTamperKind = SettingsTamperKind.NONE,
    val title: String = "",
    val explanation: String = ""
)

/**
 * Transparent Accessibility Settings Guard for non-Device-Owner phones.
 *
 * When Protection Lock (or Lock for Life) is active and permissions are healthy,
 * intercepts attempts to open Android Settings -> App Info -> Screen Guard (Force Stop,
 * Clear Data, Uninstall), Accessibility -> Screen Guard (Disable), or Device Admin
 * deactivation for Screen Guard:
 * 1. Navigates away cleanly (`GLOBAL_ACTION_BACK` / `GLOBAL_ACTION_HOME`) before
 *    Force Stop or Uninstall can be tapped.
 * 2. Immediately displays a calm, plain-language explanation card telling the user WHY
 *    they were redirected and how to legitimately unlock Protection Lock in the Protect tab,
 *    so the user is never weirded out or confused.
 *
 * Safety guarantees:
 * - NEVER blocks Settings while Protection Lock is OFF.
 * - NEVER blocks Settings during initial setup, permission recovery, or the 1-minute reset grace.
 * - NEVER blocks App Info for other apps, or Settings -> Accounts / Wi-Fi / Display / Battery.
 */
object SettingsTamperGuard {

    private const val MIN_REDIRECT_INTERVAL_MS = 1_800L
    private const val SELF_PACKAGE = "com.paulfruitful.screenguard"

    private val WATCHED_SETTINGS_PACKAGES = setOf(
        "com.android.settings",
        "com.miui.securitycenter",
        "com.samsung.android.lool",
        "com.samsung.android.sm",
        "com.coloros.safecenter",
        "com.oplus.safecenter",
        "com.oplus.securitypermission",
        "com.iqoo.secure",
        "com.vivo.permissionmanager",
        "com.huawei.systemmanager",
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.miui.packageinstaller"
    )

    private val APP_INFO_TAMPER_TERMS = listOf(
        "app info",
        "force stop",
        "clear data",
        "clear storage",
        "clear all data",
        "clear cache",
        "uninstall",
        "uninstall updates",
        "disable app"
    )

    private val ACCESSIBILITY_TAMPER_TERMS = listOf(
        "use screen guard",
        "stop screen guard",
        "turn off screen guard",
        "screen guard shortcut",
        "allow screen guard"
    )

    private val DEVICE_ADMIN_TAMPER_TERMS = listOf(
        "deactivate this device admin",
        "deactivate device admin",
        "deactivate & uninstall",
        "remove device admin",
        "deactivate"
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lastRedirectElapsedMs = AtomicLong(0L)
    private val lastSeenSelfAppInfoElapsedMs = AtomicLong(0L)

    @Volatile
    private var noticeWindowManager: WindowManager? = null

    @Volatile
    private var noticeView: FrameLayout? = null

    fun isWatchedSettingsPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty()) return false
        if (pkg in WATCHED_SETTINGS_PACKAGES) return true
        return pkg.contains("packageinstaller")
    }

    /**
     * Pure JVM-testable evaluator that decides whether a Settings / App Info screen is
     * attempting to Force Stop, Clear Data, Uninstall, or disable Screen Guard while locked.
     */
    fun detectTamperTarget(
        packageName: String,
        visibleText: String,
        lockActive: Boolean,
        lockForLife: Boolean,
        permissionsHealthy: Boolean,
        inGraceWindow: Boolean
    ): SettingsTamperMatch {
        if (!lockActive || !permissionsHealthy || inGraceWindow) {
            return SettingsTamperMatch()
        }
        if (!isWatchedSettingsPackage(packageName)) {
            return SettingsTamperMatch()
        }
        val lower = visibleText.trim().lowercase()
        if (lower.isBlank()) return SettingsTamperMatch()

        // Must explicitly be about Screen Guard (never interferes with other apps or general Settings).
        val mentionsScreenGuard = lower.contains("screen guard") ||
            lower.contains("screenguard") ||
            lower.contains(SELF_PACKAGE)
        if (!mentionsScreenGuard) {
            return SettingsTamperMatch()
        }

        val unlockGuidance = if (lockForLife) {
            "Lock for Life is active, so Protection Lock stays permanently on to guard you in moments of temptation."
        } else {
            "If you genuinely want to adjust or remove Screen Guard, open the Protect tab and complete the 5-minute Cool-Off + PIN unlock first."
        }

        // 1. Device Admin deactivation screen for Screen Guard
        val isDeviceAdminScreen = lower.contains("device admin") &&
            DEVICE_ADMIN_TAMPER_TERMS.any { lower.contains(it) }
        if (isDeviceAdminScreen) {
            return SettingsTamperMatch(
                shouldBlock = true,
                kind = SettingsTamperKind.DEVICE_ADMIN_DISABLE,
                title = "Protection Lock Guarded Device Admin",
                explanation = "You were redirected away from Device Admin settings for Screen Guard because your Protection Lock is active. $unlockGuidance"
            )
        }

        // 2. App Info / PackageInstaller screen (Force Stop, Clear Data, Uninstall)
        val isAppInfoTamper = APP_INFO_TAMPER_TERMS.any { lower.contains(it) } ||
            (packageName.lowercase().contains("packageinstaller") &&
                (lower.contains("uninstall") || lower.contains("remove")))
        if (isAppInfoTamper) {
            return SettingsTamperMatch(
                shouldBlock = true,
                kind = SettingsTamperKind.FORCE_STOP_OR_APP_INFO,
                title = "Protection Lock Blocked Force Stop / App Info",
                explanation = "You were redirected away from Screen Guard's App Info screen because your Protection Lock is active. Screen Guard guards Force Stop, Clear Data, and Uninstall so protection cannot be disabled impulsively. $unlockGuidance"
            )
        }

        // 3. Accessibility service toggle screen for Screen Guard (only when already healthy!)
        val isAccessibilityDisable = ACCESSIBILITY_TAMPER_TERMS.any { lower.contains(it) } ||
            (lower.contains("accessibility") &&
                (lower.contains("stop") || lower.contains("turn off") || lower.contains("shortcut")))
        if (isAccessibilityDisable) {
            return SettingsTamperMatch(
                shouldBlock = true,
                kind = SettingsTamperKind.ACCESSIBILITY_DISABLE,
                title = "Protection Lock Guarded Accessibility",
                explanation = "You were redirected away from Screen Guard's Accessibility toggle because your Protection Lock is active. Keeping Accessibility on prevents bypassing protection during temptation. $unlockGuidance"
            )
        }

        return SettingsTamperMatch()
    }

    /**
     * Evaluates the active Settings screen off the main thread and, if it is a Screen Guard
     * tamper screen while Protection Lock is active, redirects away and shows a calm explanation card.
     */
    fun inspectAndGuardIfNeeded(
        service: AccessibilityService,
        packageName: String,
        inlineText: String
    ): Boolean {
        val appCtx = service.applicationContext
        if (!isWatchedSettingsPackage(packageName)) return false
        AccountabilityManager.init(appCtx)
        val lockActive = AccountabilityManager.isLockActive(appCtx)
        if (!lockActive) {
            android.util.Log.d("SG_TAMPER_GUARD", "Skip pkg=$packageName lockActive=false")
            return false
        }

        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val last = lastRedirectElapsedMs.get()
        if (last > 0L && (nowElapsed - last) < MIN_REDIRECT_INTERVAL_MS) return false

        val permissionsHealthy = ScreenGuardAccessibilityService.isServiceConnected()
        val inGraceWindow = LocalStorage.getAlertGraceUntilMs(appCtx) > System.currentTimeMillis()
        if (!permissionsHealthy || inGraceWindow) {
            android.util.Log.d(
                "SG_TAMPER_GUARD",
                "Skip pkg=$packageName healthy=$permissionsHealthy grace=$inGraceWindow"
            )
            return false
        }

        val visibleText = buildString {
            if (inlineText.isNotBlank()) append(inlineText).append(' ')
            val treeText = try {
                extractSettingsWindowText(
                    service = service,
                    targetPackageName = packageName
                )
            } catch (_: Exception) {
                ""
            }
            if (treeText.isNotBlank()) append(treeText)
        }

        val lowerVisible = visibleText.lowercase()
        val mentionsSelfNow = lowerVisible.contains("screen guard") ||
            lowerVisible.contains("screenguard") ||
            lowerVisible.contains(SELF_PACKAGE)
        if (mentionsSelfNow) {
            lastSeenSelfAppInfoElapsedMs.set(nowElapsed)
        }
        // If user scrolled "Screen Guard" off the top of HyperOS App Info within the last 5s,
        // still recognize Force Stop / Uninstall / Clear data as targeting Screen Guard.
        val recentlySawSelfInSettings = !mentionsSelfNow &&
            (nowElapsed - lastSeenSelfAppInfoElapsedMs.get()) in 1L..5_000L
        val effectiveVisibleText = if (recentlySawSelfInSettings) {
            "Screen Guard $visibleText"
        } else {
            visibleText
        }

        val lockForLife = AccountabilityManager.isLockForLifeActive(appCtx)
        val match = detectTamperTarget(
            packageName = packageName,
            visibleText = effectiveVisibleText,
            lockActive = true,
            lockForLife = lockForLife,
            permissionsHealthy = permissionsHealthy,
            inGraceWindow = inGraceWindow
        )
        android.util.Log.i(
            "SG_TAMPER_GUARD",
            "Inspected pkg=$packageName block=${match.shouldBlock} kind=${match.kind} textLen=${visibleText.length}"
        )
        if (!match.shouldBlock) return false

        if (!lastRedirectElapsedMs.compareAndSet(last, nowElapsed)) return false

        LocalStorage.appendActivityLog(
            appCtx,
            ActivityLogRecord(
                type = "ACCOUNTABILITY",
                title = match.title,
                detail = "Redirected away from $packageName (${match.kind.name}) while Protection Lock was active and displayed explanation notice.",
                packageName = packageName
            )
        )

        mainHandler.post {
            try {
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            } catch (_: Exception) {
            }
            mainHandler.postDelayed({
                try {
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                } catch (_: Exception) {
                }
            }, 120L)
            showExplanationNotice(
                service = service,
                title = match.title,
                explanation = match.explanation,
                lockForLife = lockForLife
            )
        }
        return true
    }

    /**
     * Thorough off-main-thread Settings / App-Info tree reader (<= 220 nodes, <= 200 ms budget).
     * Reads all text and contentDescription fields across the active Settings window (including
     * bottom `split_action_bar` Force stop / Uninstall buttons on Xiaomi HyperOS / MIUI).
     */
    private fun extractSettingsWindowText(
        service: AccessibilityService,
        targetPackageName: String
    ): String {
        if (Looper.myLooper() == Looper.getMainLooper()) return ""
        val roots = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
        try {
            service.rootInActiveWindow?.let { active ->
                val pkg = active.packageName?.toString().orEmpty()
                if (pkg != SELF_PACKAGE && (pkg == targetPackageName || isWatchedSettingsPackage(pkg))) {
                    roots.add(active)
                } else {
                    @Suppress("DEPRECATION")
                    try { active.recycle() } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {
        }
        if (roots.isEmpty()) {
            try {
                val windows = service.windows
                if (!windows.isNullOrEmpty()) {
                    for (win in windows) {
                        if (win.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue
                        val root = try { win.root } catch (_: Exception) { null } ?: continue
                        val pkg = root.packageName?.toString().orEmpty()
                        if (pkg != SELF_PACKAGE && (pkg == targetPackageName || isWatchedSettingsPackage(pkg))) {
                            roots.add(root)
                            if (roots.size >= 2) break
                        } else {
                            @Suppress("DEPRECATION")
                            try { root.recycle() } catch (_: Exception) {}
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        if (roots.isEmpty()) return ""

        val sb = StringBuilder(1024)
        val startMs = android.os.SystemClock.elapsedRealtime()
        var visited = 0
        for (root in roots) {
            val queue = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
            queue.add(root)
            try {
                while (queue.isNotEmpty() && visited < 220) {
                    if ((android.os.SystemClock.elapsedRealtime() - startMs) >= 200L) break
                    val node = queue.removeFirst()
                    visited++
                    try {
                        val t = node.text?.toString()?.trim()
                        if (!t.isNullOrBlank() && t.length <= 200) {
                            sb.append(t).append(' ')
                        }
                        val d = node.contentDescription?.toString()?.trim()
                        if (!d.isNullOrBlank() && d.length <= 160) {
                            sb.append(d).append(' ')
                        }
                        if (sb.length >= 2400) break
                        val childCount = node.childCount.coerceAtMost(32)
                        for (i in 0 until childCount) {
                            if (visited + queue.size >= 220) break
                            node.getChild(i)?.let { queue.addLast(it) }
                        }
                    } finally {
                        if (node !== root) {
                            @Suppress("DEPRECATION")
                            try { node.recycle() } catch (_: Exception) {}
                        }
                    }
                }
            } finally {
                while (queue.isNotEmpty()) {
                    val leftover = queue.removeFirst()
                    if (leftover !== root) {
                        @Suppress("DEPRECATION")
                        try { leftover.recycle() } catch (_: Exception) {}
                    }
                }
                @Suppress("DEPRECATION")
                try { root.recycle() } catch (_: Exception) {}
            }
        }
        return sb.toString().trim()
    }

    fun dismissExplanationNotice() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dismissExplanationNoticeImmediate()
        } else {
            mainHandler.post { dismissExplanationNoticeImmediate() }
        }
    }

    private fun dismissExplanationNoticeImmediate() {
        val view = noticeView
        val wm = noticeWindowManager
        noticeView = null
        noticeWindowManager = null
        if (view != null && wm != null) {
            try {
                wm.removeViewImmediate(view)
            } catch (_: Exception) {
                try {
                    wm.removeView(view)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun showExplanationNotice(
        service: AccessibilityService,
        title: String,
        explanation: String,
        lockForLife: Boolean
    ) {
        dismissExplanationNoticeImmediate()

        val canUseA11yOverlay = Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1
        val canUseAppOverlay = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            Settings.canDrawOverlays(service.applicationContext)
        if (!canUseA11yOverlay && !canUseAppOverlay) return

        val ctx: Context = if (canUseA11yOverlay) service else service.applicationContext
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return

        val windowType = if (canUseA11yOverlay) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val root = FrameLayout(ctx).apply {
            setBackgroundColor(Color.parseColor("#E60B1220"))
            isClickable = true
            isFocusable = true
        }

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(ctx, 22)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FFFFFF"))
                cornerRadius = dp(ctx, 20).toFloat()
            }
        }

        val badge = TextView(ctx).apply {
            text = "WHY YOU WERE REDIRECTED"
            setTextColor(Color.parseColor("#1D4ED8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(dp(ctx, 10), dp(ctx, 5), dp(ctx, 10), dp(ctx, 5))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#DBEAFE"))
                cornerRadius = dp(ctx, 999).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(ctx, 12)
            }
        }

        val titleTv = TextView(ctx).apply {
            text = title
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTypeface(Typeface.DEFAULT_BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(ctx, 10)
            }
        }

        val bodyTv = TextView(ctx).apply {
            text = explanation
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(ctx, 4).toFloat(), 1f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(ctx, 18)
            }
        }

        val primaryBtn = TextView(ctx).apply {
            text = "Got It — Stay Protected"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(dp(ctx, 16), dp(ctx, 13), dp(ctx, 16), dp(ctx, 13))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1D4ED8"))
                cornerRadius = dp(ctx, 999).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(ctx, 10)
            }
            setOnClickListener {
                dismissExplanationNotice()
            }
        }

        val secondaryBtn = TextView(ctx).apply {
            text = if (lockForLife) "Open Screen Guard" else "Go to Protect Tab to Unlock"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#1D4ED8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(dp(ctx, 14), dp(ctx, 11), dp(ctx, 14), dp(ctx, 11))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EFF6FF"))
                cornerRadius = dp(ctx, 999).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                dismissExplanationNotice()
                try {
                    val intent = Intent(service, MainActivity::class.java).apply {
                        putExtra("navigateToTab", if (lockForLife) "HOME" else "PROTECT")
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP
                        )
                    }
                    service.startActivity(intent)
                } catch (_: Exception) {
                }
            }
        }

        card.addView(badge)
        card.addView(titleTv)
        card.addView(bodyTv)
        card.addView(primaryBtn)
        card.addView(secondaryBtn)

        val cardParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ).apply {
            val margin = dp(ctx, 24)
            setMargins(margin, margin, margin, margin)
        }
        root.addView(card, cardParams)

        val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        try {
            wm.addView(root, layoutParams)
            noticeView = root
            noticeWindowManager = wm
            android.util.Log.i("SG_TAMPER_GUARD", "Displayed explanation overlay type=$windowType")
        } catch (e: Exception) {
            android.util.Log.w("SG_TAMPER_GUARD", "Failed to display explanation overlay type=$windowType", e)
        }
    }

    private fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
}
