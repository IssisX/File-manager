package com.issisx.filemanager

import android.content.Intent
import com.issisx.filemanager.RecoveryActivity.TaskLane

internal fun RecoveryActivity.refreshIndexOverview() {
    if (!granted() || indexOverviewLoading) return
    indexOverviewLoading = true
    indexOverviewError = null
    // Read through the search worker's independent Index instance, not the active writer.
    contentSearchWorker.submit {
        try {
            val ov = StorageToolkit.readSharedIndexOverview(searchIndex, storageRoot())
            ui {
                indexOverview = ov
                indexOverviewLoading = false
                indexOverviewError = null
                if (page == "Home") refreshHome() else if (page == "Index") render(false)
            }
        } catch (e: Exception) {
            ui {
                indexOverviewLoading = false
                indexOverviewError = e.message?.takeIf { it.isNotBlank() } ?: "Could not load search index"
                if (page == "Index") render(false)
            }
        }
    }
}

/** Single unified on-device indexer: resumes incremental indexing across device storage without spawning duplicate follow-up jobs. */
internal fun RecoveryActivity.indexBatch(scopeFolder: String? = null) {
    if (laneBusy(TaskLane.INDEX) || !allowed()) return
    setAutomaticIndexPaused(false)
    indexPauseReason = null
    cancelAutomaticIndex()
    val requestSeqAtStart = automaticIndexRequestSeq
    val suffix = if (scopeFolder.isNullOrEmpty()) "" else " (/$scopeFolder)"
    runLaneTaskWithNext(TaskLane.INDEX, "${WorkStatus.SEARCHABLE}$suffix…", deviceSearch = true) { progress ->
        val startRevision = files.revision()
        val full = files.snapshot()
        duringIndexBatchHookForTest?.let { hook ->
            duringIndexBatchHookForTest = null
            hook()
        }
        require(full.items.isNotEmpty()) { "Wait for folder scan to finish first" }
        val targetSnapshot = if (scopeFolder.isNullOrEmpty()) full else {
            val scope = Recovery.SearchScope(scopeFolder, true)
            val subset = full.items.filter { scope.includes(it.path) }
            require(subset.isNotEmpty()) { "No scanned files in /$scopeFolder yet" }
            full.copy(items = subset)
        }
        // Same time-limited, interruptible model setup as the automatic pass: a slow download
        // must never hold the pass (or its Pause button) hostage.
        val updates = WorkStatus.ProgressGate()
        val batch = index.scanSharedBatch(targetSnapshot, Int.MAX_VALUE, prepareModel = true, automaticModel = true) { message ->
            if (updates.accept(message)) progress(message)
        }
        val ov = StorageToolkit.readSharedIndexOverview(index, storageRoot())
        val catalogAdvanced = files.revision() != startRevision
        return@runLaneTaskWithNext {
            automaticIndexModelAttempted = true
            if (scopeFolder.isNullOrEmpty()) {
                automaticIndexNeeded = batch.hasMore ||
                    automaticIndexRequestSeq != requestSeqAtStart ||
                    catalogAdvanced
            }
            indexOverview = ov
            indexOverviewError = null
            deviceIndexReport = batch.report
            setStatus(WorkStatus.finished(automaticIndexNeeded, ov.indexedFiles))
        }
    }
}

internal fun RecoveryActivity.indexPage() {
    val indexBusy = isIndexingActive()
    val externalBusy = laneBusy(TaskLane.INDEX) && !laneState(TaskLane.INDEX).deviceSearch
    val activeMsg = laneState(TaskLane.INDEX).message.takeIf { laneBusy(TaskLane.INDEX) && it.isNotBlank() }
        ?: automaticIndexProgress
    IndexUi.renderIndexPage(
        activity = this,
        parent = content,
        overview = indexOverview,
        overviewLoading = indexOverviewLoading,
        overviewError = indexOverviewError,
        busy = indexBusy,
        latestReport = deviceIndexReport,
        externalReport = safIndexReport,
        showIssues = showIndexIssues,
        safTreeUri = safTreeUri,
        safHits = safHits,
        safSearchPerformed = safSearchPerformed,
        onRefreshOverview = { refreshIndexOverview() },
        onIndexDeviceFiles = { indexBatch() },
        onToggleIssues = { showIndexIssues = !showIndexIssues; render(false) },
        onChooseExternalFolder = {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                ),
                975
            )
        },
        onIndexExternalFolder = { tree, fullRescan ->
            if (!isIndexingActive()) {
                runLaneTaskWithNext(TaskLane.INDEX, if (fullRescan) "Rescanning external folder…" else "Indexing external folder…") { progress ->
                    val rep = index.scan(tree, fullRescan) { progress(it) }
                    return@runLaneTaskWithNext {
                        safIndexReport = rep
                        setStatus("External folder indexed")
                    }
                }
            }
        },
        onSearchExternalFolder = { tree ->
            if (!laneBusy(TaskLane.INDEX)) {
                IndexUi.showExternalSearchDialog(this, query.text.toString().trim()) { term, semantic ->
                    cancelAutomaticIndex()
                    runLaneTaskWithNext(TaskLane.INDEX, "Searching attached folder…") { _ ->
                        val hits = index.search(tree, term, semantic)
                        return@runLaneTaskWithNext {
                            if (safTreeUri == tree) {
                                safHits = hits
                                safSearchPerformed = true
                            }
                        }
                    }
                }
            }
        },
        onCompareExternalModes = { tree ->
            if (!laneBusy(TaskLane.INDEX)) {
                IndexUi.showCompareModesDialog(this, query.text.toString().trim()) { qText, pText ->
                    cancelAutomaticIndex()
                    runLaneTaskWithNext(TaskLane.INDEX, "Comparing search modes…") { _ ->
                        val trials = index.compare(tree, qText, pText)
                        val summary = trials.joinToString("\n") { t ->
                            "${t.mode}: ${t.millis} ms · " + (t.rank?.let { "rank #$it" } ?: "not in top 20")
                        }
                        return@runLaneTaskWithNext {
                            safIndexReport = "Comparison for '$qText' → $pText\n$summary"
                        }
                    }
                }
            }
        },
        onOpenExternalHit = { tree, hit ->
            IndexUi.openExternalDocument(this, tree, hit) { err -> setStatus(err) }
        },
        paused = automaticIndexPaused || indexPauseReason != null,
        activeProgress = activeMsg,
        externalBusy = externalBusy,
        discovering = analyzing,
        discoveryPaused = findingPaused,
        onResumeDiscovery = { resumeFinding() },
        onPauseIndexing = { pauseDeviceIndexing() }
    )
}
