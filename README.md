# File Intelligence

Native Android read-only indexing prototype. Real file ingestion through the Storage Access Framework, SQLite catalog and chunks, local neural embeddings, OCR, content and filename retrieval with ranked evidence. No internet permission requested by the app, cloud AI, original-file writes, or analytics.

## Build and use

Android 15/API 35 or newer. Android Studio with JDK 17, SDK 35, Gradle 8.11.1. Open the root project, sync, and run the app; or use installed Gradle: gradle :app:assembleDebug. This repository does not yet include a Gradle wrapper.

1. Select an accessible folder (up to 2,000 entries). Scan. Plain-text/source files, DOCX body text, PDF embedded text and image OCR are supported by the implementation. Unsupported, empty, partial and error states are visible.
2. Download the official MediaPipe Universal Sentence Encoder model from https://storage.googleapis.com/mediapipe-models/text_embedder/universal_sentence_encoder/float32/1/universal_sentence_encoder.tflite and select Import AI model. The model is not bundled or redistributed. No model means explicit keyword-only operation. A model import runs a real inference smoke check before installation.
3. Rescan after model import. Select neural retrieval and search; results show the source path, page/character evidence and separate keyword and cosine scores. Tap a result to open the original.
4. Scan again after adding, moving, or deleting files. Full rescan bypasses metadata-based reuse.

## Prototype boundaries

SQLite is the sole catalog owner; file rows and chunks are replaced atomically. Model SHA-256 controls embedding compatibility. Current-model vectors are used exclusively. Full scan reconciliation happens after successful enumeration and processing. Android provider restrictions apply; cloud providers can deliver remote file bytes. Files are not uploaded by this app. Foreground explicit scanning; no watcher, work scheduler, mutation engine, visual object embeddings, audio/video analysis, scanned PDF OCR, or final UI. PDF text is capped at 100 pages/100,000 characters; text/DOCX reads bounded at 2 MiB, and extracted text at 100,000 characters. OCR uses downsampled images. DOCX extracts body text and equation tokens, not complete formatting or attachments. Unknown or unreliable file timestamps trigger reprocessing; same-size edits preserving timestamps require full rescan. Linear vector/keyword scan is a prototype, not a production-scale search index. Similarity is not confidence. Scan errors can invalidate prior content, and results reflect the last completed scan, not a live file guarantee.

## Verification

Host Kotlin/JVM extraction and keyword retrieval tested against three existing Linux font documentation files (54 chunks) and an existing Word equation test document (244 characters). A first DOCX test failed because equations used a different namespace; corrected and reran. Float vector serialization and cosine arithmetic checked using small numeric vectors, not AI inference. Android compilation, SAF, SQLite persistence, OCR, PDF, model import/inference and real-device latency remain unverified. See the device check instructions below.

## Device verification checklist

- Select a small folder with actual unrelated text, DOCX, PDFs and screenshots. Confirm state counts and source excerpts; test content-only queries with terms absent from filenames.
- Import the model and record its smoke-check similarities. Rescan; verify current-model chunk count. Use paraphrases with no shared keywords and compare keyword-only versus hybrid top-five against known relevant originals.
- Repeat scan unchanged, then add/edit/delete a file and scan again. Confirm reuse, replacement and stale-result removal. Relaunch and verify catalog persists; revoke the folder grant and verify searches are rejected.
- Record file/chunk count, scan time, search latency, model size and device thermal/battery observations. Report partial extraction and retrieval errors honestly before expanding scope.

## Storage recovery prototype (new)
Open Storage recovery and grant all-files access in Android settings. Scan device inventories accessible shared storage without reading file bodies, then inspect largest files or direct folders. Exact copies hashes same-size candidates of at least 1 MiB using SHA-256; the displayed savings are potential logical bytes, not guaranteed free space. No deletion is implemented. Haiku groups the largest 40 matching paths with bounded extracted excerpts where supported; review the exact request and enter your own Anthropic API key before any paid call. It is a bounded, opt-in grouping experiment, not whole-device AI indexing. Share copies to a user-selected app such as Drive; local originals remain intact, and upload success is not verified. No automatic offload or deletion. The original selected-folder content index remains the independent retrieval test path. Compare modes measures known-answer rank and latency for keyword, semantic and hybrid retrieval; scan output separates extraction and embedding time.
