# Attention Reader — Technical Architecture

**Attention Reader** (`com.kokoro.reader`) is a self-contained, 100% offline Android audiobook-grade document reader powered by **Phonon 31M Q4_K** native Rust/ARM64 CPU inference. It is engineered for mid-range ARM64 smartphones such as the **TECNO Spark 40 Pro** (MediaTek Helio G100 Ultimate: 2× Cortex-A76 + 6× Cortex-A55, 8 GB RAM, Android 15).

---

## 1. System Architecture Overview

```
                      ┌──────────────────────────────────────┐
                      │          Presentation Layer          │
                      │  Jetpack Compose + Material Design 3 │
                      │  (Ink Dark / Warm Paper / Sepia /    │
                      │   OLED + MiniPlayerBar + Dual HL)    │
                      └──────────────────┬───────────────────┘
                                         │ StateFlow / MediaController
                      ┌──────────────────▼───────────────────┐
                      │         Service & Coordinator        │
                      │  KokoroPlaybackService (Media3       │
                      │    MediaSessionService)              │
                      │  KokoroMedia3Player (ForwardingPlayer│
                      │  NarrationCoordinator (Authoritative │
                      │    Playback, Queue, Seek, Highlights)│
                      └──────────────────┬───────────────────┘
                                         │
        ┌────────────────────────────────┼────────────────────────────────┐
        │                                │                                │
┌───────▼─────────────┐        ┌─────────▼───────────┐          ┌─────────▼───────────┐
│   Document Layer    │        │  Streaming Pipeline │          │    Audio Engine     │
│ - DocumentBlock     │        │ - Single-flight     │          │ - AudioPlayerEngine │
│ - PdfExtractor      │        │ - Sentence/Para     │          │ - AudioTrack        │
│   (Layout + OCR)    │        │   Silence Padding   │          │   MODE_STREAM 24kHz │
│ - PdfOriginalView   │        │ - Bounded PCM Queue │          │ - AudioFocus &      │
│   (PdfRenderer)     │        │   (3s low / 20s hi) │          │   BecomingNoisy     │
│ - DocxExtractor     │        │ - AudioCacheManager │          │ - Hardware Clock    │
│ - EpubExtractor     │        └─────────┬───────────┘          └─────────────────────┘
│ - TextNormalizer    │                  │
│ - TextSegmenter     │        ┌─────────▼───────────┐
└─────────────────────┘        │   Phonon 31M Q4_K   │
                               │ - PhononTTS JNI     │
                               │ - CPU Feature Probe │
                               │   (libptts_ffi vs   │
                               │    _portable.so)    │
                               │ - Bundled Assets    │
                               │   (default + zoey)  │
                               └─────────────────────┘
```

---

## 2. Authoritative Service-Owned Playback (`Media3` + `NarrationCoordinator`)

- **`KokoroPlaybackService`** (`MediaSessionService`): Owns the single `MediaSession`, `DefaultMediaNotificationProvider` (`ic_stat_attention_reader`), and foreground service lifecycle. Navigating away from `ReaderScreen` (`ReaderViewModel.onCleared()`) does **not** stop playback.
- **`KokoroMedia3Player`** (`BasePlayer` / `SimpleBasePlayer` wrapper): Exposes the active document as a single listening item (`Attention Reader • <Voice>`) with Play/Pause, ±15s seek, next/previous sentence, and lockscreen/notification metadata.
- **`NarrationCoordinator`**: Single source of truth for playback state, active document ID, active sentence/word highlight indices, bounded PCM stream queue (`0.5–1.0s` startup, `3s` low watermark, `20s` high watermark), `SingleFlightExecutor` coalescing for duplicate taps, and ~280 ms sentence / ~620 ms paragraph audio-frame silence padding.
- **`AudioPlayerEngine`**: Runs `AudioTrack` in `MODE_STREAM` (24 kHz float mono), exposes `getStreamUnderrunCount()` and hardware playback frame clock (`getPlaybackHeadPosition()`), and handles Android audio focus & `ACTION_AUDIO_BECOMING_NOISY`.

---

## 3. Self-Contained Offline Phonon 31M Q4_K Engine

- **Bundled Assets (`app/src/main/assets/phonon_31m_en/`):** `model.q4k.gguf` (~55.1 MB), `config.json`, `tokenizer.json`, `default-voice.safetensors` (`default` — Gradium Default, Male), and `voices/zoey.safetensors` (`zoey` — Gradium Zoey, Female).
- **Atomic One-Time Extraction:** `KokoroModelManager.ensureBundledModelInstalled()` extracts assets off the UI thread once per asset version with no runtime network dependency.
- **Runtime ARM64 Feature Dispatch (`PhononTTS.kt`):** Reads `/proc/cpuinfo` at load time: devices with `asimddp` + `fphp`/`asimdhp` load `libptts_ffi.so` (`+dotprod,+fp16`); all other ARM64 devices safely fall back to `libptts_ffi_portable.so`. Both `.so` libraries are built with 16 KB ELF page alignment (`-Wl,-z,max-page-size=16384`).

---

## 4. Unified `DocumentBlock` Pipeline & Dual Views

- **`DocumentBlock` Model:** Stores ordered `HEADING`, `PARAGRAPH`, `LIST_ITEM`, `EQUATION`, `IMAGE`, `CAPTION`, `TABLE`, `FOOTNOTE`, and `PAGE_FURNITURE` blocks with `SourceAnchor` (page index + normalized bounding box) persisted under `filesDir/blocks/`.
- **PDF (`PdfExtractor` + `PdfOriginalView`):** Layout-aware extraction via `pdfbox-android` (2-column detection, running header/footer filtering, rotation/crop normalization, hyphenation repair) + selective bundled ML Kit Latin OCR (`OcrProcessor`) for scanned pages, paired with `PdfRenderer` pinch-zoom original page rendering and synchronized amber highlight overlays.
- **DOCX / EPUB / TXT:** Streaming OOXML parsing (`DocxExtractor` with tables, footnotes, OMML math, inline images), XXE/zip-bomb-safe `EpubExtractor`, and SHA-256 content deduplication in `DocumentRepository` with non-destructive Room `MIGRATION_1_2`.

---

## 5. Dual-Level Synchronized Highlighting & UI

- **6 Highlight Modes:** `SENTENCE_AND_WORD` (default), `PARAGRAPH_AND_WORD`, `SENTENCE`, `PARAGRAPH`, `WORD`, and `NONE`, driven by the hardware audio playback clock (`TimingExtractor`).
- **Attention Reader Theme:** Brand palette (`#151719` Ink, `#FFF4DF` Warm Paper, `#FFBA59` Amber) across `Ink Dark`, `Warm Paper Light`, `Warm Sepia`, `OLED True Black`, and `System Default`, with `MiniPlayerBar` and sliding gradient-fade reader controls.
