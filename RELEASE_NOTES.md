# Screen Guard v1.8.0 — Release Notes

**Browse Safe. Live Free.**  
*Release Date: December 22, 2026 | Platform: Android 11–17 (32-bit & 64-bit ARM)*

---

## Overview

Screen Guard v1.8.0 adds **Android Device Owner Mode** for true OS-level **Force Stop, Clear Data, Safe Mode, and Uninstall protection**—physically greying out Force Stop and Uninstall inside Android Settings when self-provisioned via ADB.

---

## What's New in v1.8.0

### OS-Level Force-Stop & Uninstall Lock (Android Device Owner Mode)
- **OS-Enforced Policies:** When enrolled as Android Device Owner (`adb shell dpm set-device-owner com.paulfruitful.screenguard/.admin.ScreenGuardDeviceAdminReceiver`), Screen Guard applies:
  - `UserManager.DISALLOW_APPS_CONTROL` — physically greys out **Force stop**, **Clear storage/cache**, and **Disable** in Android Settings.
  - `DevicePolicyManager.setUninstallBlocked(true)` — blocks uninstallation of Screen Guard at the OS level while keeping in-place updates working normally.
  - `UserManager.DISALLOW_SAFE_BOOT` — prevents rebooting into Safe Mode to bypass protection.
- **Automatic Sync with Protection Lock & Boot:** OS Force-Stop & Uninstall protection activates automatically upon Device Owner enrollment, when Protection Lock / Lock for Life is enabled, and across reboots.
- **Protect Tab Controls & Clean Unenrollment:** Added a dedicated **OS Force-Stop Lock** card in the **Protect** tab showing live enforcement checkmarks, one-tap lock activation, ADB provisioning instructions, and clean **Suspend OS Lock** / **Remove Device Owner** controls (gated behind unlocking Protection Lock—no factory reset required).

---

## Privacy Guarantee

- **100% On-Device Processing:** All visual protection, PiP dismissal, DNS filtering, and Device Owner policies stay strictly on your device.
- **Zero External Uploads:** No screenshots, audio, browsing history, or secrets are ever uploaded.
