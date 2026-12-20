# Screen Guard v1.6.10 — Release Notes

**Browse Safe. Live Free.**  
*Release Date: December 20, 2026 | Platform: Android 11–17 (32-bit & 64-bit ARM)*

---

## Overview

Screen Guard v1.6.10 casts the opaque Accessibility Connect shield across every app—hiding it **only** while you are inside Android Settings—and blocks Picture-in-Picture (PiP) explicit playback until Accessibility is back on.

---

## What's New in v1.6.10

### Settings-Only Reconnect Shield Across Every App
- **Live Foreground Settings Detection:** Added `ForegroundSettingsDetector` (`PACKAGE_USAGE_STATS`) and `ProtectionRecoveryService`, which runs only while Accessibility or Display Over Other Apps is disconnected and polls every `400 ms`.
- **Zero Free-Roam Window:** When Usage Access is granted, the opaque full-screen Accessibility Connect overlay hides only while you are on the Android Settings page (or Screen Guard), and immediately casts across every other app (browsers, social apps, launchers, video players) until Accessibility is restored.
- **Setup Checklist Integration:** Added a one-tap **Settings-Only Exception (Usage Access)** step in the Setup Checklist.

### Picture-in-Picture (PiP) Blocking Until Accessibility Reconnects
- **Disconnected PiP & Media Blocking:** Added `PipAndMediaBlocker` to steal media audio focus (`AUDIOFOCUS_GAIN`), dispatch `KEYCODE_MEDIA_PAUSE`, and terminate candidate background browser/social processes while Accessibility is disconnected—coupled with the opaque full-screen overlay over non-Settings apps until Accessibility is back on.
- **Connected PiP Full-Display Scanning:** When a Picture-in-Picture window is active while Accessibility is connected, Screen Guard forces full-display screenshot capture (`DEFAULT_DISPLAY`) even over the home launcher or Screen Guard so PiP explicit content is detected and shut down immediately.

---

## Privacy Guarantee

- **100% On-Device Processing:** All detection, foreground Settings checks, PiP blocking, and accountability enforcement stay strictly on your device.
- **Zero External Uploads:** No screenshots, audio, browsing history, or secrets are ever uploaded.
