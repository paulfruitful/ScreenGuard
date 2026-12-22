package com.paulfruitful.screenguard.admin

import com.paulfruitful.screenguard.accountability.DeviceEnforcementState
import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceOwnerPolicyTest {

    @Test
    fun buildAdbProvisionCommand_usesExpectedComponentName() {
        assertEquals(
            "adb shell dpm set-device-owner com.paulfruitful.screenguard/.admin.ScreenGuardDeviceAdminReceiver",
            DeviceAdminController.buildAdbProvisionCommand()
        )
        assertEquals(
            "adb shell dpm set-device-owner com.paulfruitful.screenguard/.admin.ScreenGuardDeviceAdminReceiver",
            DeviceAdminController.buildAdbProvisionCommand("")
        )
    }

    @Test
    fun resolveTechnicalEnforcementCode_reportsFullOsLockWhenDeviceOwnerEnforcesForceStopAndUninstall() {
        val fullOsLock = DeviceEnforcementState(
            deviceAdminActive = true,
            deviceOwnerActive = true,
            managedUninstallPolicyActive = true,
            forceStopBlocked = true,
            safeBootBlocked = true
        )
        assertEquals(
            "DEVICE_OWNER_FORCE_STOP_AND_UNINSTALL_LOCKED",
            DeviceAdminController.resolveTechnicalEnforcementCode(fullOsLock)
        )

        val ownerUninstallOnly = fullOsLock.copy(forceStopBlocked = false)
        assertEquals(
            "DEVICE_OWNER_POLICY_OBSERVED",
            DeviceAdminController.resolveTechnicalEnforcementCode(ownerUninstallOnly)
        )

        val ownerNotYetLocked = fullOsLock.copy(forceStopBlocked = false, managedUninstallPolicyActive = false)
        assertEquals(
            "DEVICE_OWNER_READY",
            DeviceAdminController.resolveTechnicalEnforcementCode(ownerNotYetLocked)
        )

        val adminOnly = DeviceEnforcementState(deviceAdminActive = true)
        assertEquals(
            "DEVICE_ADMIN_SUPPORT_ONLY",
            DeviceAdminController.resolveTechnicalEnforcementCode(adminOnly)
        )

        assertEquals(
            "NONE",
            DeviceAdminController.resolveTechnicalEnforcementCode(DeviceEnforcementState())
        )
    }
}
