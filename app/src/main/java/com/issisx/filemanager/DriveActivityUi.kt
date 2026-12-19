package com.issisx.filemanager

internal fun RecoveryActivity.refreshLiveDriveBanner() {
    if (!isLiveDriveBannerInitializedForUi()) return
    liveDriveBanner.bind(driveTransferState, visibleOnCurrentPage = page != "Drive")
}

internal fun RecoveryActivity.openDrivePage() {
    page = "Drive"
    openedGroup = null
    groupParent = null
    limit = 80
    render()
    loadLocalReceipts(reconcile = false)
}

internal fun RecoveryActivity.drivePage() {
    val directReceipts = receipts.filter(::isDirectDriveReceipt)
    liveDriveCard = DriveFlowUi.renderTransfersPage(
        activity = this,
        parent = content,
        live = driveTransferState,
        driveAccount = driveAccount,
        receipts = directReceipts,
        selectedCount = selected.size + selectedFolders.size,
        limit = limit,
        onConnectAccount = { connectDriveAccount() },
        onUploadSelected = { startOffloadSelection() },
        onResumeEntries = { resumePendingEntries(it) },
        onRemovePending = { entry ->
            if (DriveTransferService.isRunning()) {
                setStatus("Pause the active upload before editing the queue")
            } else {
                browseWorker.submit {
                    offloadJournal.removePending(entry)
                    loadLocalReceipts(false)
                }
            }
        },
        onConfirmRemoval = { confirmDriveRemoval(it) },
        onOpenInDrive = { openRemoteReceiptCopy(it) },
        onClearRemoved = { count ->
            val d = UiKit.dialogBuilder(this)
                .setTitle("Clear history")
                .setMessage("Remove ${UiKit.plural(count, "already-freed entry", "already-freed entries")} from this list? Your backups on Google Drive stay untouched.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear") { _, _ ->
                    browseWorker.submit {
                        offloadJournal.clearRemoved()
                        loadLocalReceipts(false)
                    }
                }
                .create()
            d.show()
            UiKit.styleDialog(this, d)
        },
        onLoadMore = { limit += 80; render(false) }
    )
}
