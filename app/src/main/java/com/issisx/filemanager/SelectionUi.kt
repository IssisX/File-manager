package com.issisx.filemanager

import android.view.View
import com.issisx.filemanager.RecoveryActivity.ListEntry
import com.issisx.filemanager.RecoveryActivity.Match
import java.io.File

internal fun RecoveryActivity.hasSelection(): Boolean = selected.isNotEmpty() || selectedFolders.isNotEmpty()

internal fun RecoveryActivity.clearSelection() {
    selected.clear()
    selectedFolders.clear()
}

/** Pages that list files you can select; elsewhere the bar would cover the page's own buttons. */
internal fun RecoveryActivity.selectionPage(): Boolean =
    openedGroup != null || page in setOf("Files", "Search", "Largest", "Copies", "Cleanup", "Groups")

internal fun RecoveryActivity.updateSelectionBar() {
    // The selection is kept when you leave; the bar comes back on the next file list.
    val vis = if (!hasSelection() || !selectionPage()) View.GONE else View.VISIBLE
    selectionBar.visibility = vis
    selectionDivider.visibility = vis
    if (!hasSelection()) return
    val fileBytes = selected.values.sumOf { it.bytes }
    if (selectedFolders.isEmpty()) {
        selectionLabel.text = "${selected.size} selected · ${bytes(fileBytes)}"
        return
    }
    var folderBytes = 0L
    var allFoldersKnown = true
    for (rel in selectedFolders) {
        val kb = knownFolderBytes(rel)
        if (kb == null) allFoldersKnown = false else folderBytes += kb
    }
    selectionLabel.text = buildString {
        append(UiKit.plural(selectedFolders.size, "folder"))
        if (selected.isEmpty()) {
            // The bar already says this is a selection; the cover needs the room for the size.
            if (UiKit.headerFitsSearch(this@updateSelectionBar)) append(" selected")
            if (allFoldersKnown && folderBytes > 0L) append(" · ").append(bytes(folderBytes))
        } else {
            append(", ").append(UiKit.plural(selected.size, "file"))
            val total = folderBytes + fileBytes
            if (allFoldersKnown && total > 0L) append(" · ").append(bytes(total))
            else if (fileBytes > 0L) append(" · ").append(bytes(fileBytes)).append("+")
        }
    }
}

internal fun RecoveryActivity.visibleEntries(): List<ListEntry> {
    val active = activeFileView()
    val start = active.firstVisiblePosition.coerceAtLeast(0)
    val end = (active.lastVisiblePosition + 1).coerceAtMost(publishedEntries.size)
    return if (start < end) publishedEntries.subList(start, end) else emptyList()
}

internal fun RecoveryActivity.visibleHits(): List<Match> =
    visibleEntries().mapNotNull { (it as? ListEntry.Entry)?.match }

internal fun RecoveryActivity.selectListed() {
    val shownEntries = visibleEntries()
    val shownFolders = shownEntries.mapNotNull { (it as? ListEntry.Folder)?.path }
    val shownFiles = shownEntries.mapNotNull { (it as? ListEntry.Entry)?.match?.item }
    val allFolders = listEntries.mapNotNull { (it as? ListEntry.Folder)?.path }
    val allFiles = listEntries.mapNotNull { (it as? ListEntry.Entry)?.match?.item }
    val options = if (allFolders.isEmpty()) {
        arrayOf("Select visible (${shownFiles.size})", "Select all listed (${allFiles.size})", "Clear selection")
    } else {
        arrayOf(
            "Select visible (${shownEntries.size})",
            "Select all listed (${allFolders.size + allFiles.size})",
            "Select all folders (${allFolders.size})",
            "Clear selection"
        )
    }
    val d = UiKit.dialogBuilder(this)
        .setTitle(if (allFolders.isEmpty()) "Select files" else "Select items")
        .setItems(options) { _, i ->
            if (allFolders.isEmpty()) {
                when (i) {
                    0 -> shownFiles.forEach { selected[it.path] = it }
                    1 -> allFiles.forEach { selected[it.path] = it }
                    else -> clearSelection()
                }
            } else {
                when (i) {
                    0 -> {
                        shownFolders.forEach { selectedFolders.add(it) }
                        shownFiles.forEach { selected[it.path] = it }
                    }
                    1 -> {
                        allFolders.forEach { selectedFolders.add(it) }
                        allFiles.forEach { selected[it.path] = it }
                    }
                    2 -> allFolders.forEach { selectedFolders.add(it) }
                    else -> clearSelection()
                }
            }
            render(false)
        }
        .create()
    d.show()
    UiKit.styleDialog(this, d)
}

internal fun RecoveryActivity.remapSelectedInsideFolder(oldPrefix: String, newPrefix: String?) {
    val base = storageRoot().canonicalFile
    val affected = selected.entries.filter { (p, _) -> p.startsWith("$oldPrefix/") }.map { it.value }
    affected.forEach { selected.remove(it.path) }
    if (newPrefix != null) {
        affected.forEach { item ->
            val updatedPath = newPrefix + item.path.removePrefix(oldPrefix)
            selected[updatedPath] = item.copy(file = File(base, updatedPath), path = updatedPath)
        }
    }
}

internal fun RecoveryActivity.selectionActions() {
    if (!mutationReady() || !hasSelection()) return
    val foldersSnapshot = selectedFolders.toList()
    val itemsSnapshot = selected.values.toList()
    val singleFile = if (foldersSnapshot.isEmpty()) itemsSnapshot.singleOrNull() else null
    val singleFolder = if (itemsSnapshot.isEmpty()) foldersSnapshot.singleOrNull() else null
    val actions = mutableListOf<Pair<String, () -> Unit>>(
        "Move to folder…" to {
            pickScope(folder, "Move to") { destination ->
                confirmSelectionMutation(foldersSnapshot, itemsSnapshot, destination)
            }
        }
    )
    if (singleFile != null) {
        actions.add("Rename…" to { promptRenameFile(singleFile) })
        actions.add("File info" to { showFileDetailsDialog(singleFile) })
    }
    if (singleFolder != null) {
        actions.add("Rename folder…" to { promptRenameFolder(singleFolder) })
    }
    if (foldersSnapshot.isEmpty()) {
        actions.add("Share…" to { share(itemsSnapshot) })
    }
    actions.add("Delete from device…" to { confirmSelectionMutation(foldersSnapshot, itemsSnapshot, null) })
    val dialogTitle = when {
        foldersSnapshot.isEmpty() -> "${UiKit.plural(itemsSnapshot.size, "file")} · ${bytes(itemsSnapshot.sumOf { it.bytes })}"
        itemsSnapshot.isEmpty() -> UiKit.plural(foldersSnapshot.size, "folder")
        else -> "${UiKit.plural(foldersSnapshot.size, "folder")}, ${UiKit.plural(itemsSnapshot.size, "file")}"
    }
    val d = UiKit.dialogBuilder(this)
        .setTitle(dialogTitle)
        .setItems(actions.map { it.first }.toTypedArray()) { _, i -> actions[i].second() }
        .create()
    d.show()
    UiKit.styleDialog(this, d)
}
