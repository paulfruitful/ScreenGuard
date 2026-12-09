# Screen Guard v1.6.8 — Release Notes

**Browse Safe. Live Free.**  
*Release Date: December 9, 2026 | Platform: Android 11–17 (32-bit & 64-bit ARM)*

---

## Overview

Screen Guard v1.6.8 adds a **"Check Screen Safety"** button directly on the Protective Shield, introduces a **Proactive Shield Gate** that verifies screen safety before deciding whether to cast the shield, substantially reduces false positives across everyday apps/videos/chats, and removes high-risk manifest/dropper triggers behind Google Play Protect installation warnings.

---

## What's New in v1.6.8

### Interactive "Check Screen Safety" Button on the Protective Shield
- **One-Tap False-Positive Recheck:** Tap **Check Screen Safety** directly on the Protective Shield to immediately re-inspect the underlying screen (via live Accessibility/URL checks + Android 14+ per-window behind-shield capture without flashing the overlay).
- **Smooth Auto-Clear + Memory:** If the recheck confirms safe content, the shield smoothly fades out and remembers the cleared frame hash briefly so it does not immediately re-cast on the same safe screen.

### Proactive Shield System & Major False-Positive Reductions
- **Proactive Pre-Cast Safety Gate:** Evaluates every suspicious frame before casting the shield (`CAST_SHIELD`, `HOLD_AND_VERIFY`, or `SAFE_DO_NOT_CAST`), eliminating single-model MobileNetV2 hallucinations when Stage-2 OpenNSFW ResNet-50 confirms SFW.
- **Skin-Tone-Fair Safe-Frame Heuristics:** Fast (`< 2 ms`) flat/dark-mode UI and cool non-human scene detection across the full Monk Skin Tone range so dark-mode chats, menus, black video transitions, and blue/green scenery never false-alarm.
- **Expanded Everyday-Scene & Portrait Guards:** Expanded `efficientnet_lite0` safe classes (sports, tech, buildings, outerwear, instruments, vehicles) with summed top-3 scoring, lowered talking-head/multi-person face area thresholds (`>= 4.5%` single face or `>= 5%` multi-face), and added a **Text-Dense UI Veto** for news articles, comments, and chat threads.

### Google Play Protect Compatibility Hardening
- **Removed Sensitive Dropper & Stealth Signals:** Removed `REQUEST_INSTALL_PACKAGES` (updates now open the official GitHub Release in your browser), replaced `QUERY_ALL_PACKAGES` with narrow `<queries>` declarations, and removed `excludeFromRecents="true"` from `MainActivity`.
- **Release Signing Support:** Added release-keystore signing configuration in `build.gradle` and GitHub Actions so release APKs can be signed with a dedicated developer release key instead of the debug keystore.

---

## Privacy Guarantee

- **100% On-Device Processing:** All visual detection, proactive safety checks, behind-shield rechecks, and local DNS routing stay strictly on your device.
- **Zero External Uploads:** No screenshots, audio, browsing history, or secrets are ever uploaded.
