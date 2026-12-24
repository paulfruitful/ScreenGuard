# Screen Guard v1.8.2 — Release Notes

**Browse Safe. Live Free.**  
*Release Date: December 24, 2026 | Platform: Android 11–17 (32-bit & 64-bit ARM)*

---

## Overview

Screen Guard v1.8.2 fixes the Android 14–16 `ForegroundServiceDidNotStartInTimeException` crash loop in `ProtectionRecoveryService` and upgrades the **Settings Force-Stop Guard** for Xiaomi HyperOS / MIUI (`com.miui.securitycenter`) and stock Android App Info screens.

---

## What's New in v1.8.2

### Crash Loop & Notification Storm Fix
- **Eliminated `ForegroundServiceDidNotStartInTimeException`:** Replaced repeated `ContextCompat.startForegroundService()` calls to `ProtectionRecoveryService` with a crash-safe, deduplicated in-process recovery monitor backed by `ProtectionHealthJobService` and `DnsFilterVpnService`.
- **Throttled Disconnect Notifications & Job Rescheduling:** Prevented urgent notification `4109` and recovery job scheduling from spamming every 400 ms while disconnected.

### Reliable Xiaomi HyperOS & Android Force-Stop Prevention
- **Dedicated Settings UI Tree Reader:** Increased the Settings App-Info inspection budget to 220 nodes / 200 ms so bottom action bars (`split_action_bar` with **Force stop**, **Uninstall**, and **Clear cache/data** on Xiaomi HyperOS `com.miui.securitycenter`) are always captured.
- **Instant Header + Animation-Settle Detection:** Matches `App info` + `Screen Guard` immediately (with 0 ms, 180 ms, and 420 ms retries on window transitions), checks both `eventPkg` and `activePkg`, and no longer requires `SYSTEM_ALERT_WINDOW` when `TYPE_ACCESSIBILITY_OVERLAY` is active.

---

## Privacy Guarantee

- **100% On-Device Processing:** All Settings tamper checks, visual detection, PiP dismissal, and DNS filtering stay strictly on your device.
- **Zero External Uploads:** No screenshots, audio, browsing history, or secrets are ever uploaded.
