# Screen Guard v1.6.9 — Release Notes

**Browse Safe. Live Free.**  
*Release Date: December 15, 2026 | Platform: Android 11–17 (32-bit & 64-bit ARM)*

---

## Overview

Screen Guard v1.6.9 hardens Accessibility & Display Over Other Apps disconnect detection so users are immediately alerted even when the DNS Filter VPN is off or Recents is cleared, and locks permission management shortcuts while Protection Lock is active—preserving full Google Play Protect compatibility.

---

## What's New in v1.6.9

### Reliable Disconnect & Tamper Alerts (No Silent Drops)
- **Process-Death-Resilient Watchdog:** Added a system `JobScheduler` health monitor (`ProtectionHealthJobService`) alongside real-time `ContentObserver` and `AppOpsManager` watchers (`PermissionTamperObserver`) so Accessibility or Display Over Other Apps disconnects are detected promptly—even if the DNS Filter VPN is off or the app is swiped from Recents.
- **Always Triggers After Setup:** Disconnect alerts now fire both when Android/OEM stops the Accessibility service in the background and when Accessibility or Display Over Other Apps is toggled off in Settings.
- **Alarm-Priority Notification & Android 14+ Setup Support:** Upgraded the urgent alert channel with alarm audio/vibration and added setup checklist prompts for Notifications and Android 14+ Full-Screen Intent permissions.

### Protection Lock Hardening for Accessibility & Display Over Other Apps
- **Instant Screen Lock on Locked Permission Tamper:** When Protection Lock and Device Admin are active, toggling Accessibility or Display Over Other Apps off immediately triggers `DevicePolicyManager.lockNow()` once per fault transition and records an accountability log entry.
- **Un-Snoozable Alert + 1-Minute Reset Grace Period:** Removed the `"Remind Me in 5 Minutes"` snooze button when Protection Lock is active, leaving only `"Reset Accessibility Now"` (or `"Restore Display Over Apps"`) with a **1-minute grace window** to toggle the permission back on before the urgent shield and lock protections re-arm.
- **In-App Settings Shortcut Lock:** Active Accessibility and Display Over Other Apps shortcuts in Settings are locked behind Protection Lock (requiring the 5-minute Cool-Off Room + PIN to manage healthy permissions, or permanently locked under Lock for Life) while still allowing quick repair if a permission is broken.

---

## Privacy Guarantee

- **100% On-Device Processing:** All detection, tamper monitoring, and accountability enforcement stay strictly on your device.
- **Zero External Uploads:** No screenshots, audio, browsing history, or secrets are ever uploaded.
