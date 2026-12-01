# Screen Guard v1.6.7 — Release Notes

**Browse Safe. Live Free.**  
*Release Date: December 1, 2026 | Platform: Android 11–16 (32-bit & 64-bit ARM)*

---

## Overview

Screen Guard v1.6.7 introduces **Layered Behind-Protection Verification** to automatically clear false positives, locks **Reddit, X, Telegram, Chrome, and all browser apps** from exclusion, keeps the **Protective Shield active across device sleep and unlock**, and adds **Lock for Life** alongside a **5-Minute Cool-Off Room Gate** for pausing or unlocking protection.

---

## What's New in v1.6.7

### Layered Behind-Protection Verification & Fewer False Positives
- **Continuous Behind-Shield Re-Verification:** When the Protective Shield appears, Screen Guard keeps checking the underlying content behind the overlay (via Android 14+ per-window capture `takeScreenshotOfWindow` and live Accessibility/NLP context checks across Android 11–16) without ever flashing the shield transparent. If safe content is confirmed across consecutive checks, the shield automatically fades away.
- **Multi-Crop Everyday-Scene Fallback:** Normal-content verification (`efficientnet_lite0`) now checks both the center crop and full-frame context so off-center pets, food, vehicles, landscapes, and UI screens veto false positives.

### Unbypassable Shield & Protected Apps
- **Shield Survives Sleep & Unlock:** Sleeping and unlocking the phone no longer clears an active Protective Shield—just like the Cool-Off Room, it remains locked until safe content is verified or the user returns to safety.
- **Reddit, X, Telegram & All Browsers Always Protected:** Reddit, X, Telegram, Chrome, and every installed browser app (detected statically and dynamically via Android `PackageManager`) can no longer be added to Excluded Apps.

### Lock for Life & 5-Minute Cool-Off Gate
- **Lock for Life (Unrecoverable Random Password):** Generates a 24-character cryptographically random password stored only as a salted PBKDF2 hash and discards the plaintext immediately, permanently locking Uninstall Protection, Pause Protection, and DNS Content Filter against moments of temptation.
- **5-Minute Cool-Off Room Gate:** For users who do not choose Lock for Life, pausing protection or unlocking Uninstall Protection requires waiting a full 5 minutes in the Cool-Off Room first (with a "Cancel & Stay Protected" option to abort temptation).

---

## Privacy Guarantee

- **100% On-Device Processing:** All visual detection, behind-shield verification, NLP checks, PBKDF2 locking, and local DNS routing stay strictly on your device.
- **Zero External Uploads:** No screenshots, audio, browsing history, or secrets are ever uploaded.
