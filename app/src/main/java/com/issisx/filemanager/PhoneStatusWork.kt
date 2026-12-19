package com.issisx.filemanager

import android.provider.Settings
import com.issisx.filemanager.RecoveryActivity.TaskLane
import java.util.Locale

/** The phone status text, built from counts and yes/no state only. */
internal fun RecoveryActivity.phoneStatusText(): String {
    val pkg = packageManager.getPackageInfo(packageName, 0)
    val lane = prioritizedActiveLane()
    val active = lane?.let(::laneState)
    val indexing = (laneBusy(TaskLane.INDEX) && laneState(TaskLane.INDEX).deviceSearch) || automaticIndexJob != null
    val work = buildList {
        if (analyzing) add(PhoneStatus.Work.FINDING_FILES)
        if (indexing) add(PhoneStatus.Work.MAKING_SEARCHABLE)
        if (lane != null && active != null && !(lane == TaskLane.INDEX && active.deviceSearch)) add(
            when {
                active.ai -> PhoneStatus.Work.CLAUDE
                lane == TaskLane.MUTATION -> PhoneStatus.Work.CHANGING_FILES
                else -> PhoneStatus.Work.OTHER_TASK
            }
        )
        if (DriveTransferService.isRunning()) add(PhoneStatus.Work.DRIVE_TRANSFER)
        if (searching || contentSearching) add(PhoneStatus.Work.SEARCH)
    }
    val ov = indexOverview
    val searchable = ov?.indexedFiles
    val now = android.os.SystemClock.elapsedRealtime()
    val sample = phoneStatusSample
    val gained = if (searchable != null && sample != null) searchable - sample.second else null
    val minutes = sample?.let { (now - it.first) / 60_000.0 }
    if (searchable != null) phoneStatusSample = now to searchable
    val (plans, batches) = runCatching { goalStore.stats() }.getOrDefault(0 to 0)
    val summary = catalogSummary
    val crash = CrashReport.last(this)
    return PhoneStatus.render(
        PhoneStatus.Facts(
            writtenAtMillis = System.currentTimeMillis(),
            appVersion = pkg.versionName.orEmpty(),
            appBuild = pkg.longVersionCode,
            androidSdk = android.os.Build.VERSION.SDK_INT,
            deviceModel = android.os.Build.MODEL.orEmpty(),
            foreground = inForeground,
            appOpenMinutes = (now - openedAtElapsed) / 60_000L,
            work = work,
            filesFound = summary?.count,
            foldersLeft = summary?.pending,
            filesSkipped = summary?.skipped,
            filesUnconfirmed = summary?.provisional,
            scanFinishedAtMillis = summary?.completedAt,
            scanRunning = analyzing,
            scanPaused = findingPaused,
            scanChecking = checkingChanges,
            checkMs = files.lastCheck?.ms,
            checkFolders = files.lastCheck?.folders,
            checkChanged = files.lastCheck?.changedFolders,
            checkEdited = files.lastCheck?.editedFiles,
            checkRelisted = files.lastCheck?.relisted,
            listedFolders = files.lastWalk?.folders,
            listedMs = files.lastWalk?.ms,
            searchableFiles = searchable,
            indexEntries = ov?.totalEntries,
            textParts = ov?.chunks,
            smartParts = ov?.embeddedChunks,
            smartSearchReady = ov?.neuralReady,
            indexProblems = ov?.issues?.size,
            indexRunning = indexing,
            indexPaused = !indexing && (automaticIndexPaused || indexPauseReason != null),
            indexQueued = automaticIndexNeeded,
            searchableGained = gained,
            minutesSinceLastSample = minutes,
            driveTransferRunning = DriveTransferService.isRunning(),
            goalPlans = plans,
            claudeBatchesDone = batches,
            claudeKeySaved = keys.configured(),
            lastCrashTypes = PhoneStatus.crashTypes(crash),
            lastCrashAtMillis = CrashReport.lastAt(this),
            lastCrashFrames = PhoneStatus.crashFrames(crash),
            lastCrashBuild = PhoneStatus.crashBuild(crash),
            lastCrashDuring = PhoneStatus.crashScreen(crash),
            claudeSpend = runCatching { ClaudeMeter.statusLine(ClaudeMeter.totals(), claudeState().working) }.getOrNull(),
            screenPicturesOn = ScreenPictures.enabled(this),
            screenPicturesWords = ScreenSet.statusWords(this)
        )
    )
}

/** Saves the phone status file to Drive in the background, at most once a minute, only with an existing Drive sign-in. */
internal fun RecoveryActivity.writePhoneStatus() {
    if (!PhoneStatus.enabled(this)) return
    val tokenSource = phoneStatusTokenForTest
    // Unit tests have no Google sign-in; only run there when a test supplies one.
    if (tokenSource == null && android.os.Build.FINGERPRINT == "robolectric") return
    val now = android.os.SystemClock.elapsedRealtime()
    if (lastPhoneStatusAttempt != 0L && now - lastPhoneStatusAttempt < 60_000L) return
    if (!phoneStatusBusy.compareAndSet(false, true)) return
    lastPhoneStatusAttempt = now
    val text = try {
        phoneStatusText()
    } catch (_: Exception) {
        phoneStatusBusy.set(false)
        return
    }
    val ctx = applicationContext
    val clientFactory = phoneStatusClientForTest
    val journal = offloadJournal
    try {
        phoneStatusExecutor.execute {
            val at = System.currentTimeMillis()
            try {
                // Silent: never shows a sign-in screen. Without an earlier Drive sign-in nothing is written.
                val token = if (tokenSource != null) tokenSource() else refreshDriveTokenSync()
                if (token.isNullOrBlank()) {
                    PhoneStatus.recordResult(ctx, at, saved = false, problem = "Connect Google Drive in Transfers first")
                } else {
                    val client = clientFactory?.invoke(token)
                        ?: DriveOffload(token, journal, tokenRefresher = { refreshDriveTokenSync() })
                    client.writeStatusFile(text)
                    // Which Google account it went to, shown in Settings (never in the file).
                    val account = runCatching { client.account().email }.getOrNull()
                    PhoneStatus.recordResult(ctx, at, saved = true, problem = null, account = account)
                }
            } catch (e: DriveOffload.DriveException) {
                PhoneStatus.recordResult(ctx, at, saved = false, problem = "Drive error (${e.kind.name.lowercase(Locale.US)})")
            } catch (t: Throwable) {
                PhoneStatus.recordResult(ctx, at, saved = false, problem = "Could not save (${t.javaClass.simpleName})")
            } finally {
                phoneStatusBusy.set(false)
            }
        }
    } catch (_: java.util.concurrent.RejectedExecutionException) {
        phoneStatusBusy.set(false)
    }
}
