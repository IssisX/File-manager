package com.issisx.filemanager

import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import java.io.File
import java.util.Locale

internal fun RecoveryActivity.showFileDetailsDialog(item: Recovery.Item) {
    val box = UiKit.vertical(this).apply {
        setPadding(dp(18), dp(12), dp(18), dp(12))
        setBackgroundColor(UiKit.SURFACE)
    }
    val mime = StorageToolkit.mimeTypeFor(item.file)
    val modStr = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(item.modified))
    val matchingReceipt = receipts.firstOrNull { it.path == item.path && it.bytes == item.bytes && it.modified == item.modified && it.verified }
    val infoText = buildString {
        append("Name: ").append(item.file.name).append('\n')
        append("Location: /").append(item.path.substringBeforeLast('/', "")).append('\n')
        append("Size: ").append(bytes(item.bytes)).append('\n')
        append("Modified: ").append(modStr)
        if (matchingReceipt != null) {
            if (matchingReceipt.hasUnknownDestination) {
                append("\nGoogle Drive: Backed up (folder unknown)")
            } else {
                append("\nGoogle Drive: Backed up to ").append(matchingReceipt.destinationSummary())
            }
        }
    }
    box.addView(UiKit.label(this, infoText, 13.5f, UiKit.INK).apply { setTextIsSelectable(true) })

    val shaView = UiKit.label(this, if (matchingReceipt != null) "SHA-256: ${matchingReceipt.sha}" else "SHA-256: calculating…", 11.5f, UiKit.MUTED).apply {
        setTextIsSelectable(true)
    }
    val techBox = UiKit.vertical(this).apply {
        visibility = View.GONE
        background = UiKit.round(this@showFileDetailsDialog, UiKit.BG, 10, UiKit.LINE)
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }
    techBox.addView(UiKit.label(this, "Full path: /${item.path}\nExact size: ${"%,d".format(Locale.US, item.bytes)} bytes\nType: $mime", 11.5f, UiKit.MUTED).apply {
        setTextIsSelectable(true)
        setPadding(0, 0, 0, dp(6))
    })
    techBox.addView(shaView)
    var computedSha = matchingReceipt?.sha
    techBox.addView(
        UiKit.button(this, "Copy SHA-256", primary = false) {
            val sha = computedSha
            if (sha != null) UiKit.copyToClipboard(this, "SHA-256", sha, "SHA-256 copied")
            else Toast.makeText(this, "Still calculating…", Toast.LENGTH_SHORT).show()
        },
        LinearLayout.LayoutParams(-1, dp(UiKit.CONTROL)).apply { topMargin = dp(8) }
    )

    val toggle = UiKit.button(this, "Details ▾", primary = false) {}
    toggle.textSize = 12f
    toggle.setTextColor(UiKit.MUTED)
    toggle.setOnClickListener {
        val open = techBox.visibility != View.VISIBLE
        techBox.visibility = if (open) View.VISIBLE else View.GONE
        toggle.text = if (open) "Details ▴" else "Details ▾"
    }
    box.addView(toggle, LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { topMargin = dp(10) })
    box.addView(techBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

    var cancelledHash = false
    val dlg = UiKit.dialogBuilder(this)
        .setTitle("File info")
        .setView(ScrollView(this).apply { addView(box) })
        .setOnDismissListener { cancelledHash = true }
        .setPositiveButton("Close", null)
        .create()
    dlg.show()
    UiKit.styleDialog(this, dlg)
    if (computedSha == null) {
        browseWorker.submit {
            try {
                val sha = DriveOffload.hash(storageRoot().canonicalFile, item, { if (cancelledHash) throw InterruptedException() }) { done, total ->
                    if (total > 0L) {
                        val pct = ((done * 100L) / total).toInt().coerceIn(0, 100)
                        ui { if (dlg.isShowing) shaView.text = "SHA-256: calculating ($pct%)…" }
                    }
                }
                ui {
                    computedSha = sha
                    if (dlg.isShowing) shaView.text = "SHA-256: $sha"
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                ui { if (dlg.isShowing) shaView.text = "SHA-256 unavailable: ${e.message ?: e.javaClass.simpleName}" }
            }
        }
    }
}
