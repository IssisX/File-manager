package com.issisx.filemanager

import android.widget.LinearLayout
import com.issisx.filemanager.RecoveryActivity.ReviewGroup
import com.issisx.filemanager.RecoveryActivity.TaskLane

internal fun RecoveryActivity.copiesPage() {
    val scanBtn = UiKit.button(
        this,
        if (copiesScanning) "Scanning duplicates…" else "Scan for duplicates",
        primary = duplicates == null && !copiesScanning,
        enabled = !copiesScanning && !laneBusy(TaskLane.ANALYSIS)
    ) { scanCopies() }
    content.addView(scanBtn, LinearLayout.LayoutParams(-1, dp(UiKit.CONTROL)).apply { bottomMargin = dp(8) })
    val result = duplicates
    if (copiesScanning && result == null) {
        val loadingCard = card()
        loadingCard.addView(UiKit.loadingRow(this, "Comparing files 1 MB or larger…"))
        return
    }
    if (result == null) {
        content.addView(
            UiKit.emptyCard(
                this,
                R.drawable.ic_copies_outline,
                "Find exact duplicates",
                "Compares files 1 MB or larger with identical content. Nothing is deleted automatically."
            )
        )
        return
    }
    val potential = result.groups.sumOf { it.potentialBytes }
    section(
        "Up to ${bytes(potential)} in duplicate copies",
        "${UiKit.plural(result.groups.size, "duplicate group")} found. Review each copy before deleting."
    )
    if (result.groups.isEmpty()) {
        content.addView(
            UiKit.emptyCard(
                this,
                R.drawable.ic_copies_outline,
                "No exact duplicates found",
                "No large files with matching content were found."
            )
        )
        return
    }
    result.groups.take(limit).forEach { g ->
        groupCard(
            ReviewGroup(
                name = "${bytes(g.potentialBytes)} duplicate space",
                reason = "Identical file contents. Keep at least one copy you need.",
                members = g.members,
                duplicate = true
            )
        )
    }
    if (result.groups.size > limit) row("Show more" to { limit += 80; render(false) })
}

internal fun RecoveryActivity.scanCopies() {
    if (laneBusy(TaskLane.ANALYSIS) || !allowed()) return
    page = "Copies"
    limit = 80
    duplicates = null
    copiesScanning = true
    render()
    runLaneTaskWithNext(
        TaskLane.ANALYSIS,
        "Scanning for duplicate files…",
        onFinish = { copiesScanning = false }
    ) { progress ->
        val s = files.snapshot()
        require(s.items.isNotEmpty()) { "Wait for folder scan to finish first" }
        val result = Recovery.duplicates(s) { progress(it) }
        check(granted())
        return@runLaneTaskWithNext {
            duplicates = result
            setStatus("Found ${UiKit.plural(result.groups.size, "duplicate group")}")
        }
    }
}
