package com.issisx.filemanager

import android.view.View
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.issisx.filemanager.RecoveryActivity.TaskLane
import java.io.File

/**
 * [keepInside], when set, names a file in a folder's live contents that must not go with it; such a
 * folder is skipped with that reason instead of being offered whole.
 */
internal fun RecoveryActivity.confirmSelectionMutation(
    folders: List<String>,
    items: List<Recovery.Item>,
    destination: String?,
    keepInside: ((List<Recovery.Item>) -> Recovery.Item?)? = null,
    strictMove: Boolean = false
) {
    if (folders.isEmpty()) {
        confirmMutation(items, destination)
        return
    }
    if (!mutationReady()) return
    val deleting = destination == null
    runLaneTaskWithNext(TaskLane.MUTATION, "Inspecting selected folders…") { progress ->
        val base = storageRoot().canonicalFile
        val (dedupedFolders, dedupedFiles) = FileActions.dedupeSelection(folders, items)
        val inspected = ArrayList<FileActions.FolderInspection>()
        val rejected = ArrayList<String>()
        for ((idx, rel) in dedupedFolders.withIndex()) {
            progress("Inspecting folder ${idx + 1} of ${dedupedFolders.size}…")
            try {
                if (destination != null) {
                    val destClean = destination.trim('/')
                    val parentRel = rel.substringBeforeLast('/', "")
                    val targetRel = if (destClean.isEmpty()) rel.substringAfterLast('/') else "$destClean/${rel.substringAfterLast('/')}"
                    when {
                        destClean == rel || destClean.startsWith("$rel/") -> {
                            rejected.add("$rel · Cannot move a folder into itself")
                            continue
                        }
                        destClean == parentRel -> {
                            rejected.add("$rel · Already in that folder")
                            continue
                        }
                        File(base, targetRel).exists() -> {
                            rejected.add("$rel · A folder named ${rel.substringAfterLast('/')} already exists there")
                            continue
                        }
                    }
                }
                val info = FileActions.inspectFolder(base, rel, includeDigests = deleting)
                val kept = keepInside?.invoke(info.files)
                if (kept != null) {
                    rejected.add("$rel · holds ${kept.path.removePrefix("$rel/")}, which your goal says to keep")
                    continue
                }
                if (keepInside != null && info.skipped.isNotEmpty()) {
                    rejected.add("$rel · has items that can't be checked against your goal")
                    continue
                }
                if (deleting && info.files.isEmpty() && info.skipped.isNotEmpty() && info.nestedFolders == 0) {
                    rejected.addAll(info.skipped)
                    continue
                }
                inspected.add(info)
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                rejected.add("$rel · ${e.message ?: e.javaClass.simpleName}")
            }
        }
        val (validFiles, fileRejected, _) = preflightForDrive(dedupedFiles)
        rejected.addAll(fileRejected)
        return@runLaneTaskWithNext {
            if (granted()) showSelectionMutationReview(inspected, validFiles, rejected, destination, keepInside, strictMove)
        }
    }
}

internal fun RecoveryActivity.showSelectionMutationReview(
    folders: List<FileActions.FolderInspection>,
    items: List<Recovery.Item>,
    rejected: List<String>,
    destination: String?,
    keepInside: ((List<Recovery.Item>) -> Recovery.Item?)? = null,
    strictMove: Boolean = false
) {
    val deleting = destination == null
    val nestedFiles = folders.sumOf { it.files.size }
    val totalFiles = nestedFiles + items.size
    val totalBytes = folders.sumOf { it.totalBytes } + items.sumOf { it.bytes }
    val body = UiKit.vertical(this).apply {
        setPadding(dp(16), dp(10), dp(16), dp(8))
        setBackgroundColor(UiKit.SURFACE)
    }
    val headline = buildString {
        append(UiKit.plural(folders.size, "folder"))
        if (items.isNotEmpty()) append(", ").append(UiKit.plural(items.size, "file"))
        append(" · ").append(UiKit.plural(totalFiles, "file")).append(" total")
        if (totalBytes > 0L) append(" · ").append(bytes(totalBytes))
    }
    body.addView(UiKit.label(this, headline, 15f, UiKit.INK, bold = true))
    body.addView(
        UiKit.label(
            this,
            if (deleting) "Permanently delete these folders and all files inside them from your device? This cannot be undone."
            else "Move to ${if (destination!!.isEmpty()) "Internal storage" else "/$destination"}. Existing files and folders will not be overwritten.",
            13f,
            UiKit.MUTED
        ).apply { setPadding(0, dp(4), 0, dp(8)) }
    )
    if (rejected.isNotEmpty()) {
        body.addView(UiKit.label(this, "${UiKit.plural(rejected.size, "unavailable or conflicting item")} skipped.", 12.5f, UiKit.DANGER).apply {
            setPadding(0, 0, 0, dp(6))
        })
    }
    val entries = folders.map { f ->
        buildString {
            append("/").append(f.path).append("/ · ").append(UiKit.plural(f.files.size, "file"))
            if (f.totalBytes > 0L) append(" · ").append(bytes(f.totalBytes))
            if (f.skipped.isNotEmpty()) append(" · ${f.skipped.size} restricted/skipped")
        }
    } + items.map { "${it.path} · ${bytes(it.bytes)}" } + rejected.map { "Skipped: $it" }
    val list = object : ListView(this) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = dp(minOf(260, resources.configuration.screenHeightDp / 3))
            val height = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED) {
                limit
            } else {
                minOf(limit, View.MeasureSpec.getSize(heightMeasureSpec))
            }
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST))
        }
    }.apply {
        background = UiKit.round(this@showSelectionMutationReview, UiKit.BG, 10, UiKit.LINE)
        adapter = object : ArrayAdapter<String>(this@showSelectionMutationReview, android.R.layout.simple_list_item_1, entries) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                val tv = (convertView as? TextView) ?: UiKit.label(this@showSelectionMutationReview, "", 12.5f, UiKit.INK).apply {
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                }
                val text = getItem(position).orEmpty()
                tv.text = text
                tv.setTextColor(if (text.startsWith("Skipped:")) UiKit.DANGER else UiKit.INK)
                return tv
            }
        }
        divider = android.graphics.drawable.ColorDrawable(UiKit.LINE)
        dividerHeight = dp(1)
        isNestedScrollingEnabled = true
    }
    body.addView(list, LinearLayout.LayoutParams(-1, -2))
    val hasActionable = folders.isNotEmpty() || items.isNotEmpty()
    val builder = UiKit.dialogBuilder(this)
        .setTitle(if (deleting) "Delete folders" else "Move folders")
        .setView(body)
        .setNegativeButton("Cancel", null)
    if (hasActionable) {
        builder.setPositiveButton(if (deleting) "Delete permanently" else "Move") { _, _ ->
            mutateSelection(folders, items, destination, keepInside, strictMove)
        }
    } else {
        builder.setPositiveButton("OK", null)
    }
    val dlg = builder.create()
    dlg.show()
    UiKit.styleDialog(this, dlg, dangerPositive = deleting && hasActionable)
}

internal fun RecoveryActivity.confirmMutation(items: List<Recovery.Item>, destination: String?) {
    if (!mutationReady() || items.isEmpty()) return
    val requested = items.distinctBy { it.path }
    runLaneTaskWithNext(TaskLane.MUTATION, "Checking selected files…") { _ ->
        val (valid, rejected, _) = preflightForDrive(requested)
        return@runLaneTaskWithNext { if (granted()) showMutationReview(valid, rejected, destination) }
    }
}

internal fun RecoveryActivity.showMutationReview(items: List<Recovery.Item>, rejected: List<String>, destination: String?) {
    val deleting = destination == null
    val body = UiKit.vertical(this).apply {
        setPadding(dp(16), dp(10), dp(16), dp(8))
        setBackgroundColor(UiKit.SURFACE)
    }
    body.addView(UiKit.label(this, "${UiKit.plural(items.size, "file")} · ${bytes(items.sumOf { it.bytes })}", 15f, UiKit.INK, bold = true))
    body.addView(
        UiKit.label(
            this,
            if (deleting) "Permanently delete these files from your device? This cannot be undone."
            else "Move to ${if (destination!!.isEmpty()) "Internal storage" else "/$destination"}. Existing files will not be overwritten.",
            13f,
            UiKit.MUTED
        ).apply { setPadding(0, dp(4), 0, dp(8)) }
    )
    if (rejected.isNotEmpty()) {
        body.addView(UiKit.label(this, "${UiKit.plural(rejected.size, "changed or unavailable file")} skipped.", 12.5f, UiKit.DANGER).apply {
            setPadding(0, 0, 0, dp(6))
        })
    }
    val entries = items.map { "${it.path} · ${bytes(it.bytes)}" } + rejected.map { "Skipped: $it" }
    val list = ListView(this).apply {
        background = UiKit.round(this@showMutationReview, UiKit.BG, 10, UiKit.LINE)
        adapter = object : ArrayAdapter<String>(this@showMutationReview, android.R.layout.simple_list_item_1, entries) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                val tv = (convertView as? TextView) ?: UiKit.label(this@showMutationReview, "", 12.5f, UiKit.INK).apply {
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                }
                val text = getItem(position).orEmpty()
                tv.text = text
                tv.setTextColor(if (text.startsWith("Skipped:")) UiKit.DANGER else UiKit.INK)
                return tv
            }
        }
        divider = android.graphics.drawable.ColorDrawable(UiKit.LINE)
        dividerHeight = dp(1)
        isNestedScrollingEnabled = true
    }
    body.addView(list, LinearLayout.LayoutParams(-1, dp(minOf(300, maxOf(120, resources.configuration.screenHeightDp / 3)))))
    val builder = UiKit.dialogBuilder(this)
        .setTitle(if (deleting) "Delete files" else "Move files")
        .setView(body)
        .setNegativeButton("Cancel", null)
    if (items.isNotEmpty()) {
        builder.setPositiveButton(if (deleting) "Delete permanently" else "Move") { _, _ -> mutate(items, destination) }
    } else {
        builder.setPositiveButton("OK", null)
    }
    val dlg = builder.create()
    dlg.show()
    UiKit.styleDialog(this, dlg, dangerPositive = deleting && items.isNotEmpty())
}
