package com.issisx.filemanager

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.view.Gravity
import android.widget.CheckBox
import android.widget.LinearLayout

/**
 * Plain-language UI for on-device file content/OCR indexing and optional external-folder indexing.
 * Unifies internal-storage indexing into a single Index/Pause/Resume flow and clearly separates
 * removable SD / USB SAF folders outside internal storage.
 */
object IndexUi {
    /** Tag on the header line that the activity updates live while indexing runs. */
    const val PROGRESS_TAG = "index-progress"
    const val CHECK_NEW = "Check for new files"
    const val LAST_CHECK = "Last check"

    /** First line of an index report in plain words, e.g. "4 files read · 120 unchanged". */
    fun plainReport(report: String): String {
        val first = report.lineSequence().firstOrNull().orEmpty()
        val read = Regex("Processed (\\d+)").find(first)?.groupValues?.get(1)?.toLongOrNull()
            ?: return first
        val reused = Regex("reused (\\d+)").find(first)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        return UiKit.plural(read, "file") + " read" +
            if (reused > 0) " · " + WorkStatus.count(reused) + " unchanged" else ""
    }

    /** A stored index state in words a person understands. */
    fun plainIssue(state: String, detail: String): String = when (state) {
        "error" -> "could not be opened"
        "embedding_error" -> "text read, smart search skipped"
        "empty" -> "no text found"
        "partial" -> "only part of it could be read"
        else -> state.replace('_', ' ')
    } + if (detail.isNotBlank() && state != "empty") " ($detail)" else ""


    fun renderIndexPage(
        activity: Activity,
        parent: LinearLayout,
        overview: StorageToolkit.IndexOverview?,
        overviewLoading: Boolean,
        overviewError: String?,
        busy: Boolean,
        latestReport: String,
        showIssues: Boolean,
        safTreeUri: Uri?,
        safHits: List<Retrieval.Hit>,
        safSearchPerformed: Boolean,
        onRefreshOverview: () -> Unit,
        onIndexDeviceFiles: () -> Unit,
        onToggleIssues: () -> Unit,
        onChooseExternalFolder: () -> Unit,
        onIndexExternalFolder: (Uri, Boolean) -> Unit,
        onSearchExternalFolder: (Uri) -> Unit,
        onCompareExternalModes: (Uri) -> Unit,
        onOpenExternalHit: (Uri, Retrieval.Hit) -> Unit,
        paused: Boolean = false,
        activeProgress: String = "",
        externalReport: String = "",
        externalBusy: Boolean = false,
        discovering: Boolean = false,
        discoveryPaused: Boolean = false,
        onResumeDiscovery: () -> Unit = {},
        onPauseIndexing: () -> Unit = {}
    ) {
        val deviceColumn: LinearLayout
        val healthColumn: LinearLayout
        if (UiKit.isWideScreen(activity)) {
            val columns = UiKit.horizontal(activity).apply { gravity = Gravity.TOP }
            deviceColumn = UiKit.vertical(activity)
            healthColumn = UiKit.vertical(activity)
            columns.addView(deviceColumn, LinearLayout.LayoutParams(0, -2, 1.15f).apply {
                marginEnd = UiKit.dp(activity, 8)
            })
            columns.addView(healthColumn, LinearLayout.LayoutParams(0, -2, 1f))
            parent.addView(columns, LinearLayout.LayoutParams(-1, -2))
        } else {
            deviceColumn = parent
            healthColumn = parent
        }
        // One status card: how many files are searchable, what is happening now, one control,
        // and the files that could not be read. Engine numbers live under Details.
        val issueCount = overview?.issues?.size ?: 0
        val hero = UiKit.card(activity)
        val head = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        val headText = UiKit.vertical(activity)
        headText.addView(UiKit.label(activity, "Files with searchable text", UiKit.TEXT_META, UiKit.MUTED, bold = true))
        headText.addView(
            UiKit.label(
                activity,
                when {
                    overview == null && overviewError != null -> "Not available"
                    overview == null -> "Checking…"
                    overview.indexedFiles == 0 -> "0 files"
                    else -> UiKit.plural(overview.indexedFiles, "file")
                },
                22f,
                UiKit.INK,
                bold = true
            ).apply { setPadding(0, UiKit.dp(activity, 2), 0, 0) }
        )
        head.addView(headText, LinearLayout.LayoutParams(0, -2, 1f))
        when {
            busy && !externalBusy -> head.addView(UiKit.badge(activity, "Reading", UiKit.ACCENT, UiKit.ACCENT_BG))
            paused -> head.addView(UiKit.badge(activity, "Paused", UiKit.INK, UiKit.RAISED))
            discovering || discoveryPaused -> head.addView(UiKit.badge(activity, "Waiting", UiKit.INK, UiKit.RAISED))
            overview != null -> head.addView(UiKit.badge(activity, "On device", UiKit.SUCCESS, UiKit.SUCCESS_BG))
        }
        hero.addView(head)

        val stateLine = when {
            busy && !externalBusy -> WorkStatus.localProgress(activeProgress).text
            discoveryPaused -> "File discovery is paused. Resume it to check for changes."
            paused -> "Text search is paused. Saved results are still available."
            discovering -> "Waiting for the file scan. Text search starts automatically."
            overview == null && overviewError != null -> overviewError
            overview == null -> "Checking what has been read…"
            overview.indexedFiles == 0 -> "No searchable text yet. You can still search by name."
            else -> "New and changed files are checked automatically."
        }
        hero.addView(
            UiKit.label(
                activity,
                stateLine,
                13f,
                when {
                    overview == null && overviewError != null -> UiKit.DANGER
                    busy -> UiKit.ACCENT
                    else -> UiKit.INK
                }
            ).apply {
                setPadding(0, UiKit.dp(activity, 8), 0, 0)
                if (busy && !externalBusy) tag = PROGRESS_TAG
            }
        )
        if (overview == null && overviewError == null && !overviewLoading) onRefreshOverview()
        hero.addView(
            UiKit.label(activity, "Documents and images are read on this phone for free. Claude is separate.", 12f, UiKit.MUTED).apply {
                setPadding(0, UiKit.dp(activity, 6), 0, UiKit.dp(activity, 10))
            }
        )

        val controls = UiKit.FlowRow(activity, horizontalGapDp = 8, verticalGapDp = 0)
        val primaryButton = when {
            externalBusy -> null
            busy -> UiKit.button(activity, "Pause indexing", primary = false, raised = true, enabled = true, action = onPauseIndexing)
            discoveryPaused -> UiKit.button(activity, "Resume file scan", primary = true, action = onResumeDiscovery)
            discovering -> null
            paused -> UiKit.button(activity, "Resume indexing", primary = true, enabled = true, action = onIndexDeviceFiles)
            overview == null && overviewError != null -> UiKit.button(activity, "Retry", primary = false, action = onRefreshOverview)
            else -> UiKit.button(activity, CHECK_NEW, primary = false, raised = true, enabled = true, action = onIndexDeviceFiles)
        }
        if (primaryButton != null) controls.addView(primaryButton, LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL)))
        if (issueCount > 0) {
            controls.addView(
                UiKit.button(
                    activity,
                    if (showIssues) "Hide issues" else "Review issues (" + (if (issueCount >= 80) "80+" else issueCount.toString()) + ")",
                    primary = false,
                    action = onToggleIssues
                ),
                LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL)).apply { marginStart = UiKit.dp(activity, 8) }
            )
        }
        hero.addView(controls)
        if (showIssues && overview != null && overview.issues.isNotEmpty()) {
            hero.addView(
                UiKit.label(
                    activity,
                    overview.issues.joinToString("\n") { issue ->
                        issue.path + " · " + plainIssue(issue.state, issue.detail)
                    },
                    11.5f,
                    UiKit.MUTED
                ).apply {
                    setPadding(0, UiKit.dp(activity, 10), 0, 0)
                    setTextIsSelectable(true)
                }
            )
        }
        if (latestReport.isNotBlank()) {
            hero.addView(
                UiKit.label(activity, LAST_CHECK + ": " + plainReport(latestReport), 12f, UiKit.MUTED).apply {
                    setPadding(0, UiKit.dp(activity, 10), 0, 0)
                }
            )
        }
        if (overview != null) {
            val tech = buildString {
                append("Engine: ").append(overview.modelStatus).append('\n')
                append("Files with an entry: ").append(overview.totalEntries).append('\n')
                append("Text pieces: ").append(overview.chunks).append(" (").append(overview.embeddedChunks).append(" with smart search)\n")
                append("Breakdown: ").append(overview.stateSummary)
                if (latestReport.isNotBlank()) append("\n\n").append(latestReport)
            }
            hero.addView(
                UiKit.expandableDetails(
                    activity,
                    tech,
                    labelClosed = "Details ▾",
                    labelOpen = "Details ▴",
                    copyLabel = "Search index details"
                ),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiKit.dp(activity, 4) }
            )
        }
        deviceColumn.addView(hero, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 10) })

        // Separate external SD / USB SAF folder indexing — clearly states why it is separate from internal storage
        val extCard = UiKit.card(activity)
        extCard.addView(UiKit.label(activity, "SD card or USB folder", 14.5f, UiKit.INK, bold = true))
        extCard.addView(
            UiKit.label(
                activity,
                if (safTreeUri == null) "Optional · Choose a folder outside internal storage."
                else "Attached: ${StorageToolkit.safFolderLabel(safTreeUri)} · ${safTreeUri.lastPathSegment.orEmpty()}",
                12f,
                UiKit.MUTED
            ).apply { setPadding(0, UiKit.dp(activity, 4), 0, UiKit.dp(activity, 10)) }
        )
        val extRow1 = UiKit.horizontal(activity)
        extRow1.addView(
            UiKit.button(activity, if (safTreeUri == null) "Choose folder…" else "Change folder…", primary = false, enabled = !busy, action = onChooseExternalFolder),
            LinearLayout.LayoutParams(0, UiKit.dp(activity, UiKit.CONTROL), 1f)
        )
        if (safTreeUri != null) {
            extRow1.addView(
                UiKit.button(activity, "Index folder", primary = true, enabled = !busy) { onIndexExternalFolder(safTreeUri, false) },
                LinearLayout.LayoutParams(0, UiKit.dp(activity, UiKit.CONTROL), 1f).apply { marginStart = UiKit.dp(activity, 8) }
            )
        }
        extCard.addView(extRow1)
        if (safTreeUri != null && externalReport.isNotBlank()) {
            val report = if (externalReport.startsWith("Processed ")) plainReport(externalReport) else externalReport
            extCard.addView(UiKit.label(activity, "External folder · $report", UiKit.TEXT_META, UiKit.MUTED))
        }

        if (safTreeUri != null) {
            val extRow2 = UiKit.horizontal(activity).apply { setPadding(0, UiKit.dp(activity, 8), 0, 0) }
            extRow2.addView(
                UiKit.button(activity, "Full rescan", primary = false, enabled = !busy) { onIndexExternalFolder(safTreeUri, true) },
                LinearLayout.LayoutParams(0, UiKit.dp(activity, UiKit.CONTROL), 1f)
            )
            extRow2.addView(
                UiKit.button(activity, "Compare modes", primary = false, enabled = !busy) { onCompareExternalModes(safTreeUri) },
                LinearLayout.LayoutParams(0, UiKit.dp(activity, UiKit.CONTROL), 1f).apply { marginStart = UiKit.dp(activity, 8) }
            )
            extCard.addView(extRow2)
            extCard.addView(
                UiKit.button(activity, "Search attached folder…", primary = true, enabled = !busy) { onSearchExternalFolder(safTreeUri) },
                LinearLayout.LayoutParams(-1, UiKit.dp(activity, UiKit.CONTROL)).apply { topMargin = UiKit.dp(activity, 8) }
            )
            if (safSearchPerformed) {
                extCard.addView(
                    UiKit.label(
                        activity,
                        if (safHits.isEmpty()) "No matches in indexed external folder."
                        else "${UiKit.plural(safHits.size, "match", "matches")} · tap a result to open",
                        12f,
                        UiKit.MUTED
                    ).apply { setPadding(0, UiKit.dp(activity, 10), 0, UiKit.dp(activity, 4)) }
                )
                safHits.forEachIndexed { idx, hit ->
                    val result = UiKit.vertical(activity).apply {
                        setPadding(UiKit.dp(activity, 8), UiKit.dp(activity, 10), UiKit.dp(activity, 8), UiKit.dp(activity, 10))
                        minimumHeight = UiKit.dp(activity, UiKit.CONTROL)
                        background = UiKit.rippleRound(activity, UiKit.SURFACE, 8)
                    }
                    result.addView(UiKit.label(activity, hit.path, 14f, UiKit.INK, bold = true))
                    result.addView(UiKit.label(activity, "${hit.part} · ${hit.text.take(360)}", 12f, UiKit.MUTED))
                    result.setOnClickListener { onOpenExternalHit(safTreeUri, hit) }
                    extCard.addView(result)
                    if (idx < safHits.lastIndex) {
                        extCard.addView(UiKit.divider(activity), LinearLayout.LayoutParams(-1, UiKit.dp(activity, 1)))
                    }
                }
            }
        }
        healthColumn.addView(extCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 10) })
    }

    fun showExternalSearchDialog(
        activity: Activity,
        initialQuery: String,
        onSearch: (term: String, semantic: Boolean) -> Unit
    ) {
        val body = UiKit.vertical(activity).apply {
            setPadding(UiKit.dp(activity, 16), UiKit.dp(activity, 10), UiKit.dp(activity, 16), UiKit.dp(activity, 6))
            setBackgroundColor(UiKit.SURFACE)
        }
        val input = UiKit.styledInput(activity, "Search attached folder", initialQuery)
        val hybrid = CheckBox(activity).apply {
            text = "Include meaning-based matches"
            isChecked = true
            setTextColor(UiKit.INK)
            minHeight = UiKit.dp(activity, UiKit.CONTROL)
            buttonTintList = android.content.res.ColorStateList.valueOf(UiKit.ACCENT)
        }
        body.addView(input)
        body.addView(hybrid, LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiKit.dp(activity, 6) })
        val dlg = UiKit.dialogBuilder(activity)
            .setTitle("Search attached folder")
            .setView(body)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Search") { _, _ ->
                val term = input.text.toString().trim()
                if (term.isNotEmpty()) onSearch(term, hybrid.isChecked)
            }
            .create()
        dlg.show()
        UiKit.styleDialog(activity, dlg)
    }

    fun showCompareModesDialog(
        activity: Activity,
        initialQuery: String,
        onRun: (queryText: String, expectedPath: String) -> Unit
    ) {
        val box = UiKit.vertical(activity).apply {
            setPadding(UiKit.dp(activity, 16), UiKit.dp(activity, 10), UiKit.dp(activity, 16), UiKit.dp(activity, 6))
            setBackgroundColor(UiKit.SURFACE)
        }
        val qIn = UiKit.styledInput(activity, "Search query (e.g. tax invoice)", initialQuery)
        val pIn = UiKit.styledInput(activity, "Expected relative file path")
        box.addView(
            UiKit.label(
                activity,
                "Compare keyword, meaning-based, and combined search speed on the attached folder.",
                12.5f,
                UiKit.MUTED
            ).apply { setPadding(0, 0, 0, UiKit.dp(activity, 8)) }
        )
        box.addView(qIn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 8) })
        box.addView(pIn)
        val dlg = UiKit.dialogBuilder(activity)
            .setTitle("Compare search modes")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Compare") { _, _ ->
                val q = qIn.text.toString().trim()
                val p = pIn.text.toString().trim()
                if (q.isNotEmpty() && p.isNotEmpty()) onRun(q, p)
            }
            .create()
        dlg.show()
        UiKit.styleDialog(activity, dlg)
    }

    fun openExternalDocument(activity: Activity, tree: Uri, hit: Retrieval.Hit, onError: (String) -> Unit) {
        try {
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, hit.id)
            val mime = activity.contentResolver.getType(uri) ?: "*/*"
            activity.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (e: Exception) {
            onError("Could not open document: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}
