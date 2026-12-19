package com.issisx.filemanager

import android.content.Intent
import android.net.Uri
import com.issisx.filemanager.RecoveryActivity.TaskLane

internal fun RecoveryActivity.loadLocalReceipts(reconcile: Boolean) {
    browseWorker.submit {
        try {
            if (reconcile) offloadJournal.reconcileInterrupted()
            val saved = offloadJournal.allReceipts()
            ui {
                receipts = saved
                if (page == "Drive") render(false)
            }
        } catch (_: Exception) {
        }
    }
}

/** Updates live banner and Transfers live card IN PLACE without destroying/rebuilding views on progress ticks. */
internal fun RecoveryActivity.onDriveServiceState(next: DriveTransferService.ProgressState) {
    if (isDestroyed || isFinishing) return
    val prevRunning = driveTransferState.running
    val prevIndex = driveTransferState.currentIndex
    driveTransferState = next
    next.lastAccount?.let { driveAccount = it }
    refreshLiveDriveBanner()

    if (next.running) {
        // Uploads wait on the network and indexing reads on the CPU, so both keep going.
        if (page == "Drive") {
            val cardHolder = liveDriveCard
            if (cardHolder != null && prevRunning) {
                // In-place update: zero layout rebuilds, zero scroll jump, zero flicker!
                cardHolder.bind(next)
                // A new file starting changes which row reads "Uploading" and the last one is now
                // backed up, so re-read the rows from the journal then (once per file, not per tick).
                if (next.currentIndex != prevIndex) loadLocalReceipts(reconcile = false)
            } else {
                // Transition from idle -> running while on Transfers page: render once to attach LiveCardHolder.
                render(false)
            }
        }
        refreshWork()
    } else if (prevRunning || next.resultSequence > handledDriveResultSeq) {
        val showDialog = next.resultSequence > handledDriveResultSeq && next.lastResult != null
        handledDriveResultSeq = next.resultSequence
        setStatus(next.stage)
        browseWorker.submit {
            val saved = try { offloadJournal.allReceipts() } catch (_: Exception) { receipts }
            ui {
                receipts = saved
                if (page == "Drive") render(false)
                if (showDialog) {
                    DriveFlowUi.showCompletionDialog(this, next, saved) { newlyVerified ->
                        confirmDriveRemoval(newlyVerified)
                    }
                }
                scheduleAutomaticIndex()
            }
        }
    }
}

internal fun RecoveryActivity.isDirectDriveReceipt(entry: OffloadJournal.Entry): Boolean =
    entry.account != "saf_copy_only" &&
        entry.account != "android_document_provider" &&
        !entry.remote.startsWith("content://")

internal fun RecoveryActivity.connectDriveAccount() {
    driveAuthorize { token ->
        runLaneTask(TaskLane.MUTATION, "Connecting Google Drive…") { _ ->
            val client = DriveOffload(token, offloadJournal, tokenRefresher = { refreshDriveTokenSync() })
            activeDriveClient = client
            try {
                val account = client.account()
                offloadJournal.saveAccount(account)
                val saved = offloadJournal.allReceipts()
                ui {
                    driveAccount = account
                    receipts = saved
                    page = "Drive"
                    limit = 80
                    render()
                    val avail = account.quotaAvailable?.let { " · ${bytes(it)} free" } ?: ""
                    setStatus("Connected as ${account.email}$avail")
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

internal fun RecoveryActivity.openRemoteReceiptCopy(entry: OffloadJournal.Entry) {
    try {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://drive.google.com/open?id=" + Uri.encode(entry.remote))))
    } catch (_: Exception) {
        setStatus("Could not open link directly; check Google Drive")
    }
}
