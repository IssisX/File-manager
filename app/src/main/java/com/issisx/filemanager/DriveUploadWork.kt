package com.issisx.filemanager

import com.issisx.filemanager.RecoveryActivity.TaskLane
import java.io.File

internal fun RecoveryActivity.preflightForDrive(items: List<Recovery.Item>): Triple<List<Recovery.Item>, List<String>, Int> {
    val valid = ArrayList<Recovery.Item>()
    val rejected = ArrayList<String>()
    var rounded = 0
    for (item in items.distinctBy { it.path }) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        try {
            val current = FileActions.currentSource(storageRoot(), item)
            if (current.bytes == item.bytes && current.modified == item.modified) {
                valid.add(current)
            } else if (current.bytes == item.bytes &&
                item.modified > 0L &&
                item.modified % 1000L == 0L &&
                current.modified / 1000L == item.modified / 1000L &&
                files.isProvisional(item)
            ) {
                valid.add(current)
                rounded++
            } else {
                rejected.add("${item.path} · File changed; refresh and select again")
            }
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            rejected.add("${item.path} · ${e.message ?: e.javaClass.simpleName}")
        }
    }
    return Triple(valid, rejected, rounded)
}

internal fun RecoveryActivity.startOffloadSelection() {
    if (!hasSelection()) return
    if (selectedFolders.isEmpty()) {
        startOffload(selected.values.toList(), fromSelection = true)
        return
    }
    if (!mutationReady()) return
    if (DriveTransferService.isRunning()) {
        setStatus("An upload is already running")
        openDrivePage()
        return
    }
    val foldersSnapshot = selectedFolders.toList()
    val filesSnapshot = selected.values.toList()
    runLaneTaskWithNext(TaskLane.MUTATION, "Inspecting selected folders…") { progress ->
        val (dedupedFolders, dedupedFiles) = FileActions.dedupeSelection(foldersSnapshot, filesSnapshot)
        val expanded = ArrayList<Recovery.Item>()
        val rejected = ArrayList<String>()
        for ((idx, rel) in dedupedFolders.withIndex()) {
            progress("Inspecting folder ${idx + 1} of ${dedupedFolders.size}…")
            try {
                val info = FileActions.inspectFolder(storageRoot(), rel)
                expanded.addAll(info.files)
                rejected.addAll(info.skipped)
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                rejected.add("$rel · ${e.message ?: e.javaClass.simpleName}")
            }
        }
        val (validFiles, fileRejected, _) = preflightForDrive(dedupedFiles)
        rejected.addAll(fileRejected)
        val combined = (expanded + validFiles).distinctBy { it.path }
        return@runLaneTaskWithNext {
            if (granted()) {
                if (combined.isEmpty()) {
                    UiKit.showPlainDialog(
                        context = this,
                        title = "No files ready to upload",
                        summary = "The selected folders contain no regular files ready to upload.",
                        details = rejected.take(25).joinToString("\n").ifBlank { null },
                        positiveLabel = "OK"
                    )
                } else {
                    driveAuthorize { token ->
                        openDriveDestinationBrowser(token, combined, rejected, null, selectionFolders = foldersSnapshot)
                    }
                }
            }
        }
    }
}

/** [fromSelection]: these are the selected files, so a started upload clears them from the selection. */
internal fun RecoveryActivity.startOffload(
    items: List<Recovery.Item>,
    goalHandoff: DriveTransferService.GoalHandoff? = null,
    fromSelection: Boolean = false
) {
    if (!mutationReady() || items.isEmpty()) return
    if (DriveTransferService.isRunning()) {
        setStatus("An upload is already running")
        openDrivePage()
        return
    }
    runLaneTaskWithNext(TaskLane.MUTATION, "Checking selected files…") { _ ->
        val (valid, rejected, _) = preflightForDrive(items)
        return@runLaneTaskWithNext {
            if (granted()) {
                if (valid.isEmpty()) {
                    UiKit.showPlainDialog(
                        context = this,
                        title = "No files ready to upload",
                        summary = "The selected files changed or are no longer available.",
                        details = rejected.take(25).joinToString("\n").ifBlank { null },
                        positiveLabel = "OK"
                    )
                } else {
                    driveAuthorize { token ->
                        openDriveDestinationBrowser(token, valid, rejected, goalHandoff, selectionFolders = if (fromSelection) emptyList() else null)
                    }
                }
            }
        }
    }
}

internal fun RecoveryActivity.openDriveDestinationBrowser(
    token: String,
    items: List<Recovery.Item>,
    extraNotes: List<String>,
    goalHandoff: DriveTransferService.GoalHandoff? = null,
    selectionFolders: List<String>? = null
) {
    runLaneTask(TaskLane.MUTATION, "Checking Google Drive account…") { _ ->
        val client = driveClientFactoryForTest?.invoke(token)
            ?: DriveOffload(token, offloadJournal, tokenRefresher = { refreshDriveTokenSync() })
        activeDriveClient = client
        try {
            val account = client.account()
            offloadJournal.saveAccount(account)
            ui {
                driveAccount = account
                setStatus("")
                DriveFlowUi.showDestinationBrowserDialog(
                    activity = this,
                    account = account,
                    items = items,
                    extraNotes = extraNotes,
                    client = client,
                    journal = offloadJournal,
                    ioExecutor = browseWorker,
                    initialMirror = DriveDestinationStore.mirrorFolders(this),
                    initialPromptDelete = DriveDestinationStore.promptDeleteAfterVerify(this)
                ) { destId, destName, mirrorFolders, promptDelete ->
                    val targets = items.map {
                        DriveOffload.TransferTarget(
                            item = it,
                            destinationFolderId = destId,
                            destinationFolderName = destName,
                            mirrorFolders = mirrorFolders
                        )
                    }
                    uploadDriveTargets(token, account, targets, extraNotes, promptDelete, goalHandoff, selectionFolders)
                }
            }
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            ui { handleDriveError(e) }
        } finally {
            activeDriveClient = null
        }
    }
}

internal fun RecoveryActivity.uploadDriveTargets(
    token: String,
    account: DriveOffload.Account,
    targets: List<DriveOffload.TransferTarget>,
    extraNotes: List<String> = emptyList(),
    promptDelete: Boolean = DriveDestinationStore.promptDeleteAfterVerify(this),
    goalHandoff: DriveTransferService.GoalHandoff? = null,
    /** Non-null when the upload came from the selection bar: the selected folders it covered. */
    selectionFolders: List<String>? = null
) {
    if (DriveTransferService.isRunning()) {
        setStatus("An upload is already running")
        openDrivePage()
        return
    }
    if (isFinishing || isDestroyed) return
    if (!inForeground) {
        // Returning from OAuth consent can fire onActivityResult right before onResume.
        pendingDriveStart = { uploadDriveTargets(token, account, targets, extraNotes, promptDelete, goalHandoff, selectionFolders) }
        return
    }
    requestNotificationPermissionIfNeeded()
    val started = DriveTransferService.startBatch(
        this,
        DriveTransferService.JobRequest(
            token = token,
            account = account,
            root = storageRoot().canonicalFile,
            targets = targets,
            extraNotes = extraNotes,
            tokenRefresher = { refreshDriveTokenSync() },
            promptDeleteAfterVerify = promptDelete,
            goalHandoff = goalHandoff
        )
    )
    if (!started) {
        setStatus(DriveTransferService.lastStartError ?: "Could not start upload")
    } else if (selectionFolders != null) {
        // The selection was handed to the upload, so it leaves the selection; otherwise the bar
        // follows you into Files and the next tap adds to an upload that already started.
        // Other uploads (Resume, goal handoff, Upload all shown) leave the selection alone.
        targets.forEach { selected.remove(it.item.path) }
        selectedFolders.removeAll(selectionFolders.toSet())
    }
    openDrivePage()
}

internal fun RecoveryActivity.resumePendingEntries(entries: List<OffloadJournal.Entry>) {
    if (DriveTransferService.isRunning()) {
        setStatus("An upload is already running")
        openDrivePage()
        return
    }
    val apiPending = entries.filter { it.isPending && isDirectDriveReceipt(it) }
    if (apiPending.isEmpty()) {
        setStatus("No pending uploads to resume")
        return
    }
    if (!mutationReady()) return
    driveAuthorize { token ->
        runLaneTask(TaskLane.MUTATION, "Preparing resume…") { _ ->
            val client = DriveOffload(token, offloadJournal, tokenRefresher = { refreshDriveTokenSync() })
            activeDriveClient = client
            try {
                val account = client.account()
                offloadJournal.saveAccount(account)
                val matching = apiPending.filter { it.account == account.id }
                require(matching.isNotEmpty()) {
                    "Pending uploads belong to another Google account. Switch account or start a new upload."
                }
                val base = storageRoot().canonicalFile
                val validTargets = ArrayList<DriveOffload.TransferTarget>()
                val rejected = ArrayList<String>()
                for (entry in matching) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val rawItem = Recovery.Item(File(base, entry.path), entry.path, entry.bytes, entry.modified)
                    val (okItems, errs, _) = preflightForDrive(listOf(rawItem))
                    if (okItems.isNotEmpty()) {
                        // Preserve each entry's exact persisted destination and subfolder setting!
                        validTargets.add(
                            DriveOffload.TransferTarget(
                                item = okItems.first(),
                                destinationFolderId = entry.destFolderId,
                                destinationFolderName = entry.destFolderName,
                                mirrorFolders = entry.mirrorFolders
                            )
                        )
                    } else {
                        val errMsg = errs.firstOrNull()?.substringAfter(" · ") ?: "File changed or missing"
                        rejected.add("${entry.path} · $errMsg")
                        offloadJournal.save(
                            entry.copy(
                                status = OffloadJournal.Status.FAILED,
                                lastError = errMsg,
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                    }
                }
                val updated = offloadJournal.allReceipts()
                ui {
                    driveAccount = account
                    receipts = updated
                    if (validTargets.isEmpty()) {
                        render(false)
                        setStatus("No unchanged local files to resume")
                        UiKit.showPlainDialog(
                            context = this,
                            title = "Cannot resume",
                            summary = "The files in this queue changed or are no longer on this device.",
                            details = rejected.take(20).joinToString("\n").ifBlank { null },
                            positiveLabel = "OK"
                        )
                    } else {
                        uploadDriveTargets(
                            token = token,
                            account = account,
                            targets = validTargets,
                            extraNotes = rejected,
                            promptDelete = DriveDestinationStore.promptDeleteAfterVerify(this)
                        )
                    }
                }
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                ui { handleDriveError(e) }
            } finally {
                activeDriveClient = null
            }
        }
    }
}
