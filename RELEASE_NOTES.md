# Screen Guard v1.8.1 — Release Notes

**Browse Safe. Live Free.**  
*Release Date: December 22, 2026 | Platform: Android 11–17 (32-bit & 64-bit ARM)*

---

## Overview

Screen Guard v1.8.1 adds a transparent **Settings Force-Stop & Tamper Guard** (with a clear explanation card whenever Protection Lock redirects you) and live **Always-On VPN** status & quick-setup controls in the Protect tab—protecting against Force Stop even on non-ADB / non-Device-Owner phones.

---

## What's New in v1.8.1

### Transparent Settings Force-Stop & Tamper Guard (No ADB Required)
- **Guards Screen Guard Tamper Screens While Locked:** When Protection Lock (or Lock for Life) is active and permissions are healthy, `SettingsTamperGuard` detects attempts to open **App Info → Screen Guard** (`Force Stop`, `Clear Data`, `Uninstall`), **Accessibility → Screen Guard** (disable), or **Device Admin** deactivation across stock Android, Xiaomi HyperOS/MIUI (`com.miui.securitycenter`), Samsung, Oppo/OnePlus, Vivo, and Huawei settings.
- **Clear "Why You Were Redirected" Explanation Card:** Immediately after navigating away, Screen Guard shows a calm, plain-language explanation card telling you why you were redirected and how to unlock Protection Lock in the **Protect** tab—so you are never surprised or confused.
- **Zero Disruption to Normal Settings:** Never blocks other apps' App Info, Settings → Accounts, Wi-Fi, Display, Battery, initial setup, or the 1-minute reset grace period.

### Always-On VPN Detection & Shortcut
- **Live Always-On VPN Verification:** Reports live Android `VpnService.isAlwaysOn` and `isLockdownEnabled` status inside a new **Force-Stop & VPN Guard** card in the **Protect** tab.
- **One-Tap Android VPN Settings Shortcut:** Guides users to enable **Always-on VPN** (keeping **Block connections without VPN** off for our DNS-only local VPN so normal browsing stays unbroken).

---

## Privacy Guarantee

- **100% On-Device Processing:** All Settings tamper checks, visual detection, PiP dismissal, and DNS filtering stay strictly on your device.
- **Zero External Uploads:** No screenshots, audio, browsing history, or secrets are ever uploaded.
