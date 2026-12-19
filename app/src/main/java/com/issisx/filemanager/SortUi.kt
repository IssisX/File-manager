package com.issisx.filemanager

import android.graphics.Typeface
import android.view.View
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout

/** Field named on the Files sort chip. Direction lives in the arrow, not a second control. */
internal fun RecoveryActivity.filesSortField(order: Recovery.SortOrder): String = when (order) {
    Recovery.SortOrder.NAME_ASC, Recovery.SortOrder.NAME_DESC -> "Name"
    Recovery.SortOrder.SIZE_ASC, Recovery.SortOrder.SIZE_DESC -> "Size"
    Recovery.SortOrder.DATE_ASC, Recovery.SortOrder.DATE_DESC -> "Date"
    Recovery.SortOrder.TYPE_ASC, Recovery.SortOrder.TYPE_DESC -> "Type"
    Recovery.SortOrder.RELEVANCE, Recovery.SortOrder.PATH_ASC -> "Name"
}

internal fun RecoveryActivity.filesSortPointsUp(order: Recovery.SortOrder): Boolean = when (order) {
    Recovery.SortOrder.NAME_ASC, Recovery.SortOrder.SIZE_ASC,
    Recovery.SortOrder.DATE_ASC, Recovery.SortOrder.TYPE_ASC -> true
    Recovery.SortOrder.NAME_DESC, Recovery.SortOrder.SIZE_DESC,
    Recovery.SortOrder.DATE_DESC, Recovery.SortOrder.TYPE_DESC,
    Recovery.SortOrder.RELEVANCE, Recovery.SortOrder.PATH_ASC -> false
}

internal fun RecoveryActivity.filesSortChipText(order: Recovery.SortOrder): String =
    filesSortField(order) + " " + if (filesSortPointsUp(order)) "↑" else "↓"

internal fun RecoveryActivity.flipFolderSort(order: Recovery.SortOrder): Recovery.SortOrder = when (order) {
    Recovery.SortOrder.NAME_ASC -> Recovery.SortOrder.NAME_DESC
    Recovery.SortOrder.NAME_DESC -> Recovery.SortOrder.NAME_ASC
    Recovery.SortOrder.SIZE_ASC -> Recovery.SortOrder.SIZE_DESC
    Recovery.SortOrder.SIZE_DESC -> Recovery.SortOrder.SIZE_ASC
    Recovery.SortOrder.DATE_ASC -> Recovery.SortOrder.DATE_DESC
    Recovery.SortOrder.DATE_DESC -> Recovery.SortOrder.DATE_ASC
    Recovery.SortOrder.TYPE_ASC -> Recovery.SortOrder.TYPE_DESC
    Recovery.SortOrder.TYPE_DESC -> Recovery.SortOrder.TYPE_ASC
    Recovery.SortOrder.RELEVANCE, Recovery.SortOrder.PATH_ASC -> order
}

internal fun RecoveryActivity.folderSortForField(field: String): Recovery.SortOrder {
    if (filesSortField(folderSort) == field) return flipFolderSort(folderSort)
    return when (field) {
        "Size" -> Recovery.SortOrder.SIZE_DESC
        "Date" -> Recovery.SortOrder.DATE_DESC
        "Type" -> Recovery.SortOrder.TYPE_ASC
        else -> Recovery.SortOrder.NAME_ASC
    }
}

internal fun RecoveryActivity.filesViewChip(): Button = viewModeButton()

internal fun RecoveryActivity.listSortChipText(order: Recovery.SortOrder): String = when (order) {
    Recovery.SortOrder.RELEVANCE -> "Best match"
    Recovery.SortOrder.PATH_ASC -> "Folder"
    Recovery.SortOrder.NAME_ASC, Recovery.SortOrder.NAME_DESC,
    Recovery.SortOrder.SIZE_ASC, Recovery.SortOrder.SIZE_DESC,
    Recovery.SortOrder.DATE_ASC, Recovery.SortOrder.DATE_DESC,
    Recovery.SortOrder.TYPE_ASC, Recovery.SortOrder.TYPE_DESC -> filesSortChipText(order)
}

internal fun RecoveryActivity.listSortField(order: Recovery.SortOrder): String = when (order) {
    Recovery.SortOrder.RELEVANCE -> "Best match"
    Recovery.SortOrder.PATH_ASC -> "Folder"
    Recovery.SortOrder.NAME_ASC, Recovery.SortOrder.NAME_DESC,
    Recovery.SortOrder.SIZE_ASC, Recovery.SortOrder.SIZE_DESC,
    Recovery.SortOrder.DATE_ASC, Recovery.SortOrder.DATE_DESC,
    Recovery.SortOrder.TYPE_ASC, Recovery.SortOrder.TYPE_DESC -> filesSortField(order)
}

internal fun RecoveryActivity.sortFieldPanel(fields: List<String>, current: Recovery.SortOrder, onPick: (String) -> Unit): LinearLayout {
    val panel = UiKit.vertical(this).apply {
        background = UiKit.round(this@sortFieldPanel, UiKit.SURFACE, 16, UiKit.LINE)
        setPadding(dp(8), dp(8), dp(8), dp(8))
    }
    panel.addView(UiKit.label(this, "Sort by", UiKit.TEXT_META, UiKit.MUTED, bold = true).apply {
        setPadding(dp(4), 0, 0, dp(8))
    })
    val scroll = HorizontalScrollView(this).apply { isHorizontalFadingEdgeEnabled = true; setFadingEdgeLength(dp(32)); isHorizontalScrollBarEnabled = false }
    val row = UiKit.horizontal(this)
    val active = listSortField(current)
    fields.forEachIndexed { index, field ->
        row.addView(
            UiKit.chip(this, field, selected = field == active) { onPick(field) },
            LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { if (index > 0) marginStart = dp(8) }
        )
    }
    scroll.addView(row)
    panel.addView(scroll)
    return panel
}

internal fun RecoveryActivity.pickListSort(current: Recovery.SortOrder, field: String): Recovery.SortOrder {
    if (field == "Best match") return Recovery.SortOrder.RELEVANCE
    if (field == "Folder") return Recovery.SortOrder.PATH_ASC
    if (listSortField(current) == field) return flipFolderSort(current)
    return when (field) {
        "Size" -> Recovery.SortOrder.SIZE_DESC
        "Date" -> Recovery.SortOrder.DATE_DESC
        "Type" -> Recovery.SortOrder.TYPE_ASC
        else -> Recovery.SortOrder.NAME_ASC
    }
}

internal fun RecoveryActivity.sortButtonText(order: Recovery.SortOrder) = "Sort: ${order.shortLabel} ▾"

/**
 * The one sort control used by every file list: a toolbar button that always names the
 * current order, plus an inline "Sort by" panel. Inline choices avoid modal dialogs and
 * keep tools/check_sort_ui.py selectors stable. Picking an option updates the button and
 * highlights in place, so callers can re-order without rebuilding the page.
 */
internal fun RecoveryActivity.sortControl(
    area: String,
    current: Recovery.SortOrder,
    options: List<Recovery.SortOrder>,
    open: Boolean,
    onToggle: (Boolean) -> Unit,
    onPick: (Recovery.SortOrder) -> Unit
): Pair<Button, LinearLayout> {
    val panel = UiKit.vertical(this).apply {
        background = UiKit.round(this@sortControl, UiKit.RAISED, 12, UiKit.LINE)
        setPadding(dp(8), dp(6), dp(8), dp(4))
        visibility = if (open) View.VISIBLE else View.GONE
    }
    val button = UiKit.button(this, sortButtonText(current), primary = false) {
        CrashReport.operation = "$area / open sort"
        val show = panel.visibility != View.VISIBLE
        panel.visibility = if (show) View.VISIBLE else View.GONE
        onToggle(show)
    }.apply {
        textSize = 12.5f
        setPadding(dp(6), 0, dp(6), 0)
        contentDescription = "Sort, currently ${current.label}"
    }
    panel.addView(UiKit.label(this, "Sort by", 12f, UiKit.MUTED, bold = true).apply {
        setPadding(dp(4), dp(2), 0, dp(6))
    })
    val cols = if (UiKit.isWideScreen(this)) 4 else 2
    val optionButtons = linkedMapOf<Recovery.SortOrder, Button>()
    var selected = current
    options.chunked(cols).forEach { chunk ->
        val row = UiKit.horizontal(this)
        chunk.forEachIndexed { index, order ->
            val choice = UiKit.button(this, order.label, primary = order == current) {
                CrashReport.operation = "$area / sort ${order.name}"
                panel.visibility = View.GONE
                onToggle(false)
                if (order == selected) return@button
                selected = order
                button.text = sortButtonText(order)
                button.contentDescription = "Sort, currently ${order.label}"
                optionButtons.forEach { (mode, b) ->
                    val active = mode == order
                    b.background = UiKit.rippleRound(this@sortControl, if (active) UiKit.ACCENT else UiKit.SURFACE, 10, if (active) null else UiKit.LINE, lightSurface = active)
                    b.setTextColor(if (active) UiKit.DARK_INK else UiKit.INK)
                    b.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                    b.isSelected = active
                }
                onPick(order)
            }.apply {
                textSize = 12.5f
                setPadding(dp(6), 0, dp(6), 0)
                isSelected = order == current
            }
            optionButtons[order] = choice
            row.addView(choice, LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 1f).apply { if (index > 0) marginStart = dp(6) })
        }
        repeat(cols - chunk.size) {
            row.addView(View(this), LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 1f).apply { marginStart = dp(6) })
        }
        panel.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
    }
    return button to panel
}
