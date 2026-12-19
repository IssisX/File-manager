package com.issisx.filemanager

import android.widget.LinearLayout
import com.issisx.filemanager.RecoveryActivity.CleanupReview
import com.issisx.filemanager.RecoveryActivity.ReviewGroup
import com.issisx.filemanager.RecoveryActivity.TaskLane

internal fun RecoveryActivity.reviewKey(item: Recovery.Item) = Triple(item.path, item.bytes, item.modified)

internal fun RecoveryActivity.analyzeCleanup() {
    if (laneBusy(TaskLane.ANALYSIS) || !allowed()) return
    page = "Cleanup"
    openedGroup = null
    limit = 80
    cleanupAnalyzing = true
    render()
    runLaneTaskWithNext(
        TaskLane.ANALYSIS,
        "Reviewing storage opportunities…",
        onFinish = { cleanupAnalyzing = false }
    ) { _ ->
        val snapshot = files.snapshot()
        val ranked = Cleanup.rank(snapshot.items)
        return@runLaneTaskWithNext {
            cleanupGroups = ranked
            val groupsByName = ranked.associateBy { it.title }
            cleanupReviews.entries.removeAll { (name, review) ->
                val current = groupsByName[name]?.members?.mapTo(HashSet(), ::reviewKey)
                current == null || !current.containsAll(review.reviewed)
            }
            cleanupCoverage = "${UiKit.plural(snapshot.items.size, "file")} checked"
            setStatus("")
        }
    }
}

internal fun RecoveryActivity.cleanupPage() {
    val analysisBusy = laneBusy(TaskLane.ANALYSIS)
    val bar = UiKit.horizontal(this)
    bar.addView(
        UiKit.button(this, if (cleanupAnalyzing) "Reviewing…" else "Refresh", primary = false, enabled = !cleanupAnalyzing && !analysisBusy) { analyzeCleanup() },
        LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 1f)
    )
    bar.addView(
        UiKit.button(this, "Find duplicates", primary = false, enabled = !analysisBusy) { scanCopies() },
        LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 1f).apply { marginStart = dp(8) }
    )
    content.addView(bar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    section("Suggested files to review", cleanupCoverage)
    content.addView(
        UiKit.label(
            this,
            "Grouped by size to help you spot files worth backing up to Google Drive or clearing. Nothing is deleted automatically.",
            12.5f,
            UiKit.MUTED
        ).apply { setPadding(dp(2), 0, dp(2), dp(8)) }
    )
    if (duplicates != null) {
        content.addView(
            UiKit.label(
                this,
                "${bytes(duplicates!!.groups.sumOf { it.potentialBytes })} in exact duplicates (counted separately)",
                13f,
                UiKit.ACCENT,
                bold = true
            ).apply { setPadding(dp(2), 0, 0, dp(8)) }
        )
    }
    if (cleanupGroups.isEmpty()) {
        if (cleanupAnalyzing) {
            val loadingCard = card()
            loadingCard.addView(UiKit.loadingRow(this, "Reviewing storage opportunities…"))
        } else {
            content.addView(
                UiKit.emptyCard(
                    this,
                    R.drawable.ic_cleanup_outline,
                    "No cleanup suggestions yet",
                    "Tap Refresh to check your scanned files."
                )
            )
        }
    }
    cleanupGroups.take(limit).forEach { g -> groupCard(ReviewGroup(g.title, g.reason, g.members, cleanup = true)) }
    if (cleanupGroups.size > limit) row("Show more" to { limit += 80; render(false) })
}

internal fun RecoveryActivity.analyzeGroup(g: ReviewGroup) {
    if (laneBusy(TaskLane.ANALYSIS) || !granted()) return
    if (!keys.configured()) {
        explainClaudeSetup()
        return
    }
    val previous = cleanupReviews[g.name]
    runLaneTask(TaskLane.ANALYSIS, "Preparing files for Claude…") { progress ->
        val items = g.members.asSequence()
            .filter { reviewKey(it) !in previous?.reviewed.orEmpty() }
            .filter(Recovery::unchanged)
            .take(80)
            .toList()
        require(items.isNotEmpty()) { "All current files in this group have been reviewed" }
        val candidates = items.mapIndexed { i, item ->
            progress("Preparing file ${i + 1} of ${items.size}…")
            val excerpt = try { analysisIndex.localExcerpt(item.file) } catch (e: InterruptedException) { throw e } catch (_: Exception) { "" }
            check(Recovery.unchanged(item)) { "A file changed; refresh and try again" }
            Haiku.Candidate(item.path, excerpt, item.bytes, item.modified)
        }
        val plan = Haiku.prepare(
            "Analyze cleanup group ${g.name}. Identify related projects, likely archival candidates and files needing review. Distinguish evidence from uncertainty. Never assume backup, non-use or safe deletion.",
            candidates,
            keys.selectedModel()
        )
        ui {
            approve(plan, items, g.members.size) { groups ->
                val prior = cleanupReviews[g.name]
                cleanupReviews[g.name] = CleanupReview(prior?.reviewed.orEmpty() + items.map(::reviewKey), prior?.groups.orEmpty() + groups)
                page = "Cleanup"
                openedGroup = g
                groupParent = null
                limit = 80
                render(false)
            }
        }
    }
}
