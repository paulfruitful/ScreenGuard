package com.paulfruitful.screenguard.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTamperGuardTest {

    @Test
    fun appInfoForceStopForScreenGuard_isBlockedWithClearExplanationWhenLocked() {
        val match = SettingsTamperGuard.detectTamperTarget(
            packageName = "com.miui.securitycenter",
            visibleText = "App info Screen Guard Force stop Uninstall Clear data Battery saver",
            lockActive = true,
            lockForLife = false,
            permissionsHealthy = true,
            inGraceWindow = false
        )
        assertTrue(match.shouldBlock)
        assertEquals(SettingsTamperKind.FORCE_STOP_OR_APP_INFO, match.kind)
        assertTrue(match.title.contains("Force Stop", ignoreCase = true))
        assertTrue(match.explanation.contains("Protection Lock", ignoreCase = true))
        assertTrue(match.explanation.contains("5-minute Cool-Off", ignoreCase = true))
    }

    @Test
    fun appInfoForceStopForScreenGuard_isAllowedWhenProtectionLockIsOff() {
        val match = SettingsTamperGuard.detectTamperTarget(
            packageName = "com.android.settings",
            visibleText = "App info Screen Guard Force stop Uninstall Clear storage",
            lockActive = false,
            lockForLife = false,
            permissionsHealthy = true,
            inGraceWindow = false
        )
        assertFalse(match.shouldBlock)
    }

    @Test
    fun otherAppsAppInfoAndNormalSettings_areNeverBlocked() {
        val chromeAppInfo = SettingsTamperGuard.detectTamperTarget(
            packageName = "com.android.settings",
            visibleText = "App info Chrome Force stop Clear cache Disable",
            lockActive = true,
            lockForLife = true,
            permissionsHealthy = true,
            inGraceWindow = false
        )
        assertFalse("Other apps' App Info must never be blocked", chromeAppInfo.shouldBlock)

        val accountsPage = SettingsTamperGuard.detectTamperTarget(
            packageName = "com.android.settings",
            visibleText = "Passwords & accounts Google Xiaomi Add account",
            lockActive = true,
            lockForLife = true,
            permissionsHealthy = true,
            inGraceWindow = false
        )
        assertFalse("Settings -> Accounts must never be blocked", accountsPage.shouldBlock)
    }

    @Test
    fun accessibilityAndDeviceAdminDisableForScreenGuard_areBlockedWhenHealthyAndLocked() {
        val a11yDisable = SettingsTamperGuard.detectTamperTarget(
            packageName = "com.android.settings",
            visibleText = "Accessibility Use Screen Guard Screen Guard shortcut Stop",
            lockActive = true,
            lockForLife = true,
            permissionsHealthy = true,
            inGraceWindow = false
        )
        assertTrue(a11yDisable.shouldBlock)
        assertEquals(SettingsTamperKind.ACCESSIBILITY_DISABLE, a11yDisable.kind)
        assertTrue(a11yDisable.explanation.contains("Lock for Life", ignoreCase = true))

        val adminDisable = SettingsTamperGuard.detectTamperTarget(
            packageName = "com.android.settings",
            visibleText = "Device admin app Screen Guard Deactivate this device admin app",
            lockActive = true,
            lockForLife = false,
            permissionsHealthy = true,
            inGraceWindow = false
        )
        assertTrue(adminDisable.shouldBlock)
        assertEquals(SettingsTamperKind.DEVICE_ADMIN_DISABLE, adminDisable.kind)
    }

    @Test
    fun settingsTamperGuard_neverBlocksDuringPermissionRecoveryOrResetGrace() {
        val duringSetup = SettingsTamperGuard.detectTamperTarget(
            packageName = "com.android.settings",
            visibleText = "Accessibility Use Screen Guard",
            lockActive = true,
            lockForLife = false,
            permissionsHealthy = false,
            inGraceWindow = false
        )
        assertFalse("Must allow Settings when permissions are unhealthy/recovering", duringSetup.shouldBlock)

        val duringGrace = SettingsTamperGuard.detectTamperTarget(
            packageName = "com.miui.securitycenter",
            visibleText = "App info Screen Guard Force stop",
            lockActive = true,
            lockForLife = false,
            permissionsHealthy = true,
            inGraceWindow = true
        )
        assertFalse("Must allow Settings during 1-minute reset grace window", duringGrace.shouldBlock)
    }
}
