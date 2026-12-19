package com.issisx.filemanager

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.issisx.filemanager.RecoveryActivity.ActivityJob
import com.issisx.filemanager.RecoveryActivity.Companion.RESULT_LINGER_MS
import com.issisx.filemanager.RecoveryActivity.TaskLane

internal fun RecoveryActivity.setStatus(msg: String, ai: Boolean = false) {
    statusMessage = msg
    statusUsesAi = ai
    refreshWork()
}

/** A finished move, delete or plan: shown briefly in the strip, kept under Activity. */
internal fun RecoveryActivity.showResult(msg: String) {
    lastResult = msg to System.currentTimeMillis()
    setStatus(msg)
    resultHandler.removeCallbacks(clearResult)
    resultHandler.postDelayed(clearResult, RESULT_LINGER_MS)
}

internal fun RecoveryActivity.refreshWork() {
    if (!isStatusStripInitializedForUi()) return
    val driveRunning = DriveTransferService.isRunning()
    val activeLane = prioritizedActiveLane()
    val activeState = activeLane?.let(::laneState)
    val hasStoppable = activeState != null || searching || contentSearching || analyzing || (!driveRunning && automaticIndexJob != null)
    val hideIdleIndexCompletion = !hasStoppable && page != "Home" && statusMessage.startsWith(WorkStatus.FINISHED)
    val discovering = activeState == null && !searching && !contentSearching && analyzing
    val autoReading = activeState == null && !searching && !contentSearching && !analyzing &&
        !driveRunning && automaticIndexJob != null
    val work: WorkStatus.Line = when {
        activeState != null && activeState.message.isNotBlank() ->
            if (activeLane == TaskLane.INDEX && activeState.deviceSearch)
                WorkStatus.localProgress(activeState.message)
            else WorkStatus.Line(activeState.message)
        activeState != null -> WorkStatus.Line("Working…")
        searching || contentSearching -> WorkStatus.Line(searchDetail.ifBlank { "Searching…" })
        discovering -> WorkStatus.Line(WorkStatus.FINDING,
            if (automaticIndexPaused) "On device · Text search paused"
            else "Automatic · On device · No Claude")
        autoReading -> WorkStatus.localProgress(automaticIndexProgress)
        !driveRunning && findingPaused && granted() -> WorkStatus.Line("Paused finding your files",
            statusMessage.substringAfter("Paused finding your files: ", "Resume to check for changes"))
        !driveRunning && page == "Home" && granted() &&
            (automaticIndexPaused || indexPauseReason != null) &&
            (statusMessage.isBlank() || statusMessage == WorkStatus.PAUSED || statusMessage.startsWith(WorkStatus.FINISHED)) ->
            WorkStatus.Line(WorkStatus.PAUSED, indexPauseReason ?: "Saved results are still available")
        !driveRunning && !hideIdleIndexCompletion && statusMessage.isNotBlank() -> WorkStatus.Line(statusMessage)
        else -> WorkStatus.Line("")
    }
    val line = work.text
    // A paused search setup offers Resume right where the pause is reported.
    val offerResume = !hasStoppable && !driveRunning && (findingPaused || line.startsWith(WorkStatus.PAUSED)) && granted()
    cancel.visibility = if (hasStoppable || offerResume) View.VISIBLE else View.GONE
    cancel.text = when {
        offerResume -> WorkStatus.RESUME
        activeState != null -> "Stop"
        searching || contentSearching -> "Stop"
        else -> "Pause"
    }
    val headline = when {
        discovering && checkingChanges -> WorkStatus.CHECKING
        discovering -> catalogSummary?.let { "${WorkStatus.FINDING} · ${WorkStatus.count(it.count)}" } ?: WorkStatus.FINDING + "…"
        else -> work.headline.substringBefore('\n')
    }
    if (status.text.toString() != headline) status.text = headline
    val detail = work.detail.ifBlank { work.headline.substringAfter('\n', "") }
    if (statusDetail.text.toString() != detail) statusDetail.text = detail
    statusDetail.visibility = if (detail.isBlank()) View.GONE else View.VISIBLE
    status.maxLines = 1 // one line always; the Activity sheet (tap) has the full text
    status.setTextColor(if (hasStoppable) UiKit.INK else UiKit.MUTED)
    status.setTypeface(null, if (hasStoppable) Typeface.BOLD else Typeface.NORMAL)
    val percent = work.percent
    if (percent != null) statusProgress.progress = percent
    statusSpinner.visibility = if (hasStoppable && percent == null) View.VISIBLE else View.GONE
    val showAi = activeState?.ai == true || (!hasStoppable && statusUsesAi && work.headline == statusMessage)
    statusIcon.visibility = if (showAi && line.isNotBlank()) View.VISIBLE else View.GONE
    // The Search inside files page shows indexing progress and its own Pause in its header;
    // repeating both in the strip above it read as two separate jobs.
    val indexOnly = !driveRunning && !searching && !contentSearching && !analyzing &&
        ((activeLane == TaskLane.INDEX && activeState?.deviceSearch == true) || (activeState == null && automaticIndexJob != null))
    updateGroupsLive()
    val indexPageShowsIt = page == "Index" && (indexOnly || offerResume)
    if (indexPageShowsIt && isContentInitializedForUi()) {
        content.findViewWithTag<TextView>(IndexUi.PROGRESS_TAG)?.text = work.text
    }
    val stripVis = if (!indexPageShowsIt && (line.isNotBlank() || hasStoppable)) View.VISIBLE else View.GONE
    statusProgress.visibility = if (!indexPageShowsIt && hasStoppable && percent != null) View.VISIBLE else View.GONE
    statusStrip.visibility = stripVis
    statusDivider.visibility = stripVis
    updateActivitySheet?.invoke()
    refreshClaude()
}

internal fun RecoveryActivity.activityJobs(): List<ActivityJob> {
    val findingDetail = when {
        analyzing && checkingChanges -> "Checking for changes" + (catalogSummary?.let {
            if (it.pending > 0) " · " + WorkStatus.count(it.pending) + " folders left" else " · " + WorkStatus.count(it.count) + " files saved"
        } ?: "")
        analyzing -> catalogSummary?.let { summary ->
            WorkStatus.count(summary.count) + " files listed · " + WorkStatus.count(summary.pending) + " folders pending"
        } ?: "Checking names, sizes and dates"
        findingPaused -> "Paused finding your files"
        else -> catalogSummary?.let { summary ->
            WorkStatus.count(summary.count) + " files found" +
                (if (summary.skipped > 0) " · ${summary.skipped} skipped" else "")
        } ?: "Waiting for file access"
    }
    val findingLabel = when {
        analyzing -> "Pause"
        findingPaused -> "Resume"
        else -> null
    }
    val findingAction: (() -> Unit)? = when {
        analyzing -> { { pauseFinding() } }
        findingPaused -> { { resumeFinding() } }
        else -> null
    }
    val indexing = (laneBusy(TaskLane.INDEX) && laneState(TaskLane.INDEX).deviceSearch) || automaticIndexJob != null
    val indexPaused = !indexing && (automaticIndexPaused || indexPauseReason != null)
    val searchable = indexOverview?.indexedFiles
    val indexDetail = when {
        indexing -> {
            val raw = automaticIndexProgress.ifBlank { laneState(TaskLane.INDEX).message }
            WorkStatus.activityDetail(raw)
        }
        indexPaused -> "Paused" + (indexPauseReason?.let { " · $it" } ?: "")
        findingPaused && !catalogComplete() -> "Waiting for file discovery to resume"
        analyzing && !catalogComplete() -> "Starts automatically after the file scan"
        automaticIndexNeeded -> "Queued · starts when the app is free"
        indexOverviewError != null -> "Search details unavailable"
        searchable != null -> "${WorkStatus.count(searchable.toLong())} files with searchable text"
        else -> "No results reported yet"
    }
    val indexLabel = when {
        indexing -> "Pause"
        indexPaused && !analyzing && !findingPaused && !laneBusy(TaskLane.INDEX) -> "Resume"
        else -> null
    }
    val indexAction: (() -> Unit)? = when {
        indexing -> { { pauseDeviceIndexing() } }
        indexPaused -> { { indexPauseReason = null; indexBatch() } }
        else -> null
    }
    return listOfNotNull(
        activeTaskJob(),
        ActivityJob("Finding your files", findingDetail, findingLabel, findingAction),
        ActivityJob("Making files searchable", indexDetail, indexLabel, indexAction),
        // The strip shows one line; an idle message (an error, a notice) is readable in full here.
        statusMessage.takeIf { it.isNotBlank() && it != lastResult?.first }?.let { ActivityJob("Message", it, null, null) },
        lastResult?.let { (text, at) ->
            ActivityJob("Last result", text + " · " + android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date(at)), null, null)
        }
    )
}

/** The task the status strip is showing (e.g. Claude refining a plan), so tapping the strip shows it first. */
internal fun RecoveryActivity.activeTaskJob(): ActivityJob? {
    val lane = prioritizedActiveLane() ?: return null
    val state = laneState(lane)
    if (lane == TaskLane.INDEX && state.deviceSearch) return null // has its own row below
    val title = when {
        state.ai -> "Claude (paid)"
        lane == TaskLane.MUTATION -> "Changing files"
        else -> "Working on this phone"
    }
    val detail = state.message.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: "Working…"
    return ActivityJob(title, detail, "Stop") { stopWork() }
}

internal fun RecoveryActivity.showActivitySheet(snapshot: Boolean = false): AlertDialog {
    val sheet = UiKit.vertical(this).apply { setPadding(dp(16), dp(4), dp(16), dp(8)) }
    val paidRunning = prioritizedActiveLane()?.let { laneState(it).ai } == true
    sheet.addView(
        if (paidRunning) UiKit.label(this, "Claude is paid · the rest runs on this phone for free", UiKit.TEXT_BODY, UiKit.ACCENT, bold = true)
        else UiKit.label(this, "On device · Free", UiKit.TEXT_BODY, UiKit.SUCCESS, bold = true)
    )
    val rows = UiKit.vertical(this)
    sheet.addView(rows)
    sheet.addView(UiKit.label(this, WorkStatus.ACTIVITY_FOOTNOTE, UiKit.TEXT_META, UiKit.MUTED).apply {
        setPadding(0, dp(8), 0, 0)
    })
    var dialog: AlertDialog? = null
    var previous = emptyList<Pair<String, String?>>()
    val update: () -> Unit = {
        val jobs = activityJobs()
        val actions = jobs.map { it.title to it.actionLabel }
        if (actions != previous) {
            previous = actions
            rows.removeAllViews()
            jobs.forEach { job -> rows.addView(activityJobRow(job) { dialog?.dismiss() }) }
        } else {
            jobs.forEach { job ->
                rows.findViewWithTag<TextView>(job.title)?.let { if (it.text != job.detail) it.text = job.detail }
            }
        }
    }
    update()
    val built = UiKit.dialogBuilder(this)
        .setTitle("Activity")
        .setNeutralButton("Search details") { _, _ -> switch("Index") }
        .setView(ScrollView(this).apply { addView(sheet) })
        .setPositiveButton("Close", null)
        .create()
    dialog = built
    if (snapshot) {
        // Drawn off-screen for the "every screen" set: never shown, never live-updated.
        built.create()
        return UiKit.styleDialog(this, built, track = false)
    }
    updateActivitySheet = update
    built.setOnDismissListener { if (updateActivitySheet === update) updateActivitySheet = null }
    built.show()
    return UiKit.styleDialog(this, built)
}

internal fun RecoveryActivity.activityJobRow(job: ActivityJob, onDone: () -> Unit): LinearLayout {
    val row = UiKit.horizontal(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(UiKit.CONTROL)
        setPadding(0, dp(8), 0, dp(8))
    }
    val text = UiKit.vertical(this)
    text.addView(UiKit.label(this, job.title, UiKit.TEXT_BODY, UiKit.INK, bold = true))
    text.addView(UiKit.label(this, job.detail, UiKit.TEXT_META, UiKit.MUTED).apply { tag = job.title; maxLines = 6 })
    row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
    if (job.actionLabel != null && job.action != null) {
        row.addView(
            UiKit.button(this, job.actionLabel, primary = false, raised = true) {
                job.action.invoke()
                onDone()
            },
            LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { marginStart = dp(8) }
        )
    }
    return row
}
