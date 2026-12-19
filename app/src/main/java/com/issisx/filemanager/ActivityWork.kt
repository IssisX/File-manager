package com.issisx.filemanager

import com.issisx.filemanager.RecoveryActivity.LaneState
import com.issisx.filemanager.RecoveryActivity.TaskLane
import java.io.File

internal fun RecoveryActivity.laneState(lane: TaskLane): LaneState = lanes.getValue(lane)

internal fun RecoveryActivity.laneBusy(lane: TaskLane): Boolean = laneState(lane).busy

internal fun RecoveryActivity.anyLaneBusy(): Boolean = lanes.values.any { it.busy }

internal fun RecoveryActivity.laneExecutor(lane: TaskLane) = when (lane) {
    TaskLane.INDEX -> indexWorker
    TaskLane.ANALYSIS -> analysisWorker
    TaskLane.MUTATION -> mutationWorker
}

internal fun RecoveryActivity.prioritizedActiveLane(): TaskLane? {
    val order = when (page) {
        "Index" -> listOf(TaskLane.INDEX, TaskLane.MUTATION, TaskLane.ANALYSIS)
        "Goals", "Copies", "Cleanup", "Groups" -> listOf(TaskLane.ANALYSIS, TaskLane.MUTATION, TaskLane.INDEX)
        else -> listOf(TaskLane.MUTATION, TaskLane.ANALYSIS, TaskLane.INDEX)
    }
    return order.firstOrNull { laneBusy(it) }
}

internal fun RecoveryActivity.cancelLane(lane: TaskLane, updateUi: Boolean = true) {
    val state = laneState(lane)
    val clearedBeforeStart: Boolean
    var cleanup: (() -> Unit)? = null
    synchronized(state) {
        if (!state.busy) return
        state.cancelled = true
        val f = state.future
        val t = state.thread
        f?.cancel(true)
        t?.interrupt()
        // Reading files only adds to the search index, so a pause takes effect at once even if
        // the worker is inside a slow step (a download, a big photo). Whatever it was doing is
        // discarded by generation; the single index thread keeps writers in order. File moves
        // and deletes (other lanes) still wait until they are safely finished.
        clearedBeforeStart = (t == null) || lane == TaskLane.INDEX
        if (clearedBeforeStart) {
            state.generation++
            state.busy = false
            state.future = null
            state.message = ""
            state.ai = false
            cleanup = state.onCleanup
            state.onCleanup = null
        }
    }
    cleanup?.invoke()
    if (updateUi && clearedBeforeStart) {
        setStatus(if (lane == TaskLane.INDEX) WorkStatus.PAUSED else "Stopped")
        refreshWork()
        if (page in taskGatedPages || (page == "Groups" && lane == TaskLane.ANALYSIS)) render(false)
    }
}

internal fun RecoveryActivity.stopAll() {
    cancelAutomaticIndex()
    browseGeneration++
    censusGeneration++
    cancelSearch()
    browseJob?.cancel(true)
    loadingPath = null
    censusJob?.cancel(true)
    activeDriveClient?.cancel()
    TaskLane.entries.forEach { cancelLane(it, updateUi = false) }
    searching = false
    analyzing = false
    refreshWork()
}

internal fun RecoveryActivity.stopWork() {
    // Hitting Stop or Pause on any task must keep background auto-indexing paused so it never auto-restarts right behind the user's Stop tap.
    setAutomaticIndexPaused(true)
    val activeLane = prioritizedActiveLane()
    when {
        activeLane != null -> {
            cancelAutomaticIndex()
            if (activeLane == TaskLane.MUTATION) activeDriveClient?.cancel()
            cancelLane(activeLane)
        }
        searching || contentSearching -> {
            cancelAutomaticIndex()
            cancelSearch()
            searchDetail = "Search stopped · ${localHits.size} matches kept"
            setStatus(searchDetail)
            if (page == "Search") render(false)
        }
    }
    refreshWork()
}

internal fun RecoveryActivity.pauseFinding() {
    if (!analyzing) return
    censusGeneration++
    censusJob?.cancel(true)
    analyzing = false
    findingPaused = true
    setStatus("Paused finding your files")
    if (page == "Home") refreshHome() else if (page == "Index") render(false)
}

internal fun RecoveryActivity.resumeFinding() {
    if (!findingPaused || analyzing) return
    if (statusMessage.startsWith("Paused finding")) setStatus("")
    val mode = findingModePending
    findingPaused = false
    scan(mode)
}

internal fun RecoveryActivity.ui(action: () -> Unit) {
    runOnUiThread { if (!tearingDown && !isDestroyed && !isFinishing) action() }
}

internal fun RecoveryActivity.update(message: String) {
    ui { setStatus(message, statusUsesAi) }
}

internal fun RecoveryActivity.runLaneTask(
    lane: TaskLane,
    initialMessage: String = "Working…",
    ai: Boolean = false,
    onFinish: (() -> Unit)? = null,
    action: (progress: (String) -> Unit) -> Unit
) {
    runLaneTaskWithNext(lane, initialMessage, ai, onFinish) { progress ->
        action(progress)
        null
    }
}

internal fun RecoveryActivity.runLaneTaskWithNext(
    lane: TaskLane,
    initialMessage: String = "Working…",
    ai: Boolean = false,
    onFinish: (() -> Unit)? = null,
    deviceSearch: Boolean = false,
    action: (progress: (String) -> Unit) -> (() -> Unit)?
) {
    val state = laneState(lane)
    if (state.busy) return
    if (lane == TaskLane.INDEX) cancelAutomaticIndex()
    val taskGen: Long
    synchronized(state) {
        if (state.busy) return
        taskGen = ++state.generation
        state.busy = true
        state.cancelled = false
        state.thread = null
        state.future = null
        state.message = initialMessage
        state.ai = ai
        state.deviceSearch = deviceSearch
        state.onCleanup = onFinish
    }
    refreshWork()
    if (page in taskGatedPages || (page == "Groups" && lane == TaskLane.ANALYSIS)) render(false)
    synchronized(state) {
        if (state.generation != taskGen || state.cancelled) return
        state.future = laneExecutor(lane).submit {
            val canStart = synchronized(state) {
                if (state.cancelled || state.generation != taskGen) {
                    false
                } else {
                    state.thread = Thread.currentThread()
                    true
                }
            }
            if (!canStart) return@submit
            var continuation: (() -> Unit)? = null
            var wasInterrupted = false
            val progress: (String) -> Unit = { msg ->
                ui {
                    if (state.busy && state.generation == taskGen && !state.cancelled) {
                        state.message = msg
                        refreshWork()
                    }
                }
            }
            try {
                continuation = action(progress)
            } catch (_: InterruptedException) {
                wasInterrupted = true
                ui {
                    if (state.generation == taskGen) {
                        setAutomaticIndexPaused(true)
                        setStatus(if (lane == TaskLane.INDEX) WorkStatus.PAUSED else "Stopped")
                    }
                }
            } catch (e: Throwable) {
                val msg = if (e is OutOfMemoryError) {
                    "Stopped: too many files to do this at once. Pick a smaller folder."
                } else {
                    e.message ?: e.javaClass.simpleName
                }
                ui {
                    if (state.generation == taskGen) {
                        setStatus(msg)
                    }
                }
            } finally {
                val cancelled = synchronized(state) {
                    if (state.thread === Thread.currentThread()) state.thread = null
                    state.cancelled || wasInterrupted || state.generation != taskGen
                }
                Thread.interrupted()
                val next = if (cancelled) null else continuation
                ui {
                    var cleanup: (() -> Unit)? = null
                    val stillOwner = synchronized(state) {
                        if (state.generation != taskGen) {
                            false
                        } else {
                            state.busy = false
                            state.future = null
                            state.message = ""
                            state.ai = false
                            cleanup = state.onCleanup
                            state.onCleanup = null
                            true
                        }
                    }
                    if (!stillOwner) return@ui
                    cleanup?.invoke()
                    if (cancelled && !wasInterrupted) {
                        if (lane == TaskLane.INDEX) setAutomaticIndexPaused(true)
                        setStatus(if (lane == TaskLane.INDEX) WorkStatus.PAUSED else "Stopped")
                    }
                    refreshWork()
                    next?.invoke()
                    if (page in taskGatedPages || (page == "Groups" && lane == TaskLane.ANALYSIS)) {
                        render(false)
                    }
                    if (!cancelled && !automaticIndexPaused && automaticIndexNeeded) {
                        scheduleAutomaticIndex()
                    }
                }
            }
        }
    }
}
