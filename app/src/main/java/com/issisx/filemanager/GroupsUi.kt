package com.issisx.filemanager

import android.content.Context.INPUT_METHOD_SERVICE
import android.provider.Settings
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import com.issisx.filemanager.RecoveryActivity.Companion.duplicateOffloadTargets
import com.issisx.filemanager.RecoveryActivity.GroupsLive
import com.issisx.filemanager.RecoveryActivity.GroupsOutcome
import com.issisx.filemanager.RecoveryActivity.ListEntry
import com.issisx.filemanager.RecoveryActivity.Match
import com.issisx.filemanager.RecoveryActivity.ReviewGroup
import com.issisx.filemanager.RecoveryActivity.TaskLane
import java.io.File
import java.util.Locale

internal fun RecoveryActivity.groupsPage() {
    val g = openedGroup
    if (g != null) {
        val bar = UiKit.horizontal(this).apply { gravity = Gravity.CENTER_VERTICAL }
        bar.addView(viewModeButton(), LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 0.72f))
        if (g.duplicate && g.members.size > 1) {
            val targets = duplicateOffloadTargets(g.members, selected.keys)
            val uploadLabel = if (g.members.any { selected.containsKey(it.path) }) "Upload selected (${targets.size})" else "Upload extras (${targets.size})"
            bar.addView(
                UiKit.button(this, "Select extras (keep 1)", primary = true) {
                    g.members.forEach { selected.remove(it.path) }
                    val extras = g.members.drop(1)
                    extras.forEach { selected[it.path] = it }
                    setStatus("Selected ${extras.size} duplicate ${if (extras.size == 1) "copy" else "copies"} · keeping ${g.members.first().file.name}")
                    render(false)
                }.apply { setPadding(dp(6), 0, dp(6), 0); textSize = 12f },
                LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 1.35f).apply { marginStart = dp(6) }
            )
            bar.addView(
                UiKit.button(this, uploadLabel, primary = false) {
                    startOffload(duplicateOffloadTargets(g.members, selected.keys))
                }.apply { setPadding(dp(6), 0, dp(6), 0); textSize = 12f },
                LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 1.25f).apply { marginStart = dp(6) }
            )
        } else {
            bar.addView(
                UiKit.button(this, "Select ▾", primary = false) { selectListed() }.apply { setPadding(dp(6), 0, dp(6), 0); textSize = 12.5f },
                LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 0.95f).apply { marginStart = dp(6) }
            )
            bar.addView(
                UiKit.button(this, "Upload to Drive", primary = false) { startOffload(g.members) }.apply { setPadding(dp(6), 0, dp(6), 0); textSize = 12.5f },
                LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 1.25f).apply { marginStart = dp(6) }
            )
        }
        content.addView(bar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        if (g.cleanup) {
            val review = cleanupReviews[g.name]
            val examined = review?.reviewed?.size ?: 0
            section("Claude review (paid): $examined of ${g.members.size} files")
            row(
                "Review next batch" to { analyzeGroup(g) },
                "Claude's groups" to {
                    val groups = review?.groups.orEmpty().sortedByDescending { it.members.sumOf { f -> f.bytes } }
                    if (groups.isEmpty()) setStatus("No Claude groups yet. Tap Review next batch.")
                    else {
                        val d = UiKit.dialogBuilder(this)
                            .setTitle("Claude's suggested groups")
                            .setItems(groups.map { "${it.name} · ${bytes(it.members.sumOf { f -> f.bytes })}" }.toTypedArray()) { _, i ->
                                groupParent = g
                                openedGroup = groups[i]
                                render()
                            }
                            .create()
                        d.show()
                        UiKit.styleDialog(this, d)
                    }
                }
            )
        }
        section("${UiKit.plural(g.members.size, "file")} · ${bytes(g.members.sumOf { it.bytes })}", g.reason)
        listEntries = g.members.map { ListEntry.Entry(Match(it)) }
        return
    }
    groupsLive = null
    val configured = keys.configured()
    val busy = laneBusy(TaskLane.ANALYSIS)
    val model = keys.selectedModel()
    content.addView(
        UiKit.badge(this, if (configured) "Paid · key saved" else "Paid · Not set up"),
        LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(8) }
    )
    if (configured) {
        // The model is picked here, with a typical price, before anything is prepared or sent.
        val chips = UiKit.FlowRow(this, horizontalGapDp = 4, verticalGapDp = 4)
        Haiku.ClaudeModel.entries.forEach { m ->
            chips.addView(
                UiKit.chip(this, "${m.shortName} ${groupsTypicalCost(m)}", selected = m == model) {
                    if (!laneBusy(TaskLane.ANALYSIS)) {
                        keys.saveModel(m)
                        render(false)
                    }
                }.apply {
                    textSize = 12f
                    setPadding(dp(8), 0, dp(8), 0)
                    contentDescription = "Use ${m.shortName}"
                    UiKit.applyEnabledState(this, !busy)
                },
                LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL))
            )
        }
        content.addView(chips, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        content.addView(
            UiKit.label(
                this,
                "Uses the words you type in search, or your 80 largest files. You see an estimated cost and approve it before anything is sent.",
                12f,
                UiKit.MUTED
            ),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        )
    }
    val actions = UiKit.FlowRow(this)
    actions.addView(
        UiKit.button(
            this,
            if (busy) "Organizing\u2026" else if (configured) "Organize with ${model.shortName}" else "Organize with Claude",
            primary = configured && !busy,
            enabled = !busy,
            raised = !configured
        ) { group() },
        LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL))
    )
    actions.addView(
        UiKit.button(this, "Free Goals plan", primary = !configured, raised = configured) { switch("Goals") },
        LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { marginStart = dp(8) }
    )
    content.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    if (busy) {
        content.addView(groupsLiveCard(), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    } else {
        groupsOutcome?.let { o ->
            val c = UiKit.card(this, if (o.failed) UiKit.DANGER else UiKit.LINE, if (o.failed) UiKit.DANGER_BG else UiKit.SURFACE)
            c.addView(UiKit.label(this, when { !o.failed -> "Stopped"; o.sent -> "Claude didn't finish"; else -> "Nothing sent to Claude" }, 14f, if (o.failed) UiKit.DANGER else UiKit.INK, bold = true))
            c.addView(UiKit.label(this, o.text, 12.5f, UiKit.INK).apply { setPadding(0, dp(4), 0, 0) })
            content.addView(c, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }
    }
    if (aiGroups.isEmpty()) {
        if (!busy && groupsOutcome == null) {
            content.addView(
                UiKit.emptyCard(
                    this,
                    R.drawable.ic_ai_outline,
                    "Organize scattered files",
                    if (configured) "Claude sorts the files into groups you can review, select or upload. Nothing is moved or deleted."
                    else "Claude can sort your largest files into groups to review. It's paid: add an Anthropic key in Settings, " +
                        "and you approve each cost first. Free Goals plan works on this phone at no cost."
                )
            )
        }
        return
    }
    section("Suggested groups", groupDetail)
    aiGroups.forEach { groupCard(it) }
}

internal fun RecoveryActivity.groupCard(g: ReviewGroup) {
    val c = UiKit.clickableCard(this).apply {
        setOnClickListener {
            if (openedGroup?.cleanup == true) groupParent = openedGroup
            openedGroup = g
            limit = 80
            render()
        }
    }
    val head = UiKit.horizontal(this).apply { gravity = Gravity.CENTER_VERTICAL }
    head.addView(UiKit.label(this, g.name, 15.5f, UiKit.INK, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
    if (g.ai) head.addView(UiKit.badge(this, "Claude"))
    c.addView(head)
    c.addView(UiKit.label(this, "${UiKit.plural(g.members.size, "file")} · ${bytes(g.members.sumOf { it.bytes })}", 13f, UiKit.ACCENT, bold = true).apply {
        setPadding(0, dp(4), 0, dp(4))
    })
    c.addView(UiKit.label(this, g.reason, 12.5f, UiKit.MUTED))
    content.addView(c, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
}

/** Typical price of one organize run (80 files with short excerpts), shown on the model chips. */
internal fun RecoveryActivity.groupsTypicalCost(model: Haiku.ClaudeModel): String =
    Haiku.estimateCost(model, 80 * 420 + 2_600, 80 * 30 + 250).formattedUsd()

internal fun RecoveryActivity.groupsLiveCard(): LinearLayout {
    val c = UiKit.card(this, UiKit.ACCENT, UiKit.SURFACE)
    val head = UiKit.horizontal(this).apply { gravity = Gravity.CENTER_VERTICAL }
    val text = UiKit.vertical(this)
    val title = UiKit.label(this, "", 14f, UiKit.INK, bold = true)
    val detail = UiKit.label(this, "", 12.5f, UiKit.MUTED)
    text.addView(title)
    text.addView(detail)
    head.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
    head.addView(
        UiKit.button(this, "Stop", primary = false, raised = true) { cancelLane(TaskLane.ANALYSIS) },
        LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { marginStart = dp(8) }
    )
    c.addView(head)
    val bar = UiKit.progressBar(this, indeterminate = true)
    c.addView(bar, LinearLayout.LayoutParams(-1, dp(6)).apply { topMargin = dp(8) })
    groupsLive = GroupsLive(title, detail, bar)
    updateGroupsLive()
    resultHandler.removeCallbacks(groupsTicker)
    resultHandler.postDelayed(groupsTicker, 1_000L)
    return c
}

/** Live step, count and elapsed time for the Claude card; called on each progress message and once a second. */
internal fun RecoveryActivity.updateGroupsLive() {
    val live = groupsLive ?: return
    if (page != "Groups" || openedGroup != null || !laneBusy(TaskLane.ANALYSIS)) return
    val message = laneState(TaskLane.ANALYSIS).message.ifBlank { "Working\u2026" }.removeSuffix("\u2026")
    if (live.title.text.toString() != message) live.title.text = message
    val seconds = if (groupsStartedAt > 0L) ((android.os.SystemClock.elapsedRealtime() - groupsStartedAt) / 1000L).coerceAtLeast(0L) else 0L
    val elapsed = if (seconds >= 60) "${seconds / 60} min ${seconds % 60} s" else "$seconds s"
    val detail = "$elapsed \u00b7 Stop anytime before you approve; nothing is sent until then"
    val sending = message.startsWith("Waiting for Claude")
    val shown = if (sending) "$elapsed \u00b7 usually under a minute" else detail
    if (live.detail.text.toString() != shown) live.detail.text = shown
    val count = Regex("""(\d+) of (\d+)""").find(message)
    if (count != null) {
        val done = count.groupValues[1].toInt()
        val total = count.groupValues[2].toInt().coerceAtLeast(1)
        live.bar.isIndeterminate = false
        live.bar.progress = (done * 100 / total).coerceIn(0, 100)
    } else if (!live.bar.isIndeterminate) {
        live.bar.isIndeterminate = true
    }
}

internal fun RecoveryActivity.groupsFailed(e: Throwable, sent: Boolean) {
    val reason = when (e) {
        is OutOfMemoryError -> "The phone ran low on memory. Try fewer files."
        is java.net.UnknownHostException, is java.net.ConnectException -> "No internet connection."
        is java.net.SocketTimeoutException -> "Claude took too long to answer."
        else -> e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    }
    groupsOutcome = GroupsOutcome(
        failed = true,
        text = reason + if (sent) "" else " Nothing was sent to Anthropic.",
        sent = sent
    )
}

internal fun RecoveryActivity.group(folderScope: Boolean = false) {
    if (laneBusy(TaskLane.ANALYSIS)) {
        setStatus("Claude is already working. Stop it first to start over.")
        return
    }
    if (!allowed()) return
    if (!keys.configured()) {
        explainClaudeSetup()
        return
    }
    val fromGroups = page == "Groups"
    val term = if (page == "Search") searchTerm else if (fromGroups) query.text.toString().trim() else ""
    val explicit = selected.values.toList()
    val targetFolder = folder
    val searchResults = if (term == searchTerm) orderedHits().map { it.item } else emptyList()
    val model = keys.selectedModel()
    // Words typed on the Groups page are searched here, in the task, instead of leaving for the Search page.
    val describe = explicit.isEmpty() && !folderScope && term.isNotEmpty() && term != searchTerm
    if (describe) (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(query.windowToken, 0)
    groupsOutcome = null
    groupsStartedAt = android.os.SystemClock.elapsedRealtime()
    runLaneTask(TaskLane.ANALYSIS, if (describe) "Finding files that match\u2026" else "Finding files to send\u2026") { progress ->
        try {
            val scoped = if (explicit.isEmpty() && folderScope) {
                files.search("*", Recovery.SearchScope(targetFolder, true), Recovery.SortOrder.SIZE_DESC, 80)
            } else null
            val candidates = when {
                explicit.isNotEmpty() -> explicit
                scoped != null -> scoped.items
                describe -> describedFiles(term)
                term.isNotEmpty() -> searchResults
                else -> files.largest(80)
            }
            val available = when {
                scoped != null -> scoped.matched
                explicit.isEmpty() && term.isBlank() -> files.summary().count
                else -> candidates.size.toLong()
            }
            // The file list can hold Android's media-index values (whole-second times), which never
            // match the file itself; read the real size and time instead of dropping those files.
            val items = candidates.asSequence()
                .distinctBy { it.path }
                .filter { it.file.isFile }
                .map(GoalPlanner::withLiveMeta)
                .take(80)
                .toList()
            require(items.isNotEmpty()) {
                if (describe) "No files match \u201c$term\u201d. Try other words, or clear the box to use your largest files."
                else "No files to organize yet. Select files or search first."
            }
            // Saved text from the search index first (fast); read only small text-like files live.
            // Photos are never read here: on-device text recognition can take up to 45 s per photo.
            val cached = try { analysisIndex.cachedExcerpts(storageRoot(), items) } catch (e: InterruptedException) { throw e } catch (_: Exception) { emptyMap() }
            val modelCandidates = items.mapIndexed { i, item ->
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                progress("Reading file ${i + 1} of ${items.size}\u2026")
                val excerpt = cached[item.path] ?: if (quickExcerpt(item)) {
                    try { analysisIndex.localExcerpt(item.file) } catch (e: InterruptedException) { throw e } catch (_: Exception) { "" }
                } else ""
                Haiku.Candidate(item.path, excerpt, item.bytes, item.modified)
            }
            val goal = if (term.isBlank() || folderScope || explicit.isNotEmpty()) "Group related files to recover storage" else term
            val plan = Haiku.prepare(goal, modelCandidates, model)
            ui { approve(plan, items, available.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) }
        } catch (e: InterruptedException) {
            ui { groupsOutcome = GroupsOutcome(false, "You stopped it before anything was sent. Nothing was charged.") }
            throw e
        } catch (e: Throwable) {
            ui { groupsFailed(e, sent = false) }
            throw e
        }
    }
}

/** Files for a typed description: saved text matches first, then names containing every word, largest first. */
internal fun RecoveryActivity.describedFiles(term: String): List<Recovery.Item> {
    val base = storageRoot().canonicalFile
    val byText = try {
        analysisIndex.sharedSearch(base, term, 80).first.map { hit ->
            val f = File(base, hit.path)
            Recovery.Item(f, hit.path, f.length(), f.lastModified())
        }
    } catch (e: InterruptedException) { throw e } catch (_: Exception) { emptyList() }
    // Short words like "CV" or "Q1" still count; with no usable words, the typed text itself is the name match.
    val words = GoalPlanner.subjectTokens(term).filter { it.length >= 2 }.distinct()
        .ifEmpty { listOf(term.lowercase(Locale.ROOT)) }
    val byName = run {
        val longest = words.maxBy { it.length }
        files.search(longest, Recovery.SearchScope(), Recovery.SortOrder.SIZE_DESC, 2_000).items
            .filter { item -> val p = item.path.lowercase(Locale.ROOT); words.all { p.contains(it) } }
            .ifEmpty { files.search(longest, Recovery.SearchScope(), Recovery.SortOrder.SIZE_DESC, 80).items }
    }
    return (byText + byName).distinctBy { it.path }.take(80)
}

/** Cheap to read now: plain text, Word and PDF files under 20 MB. */
internal fun RecoveryActivity.quickExcerpt(item: Recovery.Item): Boolean {
    if (item.bytes > 20L * 1024 * 1024) return false
    val ext = item.file.extension.lowercase(Locale.ROOT)
    return ext in Index.TEXT_EXTENSIONS || ext == "docx" || ext == "pdf"
}

internal fun RecoveryActivity.approve(plan: Haiku.Plan, items: List<Recovery.Item>, available: Int, onGroups: ((List<ReviewGroup>) -> Unit)? = null) {
    val est = Haiku.estimateCost(plan.model, plan.payload.length, (items.size * 30 + 250).coerceIn(300, 3500))
    val summary = "${items.size} of $available files (${bytes(items.sumOf { it.bytes })})\n" +
        "${est.summaryLine()}\n\n" +
        "File paths, sizes, and short text excerpts will be sent to Anthropic to suggest groups. No files will be moved or deleted.\n\n" +
        claudeSpentSoFar()
    UiKit.showPlainDialog(
        context = this,
        title = "Organize with ${plan.model.shortName}",
        summary = summary,
        details = plan.payload,
        positiveLabel = "Run Claude",
        onPositive = {
            groupsOutcome = null
            groupsStartedAt = android.os.SystemClock.elapsedRealtime()
            runLaneTask(TaskLane.ANALYSIS, "Waiting for Claude \u00b7 ${plan.model.shortName}\u2026", ai = true) { _ ->
                var sent = false
                try {
                    // The request describes these exact file versions; a file replaced or edited since then
                    // needs a fresh request and estimate, never the old analysis.
                    val changedBefore = items.count { !Recovery.unchanged(it) }
                    check(granted() && changedBefore == 0) {
                        "${UiKit.plural(changedBefore, "file")} changed after the request was prepared. Tap Organize again for a fresh request and estimate."
                    }
                    val key = keys.read() ?: error("Add your Anthropic API key in Settings")
                    sent = true
                    val response = Haiku.execute(plan, key, haikuTransportForTest ?: Haiku.HttpsTransport)
                    check(granted())
                    // A file that changed while Claude answered is left out: the answer was about the old version.
                    val stillSame = items.map(Recovery::unchanged)
                    val changedDuring = stillSame.count { !it }
                    val groups = response.groups
                        .map { g -> ReviewGroup(g.title, g.reason, g.refs.filter { stillSame[it - 1] }.map { items[it - 1] }, ai = true) }
                        .filter { it.members.isNotEmpty() }
                        .sortedByDescending { g -> g.members.sumOf { it.bytes } }
                    val leftOut = if (changedDuring > 0) " · ${UiKit.plural(changedDuring, "changed file")} left out" else ""
                    ui {
                        setStatus("Organized into ${groups.size} suggested groups · ${response.usage}", ai = true)
                        if (onGroups != null) onGroups(groups) else {
                            aiGroups = groups
                            openedGroup = null
                            groupDetail = "${items.size} files reviewed · ${response.usage}$leftOut"
                            // A charged run that kept nothing still says what happened, instead of the first-use card.
                            if (groups.isEmpty()) groupsOutcome = GroupsOutcome(
                                failed = true,
                                text = if (changedDuring > 0) "Claude answered (${response.usage}), but every file it grouped changed while it worked, so nothing was kept. Tap Organize again."
                                else "Claude answered (${response.usage}) but suggested no groups. Try other words or Sonnet.",
                                sent = true
                            )
                            page = "Groups"
                            limit = 80
                            render()
                        }
                    }
                } catch (e: InterruptedException) {
                    ui {
                        groupsOutcome = GroupsOutcome(
                            false,
                            if (sent) "You stopped it while Claude was answering. Anthropic may still charge for that request."
                            else "You stopped it before anything was sent. Nothing was charged."
                        )
                    }
                    throw e
                } catch (e: Throwable) {
                    ui { groupsFailed(e, sent && e !is ClaudeMeter.NotSentException) }
                    throw e
                }
            }
        },
        negativeLabel = "Cancel",
        onNegative = {
            if (onGroups == null && page == "Groups") {
                groupsOutcome = GroupsOutcome(false, "You cancelled before anything was sent. Nothing was charged.")
                render(false)
            }
        }
    )
}
