package com.issisx.filemanager

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.ExecutorService

/**
 * Cohesive Google Drive API UI:
 * - Integrated Drive folder browser with navigation, folder creation, recent destinations,
 *   account/quota confirmation, and optional source-folder mirroring.
 * - Zero-flicker in-place live transfer progress banner & Transfers-tab live card.
 * - Plain-language Transfers page, completion summary, verified local deletion, and error dialogs
 *   with technical diagnostics tucked behind collapsible Details.
 */
object DriveFlowUi {
    /** An upload error in words a person can act on. Unknown errors keep a short form of the original. */
    fun plainUploadError(raw: String): String {
        val m = raw.trim()
        val low = m.lowercase()
        return when {
            m.isEmpty() -> "Upload failed. Tap Retry."
            "quota" in low || "storagequotaexceeded" in low -> "Google Drive is full. Free space in Drive, then retry."
            "401" in low || "unauthorized" in low || "invalid_grant" in low || "token" in low && "expired" in low ->
                "Google sign-in expired. Sign in again, then retry."
            "403" in low || "forbidden" in low || "insufficient" in low -> "Google did not allow this upload. Choose the folder again, then retry."
            "404" in low || "not found" in low && "file" !in low -> "The Drive folder is gone. Choose another folder."
            "unknownhost" in low || "unable to resolve" in low || "timeout" in low || "timed out" in low || "network" in low ->
                "No internet connection. It will retry when you're back online."
            "enoent" in low || "no such file" in low || "filenotfound" in low -> "The file was moved or deleted on this phone."
            "changed while" in low || "modified during" in low -> "The file changed during upload. Retry to send the new version."
            else -> if (m.length > 140) m.take(137) + "…" else m
        }
    }


    /** Live banner shown at the top of non-Transfer pages during an active upload (updated in place). */
    /**
     * Upload progress on every page but Transfers: one slim line (percent, speed, time left, Pause)
     * over a thin bar. Tapping it opens Transfers, which has the destination and file details.
     */
    class LiveBannerHolder(private val activity: Activity) {
        val root: LinearLayout = UiKit.vertical(activity).apply {
            background = UiKit.rippleRound(activity, UiKit.RAISED, 6, UiKit.ACCENT)
            setPadding(UiKit.dp(activity, 10), 0, UiKit.dp(activity, 2), UiKit.dp(activity, 4))
            visibility = View.GONE
            contentDescription = "Upload in progress. Open Transfers"
        }
        private val titleView: TextView
        private val rateView: TextView
        private val bar: ProgressBar
        private val line: LinearLayout

        init {
            line = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
            line.addView(
                UiKit.icon(activity, R.drawable.ic_cloud_outline, UiKit.ACCENT),
                LinearLayout.LayoutParams(UiKit.dp(activity, 16), UiKit.dp(activity, 16)).apply {
                    marginEnd = UiKit.dp(activity, 8)
                }
            )
            titleView = UiKit.label(activity, "Uploading", 12.5f, UiKit.ACCENT, bold = true).apply {
                maxLines = 1
            }
            line.addView(titleView, LinearLayout.LayoutParams(-2, -2))
            rateView = UiKit.label(activity, "", 12f, UiKit.INK).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(UiKit.dp(activity, 6), 0, 0, 0)
            }
            line.addView(rateView, LinearLayout.LayoutParams(0, -2, 1f))
            root.addView(line, LinearLayout.LayoutParams(-1, -2))

            bar = UiKit.progressBar(activity).apply {
                contentDescription = "Google Drive upload progress"
            }
            root.addView(bar, LinearLayout.LayoutParams(-1, UiKit.dp(activity, 3)).apply {
                marginEnd = UiKit.dp(activity, 8)
            })
        }

        fun attachActions(onOpenTransfers: () -> Unit, onPause: () -> Unit) {
            root.setOnClickListener { onOpenTransfers() }
            line.addView(
                UiKit.button(activity, "Pause", primary = false, action = onPause).apply {
                    contentDescription = "Pause upload"
                    setPadding(UiKit.dp(activity, 10), 0, UiKit.dp(activity, 10), 0)
                },
                LinearLayout.LayoutParams(-2, UiKit.dp(activity, 36)).apply { marginStart = UiKit.dp(activity, 4) }
            )
        }

        fun bind(state: DriveTransferService.ProgressState, visibleOnCurrentPage: Boolean) {
            if (!state.running || !visibleOnCurrentPage) {
                root.visibility = View.GONE
                return
            }
            root.visibility = View.VISIBLE
            titleView.text = "Uploading ${state.batchPercent}%"
            // Time left matters most on one narrow line; the speed shows when there is room.
            val full = state.rateAndEtaLabel(activity)
            rateView.text = if (!UiKit.headerFitsSearch(activity)) full.substringAfter(" · ", full) else full
            val indeterminate = isIndeterminateStage(state)
            if (bar.isIndeterminate != indeterminate) bar.isIndeterminate = indeterminate
            if (!indeterminate) bar.progress = state.batchPercent
        }
    }

    /** Live upload card rendered inside the Transfers tab and updated in place without rebuilding the page. */
    class LiveCardHolder(private val activity: Activity) {
        val root: LinearLayout = UiKit.card(activity, strokeColor = UiKit.ACCENT, fillColor = UiKit.RAISED)
        private val headingView: TextView
        private val rateView: TextView
        private val destinationView: TextView
        private val fileLineView: TextView
        private val batchLineView: TextView
        private val bar: ProgressBar

        init {
            val top = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
            headingView = UiKit.label(activity, "Uploading to Google Drive", 15f, UiKit.ACCENT, bold = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            top.addView(headingView, LinearLayout.LayoutParams(0, -2, 1f))
            rateView = UiKit.label(activity, "", 12f, UiKit.INK, bold = true).apply {
                maxLines = 1
                setPadding(UiKit.dp(activity, 8), 0, 0, 0)
            }
            top.addView(rateView)
            root.addView(top)

            destinationView = UiKit.label(activity, "", 12.5f, UiKit.INK, bold = true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(0, UiKit.dp(activity, 4), 0, 0)
            }
            root.addView(destinationView)

            fileLineView = UiKit.label(activity, "", 12.5f, UiKit.INK).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(0, UiKit.dp(activity, 4), 0, UiKit.dp(activity, 4))
            }
            root.addView(fileLineView)

            batchLineView = UiKit.label(activity, "", 11.5f, UiKit.MUTED).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(0, 0, 0, UiKit.dp(activity, 8))
            }
            root.addView(batchLineView)

            bar = UiKit.progressBar(activity).apply {
                contentDescription = "Active Google Drive upload progress"
            }
            root.addView(bar, LinearLayout.LayoutParams(-1, UiKit.dp(activity, 8)).apply {
                bottomMargin = UiKit.dp(activity, 10)
            })

            root.addView(
                UiKit.button(activity, "Pause upload", primary = false) {
                    DriveTransferService.requestPause()
                },
                LinearLayout.LayoutParams(-1, UiKit.dp(activity, UiKit.CONTROL))
            )
        }

        fun bind(state: DriveTransferService.ProgressState) {
            headingView.text = "Uploading · ${state.batchPercent}%"
            rateView.text = state.rateAndEtaLabel(activity)
            val dest = state.destinationLabel.ifBlank { "My Drive" }
            destinationView.text = "Destination: $dest"
            fileLineView.text = formatFileProgressLine(activity, state)
            batchLineView.text = buildString {
                if (state.batchTotal > 0L) {
                    append(UiKit.formatBytes(activity, state.batchSent))
                    append(" of ")
                    append(UiKit.formatBytes(activity, state.batchTotal))
                }
                if (state.accountEmail.isNotBlank()) {
                    if (isNotEmpty()) append(" · ")
                    append(state.accountEmail)
                }
            }
            batchLineView.visibility = if (batchLineView.text.isNotBlank()) View.VISIBLE else View.GONE
            val indeterminate = isIndeterminateStage(state)
            if (bar.isIndeterminate != indeterminate) bar.isIndeterminate = indeterminate
            if (!indeterminate) bar.progress = state.batchPercent
        }
    }

    private fun isIndeterminateStage(state: DriveTransferService.ProgressState): Boolean =
        state.batchTotal == 0L || (state.batchSent == 0L && (state.stage.startsWith("Starting") || state.stage.startsWith("Checking")))

    private fun formatFileProgressLine(activity: Activity, state: DriveTransferService.ProgressState): String {
        val idx = state.currentIndex.coerceAtLeast(1)
        val total = state.totalItems.coerceAtLeast(1)
        return if (state.itemTotal > 0L && state.stage.startsWith("Uploading")) {
            "File $idx of $total · ${state.currentFileName} (${UiKit.formatBytes(activity, state.itemSent)} / ${UiKit.formatBytes(activity, state.itemTotal)})"
        } else {
            "File $idx of $total · ${state.stage}"
        }
    }

    /**
     * Integrated Google Drive folder browser & pre-upload confirmation dialog.
     * Supports browsing folders, navigating up, creating new folders, recent destinations,
     * keeping source subfolders, and confirming account/quota before uploading.
     */
    internal const val FIND_HINT = "Find a folder by name"
    internal const val SHARING_CHECK_FAILED_NOTE =
        "Could not check who can see this folder, so Upload is off. Tap Refresh to try again."
    internal const val SHARED_DEST_NOTE = "This folder is shared: people who can open it will see the uploaded files."

    /** Second line under a folder row, or null for a plain private folder while browsing. */
    internal fun folderSubtitle(folder: DriveOffload.DriveFolder, isSearchResult: Boolean): String? {
        val parts = ArrayList<String>(2)
        if (isSearchResult) parts.add(folder.location?.let { if (it == "Shared with you") it else "in $it" } ?: "in a Drive folder")
        when {
            !folder.ownedByMe -> if (parts.none { it == "Shared with you" }) parts.add("someone else's, shared")
            folder.shared -> parts.add("shared with others")
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    internal fun uploadButtonLabel(destination: String): String {
        val name = destination.substringAfterLast(" / ").trim().ifEmpty { "My Drive" }
        return "Upload to " + if (name.length > 28) name.take(27) + "…" else name
    }

    fun showDestinationBrowserDialog(
        activity: Activity,
        account: DriveOffload.Account,
        items: List<Recovery.Item>,
        extraNotes: List<String>,
        client: DriveOffload,
        journal: OffloadJournal,
        ioExecutor: ExecutorService,
        initialMirror: Boolean,
        initialPromptDelete: Boolean,
        onConfirm: (destinationId: String, destinationName: String, mirrorFolders: Boolean, promptDelete: Boolean) -> Unit
    ): AlertDialog {
        val batchBytes = items.sumOf { it.bytes }
        val existingReceipts = try { journal.receipts(account.id) } catch (_: Exception) { emptyList() }
        var recents = DriveDestinationStore.recentDestinations(activity, account.id)

        // Navigation stack: empty list = My Drive root.
        val pathStack = ArrayList<DriveOffload.DriveFolder>()
        var selectedDestId = ""
        var selectedDestName = "My Drive"
        // Nothing uploads until the person picks a destination in this dialog. An earlier
        // version silently pre-selected the last used folder, so a picker that returned
        // nothing left an old folder in place and files went somewhere else.
        var destinationChosen = false
        // Non-null while the list shows folder-name search results instead of one folder's subfolders.
        var searchTerm: String? = null
        var searchComplete = true
        // Whether people other than this account can see files put in the chosen folder; null = not checked yet.
        var selectedVisibleToOthers: Boolean? = null
        var sharingCheckFailed = false
        var currentFolders = emptyList<DriveOffload.DriveFolder>()
        var loadError: String? = null
        var loadErrorDetail: String? = null
        var loading = true
        var creatingFolder = false
        var loadSeq = 0L
        var createSeq = 0L

        val outer = UiKit.vertical(activity).apply {
            setPadding(UiKit.dp(activity, 14), UiKit.dp(activity, 2), UiKit.dp(activity, 14), UiKit.dp(activity, 6))
            setBackgroundColor(UiKit.BG)
        }

        // 1. Which account receives the files, then what is uploading: plain lines, no card.
        // The account wraps and is never cut short, so two accounts that differ only near the
        // end (same name, other domain) stay distinguishable before Upload.
        outer.addView(UiKit.label(activity, "To ${account.email}", 13f))
        val batchLine = buildString {
            append(items.size).append(if (items.size == 1) " file" else " files")
            append(" · ").append(UiKit.formatBytes(activity, batchBytes))
            account.quotaAvailable?.let { avail ->
                append(" · ").append(UiKit.formatBytes(activity, avail)).append(" free")
            }
        }
        outer.addView(UiKit.label(activity, batchLine, 12.5f, UiKit.MUTED).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })

        val quotaAvail = account.quotaAvailable
        if (quotaAvail != null && batchBytes > quotaAvail) {
            outer.addView(
                UiKit.label(
                    activity,
                    "This upload is larger than your remaining Google Drive space.",
                    12f,
                    UiKit.DANGER,
                    bold = true
                ).apply { setPadding(0, UiKit.dp(activity, 4), 0, 0) }
            )
        }
        if (extraNotes.isNotEmpty()) {
            outer.addView(
                UiKit.label(
                    activity,
                    "${extraNotes.size} changed or unavailable ${if (extraNotes.size == 1) "file was" else "files were"} skipped.",
                    12f,
                    UiKit.MUTED
                ).apply { setPadding(0, UiKit.dp(activity, 4), 0, 0) }
            )
            outer.addView(
                UiKit.expandableDetails(activity, extraNotes.take(30).joinToString("\n"), labelClosed = "Skipped files ▾", labelOpen = "Skipped files ▴"),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiKit.dp(activity, 2) }
            )
        }

        // 2. Quick destinations: chips that wrap instead of running off the edge.
        val quickRow = UiKit.FlowRow(activity, horizontalGapDp = 6, verticalGapDp = 6)
        outer.addView(quickRow, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(activity, 8)
            bottomMargin = UiKit.dp(activity, 8)
        })

        // 3. Folder browser: path and controls on one row, search, the list, then + New folder.
        val browserCard = UiKit.card(activity).apply {
            setPadding(UiKit.dp(activity, 10), UiKit.dp(activity, 6), UiKit.dp(activity, 10), UiKit.dp(activity, 6))
        }
        val browserHead = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        val breadcrumbView = UiKit.label(activity, "My Drive", 14f, UiKit.INK, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
        }
        val upButton = UiKit.button(activity, "Up", primary = false, enabled = false) {}.apply {
            setPadding(UiKit.dp(activity, 10), 0, UiKit.dp(activity, 10), 0)
        }
        val refreshButton = UiKit.button(activity, "Refresh", primary = false) {}.apply {
            setPadding(UiKit.dp(activity, 10), 0, UiKit.dp(activity, 10), 0)
        }
        browserHead.addView(breadcrumbView, LinearLayout.LayoutParams(0, -2, 1f))
        browserHead.addView(upButton, LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL)).apply { marginStart = UiKit.dp(activity, 4) })
        browserHead.addView(refreshButton, LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL)).apply { marginStart = UiKit.dp(activity, 2) })
        browserCard.addView(browserHead)

        val findRow = UiKit.horizontal(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiKit.dp(activity, 4), 0, UiKit.dp(activity, 4))
        }
        val findInput = UiKit.styledInput(activity, FIND_HINT).apply {
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            contentDescription = FIND_HINT
            setPadding(UiKit.dp(activity, 12), 0, UiKit.dp(activity, 12), 0)
        }
        val findButton = UiKit.button(activity, "Find", primary = false) {}.apply {
            setPadding(UiKit.dp(activity, 12), 0, UiKit.dp(activity, 12), 0)
        }
        findRow.addView(findInput, LinearLayout.LayoutParams(0, UiKit.dp(activity, UiKit.CONTROL), 1f))
        findRow.addView(findButton, LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL)).apply { marginStart = UiKit.dp(activity, 6) })
        browserCard.addView(findRow)

        val folderListContainer = UiKit.vertical(activity)
        browserCard.addView(folderListContainer)
        val newFolderButton = UiKit.button(activity, "+ New folder", primary = false) {}.apply {
            setPadding(UiKit.dp(activity, 8), 0, UiKit.dp(activity, 8), 0)
        }
        browserCard.addView(newFolderButton, LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL)))
        outer.addView(browserCard, LinearLayout.LayoutParams(-1, -2))

        // 4. Destination and options: plain section under the list, no card.
        val confirmDestView = UiKit.label(activity, "", 13.5f, UiKit.ACCENT, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setPadding(0, UiKit.dp(activity, 10), 0, 0)
        }
        val confirmNoteView = UiKit.label(activity, "", 12f, UiKit.MUTED).apply {
            setPadding(0, UiKit.dp(activity, 2), 0, UiKit.dp(activity, 2))
        }
        outer.addView(confirmDestView)
        outer.addView(confirmNoteView)

        val mirrorBox = CheckBox(activity).apply {
            text = "Keep source subfolders"
            isChecked = initialMirror
            setTextColor(UiKit.INK)
            textSize = 13f
            minHeight = UiKit.dp(activity, UiKit.CONTROL)
            buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
        }
        val moveBox = CheckBox(activity).apply {
            text = "Offer to delete local copies after backup is verified"
            isChecked = initialPromptDelete
            setTextColor(UiKit.INK)
            textSize = 13f
            minHeight = UiKit.dp(activity, UiKit.CONTROL)
            buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
        }
        outer.addView(mirrorBox)
        outer.addView(moveBox)

        val dialogHolder = arrayOfNulls<AlertDialog>(1)

        // Upload stays off until it is known who can see the chosen folder (My Drive itself is private).
        fun canUpload(): Boolean =
            destinationChosen && !creatingFolder && (selectedDestId.isEmpty() || selectedVisibleToOthers != null)

        fun updateDestinationSummary() {
            val mirror = mirrorBox.isChecked
            val baseDest = if (selectedDestId.isEmpty()) "My Drive" else selectedDestName
            dialogHolder[0]?.getButton(AlertDialog.BUTTON_POSITIVE)?.let { pos ->
                pos.text = if (destinationChosen) uploadButtonLabel(baseDest) else "Upload"
                UiKit.applyEnabledState(pos, canUpload())
            }
            if (!destinationChosen) {
                confirmDestView.text = "Destination: not chosen yet"
                confirmNoteView.text = "Pick a folder above, or Find any Drive folder by name."
                return
            }
            confirmDestView.text = if (mirror) {
                if (selectedDestId.isEmpty()) "Destination: My Drive / ${DriveOffload.OFFLOAD_ROOT_FOLDER} / source subfolders"
                else "Destination: $baseDest / source subfolders"
            } else {
                "Destination: $baseDest"
            }

            val matching = existingReceipts.filter {
                !it.hasUnknownDestination && it.destFolderId == selectedDestId && it.mirrorFolders == mirror
            }
                .associateBy { Triple(it.path, it.bytes, it.modified) }
            val resumable = items.count {
                val e = matching[Triple(it.path, it.bytes, it.modified)]
                e != null && e.isPending && e.bytesUploaded > 0L
            }
            val alreadyVerified = items.count {
                val e = matching[Triple(it.path, it.bytes, it.modified)]
                e != null && e.isReadyForRemoval
            }
            val sharedDest = selectedDestId.isNotEmpty() && selectedVisibleToOthers == true
            val sharingUnknown = selectedDestId.isNotEmpty() && selectedVisibleToOthers == null
            confirmNoteView.setTextColor(if (sharedDest || (sharingUnknown && sharingCheckFailed)) UiKit.DANGER else UiKit.MUTED)
            if (sharingUnknown) {
                confirmNoteView.text = if (sharingCheckFailed) SHARING_CHECK_FAILED_NOTE else "Checking who can see this folder…"
                return
            }
            confirmNoteView.text = buildString {
                if (sharedDest) append(SHARED_DEST_NOTE).append(' ')
                if (resumable > 0) append("$resumable ${if (resumable == 1) "file" else "files"} will resume where left off. ")
                if (alreadyVerified > 0) append("$alreadyVerified ${if (alreadyVerified == 1) "file is" else "files are"} already backed up to this folder and will be re-checked. ")
                append("Uploads run in the background. Nothing on your phone is deleted automatically.")
            }
        }

        lateinit var loadCurrentFolder: (Boolean) -> Unit
        lateinit var runFolderSearch: (String) -> Unit
        lateinit var renderQuickChips: () -> Unit

        fun renderFolderList() {
            val term = searchTerm
            breadcrumbView.text = when {
                term != null -> "Search results"
                pathStack.isEmpty() -> "My Drive"
                // A folder reached by search or a recent chip: its full path above it is not known.
                pathStack.first().parentId != null -> "… › " + pathStack.joinToString(" › ") { it.name }
                else -> "My Drive › " + pathStack.joinToString(" › ") { it.name }
            }
            val controlsBusy = creatingFolder
            UiKit.applyEnabledState(upButton, (term != null || pathStack.isNotEmpty()) && !loading && !controlsBusy)
            upButton.text = if (term != null) "Back" else "Up"
            UiKit.applyEnabledState(newFolderButton, term == null && !loading && !controlsBusy)
            newFolderButton.visibility = if (term == null) View.VISIBLE else View.GONE
            UiKit.applyEnabledState(refreshButton, !loading && !controlsBusy)
            UiKit.applyEnabledState(findButton, !loading && !controlsBusy)
            for (i in 0 until quickRow.childCount) {
                UiKit.applyEnabledState(quickRow.getChildAt(i), !controlsBusy)
            }
            dialogHolder[0]?.getButton(AlertDialog.BUTTON_POSITIVE)?.let { pos ->
                UiKit.applyEnabledState(pos, canUpload())
            }

            folderListContainer.removeAllViews()
            when {
                creatingFolder -> {
                    folderListContainer.addView(UiKit.loadingRow(activity, "Creating Google Drive folder…"))
                }
                loading -> {
                    folderListContainer.addView(
                        UiKit.loadingRow(activity, if (term != null) "Searching your Drive folders…" else "Loading Google Drive folders…")
                    )
                }
                loadError != null -> {
                    folderListContainer.addView(
                        UiKit.label(activity, loadError!!, 12.5f, UiKit.DANGER).apply {
                            setPadding(0, UiKit.dp(activity, 4), 0, UiKit.dp(activity, 8))
                        }
                    )
                    folderListContainer.addView(
                        UiKit.button(activity, "Retry", primary = false) { loadCurrentFolder(false) },
                        LinearLayout.LayoutParams(-1, UiKit.dp(activity, UiKit.CONTROL))
                    )
                    if (!loadErrorDetail.isNullOrBlank()) {
                        folderListContainer.addView(
                            UiKit.expandableDetails(activity, loadErrorDetail!!),
                            LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiKit.dp(activity, 6) }
                        )
                    }
                }
                currentFolders.isEmpty() -> {
                    val emptyCopy = when {
                        term != null && !searchComplete -> "None of your first 20,000 Drive folders has \u201c$term\u201d in its name. Try a longer part of the name."
                        term != null -> "No Drive folder name contains \u201c$term\u201d. Check the spelling or try part of the name."
                        pathStack.isEmpty() -> "No folders in My Drive yet. Upload directly into My Drive or tap + New folder."
                        else -> "No folders inside this one. You can upload here."
                    }
                    folderListContainer.addView(
                        UiKit.label(
                            activity,
                            emptyCopy,
                            12.5f,
                            UiKit.MUTED
                        ).apply { setPadding(0, UiKit.dp(activity, 6), 0, UiKit.dp(activity, 4)) }
                    )
                }
                else -> {
                    if (term != null && !searchComplete) {
                        folderListContainer.addView(
                            UiKit.label(activity, "Searched your first 20,000 Drive folders.", 12f, UiKit.MUTED).apply {
                                setPadding(0, 0, 0, UiKit.dp(activity, 6))
                            }
                        )
                    }
                    currentFolders.forEachIndexed { idx, folder ->
                        val row = UiKit.horizontal(activity).apply {
                            gravity = Gravity.CENTER_VERTICAL
                            minimumHeight = UiKit.dp(activity, UiKit.CONTROL)
                            setPadding(UiKit.dp(activity, 4), UiKit.dp(activity, 3), UiKit.dp(activity, 4), UiKit.dp(activity, 3))
                            background = UiKit.rippleRound(activity, if (selectedDestId == folder.id) UiKit.RAISED else UiKit.SURFACE, 8)
                        }
                        row.addView(
                            UiKit.iconBadge(activity, R.drawable.ic_folder_outline, UiKit.FOLDER_TINT, 28),
                            LinearLayout.LayoutParams(UiKit.dp(activity, 28), UiKit.dp(activity, 28)).apply { marginEnd = UiKit.dp(activity, 10) }
                        )
                        val nameLabel = UiKit.label(activity, folder.name, 14f, UiKit.INK, bold = selectedDestId == folder.id).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        }
                        // Search results say where each folder sits, so same-named folders can be told apart,
                        // and any folder other people can see says so before it is chosen.
                        val subtitle = folderSubtitle(folder, isSearchResult = term != null)
                        if (subtitle == null) {
                            row.addView(nameLabel, LinearLayout.LayoutParams(0, -2, 1f))
                        } else {
                            val rowText = UiKit.vertical(activity)
                            rowText.addView(nameLabel)
                            rowText.addView(
                                UiKit.label(activity, subtitle, 12f, if (folder.visibleToOthers) UiKit.DANGER else UiKit.MUTED).apply {
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                }
                            )
                            row.addView(rowText, LinearLayout.LayoutParams(0, -2, 1f))
                        }
                        row.addView(UiKit.label(activity, "›", 18f, UiKit.MUTED).apply {
                            setPadding(UiKit.dp(activity, 8), 0, UiKit.dp(activity, 4), 0)
                        })
                        row.setOnClickListener {
                            if (loading || creatingFolder) return@setOnClickListener
                            if (searchTerm != null) {
                                // A search result: open it as the top of a new path.
                                searchTerm = null
                                findInput.setText("")
                                pathStack.clear()
                                pathStack.add(folder)
                                DriveDestinationStore.recordDestination(activity, account.id, folder.id, folder.name)
                            } else {
                                pathStack.add(folder)
                            }
                            selectedDestId = folder.id
                            selectedDestName = pathStack.joinToString(" / ") { it.name }
                            // One gate for every destination: sharing comes only from the fresh read in loadCurrentFolder.
                            selectedVisibleToOthers = null
                            sharingCheckFailed = false
                            destinationChosen = true
                            renderQuickChips()
                            updateDestinationSummary()
                            loadCurrentFolder(false)
                        }
                        folderListContainer.addView(row, LinearLayout.LayoutParams(-1, -2))
                        if (idx < currentFolders.lastIndex) {
                            folderListContainer.addView(
                                UiKit.divider(activity),
                                LinearLayout.LayoutParams(-1, UiKit.dp(activity, 1)).apply { marginStart = UiKit.dp(activity, UiKit.CONTROL) }
                            )
                        }
                    }
                }
            }
        }

        renderQuickChips = {
            recents = DriveDestinationStore.recentDestinations(activity, account.id)
            quickRow.removeAllViews()
            fun addChip(label: String, isSelected: Boolean, onClick: () -> Unit) {
                val c = UiKit.chip(activity, label, isSelected) {
                    if (creatingFolder) return@chip
                    onClick()
                }
                UiKit.applyEnabledState(c, !creatingFolder)
                quickRow.addView(c, android.view.ViewGroup.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL)))
            }
            addChip("My Drive", destinationChosen && selectedDestId.isEmpty()) {
                if (creatingFolder) return@addChip
                searchTerm = null
                pathStack.clear()
                selectedDestId = ""
                selectedDestName = "My Drive"
                destinationChosen = true
                renderQuickChips()
                updateDestinationSummary()
                loadCurrentFolder(false)
            }
            val defaultInRecents = recents.firstOrNull { it.name == DriveOffload.OFFLOAD_ROOT_FOLDER && it.id.isNotEmpty() }
            if (defaultInRecents == null) {
                addChip(DriveOffload.OFFLOAD_ROOT_FOLDER, destinationChosen && selectedDestName == DriveOffload.OFFLOAD_ROOT_FOLDER) {
                    if (loading || creatingFolder) return@addChip
                    creatingFolder = true
                    loading = true
                    val seq = ++loadSeq
                    createSeq = seq
                    renderFolderList()
                    ioExecutor.execute {
                        try {
                            val rootFolder = client.ensureDefaultOffloadRoot()
                            val kids = client.listFolders(rootFolder.id)
                            // It may already exist and have been shared in Drive: read its sharing fresh.
                            val rootMeta = runCatching { client.getFolder(rootFolder.id) }.getOrNull()
                            activity.runOnUiThread {
                                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                                if (seq == createSeq) creatingFolder = false
                                if (seq != loadSeq) {
                                    renderFolderList()
                                    return@runOnUiThread
                                }
                                loading = false
                                loadError = null
                                loadErrorDetail = null
                                pathStack.clear()
                                pathStack.add(rootFolder)
                                selectedDestId = rootFolder.id
                                selectedVisibleToOthers = rootMeta?.visibleToOthers
                                sharingCheckFailed = rootMeta == null
                                selectedDestName = rootFolder.name
                                destinationChosen = true
                                searchTerm = null
                                currentFolders = kids
                                renderQuickChips()
                                updateDestinationSummary()
                                renderFolderList()
                            }
                        } catch (e: Exception) {
                            activity.runOnUiThread {
                                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                                if (seq == createSeq) creatingFolder = false
                                if (seq != loadSeq) {
                                    renderFolderList()
                                    return@runOnUiThread
                                }
                                loading = false
                                loadError = e.message ?: "Could not open ${DriveOffload.OFFLOAD_ROOT_FOLDER}"
                                loadErrorDetail = (e as? DriveOffload.DriveException)?.technicalDetail
                                renderFolderList()
                            }
                        }
                    }
                }
            }
            // A few recents keep the chips to a line or two; Find reaches any other folder.
            recents.filter { !it.isRoot }.take(4).forEach { dest ->
                addChip(dest.displayName(), selectedDestId == dest.id) {
                    if (creatingFolder) return@addChip
                    searchTerm = null
                    pathStack.clear()
                    pathStack.add(DriveOffload.DriveFolder(dest.id, dest.displayName(), null))
                    selectedDestId = dest.id
                    selectedVisibleToOthers = null
                    sharingCheckFailed = false
                    selectedDestName = dest.displayName()
                    destinationChosen = true
                    renderQuickChips()
                    updateDestinationSummary()
                    loadCurrentFolder(false)
                }
            }
        }

        runFolderSearch = { term ->
            val seq = ++loadSeq
            searchTerm = term
            loading = true
            loadError = null
            loadErrorDetail = null
            currentFolders = emptyList()
            renderFolderList()
            ioExecutor.execute {
                try {
                    val found = client.searchFolders(term)
                    activity.runOnUiThread {
                        if (seq != loadSeq || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        loading = false
                        searchComplete = found.complete
                        currentFolders = found.folders
                        renderFolderList()
                    }
                } catch (e: Exception) {
                    activity.runOnUiThread {
                        if (seq != loadSeq || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        loading = false
                        loadError = e.message ?: "Could not search Drive folders"
                        loadErrorDetail = (e as? DriveOffload.DriveException)?.technicalDetail
                        renderFolderList()
                    }
                }
            }
        }

        loadCurrentFolder = { silent ->
            val seq = ++loadSeq
            searchTerm = null
            if (sharingCheckFailed) {
                sharingCheckFailed = false
                updateDestinationSummary()
            }
            val targetParentId = pathStack.lastOrNull()?.id
            if (!silent) {
                loading = true
                loadError = null
                loadErrorDetail = null
                renderFolderList()
            }
            ioExecutor.execute {
                try {
                    val folders = client.listFolders(targetParentId)
                    // Recheck who can see the open folder: recents and new folders carry no sharing flags.
                    val openFolder = targetParentId?.let { id -> runCatching { client.getFolder(id) }.getOrNull() }
                    val checkFailed = targetParentId != null && openFolder == null
                    activity.runOnUiThread {
                        if (seq != loadSeq || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        loading = false
                        loadError = null
                        loadErrorDetail = null
                        currentFolders = folders
                        if (targetParentId == selectedDestId) {
                            if (openFolder != null) selectedVisibleToOthers = openFolder.visibleToOthers
                            sharingCheckFailed = checkFailed && selectedVisibleToOthers == null
                            updateDestinationSummary()
                        }
                        renderFolderList()
                    }
                } catch (e: Exception) {
                    activity.runOnUiThread {
                        if (seq != loadSeq || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        loading = false
                        loadError = e.message ?: "Could not load Drive folders"
                        loadErrorDetail = (e as? DriveOffload.DriveException)?.technicalDetail
                        if (targetParentId == selectedDestId && selectedVisibleToOthers == null) {
                            sharingCheckFailed = true
                            updateDestinationSummary()
                        }
                        renderFolderList()
                    }
                }
            }
        }

        upButton.setOnClickListener {
            if (loading || creatingFolder) return@setOnClickListener
            if (searchTerm != null) {
                // Back from search results to the folder that was open before.
                searchTerm = null
                loadCurrentFolder(false)
                return@setOnClickListener
            }
            if (pathStack.isEmpty()) return@setOnClickListener
            pathStack.removeAt(pathStack.lastIndex)
            val top = pathStack.lastOrNull()
            selectedDestId = top?.id.orEmpty()
            selectedVisibleToOthers = null
            sharingCheckFailed = false
            destinationChosen = true
            selectedDestName = if (pathStack.isEmpty()) "My Drive" else pathStack.joinToString(" / ") { it.name }
            renderQuickChips()
            updateDestinationSummary()
            loadCurrentFolder(false)
        }

        refreshButton.setOnClickListener {
            if (loading || creatingFolder) return@setOnClickListener
            val term = searchTerm
            if (term != null) {
                // Refresh means read Drive again, not reuse the folder list from the last search.
                client.clearFolderIndex()
                runFolderSearch(term)
            } else {
                loadCurrentFolder(false)
            }
        }

        val startSearch = {
            val term = findInput.text.toString().trim()
            if (term.isEmpty()) {
                findInput.error = "Type part of a folder name"
            } else if (!loading && !creatingFolder) {
                findInput.error = null
                (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                    ?.hideSoftInputFromWindow(findInput.windowToken, 0)
                runFolderSearch(term)
            }
        }
        findButton.setOnClickListener { startSearch() }
        findInput.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH || enter) {
                startSearch()
                true
            } else {
                false
            }
        }

        newFolderButton.setOnClickListener {
            if (loading || creatingFolder || searchTerm != null) return@setOnClickListener
            val box = UiKit.vertical(activity).apply {
                setPadding(UiKit.dp(activity, 16), UiKit.dp(activity, 10), UiKit.dp(activity, 16), UiKit.dp(activity, 6))
                setBackgroundColor(UiKit.SURFACE)
            }
            val loc = if (pathStack.isEmpty()) "My Drive" else pathStack.joinToString(" / ") { it.name }
            box.addView(UiKit.label(activity, "Create inside $loc", 12f, UiKit.MUTED).apply {
                setPadding(0, 0, 0, UiKit.dp(activity, 8))
            })
            val nameIn = UiKit.styledInput(activity, "Folder name")
            box.addView(nameIn)
            val createDlg = UiKit.dialogBuilder(activity)
                .setTitle("New Drive folder")
                .setView(box)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Create", null)
                .create()
            createDlg.show()
            UiKit.styleDialog(activity, createDlg)
            createDlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = nameIn.text.toString()
                try {
                    StorageToolkit.validateSingleName(raw, "Folder name")
                } catch (e: Exception) {
                    nameIn.error = e.message
                    return@setOnClickListener
                }
                createDlg.dismiss()
                creatingFolder = true
                loading = true
                val parentId = pathStack.lastOrNull()?.id
                val seq = ++loadSeq
                createSeq = seq
                renderFolderList()
                ioExecutor.execute {
                    try {
                        val created = client.createFolder(raw, parentId)
                        val kids = client.listFolders(created.id)
                        // A new folder inherits its parent's sharing: read it fresh like any other destination.
                        val createdMeta = runCatching { client.getFolder(created.id) }.getOrNull()
                        activity.runOnUiThread {
                            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                            if (seq == createSeq) creatingFolder = false
                            if (seq != loadSeq) {
                                renderFolderList()
                                return@runOnUiThread
                            }
                            loading = false
                            loadError = null
                            loadErrorDetail = null
                            pathStack.add(created)
                            selectedDestId = created.id
                            selectedVisibleToOthers = createdMeta?.visibleToOthers
                            sharingCheckFailed = createdMeta == null
                            selectedDestName = pathStack.joinToString(" / ") { it.name }
                            destinationChosen = true
                            currentFolders = kids
                            renderQuickChips()
                            updateDestinationSummary()
                            renderFolderList()
                        }
                    } catch (e: Exception) {
                        activity.runOnUiThread {
                            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                            if (seq == createSeq) creatingFolder = false
                            if (seq != loadSeq) {
                                renderFolderList()
                                return@runOnUiThread
                            }
                            loading = false
                            loadError = e.message ?: "Could not create folder"
                            loadErrorDetail = (e as? DriveOffload.DriveException)?.technicalDetail
                            renderFolderList()
                        }
                    }
                }
            }
        }

        mirrorBox.setOnCheckedChangeListener { _, _ -> updateDestinationSummary() }

        // No pre-selection: recent folders are one tap away as chips, but the person picks.

        renderQuickChips()
        updateDestinationSummary()

        val dialog = UiKit.dialogBuilder(activity)
            .setTitle("Upload to Google Drive")
            .setView(ScrollView(activity).apply { addView(outer) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Upload") { _, _ ->
                if (!canUpload()) return@setPositiveButton
                val mirror = mirrorBox.isChecked
                val promptDelete = moveBox.isChecked
                val finalName = if (selectedDestId.isEmpty()) "My Drive" else selectedDestName
                DriveDestinationStore.setMirrorFolders(activity, mirror)
                DriveDestinationStore.setPromptDeleteAfterVerify(activity, promptDelete)
                DriveDestinationStore.recordDestination(activity, account.id, selectedDestId, finalName)
                onConfirm(selectedDestId, finalName, mirror, promptDelete)
            }
            .create()
        dialogHolder[0] = dialog
        // A stray tap beside this tall window used to close it and throw away the folder you had
        // browsed to; Cancel and Back still close it.
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        UiKit.styleDialog(activity, dialog)
        updateDestinationSummary()
        loadCurrentFolder(false)
        return dialog
    }

    /** Renders the Transfers page into [parent] and returns an active [LiveCardHolder] if an upload is running. */
    fun renderTransfersPage(
        activity: Activity,
        parent: LinearLayout,
        live: DriveTransferService.ProgressState,
        driveAccount: DriveOffload.Account?,
        receipts: List<OffloadJournal.Entry>,
        selectedCount: Int,
        limit: Int,
        onConnectAccount: () -> Unit,
        onUploadSelected: () -> Unit,
        onResumeEntries: (List<OffloadJournal.Entry>) -> Unit,
        onRemovePending: (OffloadJournal.Entry) -> Unit,
        onConfirmRemoval: (List<OffloadJournal.Entry>) -> Unit,
        onOpenInDrive: (OffloadJournal.Entry) -> Unit,
        onClearRemoved: (Int) -> Unit,
        onLoadMore: () -> Unit
    ): LiveCardHolder? {
        var liveCardHolder: LiveCardHolder? = null
        if (live.running) {
            liveCardHolder = LiveCardHolder(activity).also {
                it.bind(live)
                parent.addView(it.root, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 10) })
            }
        }

        // The file the running upload is sending right now, and the rest of its batch. Their saved
        // rows still read "uploading" from the journal, which used to show as "Paused" and "Waiting".
        val livePaths = if (live.running) live.jobPaths.toSet() else emptySet()
        val currentPath = if (live.running) live.jobTargets.getOrNull(live.currentIndex - 1)?.item?.path else null
        val pending = receipts.filter { it.isPending && it.path != currentPath }
        val failed = pending.filter { it.status == OffloadJournal.Status.FAILED }
        val ready = receipts.filter { it.isReadyForRemoval }
        val removedHistory = receipts.filter { it.removed }

        // Account & summary card: account line, one row of counts and the safety note.
        val summaryCard = UiKit.card(activity)
        val headRow = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        headRow.addView(
            UiKit.iconBadge(activity, R.drawable.ic_cloud_outline, UiKit.ACCENT, 28),
            LinearLayout.LayoutParams(UiKit.dp(activity, 28), UiKit.dp(activity, 28)).apply { marginEnd = UiKit.dp(activity, 10) }
        )
        val headText = UiKit.vertical(activity)
        val accountTitle = driveAccount?.email
            ?: receipts.firstOrNull { it.accountEmail.isNotBlank() }?.accountEmail
            ?: "Google Drive"
        val accountSub = driveAccount?.quotaAvailable?.let { "${UiKit.formatBytes(activity, it)} Drive space free" }
            ?: if (receipts.isNotEmpty()) "Connect to upload or verify backups" else "Connect your account to back up files"
        headText.addView(UiKit.label(activity, accountTitle, 14f, UiKit.INK, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        headText.addView(UiKit.label(activity, accountSub, 11.5f, UiKit.MUTED).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        headRow.addView(headText, LinearLayout.LayoutParams(0, -2, 1f))
        summaryCard.addView(headRow)

        // Counts on one line ("1 Waiting  7 Backed up …") instead of four tall tiles.
        val statsRow = UiKit.FlowRow(activity, horizontalGapDp = 14, verticalGapDp = 2).apply {
            setPadding(0, UiKit.dp(activity, 6), 0, 0)
        }
        fun statCell(count: String, label: String, color: Int) {
            val cell = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
            cell.addView(UiKit.label(activity, count, 13.5f, color, bold = true))
            cell.addView(UiKit.label(activity, label, 12f, UiKit.MUTED).apply {
                maxLines = 1
                setPadding(UiKit.dp(activity, 4), 0, 0, 0)
            })
            statsRow.addView(cell)
        }
        statCell(WorkStatus.count((pending.size - failed.size).coerceAtLeast(0).toLong()), "Waiting", UiKit.INK)
        if (failed.isNotEmpty()) statCell(WorkStatus.count(failed.size.toLong()), "Failed", UiKit.DANGER)
        statCell(WorkStatus.count(ready.size.toLong()), "Backed up", UiKit.SUCCESS)
        statCell(WorkStatus.count(removedHistory.size.toLong()), "Freed", UiKit.MUTED)
        summaryCard.addView(statsRow)

        summaryCard.addView(
            UiKit.label(
                activity,
                "Delete local unlocks only after Drive verifies the copy.",
                11f,
                UiKit.MUTED
            ).apply { setPadding(0, UiKit.dp(activity, 4), 0, 0) }
        )
        parent.addView(summaryCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 6) })

        // All page actions in one wrapping row of normal-width buttons (they used to fill two full-width rows).
        val actions = UiKit.FlowRow(activity, horizontalGapDp = 6, verticalGapDp = 0)
        fun pageAction(label: String, primary: Boolean = false, danger: Boolean = false, action: () -> Unit) {
            actions.addView(UiKit.button(activity, label, primary = primary, dangerText = danger, raised = !primary, action = action))
        }
        if (!live.running && pending.isNotEmpty()) {
            pageAction("Resume (${pending.size})", primary = true) { onResumeEntries(pending) }
        }
        if (!live.running && selectedCount > 0) {
            pageAction("Upload selected ($selectedCount)", primary = pending.isEmpty(), action = onUploadSelected)
        }
        if (!live.running && ready.isNotEmpty()) {
            pageAction("Delete local (${ready.size})", danger = true) { onConfirmRemoval(ready) }
        }
        pageAction(if (driveAccount != null) "Refresh account" else "Connect Drive", action = onConnectAccount)
        if (removedHistory.isNotEmpty()) {
            pageAction("Clear history (${removedHistory.size})") { onClearRemoved(removedHistory.size) }
        }
        parent.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 4) })

        if (receipts.isEmpty() && !live.running) {
            parent.addView(
                UiKit.emptyCard(
                    activity,
                    R.drawable.ic_cloud_outline,
                    "No Google Drive uploads yet",
                    "Select files from Files or Storage, then tap Upload to choose a Drive folder and back them up safely.",
                    ctaLabel = if (driveAccount == null) "Connect Google Drive" else null,
                    onCta = if (driveAccount == null) onConnectAccount else null
                )
            )
            return liveCardHolder
        }

        if (receipts.isEmpty()) return liveCardHolder

        parent.addView(
            UiKit.label(activity, "Uploads (${receipts.size})", 13f, UiKit.INK, bold = true).apply {
                setPadding(UiKit.dp(activity, 2), UiKit.dp(activity, 4), 0, UiKit.dp(activity, 6))
            }
        )

        // One list card, one two-line row per upload. Rows waiting on you show their buttons;
        // the rest open Open in Drive, Delete local and the technical details on tap.
        val list = UiKit.card(activity).apply {
            setPadding(UiKit.dp(activity, 12), 0, UiKit.dp(activity, 6), 0)
        }
        receipts.take(limit).forEachIndexed { idx, entry ->
            if (idx > 0) list.addView(UiKit.divider(activity), LinearLayout.LayoutParams(-1, 1))
            list.addView(
                uploadRow(activity, entry, live, livePaths, currentPath, accountTitle, onResumeEntries, onRemovePending, onConfirmRemoval, onOpenInDrive),
                LinearLayout.LayoutParams(-1, -2)
            )
        }
        parent.addView(list, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 8) })

        if (receipts.size > limit) {
            parent.addView(
                UiKit.button(activity, "Show more", primary = false, action = onLoadMore),
                LinearLayout.LayoutParams(-1, UiKit.dp(activity, UiKit.CONTROL))
            )
        }
        return liveCardHolder
    }

    /** Upload rows whose buttons and details are open; kept while the Transfers page re-renders. */
    private val expandedUploads = HashSet<String>()

    private fun uploadKey(e: OffloadJournal.Entry) = "${e.account}|${e.path}|${e.bytes}|${e.modified}|${e.destFolderId}|${e.mirrorFolders}"

    /**
     * One compact upload row: name and status on the first line; size, destination and source
     * folder on the second. Progress and errors always show. Paused or failed rows show Resume and
     * Remove; finished rows open Open in Drive, Delete local and the details on tap.
     */
    private fun uploadRow(
        activity: Activity,
        entry: OffloadJournal.Entry,
        live: DriveTransferService.ProgressState,
        livePaths: Set<String>,
        currentPath: String?,
        mainAccount: String,
        onResumeEntries: (List<OffloadJournal.Entry>) -> Unit,
        onRemovePending: (OffloadJournal.Entry) -> Unit,
        onConfirmRemoval: (List<OffloadJournal.Entry>) -> Unit,
        onOpenInDrive: (OffloadJournal.Entry) -> Unit
    ): View {
        val fileName = entry.path.substringAfterLast('/')
        val parentDir = entry.path.substringBeforeLast('/', "")
        val key = uploadKey(entry)
        val row = UiKit.vertical(activity).apply {
            setPadding(0, UiKit.dp(activity, 7), UiKit.dp(activity, 6), UiKit.dp(activity, 7))
        }

        val line1 = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        line1.addView(
            UiKit.label(activity, fileName, 13.5f, UiKit.INK, bold = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setLineSpacing(0f, 1f)
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        val (badgeText, badgeFg, badgeBg) = when {
            entry.removed -> Triple("Local freed", UiKit.MUTED, UiKit.RAISED)
            entry.verified -> Triple("Backed up", UiKit.SUCCESS, UiKit.SUCCESS_BG)
            entry.status == OffloadJournal.Status.FAILED -> Triple("Needs attention", UiKit.DANGER, UiKit.DANGER_BG)
            entry.path == currentPath -> Triple("Uploading", UiKit.ACCENT, UiKit.ACCENT_BG)
            entry.path in livePaths -> Triple("Up next", UiKit.ACCENT, UiKit.ACCENT_BG)
            entry.status == OffloadJournal.Status.QUEUED -> Triple("Queued", UiKit.ACCENT, UiKit.ACCENT_BG)
            else -> Triple("Paused", UiKit.ACCENT, UiKit.ACCENT_BG)
        }
        line1.addView(
            UiKit.badge(activity, badgeText, badgeFg, badgeBg).apply {
                textSize = 10.5f
                setPadding(UiKit.dp(activity, 6), UiKit.dp(activity, 1), UiKit.dp(activity, 6), UiKit.dp(activity, 1))
            },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = UiKit.dp(activity, 8) }
        )
        row.addView(line1)

        val partial = entry.isPending && entry.path !in livePaths && entry.bytes > 0L && entry.bytesUploaded > 0L
        val pct = if (partial) ((entry.bytesUploaded * 100L) / entry.bytes).toInt().coerceIn(0, 100) else 0
        val meta = buildString {
            if (partial) {
                append(UiKit.formatBytes(activity, entry.bytesUploaded)).append(" of ")
                    .append(UiKit.formatBytes(activity, entry.bytes)).append(" ($pct%)")
            } else {
                append(UiKit.formatBytes(activity, entry.bytes))
            }
            if (entry.hasUnknownDestination) append(" · Folder unknown")
            else append(" · To ").append(entry.destinationDisplayName())
            if (parentDir.isNotEmpty()) append(" · /").append(parentDir)
        }
        val line2 = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        line2.addView(
            UiKit.label(activity, meta, 12f, UiKit.MUTED).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(0f, 1f)
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        val chevron = UiKit.label(activity, "▾", 12f, UiKit.MUTED).apply {
            setPadding(UiKit.dp(activity, 8), 0, 0, 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        line2.addView(chevron)
        row.addView(line2, LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiKit.dp(activity, 2) })

        if (partial) {
            row.addView(
                UiKit.progressBar(activity).apply {
                    progress = pct
                    contentDescription = "Saved upload progress $pct%"
                },
                LinearLayout.LayoutParams(-1, UiKit.dp(activity, 3)).apply { topMargin = UiKit.dp(activity, 5) }
            )
        }
        if (entry.lastError.isNotBlank() && !entry.verified && !entry.removed) {
            row.addView(
                UiKit.label(
                    activity,
                    plainUploadError(entry.lastError),
                    12f,
                    if (entry.status == OffloadJournal.Status.FAILED) UiKit.DANGER else UiKit.MUTED
                ).apply { setPadding(0, UiKit.dp(activity, 3), 0, 0) }
            )
        }

        // Details: where it came from, where it went, and the Drive and checksum facts.
        val tech = buildString {
            append("From ").append(if (parentDir.isEmpty()) "Internal storage" else "/$parentDir").append('\n')
            append("To ").append(entry.destinationSummary())
            if (entry.accountEmail.isNotBlank()) append(" · ").append(entry.accountEmail)
            if (entry.remote.isNotBlank()) append("\nDrive file ID: ").append(entry.remote)
            if (entry.sha.isNotBlank()) append("\nSHA-256: ").append(entry.sha)
        }
        val details = UiKit.vertical(activity).apply { setPadding(0, UiKit.dp(activity, 2), 0, 0) }

        val buttons = UiKit.FlowRow(activity, horizontalGapDp = 6, verticalGapDp = 0)
        val needsAction = !entry.verified && !entry.removed && entry.path !in livePaths
        if (entry.verified) {
            buttons.addView(UiKit.button(activity, "Open in Drive", raised = true) { onOpenInDrive(entry) })
            if (!entry.removed) {
                buttons.addView(UiKit.button(activity, "Delete local", enabled = !live.running, dangerText = true, raised = true) {
                    onConfirmRemoval(listOf(entry))
                })
            }
        }
        buttons.addView(UiKit.button(activity, "Copy details") {
            UiKit.copyToClipboard(activity, entry.path, tech, "Details copied")
        }.apply { setTextColor(UiKit.MUTED) })
        details.addView(buttons, LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiKit.dp(activity, 2) })
        details.addView(UiKit.label(activity, tech, 11f, UiKit.MUTED).apply {
            setTextIsSelectable(true)
            setPadding(0, UiKit.dp(activity, 2), 0, 0)
        })

        if (needsAction) {
            // Paused or failed uploads wait on you, so their buttons are always out.
            val pendingButtons = UiKit.FlowRow(activity, horizontalGapDp = 6, verticalGapDp = 0)
            pendingButtons.addView(UiKit.button(activity, "Resume", primary = true, enabled = !live.running) { onResumeEntries(listOf(entry)) })
            pendingButtons.addView(UiKit.button(activity, "Remove", enabled = !live.running, raised = true) { onRemovePending(entry) })
            row.addView(pendingButtons, LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiKit.dp(activity, 4) })
        }

        fun applyOpen(open: Boolean) {
            details.visibility = if (open) View.VISIBLE else View.GONE
            chevron.text = if (open) "▴" else "▾"
            row.contentDescription = (if (open) "Hide details for " else "Show details for ") + fileName
        }
        applyOpen(key in expandedUploads)
        row.addView(details)
        row.background = UiKit.rippleRound(activity, android.graphics.Color.TRANSPARENT, 4)
        row.setOnClickListener {
            val open = details.visibility != View.VISIBLE
            if (open) expandedUploads.add(key) else expandedUploads.remove(key)
            applyOpen(open)
        }
        return row
    }

    fun showCompletionDialog(
        activity: Activity,
        state: DriveTransferService.ProgressState,
        savedReceipts: List<OffloadJournal.Entry>,
        onReviewDelete: (List<OffloadJournal.Entry>) -> Unit
    ) {
        val result = state.lastResult ?: return
        val remaining = (result.total - result.verified).coerceAtLeast(0)
        val targetKeys = state.jobTargets.mapTo(HashSet()) {
            Triple(it.item.path, it.destinationFolderId.trim(), it.mirrorFolders)
        }
        val newlyVerified = savedReceipts.filter {
            it.isReadyForRemoval &&
                (targetKeys.isEmpty() || Triple(it.path, it.destFolderId.trim(), it.mirrorFolders) in targetKeys) &&
                (state.lastAccount == null || it.account == state.lastAccount.id)
        }

        val summary = buildString {
            append("${result.verified} of ${result.total} ${if (result.total == 1) "file" else "files"} backed up and verified on Google Drive.")
            if (state.destinationLabel.isNotBlank()) append("\nDestination: ").append(state.destinationLabel)
            if (state.accountEmail.isNotBlank()) append("\nAccount: ").append(state.accountEmail)
            if (newlyVerified.isNotEmpty()) {
                append("\nReady to free up space: ${newlyVerified.size} (${UiKit.formatBytes(activity, newlyVerified.sumOf { it.bytes })})")
            }
            if (remaining > 0) {
                append("\nRemaining in queue: $remaining (resume anytime from Transfers)")
            }
            if (!result.blocker.isNullOrBlank()) {
                append("\n\nStopped early: ").append(result.blocker)
            }
            append("\n\nYour local files are untouched until you choose to delete them.")
        }

        val details = buildString {
            if (state.lastExtraNotes.isNotEmpty()) {
                append("Skipped before upload:\n")
                append(state.lastExtraNotes.take(30).joinToString("\n"))
                if (state.lastExtraNotes.size > 30) append("\n+${state.lastExtraNotes.size - 30} more")
                append("\n\n")
            }
            if (result.failures.isNotEmpty()) {
                append("Files needing attention:\n")
                append(result.failures.take(100).joinToString("\n") { "${it.path.substringAfterLast('/')} · ${plainUploadError(it.message)}" })
                if (result.failures.size > 100) append("\n+${result.failures.size - 100} more")
            }
        }.trim()

        val title = when {
            result.verified > 0 && result.failed == 0 && !result.cancelled -> "Upload complete"
            result.cancelled -> "Upload paused"
            else -> "Upload finished with issues"
        }

        if (newlyVerified.isNotEmpty() && state.promptDeleteAfterVerify) {
            UiKit.showPlainDialog(
                context = activity,
                title = title,
                summary = summary,
                details = details.ifEmpty { null },
                positiveLabel = "Delete local (${newlyVerified.size})…",
                onPositive = { onReviewDelete(newlyVerified) },
                negativeLabel = "Keep local copies",
                dangerPositive = true
            )
        } else {
            UiKit.showPlainDialog(
                context = activity,
                title = title,
                summary = summary,
                details = details.ifEmpty { null },
                positiveLabel = "Done",
                neutralLabel = if (newlyVerified.isNotEmpty()) "Delete local (${newlyVerified.size})…" else null,
                onNeutral = if (newlyVerified.isNotEmpty()) ({ onReviewDelete(newlyVerified) }) else null
            )
        }
    }

    fun showDriveSetupErrorDialog(
        activity: Activity,
        headline: String,
        plainMessage: String,
        technicalDetails: String,
        activationUrl: String? = null
    ) {
        val body = UiKit.vertical(activity).apply {
            setPadding(UiKit.dp(activity, 18), UiKit.dp(activity, 12), UiKit.dp(activity, 18), UiKit.dp(activity, 12))
            setBackgroundColor(UiKit.SURFACE)
        }
        body.addView(UiKit.label(activity, headline, 15f, UiKit.ACCENT, bold = true))
        body.addView(UiKit.label(activity, plainMessage, 13f, UiKit.INK).apply {
            setPadding(0, UiKit.dp(activity, 6), 0, UiKit.dp(activity, 12))
        })
        if (!activationUrl.isNullOrBlank()) {
            body.addView(
                UiKit.button(activity, "Open Google Cloud setup", primary = true) {
                    try {
                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(activationUrl)))
                    } catch (_: Exception) {
                        UiKit.copyToClipboard(activity, "Google Cloud URL", activationUrl, "Setup link copied")
                    }
                },
                LinearLayout.LayoutParams(-1, UiKit.dp(activity, UiKit.CONTROL)).apply { bottomMargin = UiKit.dp(activity, 8) }
            )
        }
        body.addView(UiKit.expandableDetails(activity, technicalDetails, copyLabel = "Google Drive setup details"))
        val dlg = UiKit.dialogBuilder(activity)
            .setTitle("Google Drive setup")
            .setView(ScrollView(activity).apply { addView(body) })
            .setPositiveButton("Close", null)
            .create()
        dlg.show()
        UiKit.styleDialog(activity, dlg)
    }
}
