package com.issisx.filemanager

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import android.os.StatFs
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.issisx.filemanager.RecoveryActivity.Companion.LARGEST_HOME_COUNT
import com.issisx.filemanager.RecoveryActivity.Companion.RESCAN_LABEL
import com.issisx.filemanager.RecoveryActivity.FolderRowHolder
import com.issisx.filemanager.RecoveryActivity.HomeLive
import com.issisx.filemanager.RecoveryActivity.HomeSpace
import com.issisx.filemanager.RecoveryActivity.ScanMode
import com.issisx.filemanager.RecoveryActivity.TaskLane

internal fun RecoveryActivity.home() {
    val hero = card()
    val space = storageSpace()?.let { (free, total) ->
        val usage = UiKit.horizontal(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val main = UiKit.vertical(this)
        main.addView(UiKit.label(this, "Internal storage", 12f, UiKit.MUTED))
        val freeLabel = UiKit.label(this, "", 22f, UiKit.INK, bold = true)
        main.addView(freeLabel)
        usage.addView(main, LinearLayout.LayoutParams(0, -2, 1f))
        val totals = UiKit.vertical(this).apply { gravity = Gravity.END }
        val percentLabel = UiKit.label(this, "", 14f, UiKit.ACCENT, bold = true)
        totals.addView(percentLabel)
        val usedLabel = UiKit.label(this, "", 11.5f, UiKit.MUTED)
        totals.addView(usedLabel)
        usage.addView(totals)
        hero.addView(usage)
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressBackgroundTintList = ColorStateList.valueOf(UiKit.LINE)
            contentDescription = "Internal storage usage"
        }
        hero.addView(bar, LinearLayout.LayoutParams(-1, dp(5)).apply { topMargin = dp(5) })
        HomeSpace(freeLabel, percentLabel, usedLabel, bar).also { bindHomeSpace(it, free, total) }
    }
    if (space == null) {
        hero.addView(UiKit.label(this, "Internal storage", 12f, UiKit.MUTED))
        hero.addView(UiKit.label(this, "Storage totals unavailable", 14f, UiKit.MUTED))
    }

    if (!granted()) {
        row("Allow file access" to { allowed() }, primary = true)
        return
    }

    val wide = UiKit.isWideScreen(this)
    val leftCol: LinearLayout
    val rightCol: LinearLayout
    if (wide) {
        val split = UiKit.horizontal(this).apply { gravity = Gravity.TOP }
        leftCol = UiKit.vertical(this)
        rightCol = UiKit.vertical(this)
        split.addView(leftCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(12) })
        split.addView(rightCol, LinearLayout.LayoutParams(0, -2, 1f))
        content.addView(split, LinearLayout.LayoutParams(-1, -2))
    } else {
        leftCol = content
        rightCol = content
    }

    section("Free up space", target = leftCol)
    val recovery = UiKit.vertical(this).apply {
        background = UiKit.round(this@home, UiKit.SURFACE, 6, UiKit.LINE)
        setPadding(dp(6), 0, dp(6), 0)
    }
    leftCol.addView(recovery, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    val largestValue = recoveryRow(
        recovery,
        R.drawable.ic_file_outline,
        "Largest files",
        "Ranked by size",
        // Always the biggest 160, so the number stays put however many rows "Show more" loaded.
        homeLargestValue(),
        keepValue = true
    ) { switch("Largest") }
    recoveryRow(
        recovery,
        R.drawable.ic_copies_outline,
        "Exact duplicates",
        "Compare identical files",
        duplicates?.let { "${bytes(it.groups.sumOf { g -> g.potentialBytes })} possible" } ?: ""
    ) {
        if (!laneBusy(TaskLane.ANALYSIS)) scanCopies() else setStatus("Wait for the current analysis task to finish first")
    }
    recoveryRow(
        recovery,
        R.drawable.ic_cleanup_outline,
        "Cleanup suggestions",
        "Review before removing anything",
        if (cleanupGroups.isEmpty()) "" else bytes(cleanupGroups.sumOf { g -> g.members.sumOf { it.bytes } }),
        last = true
    ) { analyzeCleanup() }

    // Free on-device tools first; the one paid tool says so before it is opened.
    section("Organize and search", target = leftCol)
    val tools = UiKit.vertical(this).apply {
        background = UiKit.round(this@home, UiKit.SURFACE, 6, UiKit.LINE)
        setPadding(dp(6), 0, dp(6), 0)
    }
    leftCol.addView(tools, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    recoveryRow(
        tools,
        R.drawable.ic_folder_outline,
        "Goal planner",
        "Plan moves and cleanup for free",
        if (savedGoalPlanCount == 0) "" else "$savedGoalPlanCount saved"
    ) {
        switch("Goals")
    }
    val searchValue = recoveryRow(
        tools,
        R.drawable.ic_file_outline,
        "Search inside files",
        if (automaticIndexPaused) "Resume to read new files" else "Automatic · On device · Free",
        searchToolValue(),
        keepValue = true
    ) { switch("Index") }
    recoveryRow(
        tools,
        R.drawable.ic_ai_outline,
        "Claude groups",
        "Paid · you approve each cost",
        if (keys.configured()) "Ready" else "Not set up",
        last = true
    ) { switch("Groups") }

    val folderDesc = section("Largest folders", homeFolderDescription(), target = rightCol)
    val foldersCard = UiKit.vertical(this).apply {
        background = UiKit.round(this@home, UiKit.SURFACE, 6, UiKit.LINE)
        setPadding(dp(6), 0, dp(6), 0)
    }
    rightCol.addView(foldersCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

    // Sizes refresh by themselves; a quiet Rescan stays for after big copies from a computer.
    val rescanRow = UiKit.horizontal(this).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
    val foundLabel = UiKit.label(this, "", UiKit.TEXT_META, UiKit.MUTED)
    rescanRow.addView(foundLabel, LinearLayout.LayoutParams(0, -2, 1f))
    val rescan = UiKit.button(this, RESCAN_LABEL, primary = false) { scan(ScanMode.FULL) }
    rescanRow.addView(rescan, LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)))
    rightCol.addView(rescanRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    val live = HomeLive(wide, automaticIndexPaused, space, folderDesc, foldersCard, foundLabel, rescan, largestValue, searchValue)
    syncHome(live)
    homeLive = live
}

/** Free and total bytes of shared storage, or null when Android won't say. */
internal fun RecoveryActivity.storageSpace(): Pair<Long, Long>? = try {
    val fs = StatFs(storageRoot().absolutePath)
    fs.availableBytes to fs.totalBytes
} catch (_: Exception) {
    null
}

internal fun RecoveryActivity.bindHomeSpace(views: HomeSpace, free: Long, total: Long) {
    val used = (total - free).coerceAtLeast(0L)
    val fraction = if (total > 0L) (used.toDouble() / total).coerceIn(0.0, 1.0) else 0.0
    val meterColor = if (fraction >= 0.90) UiKit.DANGER else UiKit.ACCENT
    setTextIfChanged(views.free, "${bytes(free)} free")
    setTextIfChanged(views.percent, "${(fraction * 100).toInt()}% used")
    views.percent.setTextColor(meterColor)
    setTextIfChanged(views.usedTotal, "${bytes(used)} / ${bytes(total)}")
    views.bar.progress = (fraction * 1000).toInt()
    if (views.bar.progressTintList?.defaultColor != meterColor) views.bar.progressTintList = ColorStateList.valueOf(meterColor)
}

/** Scan updates arrive every second or two; unchanged text shouldn't ask for a new layout each time. */
internal fun RecoveryActivity.setTextIfChanged(label: TextView, text: String) {
    if (label.text.toString() != text) label.text = text
}

internal fun RecoveryActivity.homeLargestValue(): String =
    if (largestItems.isEmpty()) "" else bytes(largestItems.take(LARGEST_HOME_COUNT).sumOf { it.bytes })

internal fun RecoveryActivity.homeFolderDescription(): String {
    val s = catalogSummary
    return when {
        s != null -> "${UiKit.plural(s.count, "file")} · ${bytes(s.bytes)} total"
        analyzing -> "${WorkStatus.FINDING}…"
        else -> "Ready to scan"
    }
}

internal fun RecoveryActivity.bindHomeFolderRows(rows: List<FolderRowHolder>) {
    val topFolders = homeFolders.take(rows.size)
    val largest = topFolders.firstOrNull()?.bytes ?: 0L
    topFolders.forEachIndexed { idx, total ->
        val ratio = if (largest > 0L) (total.bytes.toDouble() / largest).coerceIn(0.0, 1.0) else null
        bindFolderRowHolder(rows[idx], total.path, isHome = true, sizeFraction = ratio, showDivider = idx < topFolders.lastIndex)
    }
}

/**
 * New scan numbers on Storage. While the scan runs they arrive every second or two, and rebuilding the
 * whole page each time made it stutter: change the numbers and rows in place, and rebuild only when
 * the page would be laid out differently (rows added or removed, the scan starting or ending).
 */
internal fun RecoveryActivity.refreshHome() {
    val live = homeLive
    if (live == null || page != "Home" || openedGroup != null || !granted() ||
        live.wide != UiKit.isWideScreen(this) || live.indexPaused != automaticIndexPaused) {
        render(false)
        return
    }
    syncHome(live)
}

/** Brings Storage's scan- and search-driven parts up to date, adding or removing only folder rows. */
internal fun RecoveryActivity.syncHome(live: HomeLive) {
    // Copies from a computer or deletes change free space too; Rescan and file actions land here.
    live.space?.let { views -> storageSpace()?.let { (free, total) -> bindHomeSpace(views, free, total) } }
    live.folderDescription?.let { setTextIfChanged(it, homeFolderDescription()) }
    val kind = when {
        homeFolders.isNotEmpty() -> 0
        analyzing -> 1
        else -> 2
    }
    if (kind != live.placeholderKind) {
        live.placeholder?.let { live.foldersCard.removeView(it) }
        live.placeholder = when (kind) {
            1 -> UiKit.loadingRow(this, "Calculating folder sizes…")
            2 -> UiKit.label(this, "No folders found yet.", 13f, UiKit.MUTED).apply {
                setPadding(dp(4), dp(14), dp(4), dp(14))
            }
            else -> null
        }?.also { live.foldersCard.addView(it, 0) }
        live.placeholderKind = kind
    }
    val rows = homeFolders.size.coerceAtMost(5)
    while (live.folderRows.size > rows) live.foldersCard.removeView(live.folderRows.removeAt(live.folderRows.lastIndex).outer)
    while (live.folderRows.size < rows) {
        val holder = createFolderRowHolder()
        live.folderRows.add(holder)
        live.foldersCard.addView(holder.outer, LinearLayout.LayoutParams(-1, -2))
    }
    bindHomeFolderRows(live.folderRows)
    val s = catalogSummary
    showValue(live.foundLabel, if (s != null && !analyzing) "${UiKit.plural(s.count, "file")} found" else "")
    setTextIfChanged(live.rescan, if (analyzing) "${WorkStatus.FINDING}…" else RESCAN_LABEL)
    UiKit.applyEnabledState(live.rescan, !analyzing)
    live.largestValue?.let { showValue(it, homeLargestValue()) }
    live.searchValue?.let { showValue(it, searchToolValue()) }
}

/** A value that hides when empty instead of leaving a gap or stale text. */
internal fun RecoveryActivity.showValue(label: TextView, value: String) {
    setTextIfChanged(label, value)
    label.visibility = if (value.isBlank()) View.GONE else View.VISIBLE
}

/** Live, plain status for the Search inside files row on Storage. */
internal fun RecoveryActivity.searchToolValue(): String {
    val lane = laneState(TaskLane.INDEX)
    // Live progress is in the status strip; this row is not redrawn per file, so no stale percent here.
    if ((lane.busy && lane.deviceSearch) || automaticIndexJob != null) return "Running"
    if (automaticIndexPaused || indexPauseReason != null) return "Paused"
    if (findingPaused || analyzing || automaticIndexNeeded) return "Waiting"
    val searchable = indexOverview?.indexedFiles ?: return ""
    return if (searchable == 0) "None yet" else "${WorkStatus.count(searchable.toLong())} files"
}

internal fun RecoveryActivity.recoveryRow(
    parent: LinearLayout,
    icon: Int,
    name: String,
    description: String,
    value: String,
    last: Boolean = false,
    keepValue: Boolean = false,
    action: () -> Unit
): TextView? {
    val r = UiKit.horizontal(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(UiKit.CONTROL)
        setPadding(dp(4), dp(3), dp(4), dp(3))
        background = RippleDrawable(ColorStateList.valueOf(0x16ffffff), null, UiKit.round(this@recoveryRow, Color.WHITE, 10))
    }
    r.addView(UiKit.icon(this, icon, UiKit.ACCENT), LinearLayout.LayoutParams(dp(19), dp(19)).apply { marginEnd = dp(9) })
    val details = UiKit.vertical(this)
    details.addView(UiKit.label(this, name, 14.5f, UiKit.INK, bold = true))
    details.addView(UiKit.label(this, description, 12f, UiKit.MUTED).apply { maxLines = 2 })
    r.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
    // keepValue: the value can arrive later, so the label stays (hidden while empty) for refreshHome to fill.
    val valueLabel = if (value.isNotBlank() || keepValue) {
        UiKit.label(this, value, 11.5f, UiKit.ACCENT, bold = true).apply {
            maxLines = 2
            gravity = Gravity.END
            if (value.isBlank()) visibility = View.GONE
        }.also { r.addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8); marginEnd = dp(6) }) }
    } else null
    r.addView(UiKit.label(this, "›", 20f, UiKit.MUTED))
    parent.addView(r, LinearLayout.LayoutParams(-1, -2))
    if (!last) {
        parent.addView(UiKit.divider(this), LinearLayout.LayoutParams(-1, dp(1)).apply { marginStart = dp(33) })
    }
    r.setOnClickListener { action() }
    return valueLabel
}
