package com.paulfruitful.screenguard.admin

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import com.paulfruitful.screenguard.accountability.DeviceEnforcementState
import com.paulfruitful.screenguard.storage.ActivityLogRecord
import com.paulfruitful.screenguard.storage.LocalStorage

/**
 * Wrapper around Android Device Administration & opt-in Device Owner policies.
 *
 * - Standard Device Administrator (`BIND_DEVICE_ADMIN`): supports `force-lock` and accurate
 *   activation/deactivation reporting. Does NOT grey out Force Stop or Uninstall on its own.
 * - Optional Device Owner Mode (self-provisioned by the device owner via ADB):
 *   When `dpm.isDeviceOwnerApp(packageName)` is true, Screen Guard applies OS-level
 *   anti-tamper protections:
 *   1. `setUninstallBlocked(admin, packageName, true)` — greys out **Uninstall** for Screen Guard.
 *   2. `addUserRestriction(admin, UserManager.DISALLOW_APPS_CONTROL)` — greys out **Force stop**,
 *      **Clear storage/cache**, and **Disable** in Android Settings.
 *   3. `addUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)` — blocks Safe Mode bypass.
 *
 * Deliberately NEVER sets `DISALLOW_INSTALL_APPS`, `DISALLOW_FACTORY_RESET`, or
 * `DISALLOW_DEBUGGING_FEATURES`, so in-place app updates, ADB, and clean unenrollment remain safe.
 */
object DeviceAdminController {

    const val DEFAULT_PACKAGE_NAME = "com.paulfruitful.screenguard"
    const val RECEIVER_SHORT_NAME = ".admin.ScreenGuardDeviceAdminReceiver"

    fun buildAdbProvisionCommand(packageName: String = DEFAULT_PACKAGE_NAME): String {
        val pkg = packageName.ifBlank { DEFAULT_PACKAGE_NAME }
        return "adb shell dpm set-device-owner $pkg/$RECEIVER_SHORT_NAME"
    }

    fun componentName(context: Context): ComponentName =
        ComponentName(context, ScreenGuardDeviceAdminReceiver::class.java)

    private fun policyManager(context: Context): DevicePolicyManager? =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager

    fun isAdminActive(context: Context): Boolean = try {
        policyManager(context)?.isAdminActive(componentName(context)) == true
    } catch (_: Exception) {
        false
    }

    fun isDeviceOwner(context: Context): Boolean = try {
        policyManager(context)?.isDeviceOwnerApp(context.packageName) == true
    } catch (_: Exception) {
        false
    }

    fun currentState(context: Context): DeviceEnforcementState {
        val adbCmd = buildAdbProvisionCommand(context.packageName)
        val dpm = policyManager(context) ?: return DeviceEnforcementState(adbProvisionCommand = adbCmd)
        val component = componentName(context)
        val adminActive = try {
            dpm.isAdminActive(component)
        } catch (_: Exception) {
            false
        }
        val ownerActive = try {
            dpm.isDeviceOwnerApp(context.packageName)
        } catch (_: Exception) {
            false
        }
        val profileOwnerActive = try {
            dpm.isProfileOwnerApp(context.packageName)
        } catch (_: Exception) {
            false
        }
        val uninstallPolicy = if (ownerActive || profileOwnerActive) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    dpm.isUninstallBlocked(component, context.packageName)
                } else {
                    false
                }
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }

        var forceStopBlocked = false
        var safeBootBlocked = false
        if (ownerActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val restrictions = dpm.getUserRestrictions(component)
                forceStopBlocked = restrictions.getBoolean(UserManager.DISALLOW_APPS_CONTROL, false)
                safeBootBlocked = restrictions.getBoolean(UserManager.DISALLOW_SAFE_BOOT, false)
            } catch (_: Exception) {
            }
        }

        return DeviceEnforcementState(
            deviceAdminActive = adminActive,
            deviceAdminComponent = component.flattenToString(),
            deviceOwnerActive = ownerActive,
            profileOwnerActive = profileOwnerActive,
            managedUninstallPolicyActive = uninstallPolicy,
            forceStopBlocked = forceStopBlocked,
            safeBootBlocked = safeBootBlocked,
            adbProvisionCommand = adbCmd
        )
    }

    /**
     * Applies true OS-level Force-Stop, Clear-Data, Safe-Mode, and Uninstall protection when
     * Screen Guard is enrolled as Android Device Owner.
     */
    fun applyDeviceOwnerProtection(context: Context): DeviceEnforcementState {
        val appCtx = context.applicationContext
        val dpm = policyManager(appCtx) ?: return currentState(appCtx)
        val component = componentName(appCtx)
        if (!isDeviceOwner(appCtx)) {
            return currentState(appCtx)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                dpm.setUninstallBlocked(component, appCtx.packageName, true)
                dpm.addUserRestriction(component, UserManager.DISALLOW_APPS_CONTROL)
                dpm.addUserRestriction(component, UserManager.DISALLOW_SAFE_BOOT)
            }
            LocalStorage.init(appCtx)
            LocalStorage.appendActivityLog(
                appCtx,
                ActivityLogRecord(
                    type = "ACCOUNTABILITY",
                    title = "OS Force-Stop & Uninstall Lock Applied (Device Owner)",
                    detail = "Enabled Android Device Owner setUninstallBlocked, DISALLOW_APPS_CONTROL (Force Stop / Clear Data disabled), and DISALLOW_SAFE_BOOT.",
                    packageName = appCtx.packageName
                )
            )
        } catch (_: Exception) {
        }
        return currentState(appCtx)
    }

    /**
     * Suspends OS-level Force-Stop, Clear-Data, Safe-Mode, and Uninstall restrictions while
     * keeping Device Owner enrollment intact (so re-locking is a single tap).
     * Callers MUST verify that Protection Lock / Lock for Life is NOT active before invoking.
     */
    fun clearDeviceOwnerProtection(context: Context): DeviceEnforcementState {
        val appCtx = context.applicationContext
        val dpm = policyManager(appCtx) ?: return currentState(appCtx)
        val component = componentName(appCtx)
        if (!isDeviceOwner(appCtx)) {
            return currentState(appCtx)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                dpm.clearUserRestriction(component, UserManager.DISALLOW_APPS_CONTROL)
                dpm.clearUserRestriction(component, UserManager.DISALLOW_SAFE_BOOT)
                dpm.setUninstallBlocked(component, appCtx.packageName, false)
            }
            LocalStorage.init(appCtx)
            LocalStorage.appendActivityLog(
                appCtx,
                ActivityLogRecord(
                    type = "ACCOUNTABILITY",
                    title = "OS Force-Stop & Uninstall Lock Suspended",
                    detail = "Cleared DISALLOW_APPS_CONTROL, DISALLOW_SAFE_BOOT, and uninstall block.",
                    packageName = appCtx.packageName
                )
            )
        } catch (_: Exception) {
        }
        return currentState(appCtx)
    }

    /**
     * Cleanly unenrolls Screen Guard as Device Owner without requiring a factory reset:
     * clears all user restrictions and uninstall block first, then calls `clearDeviceOwnerApp`.
     * Callers MUST verify that Protection Lock / Lock for Life is NOT active before invoking.
     */
    @Suppress("DEPRECATION")
    fun removeDeviceOwner(context: Context): Boolean {
        val appCtx = context.applicationContext
        val dpm = policyManager(appCtx) ?: return false
        if (!isDeviceOwner(appCtx)) return false
        return try {
            clearDeviceOwnerProtection(appCtx)
            dpm.clearDeviceOwnerApp(appCtx.packageName)
            LocalStorage.init(appCtx)
            LocalStorage.appendActivityLog(
                appCtx,
                ActivityLogRecord(
                    type = "ACCOUNTABILITY",
                    title = "Device Owner Unenrolled",
                    detail = "Cleared all Device Owner restrictions and removed Screen Guard as Device Owner.",
                    packageName = appCtx.packageName
                )
            )
            !isDeviceOwner(appCtx)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Pure JVM-testable helper summarizing technical enforcement level from a [DeviceEnforcementState].
     */
    fun resolveTechnicalEnforcementCode(state: DeviceEnforcementState): String = when {
        state.deviceOwnerActive && state.forceStopBlocked && state.managedUninstallPolicyActive ->
            "DEVICE_OWNER_FORCE_STOP_AND_UNINSTALL_LOCKED"
        state.deviceOwnerActive && state.managedUninstallPolicyActive ->
            "DEVICE_OWNER_POLICY_OBSERVED"
        state.deviceOwnerActive ->
            "DEVICE_OWNER_READY"
        state.deviceAdminActive ->
            "DEVICE_ADMIN_SUPPORT_ONLY"
        else ->
            "NONE"
    }

    fun buildActivationIntent(context: Context): Intent =
        Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, componentName(context))
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Enabling Device Administrator protects Screen Guard from quick one-tap " +
                    "uninstallation so you stay guarded in moments of temptation."
            )
            // Do NOT add FLAG_ACTIVITY_NEW_TASK: Android's DeviceAdminAdd explicitly calls
            // finish() and refuses to open if FLAG_ACTIVITY_NEW_TASK is present.
        }

    fun buildDeactivationIntent(context: Context): Intent =
        Intent(DeviceAdminReceiver.ACTION_DEVICE_ADMIN_DISABLE_REQUESTED).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, componentName(context))
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun openSettingsIntent(context: Context): Intent {
        val primary = Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (primary.resolveActivity(context.packageManager) != null) {
            primary
        } else {
            Intent(Settings.ACTION_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        }
    }

    fun canResolve(intent: Intent, context: Context): Boolean = try {
        intent.resolveActivity(context.packageManager) != null
    } catch (_: Exception) {
        false
    }

    /**
     * Supported device-admin capability: lock the screen immediately. Returns false when
     * administrator privileges are not active; never falls back to privileged tricks.
     */
    fun lockNow(context: Context): Boolean = try {
        val dpm = policyManager(context) ?: return false
        if (!isAdminActive(context)) {
            false
        } else {
            dpm.lockNow()
            true
        }
    } catch (_: Exception) {
        false
    }
}
