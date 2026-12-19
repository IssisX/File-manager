package com.issisx.filemanager

import android.os.Environment
import com.issisx.filemanager.RecoveryActivity.Companion.EARLY_INDEX_FOLDERS
import com.issisx.filemanager.RecoveryActivity.ScanMode

internal fun RecoveryActivity.storageRoot() = Environment.getExternalStorageDirectory()

internal fun RecoveryActivity.invalidateBrowse() {
    browseGeneration++
    browseJob?.cancel(true)
    listingPath = null
    listing = null
    loadingPath = null
    listingError = null
    browseFolders = emptyMap()
}

internal fun RecoveryActivity.refreshCatalogView() {
    if (!granted()) {
        loadingMoreCatalog = false
        return
    }
    val count = maxOf(160, limit + 80)
    // Only the load "Show more" asked for scrolls to its new rows, not one already on its way.
    val reveal = revealAfterMore
    revealAfterMore = null
    catalogWorker.submit {
        try {
            val summary = files.summary()
            val largest = files.largest(count)
            val folders = files.folderTotals("")
            ui {
                loadingMoreCatalog = false
                if (granted()) {
                    catalogSummary = summary
                    largestItems = largest
                    homeFolders = folders
                    val revealAt = if (reveal != null) newLargestRowsTop(reveal, largest) else -1
                    if (revealAt >= 0) {
                        pendingListFirst = revealAt
                        pendingListOffset = 0
                    }
                    if (page == "Home") refreshHome() else if (page == "Largest") render(false)
                    if (revealAt >= 0) scrollListAfterLayout(revealAt)
                }
            }
        } catch (e: Exception) {
            ui { loadingMoreCatalog = false }
            update("Could not read file catalog: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}

/** A complete file list has been saved once, so text search can work from it while a scan runs. */
internal fun RecoveryActivity.catalogComplete(): Boolean = (catalogSummary?.completedAt ?: 0L) > 0L

internal fun RecoveryActivity.scan(mode: ScanMode) {
    if (!allowed()) return
    if (analyzing) return
    // Text search keeps going: it reads each file as it is on disk now, and a scan that adds files
    // queues another pass when this one ends. Stopping it here restarted it from the beginning.
    findingPaused = false
    findingModePending = mode
    checkingChanges = mode == ScanMode.CHECK
    analyzing = true
    val generation = ++censusGeneration
    if (statusMessage.startsWith("Paused finding")) statusMessage = ""
    refreshWork()
    if (page == "Index") render(false)
    else if (page == "Home" && homeLive != null) refreshHome()
    censusJob = censusWorker.submit {
        var lastPublish = 0L
        val scanStarted = System.nanoTime()
        android.util.Log.i("FmScan", "start mode=$mode")
        fun publish(force: Boolean = false): FileCatalog.Summary? {
            val now = System.nanoTime()
            if (!force && now - lastPublish < 1_500_000_000L) return null
            lastPublish = now
            val summary = files.summary()
            android.util.Log.i("FmScan", "progress ms=${(now - scanStarted) / 1_000_000} files=${summary.count} pending=${summary.pending}")
            val visible = page
            val largest = if (force || visible == "Home" || visible == "Largest") files.largest(160) else null
            val folders = if (force || visible == "Home") files.folderTotals("") else null
            val visibleFolder = if (page == "Files") folder else null
            val visibleTotals = visibleFolder?.let { p ->
                files.folderTotals(p, includeCompletedZero = true).associateBy { it.path }
            }
            ui {
                if (generation == censusGeneration && granted()) {
                    val summaryChanged = catalogSummary != summary
                    val foldersChanged = folders != null && homeFolders != folders
                    val largestChanged = largest != null && limit <= 160 && largestItems != largest
                    catalogSummary = summary
                    if (folders != null) homeFolders = folders
                    if (largest != null && limit <= 160) largestItems = largest
                    refreshWork()
                    if (page == "Home" && (summaryChanged || foldersChanged || largestChanged)) refreshHome()
                    else if (page == "Largest" && (summaryChanged || largestChanged)) render(false)
                    else if (page == "Files" && visibleFolder == folder && listingPath == folder && visibleTotals != null && visibleTotals != browseFolders) {
                        browseFolders = visibleTotals
                        render(false)
                    }
                }
            }
            return summary
        }
        // Counts and folder sizes are read on their own thread: on the census thread these whole-catalog
        // queries paused the scan every 1.5 s. One at a time; a refresh still running is not doubled.
        var pendingPublish: java.util.concurrent.Future<*>? = null
        fun publishSoon() {
            if (pendingPublish?.isDone == false) return
            pendingPublish = try { scanPublishWorker.submit { publish() } } catch (_: java.util.concurrent.RejectedExecutionException) { null }
        }
        try {
            beforeCensusWorkForTest?.invoke()
            val first = publish(true)
            var byTurn = 0L
            when (mode) {
                ScanMode.FULL -> files.requestRefresh()
                ScanMode.CHECK -> {
                    val check = files.checkForChanges()
                    byTurn = check.relisted.toLong()
                    android.util.Log.i("FmScan", "check ms=${check.ms} folders=${check.folders} changed=${check.changedFolders} edited=${check.editedFiles} relisted=${check.relisted} media=${check.mediaReported}")
                }
                ScanMode.CONTINUE -> {}
            }
            findingModePending = ScanMode.CONTINUE
            val queued = files.pending(Recovery.SearchScope())
            // With a saved list, text search needn't wait for a long listing (an update's one-time
            // re-check, a full rescan). A short one (changes plus the folders whose turn came) ends in
            // seconds, so it starts after that instead of making two passes.
            if (queued - byTurn >= EARLY_INDEX_FOLDERS && (first?.completedAt ?: 0L) > 0L) {
                ui { if (generation == censusGeneration) requestAutomaticIndex() }
            }
            if (queued > 0) {
                ui { if (generation == censusGeneration) refreshWork() }
                files.populate({}, { publishSoon() })
                files.lastWalk?.let { w ->
                    android.util.Log.i("FmScan", "walk ms=${w.ms} folders=${w.folders} readMs=${w.readMs} saveMs=${w.saveMs}")
                }
            }
            checkingChanges = false
            // The last counts must land after any still on their way.
            try { pendingPublish?.get() } catch (_: java.util.concurrent.ExecutionException) {} catch (_: java.util.concurrent.CancellationException) {}
            val final = checkNotNull(publish(true))
            android.util.Log.i("FmScan", "done ms=${(System.nanoTime() - scanStarted) / 1_000_000} files=${final.count} pending=${final.pending} skipped=${final.skipped}")
            ui {
                if (generation == censusGeneration && granted()) {
                    catalogSummary = final
                    analyzing = false
                    refreshWork()
                    if (page == "Largest" && limit > 160) refreshCatalogView()
                    if (final.pending > 0) scan(ScanMode.CONTINUE)
                    else {
                        requestAutomaticIndex()
                        if (page == "Home") refreshHome()
                        else if (page == "Largest" || (page == "Index" && automaticIndexJob == null)) render(false)
                    }
                }
            }
        } catch (e: Exception) {
            ui {
                if (generation == censusGeneration) {
                    analyzing = false
                    checkingChanges = false
                    findingPaused = true
                    setStatus("Paused finding your files: ${e.message ?: e.javaClass.simpleName}")
                    if (page in setOf("Home", "Largest", "Index")) render(false)
                }
            }
        }
    }
}
