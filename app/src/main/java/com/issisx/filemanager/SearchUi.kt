package com.issisx.filemanager

import android.view.Gravity
import android.widget.LinearLayout
import com.issisx.filemanager.RecoveryActivity.ListEntry

internal fun RecoveryActivity.scopeLabel(scope: Recovery.SearchScope) =
    (if (scope.folder.isEmpty()) "Internal storage" else "/${scope.folder}") +
        if (scope.recursive) " · include subfolders" else " · this folder only"

internal fun RecoveryActivity.chooseScope() {
    val paths = listOf("", folder, searchScope.folder).distinct()
    val options = paths.map { if (it.isEmpty()) "Internal storage" else "/$it" } + "Choose folder…"
    val d = UiKit.dialogBuilder(this)
        .setTitle("Search location")
        .setItems(options.toTypedArray()) { _, i ->
            if (i == paths.size) pickScope(searchScope.folder) else setScope(paths[i])
        }
        .create()
    d.show()
    UiKit.styleDialog(this, d)
}

internal fun RecoveryActivity.pickScope(path: String, dialogTitle: String = "Search location", onPicked: (String) -> Unit = { setScope(it) }) {
    browseWorker.submit {
        try {
            val dirs = Recovery.list(storageRoot(), path).folders.sorted()
            ui {
                if (!granted()) return@ui
                val allowCreate = dialogTitle == "Move to"
                val headerActions = mutableListOf("Use this folder")
                if (allowCreate) headerActions.add("+ New folder here…")
                if (path.isNotEmpty()) headerActions.add("Up one level")
                val options = headerActions + dirs.map { it.substringAfterLast('/') }
                val d = UiKit.dialogBuilder(this)
                    .setTitle("$dialogTitle\n${if (path.isEmpty()) "Internal storage" else "/$path"}")
                    .setItems(options.toTypedArray()) { _, i ->
                        when {
                            i == 0 -> onPicked(path)
                            allowCreate && i == 1 -> promptCreateFolder(path) { created -> pickScope(created, dialogTitle, onPicked) }
                            path.isNotEmpty() && i == (if (allowCreate) 2 else 1) -> pickScope(path.substringBeforeLast('/', ""), dialogTitle, onPicked)
                            else -> pickScope(dirs[i - headerActions.size], dialogTitle, onPicked)
                        }
                    }
                    .create()
                d.show()
                UiKit.styleDialog(this, d)
            }
        } catch (e: Exception) {
            update("Folder unavailable: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}

internal fun RecoveryActivity.setScope(path: String) {
    searchScope = Recovery.SearchScope(path, searchScope.recursive)
    if (query.text.isNotBlank()) find() else render()
}

internal fun RecoveryActivity.orderedHits() = localHits

// Inline choices avoid modal dialogs and keep tools/check_sort_ui.py selectors intact.
internal fun RecoveryActivity.selectSort(next: Recovery.SortOrder) {
    sortMenuOpen = false
    if (next == searchSort) {
        render(false)
        return
    }
    searchSort = next
    if (searchTerm.isNotEmpty()) {
        searchDetail = "Sorting results…"
        setStatus(searchDetail)
        startCatalogSearch(forceLive = false, prioritize = false, resetScroll = true)
    } else {
        render(false)
    }
}

internal fun RecoveryActivity.searchPage() {
    val scopeBar = UiKit.horizontal(this)
    val locationChip = UiKit.chip(this, "Location: ${if (searchScope.folder.isEmpty()) "Storage" else searchScope.folder.substringAfterLast('/')}", selected = false) { chooseScope() }
    scopeBar.addView(locationChip, LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 1f).apply { marginEnd = dp(8) })
    scopeBar.addView(
        UiKit.chip(this, if (searchScope.recursive) "Subfolders: on" else "Subfolders: off", selected = searchScope.recursive) {
            searchScope = searchScope.copy(recursive = !searchScope.recursive)
            if (query.text.isNotBlank()) find() else render()
        },
        LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL))
    )
    content.addView(scopeBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

    val toolbar = UiKit.horizontal(this).apply { gravity = Gravity.CENTER_VERTICAL }
    toolbar.addView(
        UiKit.chip(this, listSortChipText(searchSort), selected = true) {
            sortMenuOpen = !sortMenuOpen
            render(false)
        }.apply {
            contentDescription = "Sort, currently ${listSortField(searchSort)}"
        },
        LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { marginEnd = dp(8) }
    )
    toolbar.addView(viewModeButton(), LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { marginEnd = dp(8) })
    toolbar.addView(
        UiKit.chip(this, "Select", selected = false) { selectListed() },
        LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { marginEnd = dp(8) }
    )
    toolbar.addView(
        UiKit.chip(this, "More", selected = false) {
            val d = UiKit.dialogBuilder(this)
                .setTitle("Search actions")
                .setItems(arrayOf("Organize with Claude (paid)…", "Refresh location", "Back to folders")) { _, i ->
                    when (i) {
                        0 -> group()
                        1 -> find(forceLive = true)
                        else -> switch("Files")
                    }
                }
                .create()
            d.show()
            UiKit.styleDialog(this, d)
        },
        LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL))
    )
    content.addView(toolbar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    if (sortMenuOpen) {
        content.addView(sortFieldPanel(listOf("Best match", "Name", "Size", "Date", "Type", "Folder"), searchSort) { field ->
            val next = pickListSort(searchSort, field)
            sortMenuOpen = false
            selectSort(next)
        })
    }

    val summaryLine = buildString {
        if (searchTerm.isNotEmpty() && localHits.isNotEmpty()) {
            append(UiKit.plural(localHits.size, "match", "matches")).append(" · ")
        }
        append(searchSort.label).append(" · ").append(scopeLabel(resultScope))
    }
    content.addView(UiKit.label(this, summaryLine, 11.5f, UiKit.MUTED).apply {
        setPadding(dp(2), 0, 0, dp(4))
    })

    if (searchTerm.isEmpty()) {
        content.addView(
            UiKit.emptyCard(
                this,
                R.drawable.ic_file_outline,
                "Search by name or file text",
                "Try wildcards like *.zip or report-??.pdf, or plain words to also search inside indexed files."
            )
        )
        return
    }
    if (localHits.isEmpty()) {
        if (searching || contentSearching) {
            content.addView(UiKit.loadingRow(this, "Searching files…"))
        } else {
            content.addView(
                UiKit.emptyCard(
                    this,
                    R.drawable.ic_file_outline,
                    "No matches found",
                    "Try another search term or refresh this folder."
                )
            )
        }
    }
    listEntries = localHits.map { ListEntry.Entry(it) }
}
