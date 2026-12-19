package com.issisx.filemanager

import android.media.MediaScannerConnection
import com.issisx.filemanager.RecoveryActivity.ScanMode
import com.issisx.filemanager.RecoveryActivity.TaskLane
import java.io.File

internal fun RecoveryActivity.confirmDriveRemoval(entries: List<OffloadJournal.Entry>) {
    if (!mutationReady()) return
    val eligible = entries.filter { it.isReadyForRemoval && isDirectDriveReceipt(it) }
    if (eligible.isEmpty()) {
        setStatus("No verified backups ready for local deletion")
        return
    }
    val totalBytes = eligible.sumOf { it.bytes }
    val summary = "Delete ${UiKit.plural(eligible.size, "local file")} (${bytes(totalBytes)}) from this device?\n\n" +
        "Each file is verified again against Google Drive before its local copy is permanently removed."
    val listDetail = eligible.take(100).joinToString("\n") { "${it.path} · ${bytes(it.bytes)} → ${it.destinationSummary()}" } +
        if (eligible.size > 100) "\n+${eligible.size - 100} more" else ""
    UiKit.showPlainDialog(
        context = this,
        title = "Delete local copies",
        summary = summary,
        details = listDetail,
        positiveLabel = "Verify & delete local",
        onPositive = {
            driveAuthorize { token -> removeVerifiedReceipts(token, eligible) }
        },
        negativeLabel = "Keep local copies",
        dangerPositive = true
    )
}

internal fun RecoveryActivity.removeVerifiedReceipts(token: String, entries: List<OffloadJournal.Entry>) {
    runLaneTask(TaskLane.MUTATION, "Verifying backups on Google Drive…") { progress ->
        val apiEntries = entries.filter(::isDirectDriveReceipt)
        require(apiEntries.isNotEmpty()) { "No verified Google Drive backups selected" }
        val apiClient = DriveOffload(token, offloadJournal, tokenRefresher = { refreshDriveTokenSync() })
        activeDriveClient = apiClient
        try {
            val connectedAccount = apiClient.account()
            offloadJournal.saveAccount(connectedAccount)
            val matchingApi = apiEntries.filter { it.account == connectedAccount.id }
            if (matchingApi.isEmpty()) {
                error("Signed in as ${connectedAccount.email}, which does not match these backups. Local files were kept.")
            }

            val skippedAccount = apiEntries.size - matchingApi.size
            val removed = HashSet<String>()
            val errors = ArrayList<String>()
            var freedBytes = 0L
            var attempted = 0
            if (skippedAccount > 0) errors.add("$skippedAccount backup(s) belong to another Google account and were skipped.")

            for (entry in matchingApi) {
                if (Thread.currentThread().isInterrupted || !granted()) break
                attempted++
                progress("Verifying $attempted of ${matchingApi.size} · ${entry.path.substringAfterLast('/')}")
                try {
                    val base = storageRoot().canonicalFile
                    val item = Recovery.Item(File(base, entry.path), entry.path, entry.bytes, entry.modified)
                    val change = apiClient.removeVerified(base, connectedAccount, item, entry)
                    removed.add(entry.path)
                    freedBytes += entry.bytes
                    val interrupted = Thread.interrupted()
                    try {
                        try {
                            offloadJournal.save(
                                entry.copy(
                                    removed = true,
                                    status = OffloadJournal.Status.REMOVED,
                                    lastError = "",
                                    updatedAt = System.currentTimeMillis()
                                )
                            )
                        } finally {
                            files.recordChange(change)
                        }
                    } finally {
                        if (interrupted) Thread.currentThread().interrupt()
                    }
                    android.media.MediaScannerConnection.scanFile(this, arrayOf(item.file.absolutePath), null, null)
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    val detail = if (entry.path in removed) "Deleted locally; history update failed"
                    else (e.message ?: "Verification failed; local file kept").take(220)
                    errors.add("${entry.path} · $detail")
                    if (e is DriveOffload.DriveException && e.stopsBatch) break
                }
            }
            Thread.interrupted()
            val saved = offloadJournal.allReceipts()
            ui {
                driveAccount = connectedAccount
                cancelSearch()
                removed.forEach { selected.remove(it) }
                localHits = localHits.filterNot { it.item.path in removed }
                contentMatches = contentMatches.filterNot { it.item.path in removed }
                aiGroups = emptyList()
                cleanupGroups = emptyList()
                cleanupReviews.clear()
                openedGroup = null
                duplicates = null
                receipts = saved
                invalidateBrowse()
                refreshCatalogView()
                if (removed.isNotEmpty() && !analyzing) scan(if (errors.isNotEmpty()) ScanMode.CHECK else ScanMode.CONTINUE)
                val headline = "Deleted ${removed.size} local ${if (removed.size == 1) "file" else "files"} · ${bytes(freedBytes)} freed"
                showResult(headline)
                render(false)
                val summary = buildString {
                    append(headline)
                    append("\nGoogle Drive account: ").append(connectedAccount.email)
                    val notAttempted = matchingApi.size - attempted
                    if (notAttempted > 0) append("\nNot checked: ").append(notAttempted)
                    if (errors.isNotEmpty()) append("\nKept locally (${errors.size}): open Details to review.")
                }
                UiKit.showPlainDialog(
                    context = this,
                    title = "Local cleanup complete",
                    summary = summary,
                    details = errors.take(100).joinToString("\n").ifBlank { null },
                    positiveLabel = "Done"
                )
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
