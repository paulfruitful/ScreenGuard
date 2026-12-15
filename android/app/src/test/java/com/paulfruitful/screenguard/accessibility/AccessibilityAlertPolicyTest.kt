package com.paulfruitful.screenguard.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityAlertPolicyTest {

    private fun baseInput(
        protectionEnabled: Boolean = true,
        lockActive: Boolean = false,
        hasCompletedSetup: Boolean = true,
        accessibilityEnabledInSettings: Boolean = true,
        serviceConnected: Boolean = true,
        overlayGranted: Boolean = true,
        deviceAdminActive: Boolean = true,
        nowMs: Long = 100_000L,
        graceUntilMs: Long = 0L,
        snoozedUntilMs: Long = 0L,
        lastAlertShownMs: Long = 0L,
        isOverlayShowing: Boolean = false,
        tamperLockTriggered: Boolean = false,
        forceImmediate: Boolean = false
    ) = AlertPolicyInput(
        protectionEnabled = protectionEnabled,
        lockActive = lockActive,
        hasCompletedSetup = hasCompletedSetup,
        accessibilityEnabledInSettings = accessibilityEnabledInSettings,
        serviceConnected = serviceConnected,
        overlayGranted = overlayGranted,
        deviceAdminActive = deviceAdminActive,
        nowMs = nowMs,
        graceUntilMs = graceUntilMs,
        snoozedUntilMs = snoozedUntilMs,
        lastAlertShownMs = lastAlertShownMs,
        isOverlayShowing = isOverlayShowing,
        tamperLockTriggered = tamperLockTriggered,
        forceImmediate = forceImmediate
    )

    @Test
    fun healthyProtectionDismissesAlertsAndClearsTamperFlags() {
        val decision = AccessibilityAlertPolicy.evaluate(baseInput())
        assertEquals(AlertFaultKind.NONE, decision.faultKind)
        assertTrue(decision.shouldDismissAll)
        assertFalse(decision.shouldAlert)
        assertTrue(decision.clearTamperLockFlag)
        assertTrue(decision.clearGracePeriod)
    }

    @Test
    fun doesNotAlertBeforeInitialSetupCompletesWhenUnlocked() {
        val decision = AccessibilityAlertPolicy.evaluate(
            baseInput(
                hasCompletedSetup = false,
                accessibilityEnabledInSettings = false,
                serviceConnected = false
            )
        )
        assertFalse(decision.shouldAlert)
        assertFalse(decision.shouldShowOverlay)
        assertFalse(decision.shouldPostNotification)
        assertFalse(decision.shouldTriggerDeviceLockNow)
    }

    @Test
    fun triggersUrgentAlertWhenAccessibilityToggledOffAfterSetup() {
        val decision = AccessibilityAlertPolicy.evaluate(
            baseInput(
                lockActive = false,
                hasCompletedSetup = true,
                accessibilityEnabledInSettings = false,
                serviceConnected = false,
                overlayGranted = true
            )
        )
        assertEquals(AlertFaultKind.ACCESSIBILITY_DISABLED, decision.faultKind)
        assertTrue(decision.shouldAlert)
        assertTrue(decision.shouldPostNotification)
        assertTrue(decision.shouldShowOverlay)
        assertTrue(decision.allowSnoozeButton)
        assertFalse(decision.shouldTriggerDeviceLockNow)
    }

    @Test
    fun triggersLockNowAndDisablesSnoozeWhenAccessibilityToggledOffWhileLocked() {
        val decision = AccessibilityAlertPolicy.evaluate(
            baseInput(
                lockActive = true,
                deviceAdminActive = true,
                accessibilityEnabledInSettings = false,
                serviceConnected = false,
                overlayGranted = true,
                snoozedUntilMs = 999_999L // Must be ignored when locked
            )
        )
        assertEquals(AlertFaultKind.ACCESSIBILITY_DISABLED, decision.faultKind)
        assertTrue(decision.shouldTriggerDeviceLockNow)
        assertTrue(decision.markTamperLockTriggered)
        assertFalse(decision.allowSnoozeButton)
        assertTrue(decision.shouldShowOverlay)
        assertTrue(decision.shouldPostNotification)
        assertEquals(60_000L, decision.resetGracePeriodMs)
    }

    @Test
    fun triggersLockNowOnceWhenOverlayToggledOffWhileLocked() {
        val first = AccessibilityAlertPolicy.evaluate(
            baseInput(
                lockActive = true,
                deviceAdminActive = true,
                accessibilityEnabledInSettings = true,
                serviceConnected = true,
                overlayGranted = false,
                tamperLockTriggered = false
            )
        )
        assertEquals(AlertFaultKind.OVERLAY_DISABLED, first.faultKind)
        assertTrue(first.shouldTriggerDeviceLockNow)
        assertTrue(first.markTamperLockTriggered)
        assertFalse(first.shouldShowOverlay)
        assertTrue(first.shouldPostNotification)

        val second = AccessibilityAlertPolicy.evaluate(
            baseInput(
                lockActive = true,
                deviceAdminActive = true,
                accessibilityEnabledInSettings = true,
                serviceConnected = true,
                overlayGranted = false,
                tamperLockTriggered = true
            )
        )
        assertFalse(second.shouldTriggerDeviceLockNow)
    }

    @Test
    fun respectsOneMinuteResetGracePeriodThenReAlertsAfterExpiry() {
        val graceUntil = 100_000L + AccessibilityAlertPolicy.LOCKED_RESET_GRACE_PERIOD_MS
        val duringGrace = AccessibilityAlertPolicy.evaluate(
            baseInput(
                lockActive = true,
                deviceAdminActive = true,
                accessibilityEnabledInSettings = false,
                serviceConnected = false,
                overlayGranted = true,
                nowMs = 130_000L,
                graceUntilMs = graceUntil,
                tamperLockTriggered = false
            )
        )
        assertFalse(duringGrace.shouldShowOverlay)
        assertFalse(duringGrace.shouldTriggerDeviceLockNow)
        assertTrue(duringGrace.shouldPostNotification)

        val afterGrace = AccessibilityAlertPolicy.evaluate(
            baseInput(
                lockActive = true,
                deviceAdminActive = true,
                accessibilityEnabledInSettings = false,
                serviceConnected = false,
                overlayGranted = true,
                nowMs = graceUntil + 1L,
                graceUntilMs = graceUntil,
                tamperLockTriggered = true
            )
        )
        assertTrue(afterGrace.shouldShowOverlay)
        assertTrue(afterGrace.shouldPostNotification)
        assertFalse(afterGrace.allowSnoozeButton)
    }

    @Test
    fun oemBackgroundKillShowsShieldWithoutTriggeringLockNow() {
        val decision = AccessibilityAlertPolicy.evaluate(
            baseInput(
                lockActive = true,
                deviceAdminActive = true,
                accessibilityEnabledInSettings = true,
                serviceConnected = false,
                overlayGranted = true
            )
        )
        assertEquals(AlertFaultKind.SERVICE_CRASHED_OR_STOPPED, decision.faultKind)
        assertFalse(decision.shouldTriggerDeviceLockNow)
        assertTrue(decision.shouldShowOverlay)
        assertFalse(decision.allowSnoozeButton)
    }

    @Test
    fun settingsShortcutsAreGatedWhenLockedAndHealthyButAllowedWhenBroken() {
        assertFalse(
            PermissionSettingsGatePolicy.canOpenAccessibilitySettings(
                lockActive = true,
                accessibilityEnabledInSettings = true,
                serviceConnected = true
            )
        )
        assertTrue(
            PermissionSettingsGatePolicy.canOpenAccessibilitySettings(
                lockActive = true,
                accessibilityEnabledInSettings = true,
                serviceConnected = false
            )
        )
        assertTrue(
            PermissionSettingsGatePolicy.canOpenAccessibilitySettings(
                lockActive = true,
                accessibilityEnabledInSettings = false,
                serviceConnected = false
            )
        )
        assertFalse(
            PermissionSettingsGatePolicy.canOpenOverlaySettings(
                lockActive = true,
                overlayGranted = true
            )
        )
        assertTrue(
            PermissionSettingsGatePolicy.canOpenOverlaySettings(
                lockActive = true,
                overlayGranted = false
            )
        )
        assertTrue(
            PermissionSettingsGatePolicy.canOpenOverlaySettings(
                lockActive = false,
                overlayGranted = true
            )
        )
    }
}
