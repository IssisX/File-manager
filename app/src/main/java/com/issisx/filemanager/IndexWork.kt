package com.issisx.filemanager

import android.content.Context.MODE_PRIVATE
import com.issisx.filemanager.RecoveryActivity.TaskLane

internal fun RecoveryActivity.isIndexingActive(): Boolean = laneBusy(TaskLane.INDEX) || automaticIndexJob != null

internal fun RecoveryActivity.setAutomaticIndexPaused(paused: Boolean) {
    automaticIndexPaused = paused
    getSharedPreferences("file_presentation", MODE_PRIVATE)
        .edit()
        .putBoolean("automatic_index_paused", paused)
        .apply()
}

internal fun RecoveryActivity.requestAutomaticIndex() {
    automaticIndexRequestSeq++
    automaticIndexNeeded = true
    scheduleAutomaticIndex()
}

internal fun RecoveryActivity.pauseDeviceIndexing() {
    setAutomaticIndexPaused(true)
    val hadAuto = automaticIndexJob != null
    val hadLane = laneBusy(TaskLane.INDEX) && laneState(TaskLane.INDEX).deviceSearch
    cancelAutomaticIndex()
    if (hadLane) cancelLane(TaskLane.INDEX)
    if (hadAuto || !hadLane) {
        setStatus(WorkStatus.PAUSED)
    }
    if (page == "Home") refreshHome() else if (page == "Index") render(false)
}

internal fun RecoveryActivity.cancelAutomaticIndex() {
    automaticIndexGeneration++
    automaticIndexJob?.cancel(true)
    automaticIndexJob = null
    automaticIndexProgress = ""
    refreshWork()
}

/** Run only while the app is usable and idle; interactive index work preempts the index worker without blocking file actions or goal planning. */
internal fun RecoveryActivity.scheduleAutomaticIndex() {
    if (!automaticIndexNeeded || automaticIndexPaused || automaticIndexJob != null ||
        ((analyzing || findingPaused) && !catalogComplete()) ||
        anyLaneBusy() || !inForeground || !granted() || isFinishing || isDestroyed) return
    indexPauseReason = null
    val generation = ++automaticIndexGeneration
    val requestSeqAtStart = automaticIndexRequestSeq
    val prepareModel = !automaticIndexModelAttempted && automaticIndexDownloadModelForTest
    automaticIndexProgress = ""
    automaticIndexJob = indexWorker.submit {
        if (generation != automaticIndexGeneration) return@submit
        val updates = WorkStatus.ProgressGate()
        try {
            if (automaticIndexPaused || Thread.currentThread().isInterrupted) throw InterruptedException()
            val startRevision = files.revision()
            val snapshot = files.snapshot()
            val batch = if (snapshot.items.isEmpty()) null else
                // A single incremental pass avoids repeatedly walking the whole catalog.
                // Each file is committed independently; interactive work cancels this Future.
                index.scanSharedBatch(snapshot, Int.MAX_VALUE, prepareModel, automaticModel = true) { message ->
                    if (updates.accept(message)) {
                        ui {
                            if (generation == automaticIndexGeneration) {
                                automaticIndexProgress = message
                                refreshWork()
                            }
                        }
                    }
                }
            val ov = StorageToolkit.readSharedIndexOverview(index, storageRoot())
            val catalogAdvanced = files.revision() != startRevision
            ui {
                if (generation == automaticIndexGeneration) {
                    automaticIndexJob = null
                    automaticIndexModelAttempted = true
                    automaticIndexNeeded = (batch?.hasMore == true) ||
                        automaticIndexRequestSeq != requestSeqAtStart ||
                        catalogAdvanced
                    automaticIndexProgress = ""
                    indexOverview = ov
                    indexOverviewError = null
                    val autoRep = batch?.report.orEmpty()
                    if (autoRep.isNotBlank() && !autoRep.startsWith("Processed 0 · reused 0 · removed 0")) {
                        deviceIndexReport = autoRep
                    }
                    // An empty file list means nothing was checked yet, so claim nothing.
                    if (batch != null || automaticIndexNeeded) {
                        setStatus(WorkStatus.finished(automaticIndexNeeded, ov.indexedFiles))
                    }
                    if (page == "Home") refreshHome() else if (page == "Index") render(false)
                    scheduleAutomaticIndex()
                }
            }
        } catch (_: InterruptedException) {
            // Explicit cancellation invalidates the generation. Unexpected interruption
            // must also clear the running indicator, without discarding committed entries.
            ui {
                if (generation == automaticIndexGeneration) {
                    automaticIndexJob = null
                    automaticIndexProgress = ""
                    setAutomaticIndexPaused(true)
                    setStatus(WorkStatus.PAUSED)
                    if (page == "Home") refreshHome() else if (page == "Index") render(false)
                }
            }
        } catch (e: Throwable) {
            // Errors too (a native library that fails to load, out of memory): anything that
            // escapes here would otherwise leave "Making files searchable" showing forever.
            ui {
                if (generation == automaticIndexGeneration) {
                    automaticIndexJob = null
                    automaticIndexNeeded = false
                    automaticIndexProgress = ""
                    // An Error's message is a stack-level detail (e.g. a missing native method); keep it out of the UI.
                    indexPauseReason = WorkStatus.pauseReason(e)
                    setStatus(WorkStatus.PAUSED)
                    if (page == "Home") refreshHome() else if (page == "Index") render(false)
                }
            }
        }
    }
    refreshWork()
    if (page == "Index") render(false)
    else if (page == "Home" && homeLive != null) refreshHome()
}
