# Kokoro Reader 📖🎙️

**Native Android AI-Powered Document Reader**  
*Optimised for 100% Offline, Low-Latency Neural Text-to-Speech using Kokoro-82M on ARM64*

---

## Overview

**Kokoro Reader** provides an experience comparable to ElevenReader, but with a critical architectural advantage: **all text-to-speech inference occurs 100% locally on your Android device**.

There are **zero cloud subscriptions, zero remote API calls, zero telemetry tracking, and zero hidden costs**. Once the Kokoro-82M model weights are installed, the application runs entirely offline.

The application is tailored for mid-range ARM64 devices such as the **TECNO Spark 40 Pro** (MediaTek Helio G100 Ultimate: 2× Cortex-A76 performance cores + 6× Cortex-A55 efficiency cores, 8 GB RAM), prioritizing thermal efficiency, rapid time-to-first-audio (2–5 seconds), seamless continuous listening, and comfortable reading.

---

## Key Features

- **On-Device Kokoro-82M Neural Speech:**
  - High-fidelity natural speech generated locally via ONNX Runtime / Sherpa-ONNX.
  - Multi-voice support with English voices:
    - **`af_heart`** (Default American Female — warm, natural tone)
    - **`af_bella`** (American Female — expressive and bright)
    - **`af_nicole`** (American Female — calm, ideal for audiobooks)
    - **`bf_emma`** (British Female — refined British accent)
    - **`bm_fable`** (British Male — deep, storytelling cadence)
    - **`bm_george`** (British Male — scholarly, dignified cadence)
  - Instant voice previews with locally generated sample sentences.

- **Progressive Text-to-Speech Pipeline:**
  - **No waiting for entire books to convert:** Playback begins within 2–5 seconds.
  - **Adaptive Chunking:** First segment is kept compact (~20–45 words) for instantaneous audio startup.
  - **Background Prefetching:** Continuously generates upcoming audio chunks into a 15–30 second ready-to-play buffer ahead of the playhead.
  - **Zero-Stutter Transitions:** Smooth, uninterrupted playback between adjacent sentence chunks.

- **Synchronized Text Highlighting:**
  - **Mode A (Sentence Highlighting):** Clearly illuminates the currently spoken sentence.
  - **Mode B (Word-by-Word Highlighting):** Synchronizes individual words in real time with audio playback.
  - **Viewport-Aware Auto-Scrolling:** Smoothly scrolls the document to keep the currently spoken passage in view.
  - **Manual Scroll Override:** Automatically suspends auto-scrolling when you touch or drag the screen, displaying a "Return to speech" button to resume following whenever you're ready.
  - **Tap-to-Speak Navigation:** Tap any sentence in the reader to jump audio playback directly to that position.

- **Document Import & Text Input:**
  - **PDF Documents:** Multi-page extraction with academic two-column heuristic sorting and automatic scanned-PDF detection.
  - **DOCX Documents:** Native streaming extraction of headings, paragraphs, lists, and tables without heavyweight dependencies.
  - **Paste Text:** Dedicated distraction-free text editor with instant word count and one-tap reading.
  - **Android Integration:** Supports Storage Access Framework (SAF), system "Open with" for PDF/DOCX, and Android "Share Text" intents.

- **Full Playback Controls & Background Audio:**
  - Android foreground playback service (`MediaSessionService`) with notification and lock-screen media controls.
  - Pitch-preserving speed adjustment from **0.75× to 2.0×** without chipmunk artifacts.
  - Audio focus management: automatically pauses during phone calls and ducks during navigation alerts.
  - Headphone disconnect protection (`ACTION_AUDIO_BECOMING_NOISY`).

- **Persistent Bounded Audio Caching:**
  - Generates MD5 hash-keyed persistent audio segments.
  - Re-listening to previously read documents starts instantly (<10ms).
  - Configurable LRU storage limit (default 250 MB) with single-document and total cache purge options.

- **Developer & Performance Diagnostics:**
  - Real-Time Factor ($\text{RTF} = \frac{\text{Gen Time}}{\text{Audio Duration}}$) live calculation.
  - Time-to-first-audio latency counter, queue buffer duration, cache hit rate, and heap memory tracking.
  - One-click export of diagnostic sessions to local CSV files.

---

## Technology Stack

- **Language:** Kotlin 2.0
- **UI Framework:** Jetpack Compose + Material Design 3
- **Architecture:** MVVM + Clean Repository Pattern + Kotlin Coroutines & StateFlow
- **Database:** Room (SQLite) for document metadata, bookmarks, and audio cache records
- **Preferences:** Jetpack DataStore Preferences
- **Audio Output:** Android `AudioTrack` PCM-16 (24 kHz Mono) with `PlaybackParams` Sonic time stretching
- **Background Media:** Android `MediaSessionCompat` & Foreground Service
- **Inference Runtime:** Sherpa-ONNX / ONNX Runtime (ARM64 v8a optimized)
- **Document Extractors:** `pdfbox-android` for PDF; streaming `XmlPullParser` for DOCX

---

## Project Structure

```
app/src/main/kotlin/com/kokoro/reader/
├── KokoroReaderApp.kt           # Application singleton & model pre-warm
├── MainActivity.kt              # Entry activity, edge-to-edge, SAF & share intent handling
├── Navigation.kt                # App navigation routes
├── audio/
│   ├── AudioPlaybackState.kt    # Playback states (Idle, Buffering, Playing, Paused, Error)
│   ├── AudioPlayerEngine.kt     # Low-latency AudioTrack PCM player with pitch-preserving speed
│   ├── AudioProgressiveQueue.kt # Adaptive chunking, buffer management & prefetch loop
│   └── KokoroPlaybackService.kt # Foreground media session service with notification controls
├── data/
│   ├── cache/                   # Persistent LRU audio caching
│   ├── db/                      # Room entities, DAOs, and AppDatabase
│   ├── model/                   # KokoroVoice, TextSegment, WordToken, DocumentItem, Bookmark
│   ├── preferences/             # DataStore settings (theme, font, spacing, threads, cache limit)
│   └── repository/              # DocumentRepository & SettingsRepository
├── document/
│   ├── DocxExtractor.kt         # Secure XML pull parser for Word DOCX documents
│   ├── PdfExtractor.kt          # 2-column aware academic PDF extractor & scanned detector
│   ├── TextNormalizer.kt        # Numbers, years, abbreviations, decimals, ligatures
│   └── TextSegmenter.kt         # Adaptive sentence and paragraph chunker
├── tts/
│   ├── KokoroEngine.kt          # Engine abstraction & GeneratedAudioResult
│   ├── KokoroSherpaBackend.kt   # Sherpa-ONNX JNI native inference backend
│   ├── KokoroModelInfo.kt       # Model catalog & variant configurations
│   ├── KokoroModelManager.kt    # Safe download, checksum verification, storage & removal
│   ├── TimingExtractor.kt       # Speech-to-word timestamp alignment & syllabic weighting
│   └── TtsDiagnostics.kt        # RTF calculation, latency tracking & CSV exporter
└── ui/
    ├── components/              # AudioControlsBar, DocumentCard, HighlightedSegment
    ├── diagnostics/             # Live RTF diagnostics screen & CSV export
    ├── library/                 # Home library screen, search, and continue reading
    ├── models/                  # Model download & storage management screen
    ├── reader/                  # Reflowed reader with auto-scroll & manual override
    ├── settings/                # Appearance, typography, highlighting, and CPU settings
    ├── textinput/               # Dedicated paste & type text screen
    ├── theme/                   # Material 3 colors, Sepia, OLED, and Typography
    └── voices/                  # Voice selection bottom sheet with live preview
```

---

## Building the Project

### Prerequisites
- Java Development Kit (JDK): **JDK 17 or JDK 21**
- Android SDK: **Platform API 34** and **Build-Tools 34.0.0**
- Android NDK (for native ONNX inference): `arm64-v8a`

### Build Debug APK via Gradle
```bash
./gradlew clean assembleDebug
```
The compiled APK will be located at:
```
app/build/outputs/apk/debug/app-debug.apk
```

### Run Unit Tests
```bash
./gradlew testDebugUnitTest
```

---

## Automated CI/CD (GitHub Actions)

This repository includes a fully configured automated build workflow at `.github/workflows/build-apk.yml`.

Whenever code is pushed to any branch, a pull request is created, or the workflow is triggered manually via `workflow_dispatch`, GitHub Actions will:
1. Check out the repository.
2. Set up JDK 17 with Gradle caching.
3. Configure the Android SDK.
4. Execute all unit tests.
5. Compile the debug APK (`./gradlew assembleDebug`).
6. Upload the resulting APK as a downloadable artifact named **`Kokoro-Reader-Debug-APK`**.

---

## Downloading Kokoro Models

1. On first launch, tap the **Download** icon in the top right app bar of the Library screen.
2. Select **Kokoro-82M Multi-Lang (Recommended)** (~360 MB total).
3. The app will download the weights directly from the verified official Hugging Face repository (`csukuangfj/kokoro-multi-lang-v1_0`):
   - `model.onnx`
   - `voices.bin`
   - `tokens.txt`
   - `espeak-ng-data/`
   - `lexicon-us-en.txt`
4. Model files are saved securely in application-private internal storage (`context.filesDir/kokoro_models/`).
5. Once downloaded, **no further internet access is needed**.

---

## Licenses & Attributions

- **Kokoro-82M:** Model weights created by `@hexgrad` under the Apache License 2.0.
- **Sherpa-ONNX:** Created by the `k2-fsa` team under the Apache License 2.0.
- **PDFBox-Android:** Ported by Tom Roush under the Apache License 2.0.
- **Application Code:** Licensed under the Apache License 2.0.
# SmolVLA-SubBit
