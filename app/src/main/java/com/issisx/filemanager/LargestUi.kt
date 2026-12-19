package com.issisx.filemanager

import android.app.AlertDialog
import android.content.Context.MODE_PRIVATE
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import com.issisx.filemanager.RecoveryActivity.ListEntry
import com.issisx.filemanager.RecoveryActivity.Match
import java.util.Locale

internal fun RecoveryActivity.setLargestSort(order: Recovery.SortOrder) {
    largestSort = order
    getSharedPreferences("file_presentation", MODE_PRIVATE).edit().putString("largest_sort", order.name).apply()
}

internal fun RecoveryActivity.requestMoreLargestFiles() {
    if (loadingMoreCatalog || !granted()) return
    loadingMoreCatalog = true
    revealAfterMore = largestItems.mapTo(HashSet()) { it.path }
    limit = largestItems.size + 160
    refreshCatalogView()
}

/**
 * Rows loaded by "Show more" land below the ones on screen, so tapping it looked like nothing
 * happened. Returns the row to put at the top (the last old one, so the new rows fill the
 * screen), or -1 when the new rows aren't below the old ones.
 */
internal fun RecoveryActivity.newLargestRowsTop(before: Set<String>, loaded: List<Recovery.Item>): Int {
    if (page != "Largest" || before.isEmpty()) return -1
    val shown = largestSort.sorted(loaded.filter { largestCategory.matches(it) }) { it }
    val firstNew = shown.indexOfFirst { it.path !in before }
    // Only when the new rows all come after the old ones (largest first); in a name or date
    // order they are spread through the list, and jumping would lose your place.
    if (firstNew <= 0 || shown.drop(firstNew).any { it.path in before }) return -1
    return firstNew - 1
}

/**
 * A position set right after the list's data changed can be lost when the list re-syncs to its
 * old top row on its next layout, or when another redraw lands first and saves the old top row,
 * so set it again after each layout until the list is there (a few layouts at most).
 */
internal fun RecoveryActivity.scrollListAfterLayout(position: Int) {
    val active = activeFileView()
    active.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
        var layouts = 0
        override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, orr: Int, ob: Int) {
            val there = active.childCount > 0 && active.firstVisiblePosition == position
            val gone = page != "Largest" || active !== activeFileView() || position > listEntries.lastIndex
            if (there || gone || ++layouts >= 4) {
                v.removeOnLayoutChangeListener(this)
                if (there || gone) return
            }
            // Outside the layout pass, so the list lays out again with the new position.
            resultHandler.post {
                if (page != "Largest" || active !== activeFileView() || position > listEntries.lastIndex) return@post
                if (active.firstVisiblePosition == position) return@post
                if (active is ListView) active.setSelectionFromTop(position, 0) else active.setSelection(position)
            }
        }
    })
}

internal fun RecoveryActivity.largestPage() {
    val filtered = largestSort.sorted(largestItems.filter { largestCategory.matches(it) }) { it }
    val tools = HorizontalScrollView(this).apply { isHorizontalFadingEdgeEnabled = true; setFadingEdgeLength(dp(32)); isHorizontalScrollBarEnabled = false }
    val toolRow = UiKit.horizontal(this).apply { gravity = Gravity.CENTER_VERTICAL }
    toolRow.addView(
        UiKit.chip(this, listSortChipText(largestSort), selected = true) {
            largestSortMenuOpen = !largestSortMenuOpen
            render(false)
        }.apply {
            contentDescription = "Sort, currently ${listSortField(largestSort)}"
        },
        LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { marginEnd = dp(8) }
    )
    // One row of controls: the type filter is a chip that opens a short list, so the files
    // get the screen instead of a second row of chips.
    val allTypes = largestCategory == StorageToolkit.MediaCategory.entries.first()
    toolRow.addView(
        UiKit.chip(this, (if (allTypes) "All types" else largestCategory.label) + " ▾", selected = !allTypes) {
            val cats = StorageToolkit.MediaCategory.entries
            val labels = cats.mapIndexed { i, c -> if (i == 0) "All types" else c.label }.toTypedArray()
            var dlg: AlertDialog? = null
            dlg = UiKit.dialogBuilder(this)
                .setTitle("Show")
                .setSingleChoiceItems(labels, cats.indexOf(largestCategory)) { _, which ->
                    largestCategory = cats[which]
                    dlg?.dismiss()
                    render(false)
                }
                .create()
            dlg.show()
            UiKit.styleDialog(this, dlg)
        }.apply { contentDescription = "Show file type, currently " + if (allTypes) "all types" else largestCategory.label },
        LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { marginEnd = dp(8) }
    )
    toolRow.addView(viewModeButton(), LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { marginEnd = dp(8) })
    toolRow.addView(
        UiKit.chip(this, "Select", selected = false) { selectListed() },
        LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { marginEnd = dp(8) }
    )
    toolRow.addView(
        UiKit.chip(this, "More ▾", selected = false) {
            // Uploading everything shown is a bulk action, so it lives here, named with its count,
            // instead of as a one-tap chip next to Sort.
            val uploadAll = "Upload all ${UiKit.plural(filtered.size, "file")} shown to Google Drive…"
            val d = UiKit.dialogBuilder(this)
                .setTitle("Largest files")
                .setItems(arrayOf(uploadAll, "Organize with Claude (paid)…")) { _, which ->
                    when (which) {
                        0 -> if (filtered.isEmpty()) setStatus("No files in this filter") else startOffload(filtered)
                        else -> group()
                    }
                }
                .create()
            d.show()
            UiKit.styleDialog(this, d)
        },
        LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL))
    )
    tools.addView(toolRow)
    content.addView(tools, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    if (largestSortMenuOpen) {
        content.addView(sortFieldPanel(listOf("Name", "Size", "Date", "Type"), largestSort) { field ->
            setLargestSort(pickListSort(largestSort, field))
            largestSortMenuOpen = false
            render(false)
        })
    }

    val s = catalogSummary
    val subtitle = when {
        s != null -> "Biggest ${UiKit.plural(filtered.size, "file")} · ${bytes(filtered.sumOf { it.bytes })} · of ${WorkStatus.count(s.count.toLong())} on this phone"
        analyzing -> "Loading files…"
        else -> "No files scanned yet"
    }
    content.addView(
        UiKit.label(this, subtitle, 12f, UiKit.MUTED).apply {
            setPadding(dp(2), 0, dp(2), dp(4))
        }
    )
    listEntries = filtered.map { ListEntry.Entry(Match(it)) }

    // Pagination belongs BELOW the files, never pushed above the file list
    if ((s?.count ?: 0L) > largestItems.size) {
        val moreBtn = UiKit.button(
            this,
            if (loadingMoreCatalog) "Loading more files…" else "Show more · ${WorkStatus.count(largestItems.size.toLong())} of ${WorkStatus.count(s!!.count.toLong())} shown",
            primary = false,
            enabled = !loadingMoreCatalog
        ) {
            requestMoreLargestFiles()
        }
        listFooterBar.addView(moreBtn, LinearLayout.LayoutParams(-1, dp(UiKit.CONTROL)))
        listFooterBar.visibility = View.VISIBLE
    }

    if (largestItems.isEmpty()) {
        if (s == null || analyzing) {
            content.addView(UiKit.loadingRow(this, "Finding largest files…"))
        } else {
            content.addView(
                UiKit.emptyCard(
                    this,
                    R.drawable.ic_file_outline,
                    "No files found yet",
                    "Tap Rescan storage on the Storage page to look again."
                )
            )
        }
    } else if (filtered.isEmpty()) {
        content.addView(
            UiKit.emptyCard(
                this,
                R.drawable.ic_file_outline,
                "No ${largestCategory.label.lowercase(Locale.ROOT)} found yet",
                "Load more files below or switch back to All."
            )
        )
    }
}
