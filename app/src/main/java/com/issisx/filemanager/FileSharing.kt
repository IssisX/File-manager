package com.issisx.filemanager

import android.content.ClipData
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File

internal fun RecoveryActivity.open(item: Recovery.Item) {
    if (!granted()) return
    try {
        check(Recovery.unchanged(item)) { "File changed; refresh first" }
        val uri = FileProvider.getUriForFile(this, "$packageName.recovery", item.file)
        val mime = StorageToolkit.mimeTypeFor(item.file)
        startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    } catch (e: Exception) {
        setStatus("Could not open file: ${e.message ?: e.javaClass.simpleName}")
    }
}

/** Preserves ordinary Android sharing without competing with Google Drive transfers. */
internal fun RecoveryActivity.share(items: List<Recovery.Item>) {
    if (!granted() || items.isEmpty()) return
    if (items.size > 80) {
        setStatus("Select up to 80 files to share at once")
        return
    }
    val d = UiKit.dialogBuilder(this)
        .setTitle("Share files")
        .setMessage("Share ${UiKit.plural(items.size, "file")} (${bytes(items.sumOf { it.bytes })}) with another app. Your files stay on this device.")
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Share") { _, _ ->
            try {
                check(granted() && items.all(Recovery::unchanged)) { "Files changed; refresh and try again" }
                val uris = ArrayList(items.map { FileProvider.getUriForFile(this, "$packageName.recovery", it.file) })
                val intent = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
                    type = if (items.size == 1) StorageToolkit.mimeTypeFor(items.first().file) else "*/*"
                    if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris.first())
                    else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                    clipData = ClipData.newRawUri("Files", uris.first()).apply {
                        uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                    }
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "Share files"))
            } catch (e: Exception) {
                setStatus("Could not share files: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        .create()
    d.show()
    UiKit.styleDialog(this, d)
}
