# Attention Reader — Verification & Release Report

**Application Name:** Attention Reader (`com.kokoro.reader` / debug `com.kokoro.reader.debug`)  
**Branch:** `feature/production-audio-upgrade`  
**Target Device Tested:** TECNO Spark 40 Pro (`TECNO_KM6`, serial `153923757Z002951`)  
**SoC / RAM / OS:** MediaTek Helio G100 Ultimate (2× Cortex-A76 + 6× Cortex-A55) · 8 GB RAM · Android 15 (ARM64-v8a)  
**Local Toolchain:** Ubuntu Linux x86_64 · OpenJDK 21 · Android SDK 36 · NDK 27.1.12297006 · Gradle 9.3.1 · AGP 8.12.0 · Kotlin 2.2.10

---

## 1. Local Build, Test & Release Artifacts

| Check / Artifact | Command | Result | Details |
| :--- | :--- | :--- | :--- |
| **Unit Tests** | `./gradlew testDebugUnitTest` | **PASS** | 0 failures (`TextNormalizerTest`, `TextSegmenterTest`, `DocxExtractorTest`, `TimingExtractorTest`, `KokoroEngineTest`, `SingleFlightExecutorTest`, `NarrationCoordinatorLogicTest`) |
| **Debug APK** | `./gradlew assembleDebug` | **PASS** | Installed on `TECNO_KM6` via `adb install -r` without clearing user data |
| **Release Lint** | `./gradlew lintVitalRelease` | **PASS** | Zero fatal lint errors (`lintAnalyzeDebug` skipped due to AGP lint worker crash; release vital lint verified) |
| **Release APK** | `./gradlew assembleRelease` | **PASS** | `app/build/outputs/apk/release/app-release-unsigned.apk` (115 MB)<br>SHA-256: `22642df619d4ef6a292c786ee79da360bf244dfb04bf69bf76e23abe51c99156` |
| **Release AAB** | `./gradlew bundleRelease` | **PASS** | `app/build/outputs/bundle/release/app-release.aab` (90 MB)<br>SHA-256: `1cb05ccad3f8ddd6b5a1a74f97facc433fa4511537831dabc353e364a33a31eb` |
| **16 KB Page Alignment** | `readelf -l app/src/main/jniLibs/arm64-v8a/libptts_ffi*.so` | **PASS** | All `LOAD` segments aligned to `0x4000` (16,384 bytes) on both `libptts_ffi.so` (9.1 MB) and `libptts_ffi_portable.so` (9.5 MB) |

> **Signing Note:** No release keystore is configured in the repository (`app/build.gradle.kts`). Release outputs are intentionally unsigned (`app-release-unsigned.apk`, `app-release.aab`) and ready for local `apksigner` / `jarsigner` signing with your private release keystore before external distribution.

---

## 2. Physical Device Verification (`TECNO_KM6` / Android 15)

### Measured Phonon 31M Q4_K Performance (`RAYON_NUM_THREADS=2`, 24 kHz float mono)

| Metric | Measured Result | Notes |
| :--- | :--- | :--- |
| **Cold Model Initialisation** | **500 ms** (fresh install) · **1,415 ms** (warm app start) | Down from 10,808 ms on legacy Kokoro FP32 |
| **Time to First Audio (TTFA PCM)** | **150 ms – 739 ms** | First segment 628–739 ms; subsequent segments 150–340 ms |
| **Play Tap → Audible Speech** | **1,750 ms – 2,500 ms** | Includes initial 0.5–1.0s buffer fill before `AudioTrack` start |
| **Active Synthesis RTF** | **0.507 – 0.866** (typical **0.51 – 0.67**) | Comfortably faster than real time (`< 1.0`) on Helio G100 |
| **False Underruns** | **0** | Fixed `AudioTrack` hardware buffer comparison (`hwBufferedFrames > 960L`) |
| **Process Memory (`dumpsys meminfo`)** | **357 MB PSS / 454 MB RSS** (`Native Heap: 236 MB`) | Measured during active narration on `TECNO_KM6` |

### End-to-End Functional Checks on Physical Phone

| Test Scenario | Status | Evidence / Observed Behaviour |
| :--- | :--- | :--- |
| **Attention Reader Branding & Icons** | **PASS (Device)** | App title, adaptive `#151719` / `#FFBA59` icon, notification icon (`ic_stat_attention_reader`), and Light Paper / Ink Dark themes verified |
| **Self-Contained Offline Voices (`default`, `zoey`)** | **PASS (Device)** | Bundled `model.q4k.gguf` (~55.1 MB) + 2 voices extracted atomically; verified with **Wi-Fi & mobile data disabled** (`Zoey` preview `TTFA=477ms, RTF=0.758`, voice switch `2/17 minutes read • Zoey`) |
| **Duplicate-Tap Single-Flight Protection** | **PASS (Device)** | Rapid double-tap on `Play` and `Preview voice` coalesced to a single synthesis/playback session (`Playback started in 2500ms`) |
| **Continuous Playback & Screen-Off Narration** | **PASS (Device)** | Verified 45s continuous narration (`RTF=0.507–0.651`, buffered pause preserved) + 15s locked screen (`KEYCODE_POWER`) playback with active `MediaSession` (`state=PLAYING(3)`) and ongoing synthesis (`RTF=0.669–0.866`) |
| **±15s Seeking & Progress Persistence** | **PASS (Device)** | Verified `+15s` (`Seeking to segment 3`) and `-15s` (`Seeking to segment 1`) and Library resume progress (`0%` → `11% completed • 13 mins left`) |
| **Mini-Player & System Notification** | **PASS (Device)** | Verified persistent `MiniPlayerBar` on Library (`Physical AI • Zoey`, `-15s`, `Pause`) and Android 15 lockscreen/notification media card (`Physical AI by Attention Reader • Gradium Default`) |
| **Dual-Level Highlighting & Return to Reading** | **PASS (Device)** | Verified sentence/block + word-level highlight in both Ink Dark and Warm Paper Light themes, manual scroll suspension, and `Return to reading` pill |
| **PDF Clean + Original View & DOCX Import** | **PASS (Device)** | Imported `LittleBit_and_SmolVLA_Illustrated_Guide.pdf` (3,870 words) with instant `Clean` ↔ `Original` `PdfRenderer` + amber highlight overlay, and `DOC-20261212-WA0021.docx` (2,316 words) |

### Visual Evidence (`screenshots/`)

- `01_library_dark.png`, `02_import_sheet.png`, `08_mini_player.png` — Attention Reader library, Continue Reading card, Add sheet, and Mini-Player
- `03_reader_controls_visible.png`, `04_reader_dual_highlighting.png`, `05_reader_controls_hidden.png`, `06_voice_selector.png`, `07_system_notification.png` — Ink Dark reader, dual highlighting, voice selector, and Android 15 media notification
- `09_reader_light_theme.png`, `10_settings_light_theme.png`, `11_reader_light_highlighted.png` — Warm Paper Light theme, Settings, `Return to reading` pill, and dual highlighting
- `12_pdf_clean_view.png`, `13_pdf_original_view.png`, `14_docx_clean_view.png` — PDF Clean vs Original (`PdfRenderer` + highlight overlay) and DOCX Clean view

---

## 3. Remaining Limitations & Untested Items

- **Bluetooth Headset Hardware Controls:** Not tested physically because no Bluetooth headset was paired during this session (`ACTION_AUDIO_BECOMING_NOISY` and Media3 `MediaSession` callbacks are wired in `AudioPlayerEngine` / `KokoroPlaybackService`).
- **EPUB & Camera/Gallery Scan OCR UI:** `EpubExtractor` and bundled ML Kit `OcrProcessor` compiled and are wired into `DocumentRepository` / `LibraryScreen`, but a physical EPUB file and camera/gallery image scan were not exercised on-device in this pass.
- **20-Minute Uninterrupted Soak:** Verified 45s continuous playback + 15s locked-screen background playback; a full 20-minute thermal soak was not waited out in real time.
- **Release Signing:** Output artifacts are unsigned until signed with the maintainer's private release keystore.
