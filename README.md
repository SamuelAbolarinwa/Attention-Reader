# Attention Reader (v1.2.1)

**Native Android AI-Powered Document Reader**  
*100% Offline, Low-Latency Neural Text-to-Speech using Phonon 13.3M EN Q8 & PP-DocLayout-S on ARM64*

---

## Overview

**Attention Reader** is a completely offline native Android document reader and audiobook narrator. All neural text-to-speech synthesis, document parsing, and layout analysis run locally on the device—with zero cloud APIs, zero accounts, and zero telemetry.

---

## Key Capabilities

- **On-Device Phonon 13.3M EN (`Q8_0`) TTS:**
  - Bundled `model.q8.gguf` (~22.1 MB) powered by the Rust `xn-ptts` FFI runtime (`24000 Hz` Mono PCM).
  - **42 bundled offline English voices** (16 female, 14 male, 12 character voices across American and British accents), loaded lazily.
  - Independent pitch adjustment (-3 to +2 semitones) and playback speed (0.75× to 2.0×) without altering narration duration or breaking sync.
  - Punctuation-aware prosody (`ProsodyController`) with natural pauses while protecting times, ratios, decimals, and URLs.

- **Hybrid Document Intelligence:**
  - Supports **PDF**, **DOCX**, **EPUB**, **TXT**, and pasted text.
  - **Lossless Structured Extraction:** PDFBox extraction + **PP-DocLayout-S** ONNX layout detection (23 classes) + selective ML Kit OCR + occurrence-aware Unicode `ContentIntegrity` verification.
  - Cross-page/figure sentence and word repair (rejoining hyphenated/split words across intervening figures while keeping captions intact) and extraction-artefact cleanup (`U+FFFE`, `U+00AD`).
  - Dual reading modes: **Clean** (reflowed typography, inline images, adjustable appearance) and **Original** (zoomable/pannable PDF pages with synchronised sentence overlay and long-press-to-play).

- **Reliable Media3 Background Playback & Highlighting:**
  - Foreground `MediaSessionService` with lock-screen, notification, and Bluetooth media controls.
  - Dual-level synchronised highlighting (sentence/paragraph + word-level estimation) driven by playback head position, plus intelligent auto-scroll and Return-to-Reading.
  - Monochromatic high-contrast UI (`#000000` / `#FFFFFF` dark and `#FFFFFF` / `#111111` light themes) with Pocket Mode.

---

## Build & Install (Android 8.0+ / ARM64)

Requirements: JDK 21, Android SDK (API 36), Android NDK, Gradle wrapper.

```bash
# Run unit tests
./gradlew :app:testDebugUnitTest

# Build debug APK
./gradlew :app:assembleDebug

# Install onto a connected device without clearing user data
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

---

## Licences & Attribution

- **Phonon 13.3M EN (`model.q8.gguf`)**: Licensed under **CC BY-NC 4.0** (non-commercial use and experimentation).
- **Phonon Voices & `xn-ptts` Runtime**: Gradium AI (`gradium-ai/xn-ptts`).
- **PP-DocLayout-S**: PaddlePaddle ONNX layout detection model.

---

## Known Limitations

- The bundled Phonon 13.3M EN checkpoint carries a **CC BY-NC 4.0** (non-commercial) licence.
- Word-level highlighting uses duration-weighted phonetic estimation anchored at every synthesised segment boundary rather than native model word timestamps.
- APK targets `arm64-v8a` and `x86_64` ABIs on Android 8.0 (API 26) and higher.
