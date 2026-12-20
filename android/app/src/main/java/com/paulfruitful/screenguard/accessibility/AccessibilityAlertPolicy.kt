package com.paulfruitful.screenguard.accessibility

enum class AlertFaultKind {
    NONE,
    SERVICE_CRASHED_OR_STOPPED,
    ACCESSIBILITY_DISABLED,
    OVERLAY_DISABLED,
    BOTH_DISABLED
}

data class AlertPolicyInput(
    val protectionEnabled: Boolean,
    val lockActive: Boolean,
    val hasCompletedSetup: Boolean,
    val accessibilityEnabledInSettings: Boolean,
    val serviceConnected: Boolean,
    val overlayGranted: Boolean,
    val deviceAdminActive: Boolean,
    val nowMs: Long,
    val graceUntilMs: Long,
    val snoozedUntilMs: Long,
    val lastAlertShownMs: Long,
    val isOverlayShowing: Boolean,
    val tamperLockTriggered: Boolean,
    val forceImmediate: Boolean,
    val minAlertIntervalMs: Long = 20_000L,
    val usageAccessGranted: Boolean = false,
    val inAllowedSettingsOrSelfScreen: Boolean = false,
    val pendingSettingsLaunchUntilMs: Long = 0L
)

data class AlertPolicyDecision(
    val faultKind: AlertFaultKind,
    val shouldDismissAll: Boolean,
    val shouldAlert: Boolean,
    val shouldPostNotification: Boolean,
    val shouldShowOverlay: Boolean,
    val shouldHideOverlayNow: Boolean,
    val shouldBlockPipAndMedia: Boolean,
    val shouldTriggerDeviceLockNow: Boolean,
    val allowSnoozeButton: Boolean,
    val resetGracePeriodMs: Long,
    val clearTamperLockFlag: Boolean,
    val markTamperLockTriggered: Boolean,
    val clearGracePeriod: Boolean
) {
    val hasFault: Boolean get() = faultKind != AlertFaultKind.NONE
}

/**
 * Pure decision policy for Accessibility & Overlay disconnect/tamper alerts.
 *
 * Behavior:
 * - Casts the opaque Accessibility Connect overlay across EVERY app until Accessibility is
 *   restored, hiding it ONLY while the user is inside Android Settings (or Screen Guard) when
 *   Usage Access is granted (falling back to a short reset window if Usage Access is not yet granted).
 * - Blocks Picture-in-Picture / media playback while any fault persists.
 * - Triggers `DevicePolicyManager.lockNow()` once per disconnect/revoke transition when Protection
 *   Lock and Device Admin are active outside an active reset window.
 */
object AccessibilityAlertPolicy {
    const val LOCKED_RESET_GRACE_PERIOD_MS = 60_000L
    const val SETTINGS_TRANSITION_WINDOW_MS = 2_500L
    const val UNLOCKED_SNOOZE_DURATION_MS = 5 * 60 * 1000L

    fun evaluate(input: AlertPolicyInput): AlertPolicyDecision {
        val shouldProtect = input.protectionEnabled || input.lockActive
        if (!shouldProtect) {
            return AlertPolicyDecision(
                faultKind = AlertFaultKind.NONE,
                shouldDismissAll = true,
                shouldAlert = false,
                shouldPostNotification = false,
                shouldShowOverlay = false,
                shouldHideOverlayNow = true,
                shouldBlockPipAndMedia = false,
                shouldTriggerDeviceLockNow = false,
                allowSnoozeButton = true,
                resetGracePeriodMs = LOCKED_RESET_GRACE_PERIOD_MS,
                clearTamperLockFlag = true,
                markTamperLockTriggered = false,
                clearGracePeriod = true
            )
        }

        val accessibilityRevoked = !input.accessibilityEnabledInSettings
        val serviceStopped = input.accessibilityEnabledInSettings && !input.serviceConnected
        val overlayRevoked = !input.overlayGranted

        val faultKind = when {
            accessibilityRevoked && overlayRevoked -> AlertFaultKind.BOTH_DISABLED
            accessibilityRevoked -> AlertFaultKind.ACCESSIBILITY_DISABLED
            serviceStopped && overlayRevoked -> AlertFaultKind.BOTH_DISABLED
            serviceStopped -> AlertFaultKind.SERVICE_CRASHED_OR_STOPPED
            overlayRevoked -> AlertFaultKind.OVERLAY_DISABLED
            else -> AlertFaultKind.NONE
        }

        if (faultKind == AlertFaultKind.NONE) {
            return AlertPolicyDecision(
                faultKind = AlertFaultKind.NONE,
                shouldDismissAll = true,
                shouldAlert = false,
                shouldPostNotification = false,
                shouldShowOverlay = false,
                shouldHideOverlayNow = true,
                shouldBlockPipAndMedia = false,
                shouldTriggerDeviceLockNow = false,
                allowSnoozeButton = !input.lockActive,
                resetGracePeriodMs = LOCKED_RESET_GRACE_PERIOD_MS,
                clearTamperLockFlag = true,
                markTamperLockTriggered = false,
                clearGracePeriod = true
            )
        }

        if (!input.hasCompletedSetup && !input.lockActive) {
            return AlertPolicyDecision(
                faultKind = faultKind,
                shouldDismissAll = false,
                shouldAlert = false,
                shouldPostNotification = false,
                shouldShowOverlay = false,
                shouldHideOverlayNow = false,
                shouldBlockPipAndMedia = false,
                shouldTriggerDeviceLockNow = false,
                allowSnoozeButton = true,
                resetGracePeriodMs = LOCKED_RESET_GRACE_PERIOD_MS,
                clearTamperLockFlag = false,
                markTamperLockTriggered = false,
                clearGracePeriod = false
            )
        }

        val inGracePeriod = input.nowMs < input.graceUntilMs
        val inPendingSettingsTransition = input.nowMs < input.pendingSettingsLaunchUntilMs
        val isSnoozed = !input.lockActive && !input.usageAccessGranted && input.nowMs < input.snoozedUntilMs
        val explicitPermissionRevoked = accessibilityRevoked || overlayRevoked

        val shouldLockNow = input.lockActive &&
            input.deviceAdminActive &&
            explicitPermissionRevoked &&
            !input.tamperLockTriggered &&
            !inGracePeriod

        val suppressOverlayForSettings = if (input.usageAccessGranted) {
            input.inAllowedSettingsOrSelfScreen || inPendingSettingsTransition
        } else {
            inGracePeriod || isSnoozed
        }

        val intervalElapsed = (input.nowMs - input.lastAlertShownMs) >= input.minAlertIntervalMs
        val shouldShowOverlay = input.overlayGranted &&
            !suppressOverlayForSettings &&
            (input.forceImmediate || !input.isOverlayShowing || intervalElapsed)

        val shouldHideOverlayNow = suppressOverlayForSettings || !input.overlayGranted

        val shouldPostNotification = input.forceImmediate ||
            !inGracePeriod ||
            input.lockActive ||
            intervalElapsed

        return AlertPolicyDecision(
            faultKind = faultKind,
            shouldDismissAll = false,
            shouldAlert = true,
            shouldPostNotification = shouldPostNotification,
            shouldShowOverlay = shouldShowOverlay,
            shouldHideOverlayNow = shouldHideOverlayNow,
            shouldBlockPipAndMedia = true,
            shouldTriggerDeviceLockNow = shouldLockNow,
            allowSnoozeButton = !input.lockActive && !input.usageAccessGranted,
            resetGracePeriodMs = LOCKED_RESET_GRACE_PERIOD_MS,
            clearTamperLockFlag = false,
            markTamperLockTriggered = shouldLockNow,
            clearGracePeriod = false
        )
    }
}

/**
 * Pure policy governing whether in-app shortcuts to Accessibility or Display Over Other Apps
 * Settings may be opened while Protection Lock is active.
 */
object PermissionSettingsGatePolicy {
    fun canOpenAccessibilitySettings(
        lockActive: Boolean,
        accessibilityEnabledInSettings: Boolean,
        serviceConnected: Boolean
    ): Boolean {
        if (!lockActive) return true
        return !accessibilityEnabledInSettings || !serviceConnected
    }

    fun canOpenOverlaySettings(
        lockActive: Boolean,
        overlayGranted: Boolean
    ): Boolean {
        if (!lockActive) return true
        return !overlayGranted
    }
}
