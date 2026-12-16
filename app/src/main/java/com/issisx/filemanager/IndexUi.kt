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
        val hero = UiKit.card(activity)
        val head = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        val headText = UiKit.vertical(activity)
        headText.addView(UiKit.label(activity, "On-device search", 15.5f, UiKit.INK, bold = true))
        val modeLabel = when {
            busy -> if (activeProgress.isBlank()) "${WorkStatus.SEARCHABLE}…" else WorkStatus.searchableOr(activeProgress).headline
            paused -> "Paused. Stays paused until you tap Resume indexing."
            overview == null && overviewError != null -> "Could not read search index"
            overview == null -> "Checking on-device search…"
            overview.indexedFiles == 0 -> "No searchable files indexed yet"
            overview.neuralReady -> "Smart meaning + text search available"
            else -> "Text & image OCR search available"
        }
        headText.addView(
            UiKit.label(
                activity,
                modeLabel,
                12f,
                when {
                    overview == null && overviewError != null -> UiKit.DANGER
                    busy || overview?.neuralReady == true -> UiKit.ACCENT
                    else -> UiKit.MUTED
                }
            ).apply { if (busy) tag = PROGRESS_TAG }
        )
        head.addView(headText, LinearLayout.LayoutParams(0, -2, 1f))
        if (paused && !busy) {
            head.addView(UiKit.badge(activity, "Paused", UiKit.INK, UiKit.RAISED))
        } else if (busy) {
            head.addView(UiKit.badge(activity, "Running", UiKit.ACCENT, UiKit.ACCENT_BG))
        }
        hero.addView(head)

        when {
            overview != null && overview.indexedFiles == 0 -> {
                // The status line above already says nothing is indexed; avoid repeating "0 files".
            }
            overview != null -> {
                hero.addView(
                    UiKit.label(
                        activity,
                        "${UiKit.plural(overview.indexedFiles, "searchable file")} indexed on this device",
                        13.5f,
                        UiKit.INK,
                        bold = true
                    ).apply { setPadding(0, UiKit.dp(activity, 10), 0, UiKit.dp(activity, 4)) }
                )
            }
            overviewError != null -> {
                hero.addView(
                    UiKit.label(activity, overviewError, 12.5f, UiKit.DANGER).apply {
                        setPadding(0, UiKit.dp(activity, 10), 0, UiKit.dp(activity, 6))
                    }
                )
                hero.addView(
                    UiKit.button(activity, "Retry", primary = false, action = onRefreshOverview),
                    LinearLayout.LayoutParams(-2, UiKit.dp(activity, 48))
                )
            }
            else -> {
                hero.addView(UiKit.loadingRow(activity, "Loading index stats…"))
                if (!overviewLoading) onRefreshOverview()
            }
        }
        hero.addView(
            UiKit.label(
                activity,
                "Runs by itself on this phone, free, with no AI account needed. Search and Goals use it to look inside documents, text, code and images.",
                12.5f,
                UiKit.MUTED
            ).apply { setPadding(0, UiKit.dp(activity, 4), 0, UiKit.dp(activity, 10)) }
        )

        // Single unified primary control for internal-storage indexing
        val primaryButton = if (busy) {
            UiKit.button(activity, "Pause indexing", primary = false, raised = true, enabled = true, action = onPauseIndexing)
        } else {
            val label = if (paused) "Resume indexing" else "Index device files"
            UiKit.button(activity, label, primary = true, enabled = true, action = onIndexDeviceFiles)
        }
        hero.addView(primaryButton, LinearLayout.LayoutParams(-2, UiKit.dp(activity, 48)))

        if (overview != null) {
            val tech = buildString {
                append("Engine: ").append(overview.modelStatus).append('\n')
                append("Indexed files: ").append(overview.indexedFiles).append(" of ").append(overview.totalEntries).append('\n')
                append("Text chunks: ").append(overview.chunks).append(" (").append(overview.embeddedChunks).append(" embedded)\n")
                append("Breakdown: ").append(overview.stateSummary)
            }
            hero.addView(
                UiKit.expandableDetails(
                    activity,
                    tech,
                    labelClosed = "Engine details ▾",
                    labelOpen = "Engine details ▴",
                    copyLabel = "Search index details"
                ),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiKit.dp(activity, 6) }
            )
        }
        deviceColumn.addView(hero, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 10) })

        if (latestReport.isNotBlank()) {
            val repCard = UiKit.card(activity)
            repCard.addView(UiKit.label(activity, "Latest index run", 13.5f, UiKit.ACCENT, bold = true))
            val firstLine = latestReport.lineSequence().firstOrNull().orEmpty()
            repCard.addView(UiKit.label(activity, firstLine, 12.5f, UiKit.INK).apply {
                setPadding(0, UiKit.dp(activity, 4), 0, 0)
            })
            if (latestReport.contains('\n')) {
                repCard.addView(
                    UiKit.expandableDetails(
                        activity,
                        latestReport,
                        labelClosed = "Run details ▾",
                        labelOpen = "Run details ▴",
                        copyLabel = "Index report"
                    ),
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiKit.dp(activity, 6) }
                )
            }
            deviceColumn.addView(repCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 10) })
        }

        // Issues & refresh card
        val issueCount = overview?.issues?.size ?: 0
        val covCard = UiKit.card(activity)
        covCard.addView(UiKit.label(activity, "Index health", 14.5f, UiKit.INK, bold = true))
        covCard.addView(
            UiKit.label(
                activity,
                when {
                    overview == null && overviewError != null -> "Index status unavailable."
                    overview == null -> "Checking indexed files…"
                    overview.totalEntries == 0 -> "No files processed yet."
                    issueCount == 0 -> "No extraction issues recorded for processed files."
                    else -> "Showing ${UiKit.plural(issueCount, "recorded issue")}. Some files could not be fully read."
                },
                12.5f,
                UiKit.MUTED
            ).apply { setPadding(0, UiKit.dp(activity, 4), 0, UiKit.dp(activity, 10)) }
        )
        val covBtns = UiKit.horizontal(activity)
        covBtns.addView(
            UiKit.button(
                activity,
                if (showIssues) "Hide issues" else if (issueCount >= 80) "View issues (80+)" else "View issues ($issueCount)",
                primary = false,
                enabled = overview != null,
                action = onToggleIssues
            ),
            LinearLayout.LayoutParams(0, UiKit.dp(activity, 48), 1f)
        )
        covBtns.addView(
            UiKit.button(
                activity,
                if (overviewLoading) "Refreshing…" else "Refresh",
                primary = false,
                enabled = !overviewLoading,
                action = onRefreshOverview
            ),
            LinearLayout.LayoutParams(0, UiKit.dp(activity, 48), 1f).apply { marginStart = UiKit.dp(activity, 8) }
        )
        covCard.addView(covBtns)
        if (showIssues && overview != null) {
            val issueText = if (overview.issues.isEmpty()) "No extraction issues recorded."
            else overview.issues.joinToString("\n") {
                it.path + " · " + it.state + (if (it.detail.isNotBlank()) " (${it.detail})" else "")
            }
            covCard.addView(
                UiKit.label(activity, issueText, 11.5f, UiKit.MUTED).apply {
                    setPadding(0, UiKit.dp(activity, 10), 0, 0)
                    setTextIsSelectable(true)
                }
            )
        }
        healthColumn.addView(covCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 10) })

        // Separate external SD / USB SAF folder indexing — clearly states why it is separate from internal storage
        val extCard = UiKit.card(activity)
        extCard.addView(UiKit.label(activity, "SD card or USB folder", 14.5f, UiKit.INK, bold = true))
        extCard.addView(
            UiKit.label(
                activity,
                if (safTreeUri == null) "Choose a folder on an SD card, USB drive, or another Android storage provider."
                else "Attached: ${StorageToolkit.safFolderLabel(safTreeUri)} · ${safTreeUri.lastPathSegment.orEmpty()}",
                12f,
                UiKit.MUTED
            ).apply { setPadding(0, UiKit.dp(activity, 4), 0, UiKit.dp(activity, 10)) }
        )
        val extRow1 = UiKit.horizontal(activity)
        extRow1.addView(
            UiKit.button(activity, if (safTreeUri == null) "Choose folder…" else "Change folder…", primary = false, enabled = !busy, action = onChooseExternalFolder),
            LinearLayout.LayoutParams(0, UiKit.dp(activity, 48), 1f)
        )
        if (safTreeUri != null) {
            extRow1.addView(
                UiKit.button(activity, "Index folder", primary = true, enabled = !busy) { onIndexExternalFolder(safTreeUri, false) },
                LinearLayout.LayoutParams(0, UiKit.dp(activity, 48), 1f).apply { marginStart = UiKit.dp(activity, 8) }
            )
        }
        extCard.addView(extRow1)

        if (safTreeUri != null) {
            val extRow2 = UiKit.horizontal(activity).apply { setPadding(0, UiKit.dp(activity, 8), 0, 0) }
            extRow2.addView(
                UiKit.button(activity, "Full rescan", primary = false, enabled = !busy) { onIndexExternalFolder(safTreeUri, true) },
                LinearLayout.LayoutParams(0, UiKit.dp(activity, 48), 1f)
            )
            extRow2.addView(
                UiKit.button(activity, "Compare modes", primary = false, enabled = !busy) { onCompareExternalModes(safTreeUri) },
                LinearLayout.LayoutParams(0, UiKit.dp(activity, 48), 1f).apply { marginStart = UiKit.dp(activity, 8) }
            )
            extCard.addView(extRow2)
            extCard.addView(
                UiKit.button(activity, "Search attached folder…", primary = true, enabled = !busy) { onSearchExternalFolder(safTreeUri) },
                LinearLayout.LayoutParams(-1, UiKit.dp(activity, 48)).apply { topMargin = UiKit.dp(activity, 8) }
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
                        minimumHeight = UiKit.dp(activity, 48)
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
            minHeight = UiKit.dp(activity, 48)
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
