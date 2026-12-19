package com.issisx.filemanager

import android.content.res.ColorStateList
import android.media.MediaScannerConnection
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import com.issisx.filemanager.RecoveryActivity.TaskLane
import java.util.Locale

/**
 * One approval for 1..N paid batches. The first batch's exact request is shown; later batches send the
 * next files the same way. They run back to back, and Stop prevents any batch not yet sent.
 */
internal fun RecoveryActivity.showClaudeBatchPicker(
    planId: String,
    model: Haiku.ClaudeModel,
    first: GoalPlanner.PreparedAiBatch,
    snap: Recovery.Snapshot
) {
    val perBatchSize = maxOf(1, first.batchItems.size)
    val remaining = 1 + kotlin.math.ceil(first.remainingAfterBatch.toDouble() / GoalPlanner.DEFAULT_AI_BATCH_SIZE).toInt()
    val perBatchUsd = first.request.costEstimate.estimatedUsd
    // The approval is a cap: later batches are sent only while spent + their worst case fits under it.
    val perBatchCapUsd = first.request.worstCaseUsd
    val options = (listOf(1, 2, 3).filter { it < remaining } + remaining).distinct()
    var chosen = 1
    // Same format as the model chips' per-batch price, so the two screens quote matching numbers.
    fun usd(v: Double) = Haiku.usdAbout(v)
    fun cap(v: Double) = claudeLimitLabel(v)
    fun batches(n: Int) = if (n == 1) "1 batch" else "$n batches"
    fun costLine(n: Int) = "${batches(n)} · up to ${UiKit.plural(minOf(n * GoalPlanner.DEFAULT_AI_BATCH_SIZE, perBatchSize + first.remainingAfterBatch), "file")} · " +
        "${usd(perBatchUsd * n)} (limit about ${cap(perBatchCapUsd * n)}) with ${model.shortName}"

    val body = UiKit.vertical(this).apply { setPadding(dp(18), dp(8), dp(18), dp(8)) }
    body.addView(UiKit.label(
        this,
        "${batches(remaining)} of up to ${GoalPlanner.DEFAULT_AI_BATCH_SIZE} files left to check. How many should Claude do now?",
        13.5f, UiKit.INK
    ))
    val group = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
    val cost = UiKit.label(this, costLine(1), 13f, UiKit.ACCENT, bold = true).apply { setPadding(0, dp(6), 0, dp(8)) }
    options.forEach { n ->
        group.addView(RadioButton(this).apply {
            id = View.generateViewId()
            text = if (n == remaining && n > 1) "All $n" else "$n"
            isChecked = n == 1
            minHeight = dp(UiKit.CONTROL)
            setTextColor(UiKit.INK)
            buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
            contentDescription = "$n Claude ${if (n == 1) "batch" else "batches"}"
            setOnCheckedChangeListener { _, on -> if (on) { chosen = n; cost.text = costLine(n) } }
        }, RadioGroup.LayoutParams(-2, -2).apply { marginEnd = dp(12) })
    }
    if (options.size > 1) body.addView(group)
    body.addView(cost)
    body.addView(UiKit.label(
        this,
        "Only paths, sizes, dates and short text excerpts are sent to Anthropic. Batches run one after another; " +
            "Stop skips any batch not yet sent, so you only pay for batches already sent. Prices are estimates; " +
            "Claude pauses before any batch that could take the total past the limit. Nothing is moved, uploaded " +
            "or deleted until you review and apply the plan.",
        12f, UiKit.MUTED
    ))
    body.addView(UiKit.label(this, claudeSpentSoFar(), 12f, UiKit.INK).apply { setPadding(0, dp(6), 0, 0) })
    body.addView(
        UiKit.expandableDetails(this, first.request.payload, labelClosed = "First request ▾", labelOpen = "First request ▴", copyLabel = "Claude request"),
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
    )
    val dialog = UiKit.dialogBuilder(this)
        .setTitle("Refine with Claude")
        .setView(ScrollView(this).apply { addView(body) })
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Run Claude") { _, _ -> runClaudeBatches(planId, model, first, snap, chosen, perBatchCapUsd * chosen) }
        .create()
    dialog.show()
    UiKit.styleDialog(this, dialog)
}

/** A spending limit rounded up, never down: "$0.013" under ten cents, "$0.25" above. */
internal fun RecoveryActivity.claudeLimitLabel(v: Double): String =
    if (v < 0.1) String.format(Locale.US, "$%.3f", kotlin.math.ceil(v * 1000) / 1000)
    else String.format(Locale.US, "$%.2f", kotlin.math.ceil(v * 100) / 100)

internal fun RecoveryActivity.runClaudeBatches(
    planId: String,
    model: Haiku.ClaudeModel,
    first: GoalPlanner.PreparedAiBatch,
    snap: Recovery.Snapshot,
    count: Int,
    capUsd: Double
) {
    if (laneBusy(TaskLane.ANALYSIS) || !allowed()) return
    val label = if (count == 1) "Refining batch ${first.batchIndex} with Claude…" else "Claude batch 1 of $count…"
    // Batches are saved as each one finishes, so a Stop or an error still shows what was paid for.
    runLaneTaskWithNext(TaskLane.ANALYSIS, label, ai = true, onFinish = { reloadGoalPlans() }) { progress ->
        val key = keys.read() ?: error("Add your Anthropic API key in Settings")
        fun stopRequested() = Thread.currentThread().isInterrupted || laneState(TaskLane.ANALYSIS).cancelled
        var batch: GoalPlanner.PreparedAiBatch? = first
        var updated: GoalPlanStore.PlanRecord? = null
        val usage = ArrayList<String>()
        var done = 0
        var spentUsd = 0.0
        var pausedWorstUsd: Double? = null
        while (batch != null && done < count) {
            if (stopRequested()) throw InterruptedException()
            if (!Haiku.fitsBudget(capUsd, spentUsd, batch.request.worstCaseUsd)) {
                pausedWorstUsd = batch.request.worstCaseUsd // not sent: it could pass the approved limit
                break
            }
            if (count > 1) progress("Claude batch ${done + 1} of $count…")
            val response = Haiku.executeGoalPlan(
                request = batch.request,
                key = key,
                transport = haikuTransportForTest ?: Haiku.HttpsTransport,
                label = "batch ${batch.batchIndex} · ${UiKit.plural(batch.request.candidates.size, "file")}"
            )
            // Saved at once: a batch that was paid for is never lost, even if Stop comes next.
            updated = GoalPlanner.applyAiBatch(batch, response, goalStore)
            usage.add(response.usage)
            // Anthropic's own token counts; if a reply has none, count the batch at its worst case, never as free.
            spentUsd += if (response.inputTokens < 0 || response.outputTokens < 0) batch.request.worstCaseUsd
            else Haiku.actualUsd(model, response.inputTokens, response.outputTokens)
            done++
            batch = if (done < count && batch.remainingAfterBatch > 0) {
                if (stopRequested()) throw InterruptedException()
                GoalPlanner.prepareNextAiBatch(
                    planId = planId,
                    storageRoot = storageRoot(),
                    snapshot = snap,
                    index = analysisIndex,
                    store = goalStore,
                    model = model
                )
            } else null
        }
        val finished = updated
        return@runLaneTaskWithNext {
            activeGoalPlanId = finished?.id ?: planId
            reloadGoalPlans()
            fun money(v: Double) = claudeLimitLabel(v)
            setStatus(
                when {
                    pausedWorstUsd != null -> "Paused before Claude batch ${done + 1}: it could cost up to about " +
                        "${money(pausedWorstUsd)}, past the limit of about ${money(capUsd)} you approved" +
                        (if (done > 0) " · ${UiKit.plural(done, "batch", "batches")} done and saved" else "") +
                        ". Tap Refine with Claude to approve it."
                    done == 1 -> "Consolidated batch ${first.batchIndex} · ${usage.first()}"
                    else -> "Consolidated ${UiKit.plural(done, "Claude batch", "Claude batches")}"
                },
                ai = true
            )
            page = "Goals"
            render()
        }
    }
}

internal fun RecoveryActivity.confirmAndApplyGoalPlan(planId: String) {
    if (!mutationReady()) return
    val plan = goalStore.getPlan(planId) ?: return
    val actionable = plan.actions.filter { it.isActionable }
    if (actionable.isEmpty()) {
        setStatus("Select at least one action to apply")
        return
    }
    val moveN = actionable.count { it.actionType == GoalPlanStore.ActionType.MOVE }
    val renN = actionable.count { it.actionType == GoalPlanStore.ActionType.RENAME }
    val driveN = actionable.count { it.actionType == GoalPlanStore.ActionType.OFFLOAD_DRIVE }
    val delItems = actionable.filter { it.actionType == GoalPlanStore.ActionType.DELETE }
    val delN = delItems.size
    val delBytes = delItems.sumOf { it.sourceBytes }

    val summary = buildString {
        append("Apply ${UiKit.plural(actionable.size, "approved action")} for:\n\"${plan.goalText}\"\n\n")
        if (moveN > 0) append("• Move ${UiKit.plural(moveN, "file")} (no existing files will be overwritten)\n")
        if (renN > 0) append("• Rename ${UiKit.plural(renN, "file")}\n")
        if (driveN > 0) append("• Queue ${UiKit.plural(driveN, "file")} for Google Drive upload (local copies are kept until backup is verified)\n")
        if (delN > 0) append("• Permanently delete ${UiKit.plural(delN, "file")} (${bytes(delBytes)}) from this device\n")
        append("\nProgress is saved after every file so you can resume safely if interrupted.")
    }
    val fileListDetails = actionable.joinToString("\n") { a ->
        "[${a.actionType.label}] ${a.sourcePath} -> ${a.targetSummary()}"
    }
    UiKit.showPlainDialog(
        context = this,
        title = if (delN > 0) "Confirm file changes & deletions" else "Confirm file changes",
        summary = summary,
        details = fileListDetails,
        positiveLabel = if (delN > 0) "Apply & delete $delN" else "Apply changes",
        onPositive = { executeGoalPlan(planId) },
        negativeLabel = "Cancel",
        dangerPositive = delN > 0
    )
}

internal fun RecoveryActivity.executeGoalPlan(planId: String) {
    if (!mutationReady()) return
    runLaneTaskWithNext(TaskLane.MUTATION, "Applying approved plan…") { progress ->
        val report = GoalPlanExecutor.executeApproved(
            storageRoot = storageRoot(),
            planId = planId,
            store = goalStore,
            catalog = files,
            storageAllowed = { granted() },
            onProgress = { done, total, msg -> progress("Step ${done + 1}/$total · $msg") }
        )
        if (report.mediaScanPaths.isNotEmpty()) {
            MediaScannerConnection.scanFile(applicationContext, report.mediaScanPaths.toTypedArray(), null, null)
        }
        return@runLaneTaskWithNext {
            invalidateBrowse()
            refreshCatalogView()
            activeGoalPlanId = planId
            reloadGoalPlans()
            showResult(report.summary)
            render(false)
            if (report.driveHandoffs.isNotEmpty()) {
                val actionIdByPath = report.driveHandoffs.associate { it.item.path to it.actionId }
                startOffload(report.driveItems, DriveTransferService.GoalHandoff(planId, actionIdByPath))
            }
        }
    }
}
