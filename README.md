# File Manager

Android 15+ storage-recovery file manager. Native UI with storage overview, recursive folder navigation, selectable files, content search, recovery groups and settings. The former indexing lab remains available under Settings → Index diagnostics.

## Build and use

Use Android Studio/JDK 17 with SDK 35 and Gradle 8.11.1, or the repository's Android APK GitHub Actions workflow.

1. Open the app and scan shared storage. Grant all-files access when prompted. Android protected app directories remain inaccessible. Home reports actual filesystem usage separately from accessible file sizes.
2. Browse folders, search file paths, inspect largest files and exact duplicate candidates. Select files and open originals or share copies to a receiving app such as Google Drive.
3. In Settings, save an Anthropic API key. The app uses Claude Haiku 5.5 (claude-haiku-5-5); the key is encrypted with Android Keystore-backed AES-GCM. No model import, account relay or backend. An entered key is not proof of API validity; actual requests require network access, model access and API credit.
4. Index content in resumable batches of up to 250 files. The app automatically obtains Google's versioned Universal Sentence Encoder on first indexing, verifies an inference smoke check before installing it, and retains it in private app storage. If the download/model fails, indexing continues as keyword-only with an explicit warning. No Anthropic call is necessary for local indexing. Supported extraction includes UTF-8 text/source, DOCX body, PDF embedded text and image OCR.
5. Search a topic or description. The search combines indexed content with matching paths. Use AI organize on search results, selected files, a folder or the largest files. Each request examines at most 80 candidates, with bounded excerpts. Review the exact outbound payload if desired and approve each chargeable request. AI groups have validated references to actual candidate files.
6. Review groups and select files to share. Sharing is a copy handoff, not confirmed Drive upload, and never removes originals. No automatic deletion or verified remote move is implemented.

## Verification and boundaries

The preceding recovery prototype compiled successfully on GitHub Actions (run 48824440848, commit 8a53872). The redesigned interface requires its own build and device verification. No live Anthropic request or Fold 6 test is claimed. The existing diagnostics screen can run a known-answer keyword/semantic/hybrid rank and latency comparison on a selected folder.

The shared-storage census is a read-only snapshot. Index entries are stored in SQLite and reused by size, modification time and model identity. Shared search filters rows against the current census and checks file metadata; cached row counts may include obsolete entries. Shared indexing is explicit and bounded; protected or unsupported files, extraction errors, incomplete indexing, same-size changes preserving timestamps, and lack of visual object/audio/video analysis limit coverage. Files marked partial/error are retained for the current metadata/model generation rather than repeatedly blocking progress. No autonomous filesystem mutation, permanent delete, remote checksum verification, all-device AI classification or production-scale search performance is claimed. Local search is linear over the current index, not a production ANN engine. Exact duplicates are SHA-256 candidates with logical potential savings; dependency and backup status are not verified.

## Device check

Install APK, grant permission, scan, compare filesystem totals with Android Settings, browse folders, open real files, index a batch, and test content-only paraphrases. In diagnostics select known-answer files and compare ranks and elapsed times. Add the API key in the app, approve a small AI request, inspect returned group membership and token usage. Verify share handoff without assuming Drive upload success. Test folded/unfolded UI, cancellation, permission revocation and app restart.
