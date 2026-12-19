package com.issisx.filemanager

import android.content.Context.MODE_PRIVATE
import android.content.res.ColorStateList
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.AbsListView
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import com.issisx.filemanager.RecoveryActivity.FileRowHolder
import com.issisx.filemanager.RecoveryActivity.FolderRowHolder
import com.issisx.filemanager.RecoveryActivity.GridTileHolder
import com.issisx.filemanager.RecoveryActivity.ListEntry
import com.issisx.filemanager.RecoveryActivity.Match

internal fun RecoveryActivity.activeFileView(): AbsListView = when {
    gridMode -> fileGrid
    isFileColumnsInitializedForUi() && fileColumns.visibility == View.VISIBLE -> fileColumns
    else -> fileList
}

internal fun RecoveryActivity.publishFileEntries() {
    publishedEntries = listEntries
    fileAdapter.notifyDataSetChanged()
    gridAdapter.notifyDataSetChanged()
}

internal fun RecoveryActivity.toggleFileView() {
    if (!granted() || listPanel.visibility != View.VISIBLE) return
    captureListScroll()
    gridMode = !gridMode
    getSharedPreferences("file_presentation", MODE_PRIVATE).edit().putBoolean("grid", gridMode).apply()
    render(false)
}

internal fun RecoveryActivity.viewModeButton(): Button =
    UiKit.chip(this, if (gridMode) "Grid" else "List", selected = true) { toggleFileView() }.apply {
        contentDescription = if (gridMode) {
            "View, currently grid. Switch to list"
        } else {
            "View, currently list. Switch to grid"
        }
    }

/** One-line rows with right-aligned columns once the screen has the width (Fold inner). */
internal fun RecoveryActivity.tableRows(): Boolean = UiKit.headerFitsSearch(this) && !twoColumnList()

/** Tablet widths split the list in two; each half is too narrow for table columns. */
internal fun RecoveryActivity.twoColumnList(): Boolean = resources.configuration.screenWidthDp >= 840

/**
 * The checkbox and the icon beside it form one selection target the full height of the row,
 * so a compact row still has a tap area (~70dp wide) that selects instead of opening.
 */
internal fun RecoveryActivity.selectZone(checkbox: CheckBox, icon: ImageView): LinearLayout =
    UiKit.horizontal(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(checkbox, LinearLayout.LayoutParams(dp(36), dp(36)))
        addView(icon, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(4); marginEnd = dp(10) })
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        setOnClickListener { checkbox.toggle() }
    }

internal fun RecoveryActivity.createFolderRowHolder(): FolderRowHolder {
    val table = tableRows()
    val outer = UiKit.vertical(this)
    val row = UiKit.horizontal(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(if (table) 36 else 40)
        setPadding(0, if (table) 0 else dp(2), dp(6), if (table) 0 else dp(2))
    }
    val checkbox = CheckBox(this).apply {
        buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
    }
    row.addView(
        selectZone(checkbox, UiKit.icon(this, R.drawable.ic_folder_outline, UiKit.FOLDER_TINT)),
        LinearLayout.LayoutParams(-2, -1)
    )
    val nameLabel = UiKit.label(this, "", 14f, UiKit.INK).apply {
        typeface = rowNameFace
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setLineSpacing(0f, 1f)
    }
    val countLabel = UiKit.label(this, "", if (table) 12f else 11.5f, UiKit.MUTED).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setLineSpacing(0f, 1f)
    }
    val sizeLabel = UiKit.label(this, "", 12.5f, UiKit.INK).apply {
        maxLines = 1
        gravity = Gravity.END
        setLineSpacing(0f, 1f)
    }
    if (table) {
        row.addView(nameLabel, LinearLayout.LayoutParams(0, -2, 1f))
        countLabel.gravity = Gravity.END
        row.addView(countLabel, LinearLayout.LayoutParams(dp(88), -2).apply { marginStart = dp(8) })
        row.addView(sizeLabel, LinearLayout.LayoutParams(dp(80), -2).apply { marginStart = dp(8) })
    } else {
        val details = UiKit.vertical(this)
        details.addView(nameLabel)
        details.addView(countLabel)
        row.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(sizeLabel, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
    }
    outer.addView(row)
    val meter = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 1000
        progressTintList = ColorStateList.valueOf(UiKit.FOLDER_TINT)
        progressBackgroundTintList = ColorStateList.valueOf(UiKit.RAISED)
        contentDescription = "Relative folder size"
        visibility = View.GONE
    }
    outer.addView(meter, LinearLayout.LayoutParams(-1, dp(3)).apply {
        marginStart = dp(34)
        marginEnd = dp(6)
        bottomMargin = dp(6)
    })
    val divider = UiKit.divider(this).apply { alpha = 0.6f }
    outer.addView(divider, LinearLayout.LayoutParams(-1, dp(1)).apply { marginStart = dp(40) })
    val holder = FolderRowHolder(outer, row, checkbox, nameLabel, countLabel, sizeLabel, meter, divider, table)
    outer.tag = holder
    return holder
}

internal fun RecoveryActivity.bindFolderRowHolder(
    holder: FolderRowHolder,
    path: String,
    isHome: Boolean,
    sizeFraction: Double?,
    showDivider: Boolean
) {
    val total = if (isHome) homeFolders.firstOrNull { it.path == path } else browseFolders[path]
    val isChosen = !isHome && path in selectedFolders
    holder.row.background = UiKit.rippleRound(this, if (isHome) UiKit.SURFACE else if (isChosen) UiKit.RAISED else UiKit.BG, 8)
    holder.checkbox.setOnCheckedChangeListener(null)
    // Home lists folders to open, not to select: there the icon is part of the row's tap.
    (holder.checkbox.parent as? View)?.let { zone ->
        if (isHome) {
            zone.setOnClickListener(null)
            zone.isClickable = false
        } else {
            zone.setOnClickListener { holder.checkbox.toggle() }
        }
    }
    if (isHome) {
        holder.checkbox.visibility = View.GONE
        holder.checkbox.isChecked = false
        holder.checkbox.contentDescription = null
    } else {
        holder.checkbox.visibility = View.VISIBLE
        holder.checkbox.isChecked = isChosen
        holder.checkbox.contentDescription = "Select folder " + path.substringAfterLast('/')
        holder.checkbox.setOnCheckedChangeListener { _, checked ->
            if (checked) selectedFolders.add(path) else selectedFolders.remove(path)
            holder.row.background = UiKit.rippleRound(this, if (checked) UiKit.RAISED else UiKit.BG, 8)
            updateSelectionBar()
        }
    }
    holder.nameLabel.text = path.substringAfterLast('/')
    holder.countLabel.text = when {
        total != null -> counted(total.count, "file")
        // The table column is 88dp: the long words were cut to "Calculating si…" on the inner screen.
        analyzing -> if (holder.table) "Counting…" else "Calculating size…"
        else -> "Size unknown"
    }
    if (total != null && total.count > 0) {
        holder.sizeLabel.text = bytes(total.bytes)
        holder.sizeLabel.visibility = View.VISIBLE
    } else {
        holder.sizeLabel.text = ""
        holder.sizeLabel.visibility = if (holder.table) View.INVISIBLE else View.GONE
    }
    if (sizeFraction != null) {
        holder.meter.progress = (sizeFraction * 1000).toInt().coerceIn(0, 1000)
        holder.meter.visibility = View.VISIBLE
    } else {
        holder.meter.visibility = View.GONE
    }
    holder.divider.visibility = if (showDivider) View.VISIBLE else View.GONE
    holder.row.setOnClickListener {
        if (!isHome && hasSelection()) {
            holder.checkbox.isChecked = !holder.checkbox.isChecked
        } else {
            folder = path
            page = "Files"
            openedGroup = null
            groupParent = null
            limit = 80
            render()
        }
    }
    if (!isHome) {
        holder.row.setOnLongClickListener {
            holder.checkbox.isChecked = !holder.checkbox.isChecked
            true
        }
    } else {
        holder.row.setOnLongClickListener(null)
    }
}

internal fun RecoveryActivity.createFileRowHolder(): FileRowHolder {
    val table = tableRows()
    val outer = UiKit.vertical(this)
    val row = UiKit.horizontal(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(if (table) 36 else 40)
        setPadding(0, if (table) 0 else dp(3), dp(6), if (table) 0 else dp(3))
    }
    val checkbox = CheckBox(this).apply {
        buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
    }
    val iconBadge = UiKit.icon(this, R.drawable.ic_file_outline, UiKit.FILE_TINT)
    row.addView(selectZone(checkbox, iconBadge), LinearLayout.LayoutParams(-2, -1))
    // Narrow (cover): name may take two lines, details below. Wide: one line, details in
    // right-aligned columns like a desktop file list.
    val nameLabel = UiKit.label(this, "", 14f, UiKit.INK).apply {
        typeface = rowNameFace
        maxLines = if (table) 1 else 2
        ellipsize = if (table) TextUtils.TruncateAt.MIDDLE else TextUtils.TruncateAt.END
        setLineSpacing(0f, 1f)
        breakStrategy = android.text.Layout.BREAK_STRATEGY_BALANCED
        hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
    }
    val metaRow = UiKit.horizontal(this).apply { gravity = Gravity.CENTER_VERTICAL }
    val pathLabel = UiKit.label(this, "", if (table) 12f else 11.5f, UiKit.MUTED).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.MIDDLE
        setLineSpacing(0f, 1f)
        if (table) gravity = Gravity.END
    }
    val sizeLabel = UiKit.label(this, "", if (table) 12.5f else 11.5f, UiKit.INK).apply {
        maxLines = 1
        gravity = Gravity.END
        setLineSpacing(0f, 1f)
    }
    val typeTag = UiKit.label(this, "", 10.5f, UiKit.MUTED, bold = true).apply {
        gravity = Gravity.END
        maxLines = 1
        setLineSpacing(0f, 1f)
    }
    metaRow.addView(pathLabel, LinearLayout.LayoutParams(0, -2, 1f))
    if (table) {
        metaRow.addView(sizeLabel, LinearLayout.LayoutParams(dp(80), -2).apply { marginStart = dp(8) })
        metaRow.addView(typeTag, LinearLayout.LayoutParams(dp(44), -2).apply { marginStart = dp(6) })
        row.addView(nameLabel, LinearLayout.LayoutParams(0, -2, 1.1f))
        row.addView(metaRow, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
    } else {
        metaRow.addView(sizeLabel, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        metaRow.addView(typeTag, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        val details = UiKit.vertical(this)
        details.addView(nameLabel, LinearLayout.LayoutParams(-1, -2))
        details.addView(metaRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1) })
        row.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
    }
    outer.addView(row)
    val matchHeader = UiKit.label(this, "", 11f, UiKit.ACCENT, bold = true).apply {
        setPadding(dp(40), dp(2), 0, 0)
        visibility = View.GONE
    }
    val matchBody = UiKit.label(this, "", 12f, UiKit.MUTED).apply {
        setPadding(dp(40), dp(2), dp(8), dp(6))
        maxLines = 4
        ellipsize = TextUtils.TruncateAt.END
        visibility = View.GONE
    }
    outer.addView(matchHeader)
    outer.addView(matchBody)
    val divider = UiKit.divider(this).apply { alpha = 0.6f }
    outer.addView(divider, LinearLayout.LayoutParams(-1, dp(1)).apply { marginStart = dp(40) })
    val holder = FileRowHolder(outer, row, checkbox, iconBadge, nameLabel, pathLabel, sizeLabel, typeTag, matchHeader, matchBody, divider, table)
    outer.tag = holder
    return holder
}

internal fun RecoveryActivity.bindFileRowHolder(
    holder: FileRowHolder,
    match: Match,
    showPath: Boolean,
    showDivider: Boolean
) {
    val item = match.item
    val isChosen = selected.containsKey(item.path)
    val vis = UiKit.fileVisual(item.path)
    holder.row.background = UiKit.rippleRound(this, if (isChosen) UiKit.RAISED else UiKit.BG, 8)
    holder.checkbox.setOnCheckedChangeListener(null)
    holder.checkbox.isChecked = isChosen
    holder.checkbox.contentDescription = "Select " + item.file.name
    holder.checkbox.setOnCheckedChangeListener { _, checked ->
        if (checked) selected[item.path] = item else selected.remove(item.path)
        holder.row.background = UiKit.rippleRound(this, if (checked) UiKit.RAISED else UiKit.BG, 8)
        updateSelectionBar()
    }
    holder.iconBadge.setImageResource(vis.iconRes)
    holder.iconBadge.setColorFilter(vis.tint)
    holder.nameLabel.text = item.file.name
    val datePart = if (item.modified > 0L) synchronized(shortDateFormat) { shortDateFormat.format(java.util.Date(item.modified)) } else ""
    val parentFolder = item.path.substringBeforeLast('/', "Internal storage")
    if (page == "Files") {
        bindFilesSortValue(holder, item, vis, datePart)
    } else {
        holder.pathLabel.ellipsize = if (holder.table && showPath) TextUtils.TruncateAt.START else TextUtils.TruncateAt.MIDDLE
        holder.pathLabel.text = when {
            // Table column is narrow: the folder path alone, its end (the nearest folder) kept.
            holder.table && showPath -> parentFolder
            showPath && datePart.isNotEmpty() -> "$parentFolder · $datePart"
            showPath -> parentFolder
            datePart.isNotEmpty() -> datePart
            else -> vis.tag
        }
        holder.pathLabel.visibility = View.VISIBLE
        holder.sizeLabel.text = bytes(item.bytes)
        holder.sizeLabel.setTextColor(if (item.bytes >= 100L * 1024L * 1024L) UiKit.ACCENT else UiKit.INK)
        holder.typeTag.text = vis.tag
        holder.typeTag.setTextColor(vis.tint)
    }
    holder.row.setOnClickListener {
        if (hasSelection()) holder.checkbox.isChecked = !holder.checkbox.isChecked else open(item)
    }
    holder.row.isClickable = true
    holder.row.setOnLongClickListener {
        holder.checkbox.isChecked = !holder.checkbox.isChecked
        true
    }
    if (match.evidence.isNotBlank()) {
        holder.matchHeader.text = (if (match.semantic) "Smart match · " else "Text match · ") + match.part.ifBlank { "Inside file" }
        holder.matchHeader.visibility = View.VISIBLE
        holder.matchBody.text = match.evidence.take(260)
        holder.matchBody.visibility = View.VISIBLE
    } else {
        holder.matchHeader.visibility = View.GONE
        holder.matchBody.visibility = View.GONE
    }
    holder.divider.visibility = if (showDivider) View.VISIBLE else View.GONE
}

internal fun RecoveryActivity.createGridTileHolder(): GridTileHolder {
    // Top: icon, type and size, checkbox. Below: the name across the whole tile, so long
    // file names wrap in two even lines instead of being squeezed beside the checkbox.
    val tile = UiKit.vertical(this).apply {
        gravity = Gravity.START
        setPadding(dp(8), 0, 0, dp(6))
    }
    val top = UiKit.horizontal(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(UiKit.CONTROL)
    }
    val iconView = ImageView(this)
    top.addView(iconView, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(6) })
    val typeLabel = UiKit.label(this, "", 10.5f, UiKit.MUTED).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, 0, dp(5), 0)
    }
    val metadata = UiKit.vertical(this)
    val properties = UiKit.horizontal(this).apply { gravity = Gravity.CENTER_VERTICAL }
    properties.addView(typeLabel, LinearLayout.LayoutParams(-2, -2))
    val sizeLabel = UiKit.label(this, "", 11.5f, UiKit.INK, bold = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    properties.addView(sizeLabel, LinearLayout.LayoutParams(0, -2, 1f))
    metadata.addView(properties)
    val subLabel = UiKit.label(this, "", 10.5f, UiKit.MUTED).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.MIDDLE
        setPadding(0, 0, dp(2), 0)
    }
    metadata.addView(subLabel, LinearLayout.LayoutParams(-1, -2))

    top.addView(metadata, LinearLayout.LayoutParams(0, -2, 1f))
    val checkbox = CheckBox(this).apply {
        buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
    }
    top.addView(checkbox, LinearLayout.LayoutParams(dp(UiKit.CONTROL), dp(UiKit.CONTROL)))
    tile.addView(top, LinearLayout.LayoutParams(-1, -2))

    val nameLabel = UiKit.label(this, "", 13f, UiKit.INK, bold = true).apply {
        minLines = 2
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        breakStrategy = android.text.Layout.BREAK_STRATEGY_BALANCED
        hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
        gravity = Gravity.START
        setPadding(0, 0, dp(10), 0)
    }
    tile.addView(nameLabel, LinearLayout.LayoutParams(-1, -2))
    val matchLabel = UiKit.label(this, "", 11f, UiKit.ACCENT, bold = true).apply {
        gravity = Gravity.START
        setPadding(0, dp(2), 0, 0)
        visibility = View.GONE
    }
    tile.addView(matchLabel, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT))
    val holder = GridTileHolder(tile, typeLabel, checkbox, iconView, nameLabel, sizeLabel, subLabel, matchLabel)
    tile.tag = holder
    return holder
}

internal fun RecoveryActivity.bindGridTileHolder(holder: GridTileHolder, entry: ListEntry) {
    val entryRow = entry as? ListEntry.Entry
    val match = entryRow?.match
    val item = match?.item
    val path = if (entry is ListEntry.Folder) entry.path else requireNotNull(item).path
    val folderEntry = entry is ListEntry.Folder
    val total = if (folderEntry) browseFolders[path] else null
    val chosen = if (folderEntry) path in selectedFolders else (item != null && selected.containsKey(path))

    holder.tile.background = UiKit.rippleRound(this, if (chosen) UiKit.RAISED else UiKit.SURFACE, 6, if (chosen) UiKit.ACCENT else UiKit.LINE)
    if (folderEntry) {
        holder.typeLabel.visibility = View.GONE
        holder.iconView.setImageResource(R.drawable.ic_folder_outline)
        holder.iconView.imageTintList = ColorStateList.valueOf(UiKit.FOLDER_TINT)
    } else {
        val vis = UiKit.fileVisual(path)
        holder.typeLabel.visibility = View.VISIBLE
        holder.typeLabel.text = vis.tag
        holder.typeLabel.setTextColor(vis.tint)
        holder.iconView.setImageResource(vis.iconRes)
        holder.iconView.imageTintList = ColorStateList.valueOf(vis.tint)
    }

    holder.checkbox.setOnCheckedChangeListener(null)
    holder.checkbox.visibility = View.VISIBLE
    holder.checkbox.isChecked = chosen
    holder.checkbox.contentDescription = if (folderEntry) "Select folder " + path.substringAfterLast('/') else "Select " + item!!.file.name
    holder.checkbox.setOnCheckedChangeListener { _, checked ->
        if (folderEntry) {
            if (checked) selectedFolders.add(path) else selectedFolders.remove(path)
        } else if (item != null) {
            if (checked) selected[path] = item else selected.remove(path)
        }
        holder.tile.background = UiKit.rippleRound(this, if (checked) UiKit.RAISED else UiKit.SURFACE, 6, if (checked) UiKit.ACCENT else UiKit.LINE)
        updateSelectionBar()
    }
    holder.nameLabel.text = UiKit.wrappableName(path.substringAfterLast('/'))
    when {
        !folderEntry -> {
            val b = item!!.bytes
            val datePart = if (item.modified > 0L) synchronized(shortDateFormat) { shortDateFormat.format(java.util.Date(item.modified)) } else ""
            val sizeText = bytes(b)
            if (page == "Files" && (folderSort == Recovery.SortOrder.DATE_ASC || folderSort == Recovery.SortOrder.DATE_DESC)) {
                holder.sizeLabel.text = datePart.ifEmpty { "No date" }
                holder.sizeLabel.setTextColor(UiKit.ACCENT)
                holder.subLabel.text = sizeText
                holder.subLabel.visibility = View.VISIBLE
            } else if (page == "Files" && (folderSort == Recovery.SortOrder.TYPE_ASC || folderSort == Recovery.SortOrder.TYPE_DESC)) {
                holder.sizeLabel.text = holder.typeLabel.text
                holder.sizeLabel.setTextColor(holder.typeLabel.currentTextColor)
                holder.subLabel.text = sizeText
                holder.subLabel.visibility = View.VISIBLE
            } else {
                holder.sizeLabel.text = sizeText
                holder.sizeLabel.setTextColor(
                    if (page == "Files" && (folderSort == Recovery.SortOrder.SIZE_ASC || folderSort == Recovery.SortOrder.SIZE_DESC)) UiKit.ACCENT
                    else if (b >= 100L * 1024L * 1024L) UiKit.ACCENT else UiKit.INK
                )
                if (entryRow?.showPath == true) {
                    holder.subLabel.text = path.substringBeforeLast('/', "Internal storage")
                    holder.subLabel.visibility = View.VISIBLE
                } else if (datePart.isNotEmpty()) {
                    holder.subLabel.text = datePart
                    holder.subLabel.visibility = View.VISIBLE
                } else {
                    holder.subLabel.visibility = View.GONE
                }
            }
        }
        // Use the same metadata area for files and folders, leaving the full width for names.
        total != null && total.count == 0L -> {
            holder.sizeLabel.text = ""
            holder.subLabel.text = "0 files"
            holder.subLabel.visibility = View.VISIBLE
        }
        total != null -> {
            holder.sizeLabel.text = bytes(total.bytes)
            holder.sizeLabel.setTextColor(UiKit.INK)
            holder.subLabel.text = UiKit.plural(total.count, "file")
            holder.subLabel.visibility = View.VISIBLE
        }
        analyzing -> {
            holder.sizeLabel.text = ""
            holder.subLabel.text = "Calculating…"
            holder.subLabel.visibility = View.VISIBLE
        }
        else -> {
            holder.sizeLabel.text = ""
            holder.subLabel.text = "Folder"
            holder.subLabel.visibility = View.VISIBLE
        }
    }
    if (match != null && match.evidence.isNotBlank()) {
        holder.matchLabel.text = if (match.semantic) "Smart match" else "Text match"
        holder.matchLabel.visibility = View.VISIBLE
    } else {
        holder.matchLabel.visibility = View.GONE
    }
    holder.tile.setOnClickListener {
        if (hasSelection()) {
            holder.checkbox.isChecked = !holder.checkbox.isChecked
        } else if (folderEntry) {
            folder = path
            page = "Files"
            openedGroup = null
            groupParent = null
            limit = 80
            render()
        } else {
            open(item!!)
        }
    }
    holder.tile.setOnLongClickListener {
        holder.checkbox.isChecked = !holder.checkbox.isChecked
        true
    }
}
