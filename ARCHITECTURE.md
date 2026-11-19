# Kokoro Reader — Technical Architecture

**Kokoro Reader** is a native Android application designed for 100% offline, low-latency neural text-to-speech reading using the Kokoro-82M model. It is specifically architected and optimized for mid-range ARM64 devices such as the **TECNO Spark 40 Pro** (MediaTek Helio G100 Ultimate: 2× Cortex-A76 performance cores + 6× Cortex-A55 efficiency cores, Mali-G57 MC2, 8 GB physical RAM).

---

## 1. System Architecture Overview

```
                      ┌──────────────────────────────────────┐
                      │          Presentation Layer          │
                      │  Jetpack Compose + Material Design 3 │
                      └──────────────────┬───────────────────┘
                                         │ StateFlow / Events
                      ┌──────────────────▼───────────────────┐
                      │              UI Layer                │
                      │  Reader, Library, TextInput, Models, │
                      │       Settings, Diagnostics VMs      │
                      └──────────────────┬───────────────────┘
                                         │
       ┌─────────────────────────────────┼─────────────────────────────────┐
       │                                 │                                 │
┌──────▼──────────────┐        ┌─────────▼───────────┐          ┌──────────▼──────────┐
│   Document Layer    │        │  Progressive Queue  │          │  Audio & Playback   │
│ - TextNormalizer    │        │ - Adaptive Chunking │          │ - AudioPlayerEngine │
│ - TextSegmenter     │        │ - In-Flight Cancel  │          │ - AudioTrack PCM16  │
│ - PdfExtractor      │        │ - Prefetch Loop     │          │ - MediaSession      │
│ - DocxExtractor     │        │ - Buffer Evaluator  │          │ - PlaybackService   │
└──────┬──────────────┘        └─────────┬───────────┘          └──────────┬──────────┘
       │                                 │                                 │
       │                                 │ Checks Cache / Synthesizes      │
       │                       ┌─────────▼───────────┐                     │
       │                       │   Inference Engine  │                     │
       │                       │ - KokoroEngine      │                     │
       │                       │ - Sherpa-ONNX JNI   │                     │
       │                       │ - ModelManager      │                     │
       │                       └─────────┬───────────┘                     │
       │                                 │ Writes Generated Audio          │
       │                       ┌─────────▼───────────┐                     │
       │                       │  Audio Cache Layer  │                     │
       │                       │ - AudioCacheManager │                     │
       │                       │ - LRU Eviction      │                     │
       │                       └─────────┬───────────┘                     │
       │                                 │                                 │
┌──────▼─────────────────────────────────▼─────────────────────────────────▼──────────┐
│                                    Data Layer                                        │
│               Room Database (SQLite) + DataStore Preferences + App Storage           │
└──────────────────────────────────────────────────────────────────────────────────────┘
```

---

## 2. Progressive Text-To-Speech Pipeline

To achieve the **2–5 second time-to-first-audio target** without requiring the user to wait for an entire book or paper to synthesize upfront, the application implements an adaptive progressive pipeline:

```
Document Input (PDF / DOCX / Paste)
       │
       ▼
Text Extraction & Sanity Filtering (XXE-safe, zip-bomb protected, scanned heuristic)
       │
       ▼
Text Normalization (Years -> words, currency, decimals, ligatures, abbreviations)
       │
       ▼
Sentence & Paragraph Segmentation (Handles Dr., Mr., citations [1], decimal 3.14)
       │
       ▼
Adaptive Chunking
       ├── Chunk 1: Short (~20–45 words) ──► First Audio Latency: 2–5s
       └── Chunks 2+: Standard (~50–90 words) ──► Optimal Sustained RTF
       │
       ▼
Progressive Audio Queue
       ├── 1. Check Persistent Disk Cache (MD5 hash + Voice ID) ──► Hit: <5ms
       └── 2. Miss: Dispatch to Kokoro Neural Inference (Background Dispatcher)
       │
       ▼
Prefetch Engine (Target Buffer: 15–30 seconds of audio ahead of playhead)
       │
       ▼
Continuous Playback Engine (AudioTrack 24kHz PCM16 Mono + Sonic Speed Stretching)
       │
       ▼
Synchronized Highlighting (Viewport-aware Auto-Scroll, Sentence & Word Timings)
```

---

## 3. Hardware Optimization for MediaTek Helio G100 Ultimate

### CPU Core Affinity & Thermal Management
- The Helio G100 Ultimate features an asymmetric **2× Cortex-A76 (2.2 GHz) + 6× Cortex-A55 (2.0 GHz)** architecture.
- Running inference on all 8 cores causes thermal saturation, rapid battery drain, and thermal throttling within 5–10 minutes.
- **Default Thread Configuration:** Configured by default to **2 threads**. This ensures that heavy matrix operations bind to the two Cortex-A76 performance cores without context switching overhead across heterogeneous CPU clusters.
- **Real-Time Factor (RTF):**
  $$\text{RTF} = \frac{\text{Audio Generation Time (ms)}}{\text{Generated Audio Duration (ms)}}$$
  With 2 performance threads on Cortex-A76, Kokoro-82M INT8 achieves an RTF of approximately **0.35–0.55**, which generates speech **2× to 3× faster than real-time playback**.

### Memory Footprint & Storage
- Physical RAM: 8 GB.
- Heap usage is strictly bounded: document text is loaded segment by segment; audio chunks are cached in persistent storage (`cacheDir/audio_cache/`) rather than held in bloated JVM memory buffers.
- Only the currently playing chunk plus up to 3 upcoming prefetch chunks are retained in RAM simultaneously (~1.5 MB uncompressed PCM).

---

## 4. Text Extraction Strategies

### Academic & Complex PDFs (`PdfExtractor.kt`)
- Built on `pdfbox-android` with resource loading configured for Android lifecycle.
- **Academic 2-Column Sorting:** Positional analysis evaluates column boundaries to prevent reading horizontally across columns.
- **Running Headers & Footers:** Pattern matching strips repeated conference notices, journal headers, and standalone page numbers.
- **Scanned Document Detection:** Calculates the ratio of alphanumeric characters to page count. If page count > 0 and average extracted characters per page < 25, flags the document as scanned and prompts the user clearly rather than failing silently.

### Modern Word Documents (`DocxExtractor.kt`)
- Direct streaming `ZipInputStream` combined with Android's built-in `XmlPullParser`.
- **Zero External Bloat:** Avoids bundling full Apache POI (which exceeds 40MB and contains unsupported Java AWT dependencies).
- **Security Protections:**
  - `FEATURE_PROCESS_NAMESPACES = true` and `process-docdecl = false` to eliminate XML External Entity (XXE) attacks.
  - Decompression safety limit: 50 MB maximum uncompressed size to prevent zip bomb attacks.
  - Rejects or warns on legacy binary `.doc` files (identifying OLE compound document magic header `\xD0\xCF\x11\xE0`).

---

## 5. Text Highlighting & Timing Synchronization

### Mode A: Sentence Highlighting (Rock-solid Fallback)
- Maps 1:1 with progressive audio segments.
- As the audio playhead advances across segments, the active sentence segment is highlighted with adjustable theme-aware colors (Yellow, Green, Blue, Orange, Purple).

### Mode B: Word-by-Word Highlighting
- When model output provides phoneme duration vectors, word boundary timestamps are extracted directly from the tensor.
- When durations are absent, `TimingExtractor.kt` applies proportional phonetic syllabic weighting (vowel density and consonant length) across the chunk duration to derive accurate timestamps.
- **Anti-Drift Mechanism:** Timestamps are driven directly by `AudioTrack.playbackHeadPosition` (audio clock), guaranteeing zero drift regardless of pause, resume, seeking, or speed adjustments.

### Viewport-Aware Auto-Scrolling
- Follows the active sentence using Compose `LazyListState.animateScrollToItem()`.
- **Manual Scroll Suspension:** If the user drags or scrolls manually, `isScrollInProgress` detects user intent and immediately suspends auto-scroll.
- An animated "Return to speech" Floating Action Button appears at the bottom so the reader can return to current audio playback with one tap.

---

## 6. Background Audio & AndroidX Media3 Architecture

- Upgraded to **AndroidX Media3 1.4.0** (`MediaSessionService` + `MediaSession` + `SimpleBasePlayer`).
- **`KokoroPlaybackService`**: Implements `androidx.media3.session.MediaSessionService` with exported intent filter `<action android:name="androidx.media3.session.MediaSessionService" />`.
- **`KokoroMedia3Player`**: Extends `androidx.media3.common.SimpleBasePlayer` on the main looper, bridging Media3 commands directly to `NarrationCoordinator`:
  - `COMMAND_PLAY_PAUSE`, `COMMAND_STOP`
  - `COMMAND_SEEK_BACK` (15-second skip back)
  - `COMMAND_SEEK_FORWARD` (15-second skip forward)
  - `COMMAND_SEEK_TO_NEXT` (next sentence)
  - `COMMAND_SEEK_TO_PREVIOUS` (previous sentence)
  - `COMMAND_SET_SPEED_AND_PITCH` (pitch-preserving speed adjustments from 0.75× to 2.0×)
- **Lock-Screen & Notification Scrubber**: Native Android 13/14/15 system media player carousel with real-time waveform seekbar, document title, author ("Kokoro Reader • Voice Name"), and responsive transport actions.
- **Bluetooth AVRCP / Remote Controls**: Full support for wired and Bluetooth headset button clicks (single tap to play/pause, double tap to skip sentence).
- **Audio Focus & Becoming Noisy**: Automatically pauses on incoming phone calls or when Bluetooth headphones disconnect (`ACTION_AUDIO_BECOMING_NOISY`).

---

## 7. Central Narration Coordinator (`NarrationCoordinator.kt`)

The **NarrationCoordinator** manages the end-to-end audiobook reading pipeline:
1. **Three-Tier Architecture**:
   - `DocumentSegment`: source sentence text, paragraph index, segment index, and character offsets.
   - `SynthesisChunk`: units dispatched to Kokoro neural inference (with clause-aware splitting).
   - `PlaybackSegment`: ready PCM audio bytes, duration, and word timings.
2. **Dual Reading Start Modes**:
   - **Smooth Reading (Default)**: Pre-buffers 15–25 seconds of audio (2–4 chunks) before starting playback so playback is butter smooth and eliminates buffer starvation. Exposes real-time progress (`AudioPlaybackState.Preparing`).
   - **Quick Start**: Synthesizes chunk 0 and immediately begins playback.
   - **Disk Cache Hits**: 0ms instant playback for previously listened sections.
3. **Double-Buffered Pre-Warming**:
   - Next chunk is primed into `AudioTrack` buffer ahead of time via `AudioPlayerEngine.prepareNextChunk()`, dropping sentence handover latency to $< 1$ms.
4. **Single-Flight Concurrency Protection (`SingleFlightExecutor.kt`)**:
   - Eliminates duplicate executions of expensive operations across coroutines:
     - Model downloading (`downloadModel`)
     - Test audio playback (`playTestAudio`)
     - Voice preview generation (`previewVoice`)
   - Pre-cached voice previews in `AudioCacheManager` allow instantaneous (<10ms) playback on repeated previews with visual progress indicators.

---

## 8. Persistent Audio Caching (Bounded LRU)

- Key format:
  $$\text{CacheKey} = \text{MD5}(\text{documentId} + \text{segmentIndex} + \text{text} + \text{voiceId} + \text{modelVersion})$$
- Configurable cache size limit (default 250 MB).
- Database metadata tracked via Room `CachedAudioEntity`.
- **LRU Eviction:** When total cache size exceeds the user-configured limit, oldest accessed files are pruned automatically, strictly protecting `currentlyPlayingKey`.
