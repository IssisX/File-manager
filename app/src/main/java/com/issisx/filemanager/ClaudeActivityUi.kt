package com.issisx.filemanager

import android.app.AlertDialog
import android.provider.Settings

/** Claude is "on" while a paid task runs (from approval to its end) or a request is still out. */
internal fun RecoveryActivity.claudeState(): ClaudeUi.State {
    val liveCalls = ClaudeMeter.liveNow()
    val aiLane = lanes.entries.firstOrNull { it.value.busy && it.value.ai }
    val laneMsg = aiLane?.value?.message?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    val call = liveCalls.firstOrNull()
    // "Claude batch 2 of 3…" says more than the request alone; "Waiting for Claude · Haiku…" says less.
    val laneStep = laneMsg.removeSuffix("…").takeIf { it.isNotBlank() && !it.startsWith("Waiting for Claude") }
    val what = when {
        call != null -> listOf(call.feature.label, call.model.shortName, call.label).filter { it.isNotBlank() }.joinToString(" · ")
        else -> laneStep ?: "Getting ready"
    }
    val step = when {
        call != null -> (laneStep?.let { "$it · " } ?: "") + "Waiting for Claude's answer"
        else -> "Getting files ready on this phone · nothing sent yet"
    }
    return ClaudeUi.State(
        working = aiLane != null || call != null,
        what = what,
        step = step,
        keySaved = isKeysInitializedForUi() && keys.configured(),
        // After Stop the request already sent still runs to its end (Anthropic bills it if it completes).
        finishingStopped = call != null && (aiLane == null || aiLane.value.cancelled),
        startedAtMillis = call?.startedAtMillis ?: aiLane?.let { claudeTaskStartedAt }
    )
}

/** Shown where a cost is approved, so each approval is seen against what Claude already cost. */
internal fun RecoveryActivity.claudeSpentSoFar(): String {
    val t = ClaudeMeter.totals()
    return "Spent on Claude so far: ${ClaudeMeter.money(t.todayUsd)} today · ${ClaudeMeter.money(t.monthUsd)} this month."
}

internal fun RecoveryActivity.refreshClaude() {
    if (!isClaudePillInitializedForUi()) return
    val st = claudeState()
    if (st.working && claudeTaskStartedAt == null) claudeTaskStartedAt = System.currentTimeMillis()
    if (!st.working) claudeTaskStartedAt = null
    claudePill.bind(st.working)
    updateClaudeSheet?.let {
        it()
        resultHandler.removeCallbacks(claudeTicker)
        if (st.working) resultHandler.postDelayed(claudeTicker, 1000L)
    }
}

/**
 * Stops the Claude task itself, whichever task the strip is showing (a Drive check or a file move can
 * outrank it there), and leaves every other task running. No further paid batch is sent after this.
 */
internal fun RecoveryActivity.stopClaude() {
    val lane = lanes.entries.firstOrNull { it.value.busy && it.value.ai }?.key ?: return
    cancelLane(lane)
    refreshWork()
}

internal fun RecoveryActivity.showClaudeSheet(snapshot: Boolean = false): AlertDialog {
    var dialog: AlertDialog? = null
    val (view, update) = ClaudeUi.content(
        activity = this,
        state = ::claudeState,
        onStop = { stopClaude() },
        onOpenSettings = { dialog?.dismiss(); preferences() }
    )
    val built = ClaudeUi.dialog(this, view, snapshot)
    dialog = built
    if (!snapshot) {
        updateClaudeSheet = update
        built.setOnDismissListener {
            if (updateClaudeSheet === update) updateClaudeSheet = null
            resultHandler.removeCallbacks(claudeTicker)
        }
        refreshClaude()
    }
    return built
}

/** Claude features are optional and paid: explain that instead of dropping people into Settings. */
internal fun RecoveryActivity.explainClaudeSetup() {
    val d = UiKit.dialogBuilder(this)
        .setTitle("Claude is optional")
        .setMessage(
            "Claude can suggest how to group files by reading their names, sizes and short excerpts. " +
                "It's a paid service billed to your own Anthropic API key, and you approve the exact request " +
                "and cost before anything is sent.\n\nFree option: Goals builds an on-device plan at no cost."
        )
        .setPositiveButton("Add API key") { _, _ -> preferences() }
        .setNeutralButton("Use free Goals") { _, _ -> switch("Goals") }
        .setNegativeButton("Not now", null)
        .create()
    d.show()
    UiKit.styleDialog(this, d)
}
