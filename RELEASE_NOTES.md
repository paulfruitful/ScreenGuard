# Screen Guard v1.7.1 — Release Notes

**Browse Safe. Live Free.**  
*Release Date: December 22, 2026 | Platform: Android 11–17 (32-bit & 64-bit ARM)*

---

## Overview

Screen Guard v1.7.1 introduces a multi-stage Picture-in-Picture (PiP) terminator that reliably closes floating PiP videos behind the opaque Protective Shield when tapping **Return to Safe Browsing**, entering the **Cool-Off Room**, or opening **Scripture**—eliminating the PiP re-trigger and Cool-Off loop.

---

## What's New in v1.7.1

### Guaranteed Picture-in-Picture (PiP) Dismissal Behind the Opaque Shield
- **Multi-Stage `PipDismissController`:** When a floating PiP video is active and you tap **Return to Safe Browsing** (or enter **Cool-Off** / open **Scripture**), Screen Guard keeps the Protective Shield 100% opaque while terminating the PiP window underneath:
  - **Stage 1A:** Taps the PiP window to wake SystemUI controls and clicks any `Close` / `Dismiss` accessibility node.
  - **Stage 1B:** Drags the PiP window smoothly to Android's universal bottom-center dismiss circle (`50% W, 89% H`) via Accessibility gestures.
  - **Stage 1C:** Wakes controls and taps the top-right `X` close corner inside the PiP box.
  - **Stage 2 (`PipEvictionActivity`):** Launches an ephemeral blank internal PiP activity for ~160 ms to evict stubborn third-party PiP windows from Android's single pinned-task slot, then immediately removes itself (`finishAndRemoveTask()`).
  - **Stage 3:** Expands stubborn OEM freeform windows, sends `BACK` × 2 + `HOME`, pauses media, and kills the background process now that the PiP is no longer visible.
- **No PiP Re-Trigger or Cool-Off Loop:** Screen Guard pauses frame scanning and trigger counting while `PipDismissController` is actively closing a PiP window, preventing repeated shield activations and accidental Cool-Off escalations.

---

## Privacy Guarantee

- **100% On-Device Processing:** All PiP detection, dismissal gestures, and protection logic stay strictly on your device.
- **Zero External Uploads:** No screenshots, audio, browsing history, or secrets are ever uploaded.
