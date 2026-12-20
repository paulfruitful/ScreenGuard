package com.paulfruitful.screenguard.accessibility

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import com.paulfruitful.screenguard.accountability.AccountabilityManager
import com.paulfruitful.screenguard.storage.LocalStorage

/**
 * Full-screen urgent notification Activity that renders identically to the Screen Guard
 * protective shield when the user taps the urgent disconnect notification or when a
 * full-screen intent fires after Android / Xiaomi stops the AccessibilityService or
 * Display Over Other Apps is revoked.
 */
class AccessibilityAlertActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        LocalStorage.init(applicationContext)
        AccountabilityManager.init(applicationContext)

        if (handleIntentAction(intent)) {
            return
        }

        renderAlertView()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (handleIntentAction(intent)) {
            return
        }
        renderAlertView()
    }

    private fun handleIntentAction(launchIntent: Intent?): Boolean {
        val faultKind = resolveFaultKind(launchIntent)
        if (faultKind == AlertFaultKind.NONE) {
            AccessibilityDisconnectAlertManager.onServiceReconnected(applicationContext)
            finish()
            return true
        }
        if (launchIntent?.getBooleanExtra(
                AccessibilityDisconnectAlertManager.EXTRA_AUTO_OPEN_SETTINGS,
                false
            ) == true
        ) {
            AccessibilityDisconnectAlertManager.openRepairSettings(this, faultKind)
            finish()
            return true
        }
        return false
    }

    private fun renderAlertView() {
        val faultKind = resolveFaultKind(intent)
        if (faultKind == AlertFaultKind.NONE) {
            AccessibilityDisconnectAlertManager.onServiceReconnected(applicationContext)
            finish()
            return
        }

        val lockActive = AccountabilityManager.isLockActive(applicationContext)
        val usageAccessGranted = ForegroundSettingsDetector.hasUsageStatsPermission(applicationContext)
        AccessibilityDisconnectAlertManager.activeAlertActivity = this

        val shieldView = AccessibilityDisconnectAlertManager.buildShieldAlertView(
            context = this,
            faultKind = faultKind,
            allowSnoozeButton = !lockActive && !usageAccessGranted,
            usageAccessGranted = usageAccessGranted,
            onResetClicked = {
                AccessibilityDisconnectAlertManager.openRepairSettings(this, faultKind)
                finish()
            },
            onSnoozeClicked = {
                AccessibilityDisconnectAlertManager.snoozeOverlay(this)
                finish()
            }
        )
        setContentView(shieldView)
    }

    private fun resolveFaultKind(launchIntent: Intent?): AlertFaultKind {
        val liveFault = AccessibilityDisconnectAlertManager.resolveCurrentFaultKind(applicationContext)
        if (liveFault != AlertFaultKind.NONE) return liveFault
        val raw = launchIntent?.getStringExtra(AccessibilityDisconnectAlertManager.EXTRA_FAULT_KIND)
        return try {
            if (raw.isNullOrBlank()) AlertFaultKind.NONE else AlertFaultKind.valueOf(raw)
        } catch (_: Exception) {
            AlertFaultKind.NONE
        }
    }

    override fun onResume() {
        super.onResume()
        if (AccessibilityDisconnectAlertManager.resolveCurrentFaultKind(applicationContext) == AlertFaultKind.NONE) {
            AccessibilityDisconnectAlertManager.onServiceReconnected(applicationContext)
            finish()
        }
    }

    override fun onDestroy() {
        if (AccessibilityDisconnectAlertManager.activeAlertActivity === this) {
            AccessibilityDisconnectAlertManager.activeAlertActivity = null
        }
        super.onDestroy()
    }
}
