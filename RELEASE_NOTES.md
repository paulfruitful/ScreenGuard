# Screen Guard v1.7.0 — Release Notes

**Browse Safe. Live Free.**  
*Release Date: December 22, 2026 | Platform: Android 11–17 (32-bit & 64-bit ARM)*

---

## Overview

Screen Guard v1.7.0 adds dedicated Picture-in-Picture (PiP) native-resolution video cropping and detection, converts adult account names and links into calibrated visual likelihood score boosters (instead of casting the shield over text alone), and tightens dual-model visual precision to dramatically reduce false positives on non-sexual content.

---

## What's New in v1.7.0

### Picture-in-Picture (PiP) Porn Detection
- **Exact PiP Window Detection:** `ActiveWindowResolver` now locates exact screen bounds for both standard Android PiP windows (`isInPictureInPictureMode`) and OEM/MIUI floating PiP-sized application windows.
- **Native-Resolution PiP Cropping:** `ScreenshotProcessor` extracts native-resolution `224x224` crops of active PiP windows and evaluates them directly through Stage 1 (MobileNetV2) + Stage 2 (OpenNSFW ResNet-50), preventing small corner PiP videos from being diluted by the surrounding home screen or app UI.
- **PiP-Aware Verification & Hashing:** Launcher/home-screen dark wallpaper and app icon grids no longer skip or falsely veto explicit PiP videos, and PiP crops are included in perceptual frame hashing so live PiP playback over a static screen is always scanned.

### Adult Account Names & Links as Score Boosters
- **No Text-Only Shield Casts:** Removed instant text-only shield triggers when merely seeing an adult account handle, name, or link on a non-sexual screen.
- **Visual Likelihood Boosting:** Adult account names, handles, brands, and adult links now act as calibrated score boosters (`+0.14` to `+0.22`) in `MultimodalFusionEngine` that increase the likelihood score when visual evidence is sexual or suggestive.

### Reduced False Positives on Non-Sexual Content
- **Stronger Dual-Model Corroboration:** Tightened Stage 2 (OpenNSFW ResNet-50) corroboration on native ROI crops, taxonomy resolution, and `ProactiveShieldGate` so single-model hallucinations on everyday photos, clothing, fitness, or UI screens do not cast the shield.
- **Stale Text Expiry:** Added a 4-second TTL and tighter scroll trimming in `ScreenTextContextAnalyzer` so scrolled-past adult handles or links never bleed onto subsequent non-sexual posts.
- **Higher Precision Floors:** Raised category intervention thresholds (`nudity`, `sexualActivity`, and `suggestive`) while preserving fast dual-model detection on genuine explicit content.

---

## Privacy Guarantee

- **100% On-Device Processing:** All visual classification, PiP cropping, OCR/NLP score boosting, and shield decisions run strictly on your device.
- **Zero External Uploads:** No screenshots, audio, browsing history, or secrets are ever uploaded.
