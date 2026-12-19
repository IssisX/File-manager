package com.issisx.filemanager

import android.content.Context.MODE_PRIVATE
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import com.issisx.filemanager.RecoveryActivity.FileRowHolder
import com.issisx.filemanager.RecoveryActivity.ListEntry
import com.issisx.filemanager.RecoveryActivity.Match
import java.util.Locale

internal fun RecoveryActivity.lastKnownTotals(path: String): Map<String, FileCatalog.FolderTotal> =
    folderTotalsSeen[path] ?: if (path.isEmpty()) homeFolders.associateBy { it.path } else emptyMap()

internal fun RecoveryActivity.loadDirectory(path: String) {
    // A load dropped by stopAll() or a permission change must not block the next one.
    if (loadingPath == path && browseJob?.isDone == false) return
    browseJob?.cancel(true)
    val generation = ++browseGeneration
    loadingPath = path
    browseJob = browseWorker.submit {
        val result = try {
            Result.success(Recovery.list(storageRoot(), path))
        } catch (e: Throwable) {
            val message = if (e is OutOfMemoryError) "This folder has too many files to open at once." else e.message
            Result.failure(if (message.isNullOrBlank()) e else RuntimeException(message, e))
        }
        // Show the folder as soon as the disk listing is back. Folder sizes come from the catalog
        // afterwards, on their own worker, so a slow query or a running scan never holds up the list.
        ui {
            if (generation == browseGeneration && granted()) {
                loadingPath = null
                if (listingPath != path) browseFolders = lastKnownTotals(path)
                listingPath = path
                listing = result.getOrNull()
                listingError = result.exceptionOrNull()?.message
                if (page == "Files" && folder == path) render(false)
            }
        }
        if (result.isSuccess) loadFolderTotals(path, generation)
    }
}

internal fun RecoveryActivity.loadFolderTotals(path: String, generation: Long) {
    catalogWorker.submit {
        if (generation != browseGeneration) return@submit
        beforeFolderTotalsForTest?.invoke()
        val totals = try {
            files.folderTotals(path, includeCompletedZero = true).associateBy { it.path }
        } catch (_: Throwable) {
            return@submit
        }
        ui {
            folderTotalsSeen[path] = totals
            if (generation == browseGeneration && granted() && listingPath == path && totals != browseFolders) {
                browseFolders = totals
                if (page == "Files" && folder == path) render(false)
            }
        }
    }
}

internal fun RecoveryActivity.knownFolderBytes(relPath: String): Long? =
    browseFolders[relPath]?.bytes ?: homeFolders.firstOrNull { it.path == relPath }?.bytes

internal fun RecoveryActivity.folderEntries(data: Recovery.Directory): List<ListEntry> {
    val order = folderSort
    val name = compareBy<String> { it.substringAfterLast('/').lowercase(Locale.ROOT) }.thenBy { it }
    val folders = when (order) {
        Recovery.SortOrder.SIZE_DESC, Recovery.SortOrder.SIZE_ASC -> {
            val direction = if (order == Recovery.SortOrder.SIZE_DESC) -1 else 1
            data.folders.sortedWith(
                compareBy<String> { browseFolders[it] == null }
                    .thenComparator { left, right ->
                        val l = browseFolders[left]?.bytes
                        val r = browseFolders[right]?.bytes
                        if (l != null && r != null) direction * l.compareTo(r) else 0
                    }
                    .then(name)
            )
        }
        Recovery.SortOrder.NAME_DESC -> data.folders.sortedWith(name.reversed())
        else -> data.folders.sortedWith(name)
    }
    val items = order.sorted(data.items) { it }
    return folders.map { ListEntry.Folder(it) } + items.map { ListEntry.Entry(Match(it), showPath = false) }
}

internal fun RecoveryActivity.setFolderSort(order: Recovery.SortOrder) {
    folderSort = order
    getSharedPreferences("file_presentation", MODE_PRIVATE).edit().putString("folder_sort", order.name).apply()
}

internal fun RecoveryActivity.showFilesOverflow() {
    val d = UiKit.dialogBuilder(this)
        .setTitle("Folder actions")
        .setItems(arrayOf("New folder…", "Organize with Claude (paid)…", "Refresh folder")) { _, i ->
            when (i) {
                0 -> promptCreateFolder(folder) { created -> folder = created; invalidateBrowse(); render() }
                1 -> group(folderScope = true)
                else -> { invalidateBrowse(); render(false) }
            }
        }
        .create()
    d.show()
    UiKit.styleDialog(this, d)
}

internal fun RecoveryActivity.bindFilesSortValue(holder: FileRowHolder, item: Recovery.Item, vis: UiKit.FileVisual, datePart: String) {
    val sizeText = bytes(item.bytes)
    holder.pathLabel.ellipsize = TextUtils.TruncateAt.MIDDLE
    when (folderSort) {
        Recovery.SortOrder.SIZE_ASC, Recovery.SortOrder.SIZE_DESC -> {
            holder.sizeLabel.text = sizeText
            holder.sizeLabel.setTextColor(UiKit.ACCENT)
            holder.pathLabel.text = datePart.ifEmpty { vis.tag }
            holder.typeTag.text = ""
        }
        Recovery.SortOrder.DATE_ASC, Recovery.SortOrder.DATE_DESC -> {
            holder.sizeLabel.text = datePart.ifEmpty { "No date" }
            holder.sizeLabel.setTextColor(UiKit.ACCENT)
            holder.pathLabel.text = sizeText
            holder.typeTag.text = vis.tag
            holder.typeTag.setTextColor(vis.tint)
        }
        Recovery.SortOrder.TYPE_ASC, Recovery.SortOrder.TYPE_DESC -> {
            holder.sizeLabel.text = vis.tag
            holder.sizeLabel.setTextColor(vis.tint)
            holder.pathLabel.text = listOf(sizeText, datePart).filter { it.isNotEmpty() }.joinToString(" · ")
            holder.typeTag.text = ""
        }
        Recovery.SortOrder.NAME_ASC, Recovery.SortOrder.NAME_DESC,
        Recovery.SortOrder.RELEVANCE, Recovery.SortOrder.PATH_ASC -> {
            holder.sizeLabel.text = sizeText
            holder.sizeLabel.setTextColor(if (item.bytes >= 100L * 1024L * 1024L) UiKit.ACCENT else UiKit.INK)
            holder.pathLabel.text = datePart.ifEmpty { vis.tag }
            holder.typeTag.text = vis.tag
            holder.typeTag.setTextColor(vis.tint)
        }
    }
    holder.pathLabel.visibility = View.VISIBLE
}

internal fun RecoveryActivity.applyFilesSort(order: Recovery.SortOrder) {
    setFolderSort(order)
    folderSortMenuOpen = false
    render(false)
}

internal fun RecoveryActivity.browse() {
    val loadedDir = if (listingPath == folder) listing else null
    // One toolbar row: where you are (current folder kept visible) with its counts, then the
    // view controls. Two stacked rows here cost the list two of its rows.
    val bar = UiKit.horizontal(this).apply { gravity = Gravity.CENTER_VERTICAL }
    val place = UiKit.vertical(this)
    // Narrow: the current folder's name (Back goes up). Wide: the whole path.
    val pathText = when {
        folder.isEmpty() -> "Internal storage"
        !tableRows() -> folder.substringAfterLast('/')
        else -> "Internal storage / " + folder.replace("/", " / ")
    }
    place.addView(UiKit.label(this, pathText, 13f, UiKit.INK, bold = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.START
    })
    if (loadedDir != null) {
        val counts = if (!tableRows()) {
            counted(loadedDir.folders.size + loadedDir.items.size, "item") +
                if (loadedDir.skipped > 0) " · " + WorkStatus.count(loadedDir.skipped.toLong()) + " restricted" else ""
        } else buildString {
            append(counted(loadedDir.folders.size, "folder"))
            append(" · ").append(counted(loadedDir.items.size, "file"))
            if (loadedDir.skipped > 0) append(" · ").append(WorkStatus.count(loadedDir.skipped.toLong())).append(" restricted")
        }
        place.addView(UiKit.label(this, counts, 11f, UiKit.MUTED).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
    }
    bar.addView(place, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })

    val chips = UiKit.horizontal(this).apply { gravity = Gravity.CENTER_VERTICAL }
    val sortChip = UiKit.chip(this, filesSortChipText(folderSort), selected = true) {
        folderSortMenuOpen = !folderSortMenuOpen
        render(false)
    }.apply {
        contentDescription = "Sort, currently ${filesSortField(folderSort)}, " +
            if (filesSortPointsUp(folderSort)) "ascending" else "descending"
    }
    val selectChip = UiKit.chip(this, "Select", selected = false) { selectListed() }
    val chipGap = if (tableRows()) 6 else 4
    for (c in listOf(sortChip, filesViewChip(), selectChip)) {
        if (!tableRows()) {
            // Cover screen: slimmer chips so the folder name keeps its room.
            c.textSize = 12f
            c.setPadding(dp(7), 0, dp(7), 0)
        }
        chips.addView(c, LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { if (c !== selectChip) marginEnd = dp(chipGap) })
    }
    bar.addView(chips, LinearLayout.LayoutParams(-2, -2))
    content.addView(bar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2) })

    val panel = UiKit.vertical(this).apply {
        background = UiKit.round(this@browse, UiKit.SURFACE, 16, UiKit.LINE)
        setPadding(dp(8), dp(8), dp(8), dp(8))
        visibility = if (folderSortMenuOpen) View.VISIBLE else View.GONE
    }
    panel.addView(UiKit.label(this, "Sort by", UiKit.TEXT_META, UiKit.MUTED, bold = true).apply {
        setPadding(dp(4), 0, 0, dp(8))
    })
    val fields = listOf("Name", "Size", "Date", "Type")
    val fieldRow = UiKit.horizontal(this)
    fields.forEachIndexed { index, field ->
        val active = filesSortField(folderSort) == field
        val choice = UiKit.chip(this, field, selected = active) { applyFilesSort(folderSortForField(field)) }
        fieldRow.addView(choice, LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 1f).apply { if (index > 0) marginStart = dp(8) })
    }
    panel.addView(fieldRow)
    content.addView(panel, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

    if (listingPath != folder) {
        content.addView(UiKit.loadingRow(this, "Opening folder…"))
        loadDirectory(folder)
        return
    }
    val data = listing
    if (data == null) {
        val detail = listingError?.takeIf { it.isNotBlank() && !it.contains("Exception") }
            ?: "This folder could not be read."
        content.addView(
            UiKit.emptyCard(
                this,
                R.drawable.ic_folder_outline,
                "Could not open this folder",
                detail,
                ctaLabel = "Try again",
                onCta = { invalidateBrowse(); render(false) }
            )
        )
        return
    }
    listEntries = folderEntries(data)
    if (data.folders.isEmpty() && data.items.isEmpty()) {
        content.addView(
            UiKit.emptyCard(
                this,
                R.drawable.ic_folder_outline,
                "Folder is empty",
                "There are no files or subfolders here."
            )
        )
    }
}
