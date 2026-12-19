# File Manager

Android 15+ storage-recovery file manager. Native UI with storage overview, recursive folder navigation, selectable files, content search, recovery groups and settings. The former indexing lab remains available under Settings → Index diagnostics.

## Build and use

Use Android Studio/JDK 17 with SDK 35 and Gradle 8.11.1, or the repository's Android APK GitHub Actions workflow.

1. On launch the app requests all-files access through Android settings. Files opens the live internal-storage directory immediately after grant. Browsing reads only the selected directory; no recursive scan or content index is required. Home → Analyze storage runs optional whole-device metadata analysis in a separate worker. Android protected app directories remain inaccessible. Home reports filesystem usage separately from accessible file sizes.
2. Browse folders, search file paths, inspect largest files and exact duplicate candidates. Select files and open originals or share copies to a receiving app such as Google Drive.
3. In Settings, save an Anthropic API key. The app uses Claude Haiku 5.5 (claude-haiku-5-5); the key is encrypted with Android Keystore-backed AES-GCM. No model import, account relay or backend. An entered key is not proof of API validity; actual requests require network access, model access and API credit.
4. Index content in resumable batches of up to 250 files. The app automatically obtains Google's versioned Universal Sentence Encoder on first indexing, verifies an inference smoke check before installing it, and retains it in private app storage. If the download/model fails, indexing continues as keyword-only with an explicit warning. No Anthropic call is necessary for local indexing. Supported extraction includes UTF-8 text/source, DOCX body, PDF embedded text and image OCR.
5. Search a name, wildcard, topic or description. `*.zip` matches filenames case-insensitively, `report-??.pdf` matches exactly two characters, `Download/**/*.apk` matches nested or direct descendants, and `Download/*.apk` matches direct files. Wildcard queries are exact name/path matching only. Plain queries also search persisted indexed content. Without a completed storage analysis, live name search streams results as they arrive. With a completed analysis, Find uses its metadata snapshot (which can miss newer files); Live search forces fresh enumeration. The displayed name-result set is capped at 5,000; totals are reported separately. Use AI organize on search results, selected files, a folder or the largest files. Each request examines at most 80 candidates, with bounded excerpts. Review the exact outbound payload if desired and approve each chargeable request. AI groups have validated references to actual candidate files.
6. Review groups and select files to share. Sharing is a copy handoff, not confirmed Drive upload, and never removes originals. No automatic deletion or verified remote move is implemented.

## Verification and boundaries

The preceding recovery prototype compiled successfully on GitHub Actions (run 48824440848, commit 8a53872). The previous redesigned APK compiled successfully (run 48828783597). This revision still requires its own Android build and device verification. Host Kotlin/JVM checks verified direct directory listing, case-insensitive wildcards, single-character wildcards, recursive and nonrecursive path patterns, literal punctuation, protected-directory and symlink exclusions, streamed bounded results, and changed-file detection using real temporary filesystem entries. No live Anthropic request or Fold 6 test is claimed. The existing diagnostics screen can run a known-answer keyword/semantic/hybrid rank and latency comparison on a selected folder.

The shared-storage census is a read-only snapshot. Index entries are stored in SQLite and reused by size, modification time and model identity. Shared search filters rows against the current census and checks file metadata; cached row counts may include obsolete entries. Shared indexing is explicit and bounded; protected or unsupported files, extraction errors, incomplete indexing, same-size changes preserving timestamps, and lack of visual object/audio/video analysis limit coverage. Files marked partial/error are retained for the current metadata/model generation rather than repeatedly blocking progress. No autonomous filesystem mutation, permanent delete, remote checksum verification, all-device AI classification or production-scale search performance is claimed. Local search is linear over the current index, not a production ANN engine. Exact duplicates are SHA-256 candidates with logical potential savings; dependency and backup status are not verified.

## Device check

Install APK, grant permission, scan, compare filesystem totals with Android Settings, browse folders, open real files, index a batch, and test content-only paraphrases. In diagnostics select known-answer files and compare ranks and elapsed times. Add the API key in the app, approve a small AI request, inspect returned group membership and token usage. Verify share handoff without assuming Drive upload success. Test folded/unfolded UI, cancellation, permission revocation and app restart.

### Scoped search and sorting
Search from Files targets the open folder, including subfolders by default. Search has a location picker and subfolder toggle; wildcard paths are relative to the selected folder. Both name matching and indexed content are constrained to the scope. Sorting applies to all retained candidates before display pagination (not to matches beyond the 5,000 name-result cap). Select shown selects the currently displayed rows. AI grouping uses the current search order, subject to its existing 80-file request cap.

## Durable discovery architecture
Android MediaStore seeds provisional metadata on first discovery. One resumable directory crawler reconciles accessible shared storage and commits directory results atomically in a local WAL SQLite database. Pending directories and cached rows survive restart; completed catalogs reopen without a full traversal. Search queries committed catalog rows while discovery continues, and largest-file results are available progressively. Directory browsing still reads direct children. Refresh location explicitly requeues discovery. Catalog records can be stale; existing open/share/hash checks revalidate actual files. No content or keys are transmitted by discovery. Semantic retrieval remains separately indexed, and AI grouping can use partial current results. The existing Android Keystore-backed key storage is preserved and checked after saving. Device throughput, MediaStore completeness, process-death and permissions behavior require device validation. The design branch remains separate.


## Stable signed releases

The existing Android APK workflow is for test/debug builds only. Its ephemeral debug signing key is not a distribution identity. The manually dispatched **Signed Android release** workflow runs on main, builds a non-debuggable APK with an increasing version code, signs it from owner-provisioned GitHub Actions secrets, and refuses to publish unless the APK verifies against the independently pinned certificate fingerprint. It also checks alignment and emits an APK checksum. No private key is committed or generated by CI.

The signed release is **File Manager Production** (`com.issisx.filemanager.production`).
It installs alongside the existing debug app (`com.issisx.filemanager`). Neither
app changes the other's private data. The first production installation builds
its own catalog and requires entering the API key locally. Updates to Production
must keep its package ID and pinned certificate, and increase its version code.

On a trusted owner-controlled computer with Java keytool and authenticated
GitHub CLI, use the script once with a new keystore path outside the repo:

```sh
bash tools/setup-signing.sh --new "$HOME/file-manager-production.p12" file-manager
```

Back up the encrypted keystore and its password separately on owner-controlled
storage before distributing a production APK. GitHub Actions secrets are not a
recoverable backup. To reconfigure secrets for the same pinned identity, use
`--existing` with the original backed-up keystore. Never reuse an ephemeral
debug key. Dispatch **Signed Android release** on main after provisioning.

Required repository secrets: ANDROID_KEYSTORE_B64, ANDROID_KEYSTORE_PASSWORD, ANDROID_KEY_ALIAS, ANDROID_KEY_PASSWORD. Required repository variable: ANDROID_SIGNING_CERT_SHA256. They can also be configured in GitHub's Actions secrets/variables settings.

### Catalog reliability revision
Catalog schema v2 adds per-directory request revisions using a non-destructive migration. Reconciliation preserves individually unreadable paths instead of treating a whole partially readable directory as stale. A refresh queued during traversal cannot be cleared by an older listing. Scoped searches wait on their own pending directories, requery after catalog revisions, and use prioritized discovery. Cached search and recovery totals remain estimates until reconciliation. The disposable-emulator integration check uses actual Android SQLite and files, checks scoped wildcard results, sort order, reopen without recrawl, refresh deletion/update and durable pending work. Build with `gradle :app:assembleDebug :app:assembleDebugAndroidTest`, install both APKs on a disposable emulator, grant all-files access with `adb shell appops set --uid com.issisx.filemanager MANAGE_EXTERNAL_STORAGE allow`, and run `adb shell am instrument -w com.issisx.filemanager.test/com.issisx.filemanager.CatalogCheck`. Require CATALOG_CHECK_PASS, not merely shell exit status. It refuses non-emulator hardware. This is not a physical Fold benchmark or a signed upgrade test.

### File actions and intelligence indicators
Select one or more files, then Actions to move to a folder, share copies, or explicitly confirm permanent deletion. Move does not replace existing files and does not recover storage on the same volume. Every operation checks the original metadata and path; results list failures and distinguish logical bytes from measured free space. Successful changes reconcile the persistent catalog, and stale duplicate groups are invalidated. AI indicators distinguish local filename/text search, local semantic retrieval, and approved Claude requests/results. Search sorting supports relevance, name, size, date, type and folder path. Folder totals continue to show cataloged logical sizes; missing totals are not shown as zero. Drive sharing remains a copy handoff, not verified offload.


### Verified Google Drive offloading and cleanup

Enable the Google Drive API in an owner-controlled Google Cloud project and register an Android OAuth client for com.issisx.filemanager.production with the SHA-1 of the permanent APK signing certificate. Configure OAuth consent and test users as applicable. Google Identity requests the full Drive scope (https://www.googleapis.com/auth/drive) so the upload window can list and search every My Drive folder; Google shows an unverified-app notice for it unless the app is verified; no client secret or Google token is embedded or persisted. APK signing must match registration. Successful compilation does not establish OAuth access.

Selection Actions → Verified Google Drive offload. Confirm destination account before uploading. Files are placed in My Drive with original relative paths in descriptions. The private transfer database persists pre-generated remote IDs, upload sessions and checksum receipts; retry the same unchanged source to resume. Drive transfers shows pending and verified entries, permits resuming and opening the remote file, and retains removal history. Upload never removes local files. Separately review local removal; the app hashes the local file, fetches current Drive metadata and verifies ownership, download capability, size and SHA-256 immediately before deleting. Missing/mismatching checksums fail closed. No local removal on network/authorization failure or changed content. Actual filesystem free space is distinct from logical bytes. External concurrent modifications remain a race; this is not transactional across local storage and Google Drive. No background upload service or automatic restore is implemented.

Cleanup recommendations rank all positive-size cataloged files in disjoint review groups: archives, installers, generated-looking paths, backups, old downloads, large media, large files and remaining locations. Age is modification time, not usage. Exact duplicate savings are a separate overlapping estimate, not added to group totals. Claude can refine each group in successive explicitly approved batches of up to 80 files, with extracted excerpts, timestamps and real sizes. Results accumulate during the current session, ordered by logical bytes, and coverage is shown; they do not imply deletion safety or cross-batch semantic completeness. Local metadata grouping is not a claim that AI reviewed every file. The existing catalog instrumentation includes actual filesystem grouping checks and synthetic checksum-predicate tests; live Drive round trips and physical device verification remain required.

The signed release checks and reports the actual APK package and SHA-1/SHA-256 certificate fingerprints against the existing keystore and pinned SHA-256. Signing failures identify the failed stage without printing secret values or raw signing tool diagnostics. APK signer certificates are exported using Android's ApkVerifier API rather than parsing human-readable command output. The one-time repair release ran; later releases use manual dispatch.

### Simplified file and recovery navigation
Files and Storage are the two primary destinations. Search, folder browsing, largest-file results and opened review groups share a recycled native file list. Settings and contextual menus retain advanced actions. Search sorting queries the catalog on a background worker without canceling or repeating an active semantic request; loaded results are not cleared during sorting. Selection exposes Delete directly, preflights current file paths and metadata, displays exclusions, and requires one explicit destructive confirmation. Only provisional second-resolution timestamps may be normalized before review, and exact metadata is checked again before mutation. Discovery does not prevent deletion; another active file operation produces a visible blocker instead of a silent no-op. A local-only crash report in Settings omits exception messages, paths, query terms and credentials. No signing, package or Drive changes are needed. Device-specific crash cause remains unconfirmed until a stack trace or reproduction is obtained.

## UI screenshot tool for coding agents

Use the actual Android app rather than guessing what source code looks like. The
dependency-free Python helper `tools/agent_ui.py` uses ADB on a **disposable
emulator only**, with generated fixture files and the debug package. It refuses
physical devices. Do not configure personal accounts or put private data on the
test emulator. Captures are real PNG framebuffers plus separately sampled
UIAutomator XML; they do not establish physical Fold performance or functional
correctness on their own.

From the repository root, with a booted SDK 35 emulator, Python 3 and ADB:

```sh
gradle --no-daemon :app:assembleDebug
python3 tools/agent_ui.py prepare --profile cover
python3 tools/agent_ui.py tap Files
python3 tools/agent_ui.py tap Download --scroll
python3 tools/agent_ui.py tap AgentUiFixture --scroll
python3 tools/agent_ui.py capture ui-evidence/files
```

Read the PNG with the agent's image-reading capability and the XML for actual
control labels, bounds and states. Use `--help` for all commands, including
`hierarchy`, `tap-xy`, `swipe`, `text`, `wait`, and `back`. Repeat captures
after edits/rebuilds. `--serial emulator-N` goes before the command when there
are multiple running emulators. To automatically capture the main screens on
both emulated Fold viewport sizes, run
`python3 tools/agent_ui.py suite --profile both` after building the debug APK.
The suite seeds synthetic files, exercises real navigation, records the APK
hash and commit, and captures evidence on failure. It restores display size
and density to emulator defaults afterward.

### Free local screenshots (no emulator)

Cloud workspaces often have no KVM, so the emulator can't run. `tools/local_screens.sh`
renders the real screens with Robolectric native graphics at the same cover and inner
sizes and fixture as the suite above, in a few minutes, at no cost:

```bash
tools/local_screens.sh ui-evidence/local            # every screen, both sizes
tools/local_screens.sh ui-evidence/local largest inner
```

PNGs land in the output folder with a `provenance.json` (commit and a hash of uncommitted
app changes). Status-bar and system UI are not drawn. Indexing PDFs and photos hits a
Robolectric-only gap, so the status strip may read "Paused making files searchable ·
something went wrong" after the first file; phones don't do this.

### Iterate on UI changes

Prefer a local emulator: keep it running, rebuild after edits, and compare
actual PNGs for the affected screen in both Fold viewport sizes. Use
`python3 tools/agent_ui.py suite --profile both --screen index` for a focused
capture, or the interactive commands above to reach other UI states.

Without a local emulator, prefix the latest commit title on your
same-repository PR branch with a target, for example
`[ui-preview:index] Refine index status layout`. Push normally. No manual
workflow dispatch is needed. Only mark pushes that need a preview.
Targets: `storage`, `files`, `files-grid`, `largest`, `goals`, `groups`,
`settings`, `index`, or `all` when the change spans the app.

### Robot run (every screen, ~200k files)

`[ui-preview:robot]` (or workflow dispatch with screen `robot`) seeds about
200,000 made-up files, then taps through Storage, Activity, Files (a big
folder and a photo grid), Search, Largest files, Goal planner (builds a local
plan), Search inside files, Transfers, Claude groups and Settings. The cover
size is a first launch with the scan running; the inner size is a relaunch on
the saved catalog. It runs on its own for pull requests titled
`[release-apk] ...` as a pull request check, so merging only when checks are
green keeps a failed robot run from reaching the signed build. The signed
release workflow itself does not wait for it. The `robot-run` artifact holds a
video per size, a still per step, `robot-report.json` (seconds until each
screen showed and settled, skipped frames, longest frame) and the logcat; the
job summary lists the findings. Crashes, ANRs, screens that never appear, a
fixture far short of 200k files, or a size with no video fail the job; slow
screens and freezes are reported without failing it.

Open the PR's **Checks** or **Agent UI screenshots** in Actions and download
`agent-ui-evidence` for that exact update. Verify the revision, target, and
layouts in `provenance.json`. Open the PNGs, compare with the baseline from
before the edit, then refine and capture again as needed. If the sandbox can't
download artifacts, the "Print previews to the log" step also writes each
capture as a half-size base64 JPEG between `AGENT_UI_IMAGE_BEGIN <name>` and
`AGENT_UI_IMAGE_END` in the job log.

Manual dispatch still accepts a branch, screen, and profile. If the agent
can't render locally or push to this repository, report the limitation rather
than substituting older screenshots. Previews use synthetic data and a debug
build, not production signing or the full test suite.
