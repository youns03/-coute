# Changelog

Notable changes to Écoute are documented here. This file tracks repository changes; the [GitHub Releases](https://github.com/youns03/-coute/releases) page remains the source of published APKs.

## Unreleased — targeting v1.0.6

### Reading and synchronized listening
- Add word-level reading progress with persistent highlights for already-read words.
- Improve speech-to-text alignment for French preprocessing, abbreviations, numbers, and punctuation.
- Add line-aware smooth auto-follow through long paragraphs, while respecting manual scrolling and pause state.
- Refine paragraph presentation and reader translation interactions.

### Speech and local runtime
- Refine Kokoro speech policy and playback coordination.
- Improve playback lifecycle handling and model-management feedback while retaining the existing local engines and downloadable model workflow.
- Add per-voice speech previews for supported installed models.

### Interface
- Adopt the classic editorial É launcher mark, including adaptive monochrome and legacy launcher resources.
- Keep the existing Écoute visual identity and offline-first architecture.

### Reliability and release verification
- Protect runtime-active speech models and CPU fallback files from deletion; await download cancellation and keep install records when file removal fails.
- Serialize translation pause, resume, reset, and deletion with completed WorkManager cancellation so stale jobs cannot overwrite newer state.
- Publish the incoming chapter as buffering while its content loads and stop the foreground playback service after errors, including pre-playback failures.
- Write SHA-256 entries using the APK filenames users download and verify the checksum file before publication.

## v1.0.5 — 2026-11-30

### Unified local runtime
- Introduce a central local runtime that coordinates speech, translation, task execution, and memory pressure.
- Separate audio, reading, model, translation, and file workflows behind explicit contracts and dependency-injected services.
- Add shared task coordination and more consistent resource lifecycle handling.

### Documents and translation
- Expand document ingestion for PDF, DOCX, EPUB, Markdown, HTML, TXT, SRT, and VTT sources.
- Add PDF text-recognition support and improve structured extraction for supported document formats.
- Strengthen file-translation processing and chunk handling for longer documents.

### Reader and playback
- Improve audio playback service boundaries and lifecycle handling while retaining Kokoro and Piper/Sherpa-ONNX support.
- Preserve reader, synchronized listening, translation, library, and downloadable offline-model workflows.
- Strengthen regression coverage for chapter switching, stale translation cancellation, and playback synchronization.

### Build and verification
- Verify unit tests, Android Lint, Kotlin compilation, and debug APK assembly in GitHub Actions.
- Retain unit-test reports as CI artifacts when verification fails.
- Publish signed ARM64 and universal APKs with SHA-256 checksums.
- Speech and translation model packs remain separately downloadable and are not bundled in the APK.

## v1.0.4 — 2026-11-26

### Reader and interface
- Refine shared UI components, screen layouts, and icon usage for a more consistent experience.
- Optimize bundled font assets and validate the remaining font resources during tests.

### Audio and reliability
- Improve audio playback stability and cache cleanup during application startup.
- Check coroutine cancellation/context while writing audio samples to avoid stale or interrupted work continuing.
- Keep Room schema output configured for reliable database migration tracking.
- Standardize navigation labels through Android string resources.

### Build and verification
- Upgrade the GitHub Actions build environment to Java 21.
- Strengthen automated checks for the current Android source and release build.
- Publish ARM64 and universal APKs with SHA-256 checksums.

### Notes
- Existing reader, synchronized listening, Kokoro/Piper speech, translation, library, and offline model-management functionality is retained.
- Speech and translation model packs remain separately downloadable; they are not bundled in the APK.

## v1.0.3 — 2026-11-24

### Reader and typography
- Improve Arabic typography and verify required OpenType shaping features.
- Follow the active audio sentence while reading, while respecting manual scrolling.
- Add a return-to-listening-position action.
- Move reader interface labels into Android string resources.

### Playback and library
- Add a global mini-player on top-level screens outside the reader and full player.
- Add an immersive reading mode that hides app-level chrome without removing reader controls.
- Add typographic book covers and explicit start/continue-reading actions.

### Notes
- No speech-engine, translation-engine, or book-storage schema replacement is included in this release.
- Required speech and translation model packs remain separately downloadable; they are not bundled in the APK.
