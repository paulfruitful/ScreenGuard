# Screen Guard v1.8.3 — Release Notes

**Browse Safe. Live Free.**  
*Release Date: December 24, 2026 | Platform: Android 11–17 (32-bit & 64-bit ARM)*

---

## Overview

Screen Guard v1.8.3 ensures the transparent **"WHY YOU WERE REDIRECTED"** explanation card reliably stays on screen whenever Protection Lock redirects away from Force Stop, App Info, Device Admin, or Accessibility tamper screens.

---

## What's New in v1.8.3

### Transparent Force-Stop Redirect Notice Fix
- **Fixed Immediate Self-Dismiss Race on Redirect Card:** Replaced the async `mainHandler.post` cleanup call inside `SettingsTamperGuard.showExplanationNotice()` with synchronous `dismissExplanationNoticeImmediate()`, preventing the newly drawn **"WHY YOU WERE REDIRECTED"** overlay card from being removed on the next main-thread tick.
- **Improved Diagnostics:** Added clear `SG_TAMPER_GUARD` overlay display logging for live ADB verification.

### Included from v1.8.2
- **Crash Loop & Notification Storm Fix:** Eliminated `ForegroundServiceDidNotStartInTimeException` in `ProtectionRecoveryService` and throttled disconnect alerts (`4109`) and recovery job rescheduling.
- **Reliable Xiaomi HyperOS & Android Force-Stop Guard:** Dedicated 220-node / 200 ms Settings UI reader, scrolled-header memory, and transition retries for `com.miui.securitycenter` (`ApplicationsDetailsActivity`) and stock Android Settings.

---

## Privacy Guarantee

- **100% On-Device Processing:** All Settings tamper checks, visual detection, PiP dismissal, and DNS filtering stay strictly on your device.
- **Zero External Uploads:** No screenshots, audio, browsing history, or secrets are ever uploaded.
