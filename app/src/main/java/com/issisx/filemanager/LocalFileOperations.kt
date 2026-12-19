package com.issisx.filemanager

import android.app.AlertDialog
import android.media.MediaScannerConnection
import android.widget.Toast
import com.issisx.filemanager.RecoveryActivity.ScanMode
import com.issisx.filemanager.RecoveryActivity.TaskLane
import java.io.File

internal fun RecoveryActivity.promptCreateFolder(parentRel: String, onCreated: (String) -> Unit) {
    if (!mutationReady()) return
    val box = UiKit.vertical(this).apply {
        setPadding(dp(16), dp(12), dp(16), dp(8))
        setBackgroundColor(UiKit.SURFACE)
    }
    box.addView(UiKit.label(this, "Location: ${if (parentRel.isEmpty()) "Internal storage" else "/$parentRel"}", 12f, UiKit.MUTED).apply {
        setPadding(0, 0, 0, dp(8))
    })
    val nameIn = UiKit.styledInput(this, "New folder name")
    box.addView(nameIn)
    val dlg = UiKit.dialogBuilder(this)
        .setTitle("New folder")
        .setView(box)
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Create", null)
        .create()
    dlg.show()
    UiKit.styleDialog(this, dlg)
    dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        try {
            val created = StorageToolkit.createFolder(storageRoot(), parentRel, nameIn.text.toString())
            dlg.dismiss()
            setStatus("Created folder /$created")
            invalidateBrowse()
            onCreated(created)
        } catch (e: Exception) {
            nameIn.error = e.message ?: "Could not create folder"
        }
    }
}

internal fun RecoveryActivity.promptRenameFile(item: Recovery.Item) {
    if (!mutationReady()) return
    val box = UiKit.vertical(this).apply {
        setPadding(dp(16), dp(12), dp(16), dp(8))
        setBackgroundColor(UiKit.SURFACE)
    }
    box.addView(UiKit.label(this, "/${item.path}", 12f, UiKit.MUTED).apply { setPadding(0, 0, 0, dp(8)) })
    val nameIn = UiKit.styledInput(this, "File name", item.file.name)
    box.addView(nameIn)
    val dlg = UiKit.dialogBuilder(this)
        .setTitle("Rename file")
        .setView(box)
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Rename", null)
        .create()
    dlg.show()
    UiKit.styleDialog(this, dlg)
    dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val newName = nameIn.text.toString()
        try {
            StorageToolkit.validateSingleName(newName, "File name")
        } catch (e: Exception) {
            nameIn.error = e.message
            return@setOnClickListener
        }
        dlg.dismiss()
        runLaneTask(TaskLane.MUTATION, "Renaming file…") { _ ->
            val change = StorageToolkit.renameFile(storageRoot(), item, newName)
            val dest = requireNotNull(change.destination)
            val interrupted = Thread.interrupted()
            try {
                files.recordChange(change)
                goalStore.recordFileMutation(change)
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
            try {
                android.media.MediaScannerConnection.scanFile(this, arrayOf(change.source.file.absolutePath, dest.file.absolutePath), null, null)
            } catch (_: Exception) {
            }
            ui {
                if (selected.remove(item.path) != null) selected[dest.path] = dest
                localHits = localHits.map { if (it.item.path == item.path) it.copy(item = dest) else it }
                contentMatches = contentMatches.map { if (it.item.path == item.path) it.copy(item = dest) else it }
                invalidateBrowse()
                refreshCatalogView()
                setStatus("Renamed to ${dest.file.name}")
                render(false)
            }
        }
    }
}

internal fun RecoveryActivity.promptRenameFolder(relPath: String) {
    if (!mutationReady() || relPath.isBlank()) return
    val box = UiKit.vertical(this).apply {
        setPadding(dp(16), dp(12), dp(16), dp(8))
        setBackgroundColor(UiKit.SURFACE)
    }
    box.addView(UiKit.label(this, "/$relPath", 12f, UiKit.MUTED).apply { setPadding(0, 0, 0, dp(8)) })
    val nameIn = UiKit.styledInput(this, "Folder name", relPath.substringAfterLast('/'))
    box.addView(nameIn)
    val dlg = UiKit.dialogBuilder(this)
        .setTitle("Rename folder")
        .setView(box)
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Rename", null)
        .create()
    dlg.show()
    UiKit.styleDialog(this, dlg)
    dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val newName = nameIn.text.toString()
        try {
            StorageToolkit.validateSingleName(newName, "Folder name")
        } catch (e: Exception) {
            nameIn.error = e.message
            return@setOnClickListener
        }
        dlg.dismiss()
        runLaneTask(TaskLane.MUTATION, "Renaming folder…") { _ ->
            val base = storageRoot().canonicalFile
            val newRel = StorageToolkit.renameFolder(base, relPath, newName)
            val interrupted = Thread.interrupted()
            try {
                files.recordFolderMoved(relPath, newRel)
                goalStore.recordFolderMutation(relPath, newRel)
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
            try {
                MediaScannerConnection.scanFile(
                    this,
                    arrayOf(File(base, relPath).absolutePath, File(base, newRel).absolutePath),
                    null,
                    null
                )
            } catch (_: Exception) {
            }
            ui {
                if (selectedFolders.remove(relPath)) selectedFolders.add(newRel)
                remapSelectedInsideFolder(relPath, newRel)
                if (folder == relPath) folder = newRel
                else if (folder.startsWith("$relPath/")) folder = newRel + folder.removePrefix(relPath)
                invalidateBrowse()
                refreshCatalogView()
                setStatus("Renamed folder to ${newRel.substringAfterLast('/')}")
                render(false)
            }
        }
    }
}

internal fun RecoveryActivity.mutationReady(): Boolean {
    if (!allowed()) return false
    if (laneBusy(TaskLane.MUTATION)) {
        setStatus("Wait for the current file operation to finish first")
        Toast.makeText(this, "Please wait for the current file operation to finish", Toast.LENGTH_SHORT).show()
        return false
    }
    return true
}

internal fun RecoveryActivity.mutateSelection(
    folders: List<FileActions.FolderInspection>,
    items: List<Recovery.Item>,
    destination: String?,
    keepInside: ((List<Recovery.Item>) -> Recovery.Item?)? = null,
    strictMove: Boolean = false
) {
    if (!mutationReady()) return
    cancelSearch()
    val deleting = destination == null
    runLaneTask(TaskLane.MUTATION, if (deleting) "Deleting folders…" else "Moving folders…") { progress ->
        val base = storageRoot().canonicalFile
        var completedFolders = 0
        var completedFolderFiles = 0
        var totalBytes = 0L
        val completedFolderPaths = HashSet<String>()
        val movedFolderDestinations = HashMap<String, String>()
        val doneItemChanges = ArrayList<FileActions.Change>()
        val allProcessedChanges = ArrayList<FileActions.Change>()
        val errors = ArrayList<String>()
        val catalogErrors = ArrayList<String>()
        val mediaPaths = ArrayList<String>()
        var stopped = false

        for ((idx, f) in folders.withIndex()) {
            if (Thread.currentThread().isInterrupted || !granted()) {
                stopped = true
                break
            }
            val label = f.path.substringAfterLast('/')
            progress("${if (deleting) "Deleting" else "Moving"} folder ${idx + 1} of ${folders.size} · $label")
            try {
                if (deleting) {
                    val live = try { FileActions.inspectFolder(base, f.path, includeDigests = true) } catch (e: Exception) { null }
                    val liveKey = live?.files?.map { Triple(it.path, it.bytes, it.modified) }?.toSet()
                    val expectedKey = f.files.map { Triple(it.path, it.bytes, it.modified) }.toSet()
                    val allDigestsValid = live != null &&
                        f.files.all { !f.digests[it.path].isNullOrEmpty() } &&
                        live.files.all { !live.digests[it.path].isNullOrEmpty() }
                    if (live == null || !allDigestsValid || liveKey != expectedKey || live.digests != f.digests || live.nestedFolders != f.nestedFolders || live.skipped.toSet() != f.skipped.toSet()) {
                        errors.add("${f.path} · Folder contents changed after review; review again")
                        continue
                    }
                    val res = FileActions.deleteFolder(base, f.path, expectedFiles = f.files, expectedDigests = f.digests) { count ->
                        progress("Deleting $label ($count files removed)…")
                    }
                    completedFolderFiles += res.deletedFiles
                    totalBytes += res.deletedBytes
                    mediaPaths.addAll(res.mediaScanPaths)
                    if (res.skipped.isNotEmpty()) errors.addAll(res.skipped)
                    val folderDeleted = !File(base, f.path).exists()
                    if (folderDeleted) {
                        completedFolders++
                        completedFolderPaths.add(f.path)
                        allProcessedChanges.addAll(res.deletedChanges)
                        val interrupted = Thread.interrupted()
                        try {
                            files.recordFolderDeleted(f.path)
                            goalStore.recordFolderMutation(f.path, null)
                        } catch (e: Exception) {
                            catalogErrors.add("${f.path} · ${e.message ?: e.javaClass.simpleName}")
                        } finally {
                            if (interrupted) Thread.currentThread().interrupt()
                        }
                    } else {
                        val interrupted = Thread.interrupted()
                        try {
                            res.deletedChanges.forEach { change ->
                                allProcessedChanges.add(change)
                                files.recordChange(change)
                                goalStore.recordFileMutation(change)
                            }
                            files.requestRefresh(Recovery.SearchScope(f.path, true))
                        } catch (e: Exception) {
                            catalogErrors.add("${f.path} · ${e.message ?: e.javaClass.simpleName}")
                        } finally {
                            if (interrupted) Thread.currentThread().interrupt()
                        }
                    }
                    if (Thread.currentThread().isInterrupted) {
                        stopped = true
                        break
                    }
                } else {
                    // A folder from a goal with exclusions is checked again right before it moves:
                    // a file to keep may have arrived while the review was open.
                    // A folder from a goal plan moves only as it was reviewed: same files, sizes and times,
                    // and nothing the goal says to keep. Anything new or gone since then asks for a fresh review.
                    if (strictMove || keepInside != null) {
                        val live = FileActions.inspectFolder(base, f.path)
                        val kept = keepInside?.invoke(live.files)
                        val problem = when {
                            kept != null -> "holds ${kept.path.removePrefix("${f.path}/")}, which your goal says to keep"
                            keepInside != null && live.skipped.isNotEmpty() -> "has items that can't be checked; not moved"
                            strictMove && !FileActions.sameInventory(f, live) -> "Folder contents changed after review; review again"
                            else -> null
                        }
                        if (problem != null) {
                            errors.add("${f.path} · $problem")
                            continue
                        }
                    }
                    val res = FileActions.moveFolder(base, f.path, destination!!)
                    completedFolders++
                    completedFolderPaths.add(f.path)
                    movedFolderDestinations[f.path] = res.destinationPath
                    completedFolderFiles += f.files.size
                    totalBytes += f.totalBytes
                    mediaPaths.addAll(res.mediaScanPaths)
                    val interrupted = Thread.interrupted()
                    try {
                        files.recordFolderMoved(f.path, res.destinationPath)
                        goalStore.recordFolderMutation(f.path, res.destinationPath)
                    } catch (e: Exception) {
                        catalogErrors.add("${f.path} · ${e.message ?: e.javaClass.simpleName}")
                    } finally {
                        if (interrupted) Thread.currentThread().interrupt()
                    }
                }
            } catch (_: InterruptedException) {
                stopped = true
                break
            } catch (e: Exception) {
                errors.add("${f.path} · ${e.message ?: e.javaClass.simpleName}")
            }
        }

        for ((idx, item) in items.withIndex()) {
            if (Thread.currentThread().isInterrupted || !granted()) {
                stopped = true
                break
            }
            progress("${if (deleting) "Deleting" else "Moving"} file ${idx + 1} of ${items.size}…")
            val change = try {
                if (deleting) FileActions.delete(base, item) else FileActions.move(base, item, destination!!)
            } catch (_: InterruptedException) {
                stopped = true
                break
            } catch (e: Exception) {
                errors.add("${item.path} · ${e.message ?: e.javaClass.simpleName}")
                continue
            }
            doneItemChanges.add(change)
            allProcessedChanges.add(change)
            totalBytes += change.source.bytes
            mediaPaths.add(change.source.file.absolutePath)
            change.destination?.let { mediaPaths.add(it.file.absolutePath) }
            val interrupted = Thread.interrupted()
            try {
                files.recordChange(change)
                goalStore.recordFileMutation(change)
            } catch (e: Exception) {
                catalogErrors.add("${item.path} · ${e.message ?: e.javaClass.simpleName}")
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
        }

        mediaPaths.distinct().chunked(200).forEach { paths ->
            try {
                MediaScannerConnection.scanFile(this, paths.toTypedArray(), null, null)
            } catch (_: Exception) {
            }
        }

        val affectedFiles = allProcessedChanges.mapTo(HashSet()) { it.source.path }
        val report = buildString {
            append(if (deleting) "Deleted " else "Moved ")
            append("$completedFolders of ${folders.size} ")
            append(if (folders.size == 1) "folder" else "folders")
            if (items.isNotEmpty()) append(", ${doneItemChanges.size} of ${items.size} files")
            if (completedFolderFiles > 0) append(" (${UiKit.plural(completedFolderFiles, "nested file")})")
            if (totalBytes > 0L) append(" · ${bytes(totalBytes)}")
            if (stopped) append(" · stopped")
        }
        ui {
            if (completedFolders > 0 || allProcessedChanges.isNotEmpty()) cancelSearch()
            completedFolderPaths.forEach { rel ->
                selectedFolders.remove(rel)
                selectedFolders.removeAll { it.startsWith("$rel/") }
                remapSelectedInsideFolder(rel, null)
                if (folder == rel || folder.startsWith("$rel/")) {
                    folder = rel.substringBeforeLast('/', "")
                }
            }
            affectedFiles.forEach { selected.remove(it) }
            fun pathRemoved(p: String) = p in affectedFiles || completedFolderPaths.any { fp -> p == fp || p.startsWith("$fp/") }
            localHits = localHits.filterNot { pathRemoved(it.item.path) }
            contentMatches = contentMatches.filterNot { pathRemoved(it.item.path) }
            aiGroups = aiGroups.map { it.copy(members = it.members.filterNot { f -> pathRemoved(f.path) }) }.filter { it.members.isNotEmpty() }
            openedGroup = null
            groupParent = null
            duplicates = null
            cleanupGroups = emptyList()
            cleanupReviews.clear()
            invalidateBrowse()
            showResult(report)
            if ((completedFolders > 0 || allProcessedChanges.isNotEmpty()) && searchTerm.isNotEmpty()) {
                searchDetail = "Files changed · refresh search"
            }
            render(false)
            refreshCatalogView()
            if ((completedFolders > 0 || allProcessedChanges.isNotEmpty()) && !analyzing) scan(if (catalogErrors.isNotEmpty()) ScanMode.CHECK else ScanMode.CONTINUE)

            val details = buildString {
                if (errors.isNotEmpty()) {
                    append("Could not complete (${errors.size}):\n")
                    append(errors.take(100).joinToString("\n"))
                    if (errors.size > 100) append("\n+${errors.size - 100} more")
                }
                if (catalogErrors.isNotEmpty()) {
                    if (isNotEmpty()) append("\n\n")
                    append("Index refresh needed (${catalogErrors.size}):\n")
                    append(catalogErrors.take(100).joinToString("\n"))
                }
            }
            UiKit.showPlainDialog(
                context = this,
                title = if (deleting) "Delete complete" else "Move complete",
                summary = report,
                details = details.ifBlank { null },
                positiveLabel = "Done"
            )
        }
    }
}

internal fun RecoveryActivity.mutate(items: List<Recovery.Item>, destination: String?) {
    if (!mutationReady()) return
    cancelSearch()
    runLaneTask(TaskLane.MUTATION, if (destination == null) "Deleting files…" else "Moving files…") { progress ->
        val done = ArrayList<FileActions.Change>()
        val errors = ArrayList<String>()
        val catalogErrors = ArrayList<String>()
        var stopped = false
        var lastProgress = 0L
        for ((i, item) in items.withIndex()) {
            if (Thread.currentThread().isInterrupted || !granted()) {
                stopped = true
                break
            }
            val now = System.nanoTime()
            if (now - lastProgress >= 150_000_000L) {
                progress((if (destination == null) "Deleting " else "Moving ") + "${i + 1} of ${items.size}…")
                lastProgress = now
            }
            val change = try {
                if (destination == null) FileActions.delete(storageRoot(), item) else FileActions.move(storageRoot(), item, destination)
            } catch (_: InterruptedException) {
                stopped = true
                break
            } catch (e: Exception) {
                errors.add("${item.path} · ${e.message ?: e.javaClass.simpleName}")
                continue
            }
            done.add(change)
            val interrupted = Thread.interrupted()
            try {
                files.recordChange(change)
                goalStore.recordFileMutation(change)
            } catch (e: Exception) {
                catalogErrors.add("${item.path} · ${e.message ?: e.javaClass.simpleName}")
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
        done.flatMap { listOfNotNull(it.source.file.absolutePath, it.destination?.file?.absolutePath) }
            .chunked(200)
            .forEach { paths ->
                try {
                    android.media.MediaScannerConnection.scanFile(this, paths.toTypedArray(), null, null)
                } catch (_: Exception) {
                }
            }
        val removed = done.mapTo(HashSet()) { it.source.path }
        val totalBytes = done.sumOf { it.source.bytes }
        val report = (if (destination == null) "Deleted " else "Moved ") +
            "${done.size} of ${items.size} files (${bytes(totalBytes)})" +
            if (stopped) " · stopped" else ""
        ui {
            if (done.isNotEmpty()) cancelSearch()
            removed.forEach { selected.remove(it) }
            localHits = localHits.filterNot { it.item.path in removed }
            contentMatches = contentMatches.filterNot { it.item.path in removed }
            aiGroups = aiGroups.map { it.copy(members = it.members.filterNot { f -> f.path in removed }) }.filter { it.members.isNotEmpty() }
            openedGroup = null
            groupParent = null
            duplicates = null
            cleanupGroups = emptyList()
            cleanupReviews.clear()
            invalidateBrowse()
            showResult(report)
            if (removed.isNotEmpty() && searchTerm.isNotEmpty()) searchDetail = "Files changed · refresh search"
            render(false)
            refreshCatalogView()
            if (done.isNotEmpty() && !analyzing) scan(if (catalogErrors.isNotEmpty()) ScanMode.CHECK else ScanMode.CONTINUE)

            val details = buildString {
                if (errors.isNotEmpty()) {
                    append("Could not complete (${errors.size}):\n")
                    append(errors.take(100).joinToString("\n"))
                    if (errors.size > 100) append("\n+${errors.size - 100} more")
                }
                if (catalogErrors.isNotEmpty()) {
                    if (isNotEmpty()) append("\n\n")
                    append("Index refresh needed (${catalogErrors.size}):\n")
                    append(catalogErrors.take(100).joinToString("\n"))
                }
                val remaining = items.size - done.size - errors.size
                if (remaining > 0) {
                    if (isNotEmpty()) append("\n\n")
                    append("Not processed: $remaining")
                }
            }
            UiKit.showPlainDialog(
                context = this,
                title = if (destination == null) "Delete complete" else "Move complete",
                summary = report,
                details = details.ifBlank { null },
                positiveLabel = "Done"
            )
        }
    }
}
