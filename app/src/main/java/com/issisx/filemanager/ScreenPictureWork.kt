package com.issisx.filemanager

import android.view.View
import java.util.Locale

/** Takes a screen picture once the screen settles, if they are switched on. Cheap to call often. */
internal fun RecoveryActivity.scheduleScreenPicture() {
    if (screenPictureScheduled || !inForeground || !ScreenPictures.enabled(this)) return
    screenPictureScheduled = true
    phoneStatusHandler.postDelayed(screenPictureRun, ScreenPictures.SETTLE_MS)
}

/**
 * Copies this window (plus the dialog on top, if any) into a small JPEG and saves it to Drive in the
 * background, replacing the oldest of the kept pictures. Pictures show names, so they only ever go to
 * the user's own Drive: never to logs, the status file or anywhere else.
 */
internal fun RecoveryActivity.captureScreenPicture() {
    if (!inForeground || isFinishing || !ScreenPictures.enabled(this)) return
    val sink = screenPictureSinkForTest
    if (sink == null && android.os.Build.FINGERPRINT == "robolectric") return
    val dialog = UiKit.topDialog()
    val cover = resources.configuration.screenWidthDp < 500
    val screen = ScreenPictures.screenWord(page, openedGroup != null, dialog != null)
    // Local only (never uploaded): the folder or group shown, so moving between folders counts as a new screen.
    val key = "$screen|$cover|${dialog?.let { System.identityHashCode(it) } ?: 0}|${folder.hashCode()}|" +
        "${openedGroup?.let { System.identityHashCode(it) } ?: 0}"
    val now = android.os.SystemClock.elapsedRealtime()
    if (!ScreenPictures.due(lastScreenPictureKey, lastScreenPictureAt, key, now)) {
        // A new screen too soon after the last picture: try again when the gap is over (if still open).
        if (key != lastScreenPictureKey && !screenPictureScheduled) {
            screenPictureScheduled = true
            phoneStatusHandler.postDelayed(screenPictureRun, ScreenPictures.NEW_SCREEN_GAP_MS - (now - lastScreenPictureAt))
        }
        return
    }
    val decor = window?.decorView ?: return
    if (decor.width <= 0 || decor.height <= 0) return
    if (!screenPictureBusy.compareAndSet(false, true)) return
    lastScreenPictureKey = key
    lastScreenPictureAt = now
    val scale = ScreenPictures.scaleFor(decor.width)
    val base = try {
        android.graphics.Bitmap.createBitmap(
            maxOf(1, (decor.width * scale).toInt()), maxOf(1, (decor.height * scale).toInt()), android.graphics.Bitmap.Config.ARGB_8888
        )
    } catch (_: Throwable) {
        screenPictureBusy.set(false)
        return
    }
    val at = System.currentTimeMillis()
    copyWindowInto(window, decor, base, scale) {
        val dWindow = dialog?.window
        val dDecor = dWindow?.decorView
        if (dialog == null || !dialog.isShowing || dDecor == null || dDecor.width <= 0 || dDecor.height <= 0) {
            saveScreenPicture(base, at, screen, cover, sink)
            return@copyWindowInto
        }
        val over = try {
            android.graphics.Bitmap.createBitmap(
                maxOf(1, (dDecor.width * scale).toInt()), maxOf(1, (dDecor.height * scale).toInt()), android.graphics.Bitmap.Config.ARGB_8888
            )
        } catch (_: Throwable) {
            null
        }
        if (over == null) {
            saveScreenPicture(base, at, screen, cover, sink)
            return@copyWindowInto
        }
        copyWindowInto(dWindow, dDecor, over, scale) {
            val mine = IntArray(2).also { decor.getLocationOnScreen(it) }
            val theirs = IntArray(2).also { dDecor.getLocationOnScreen(it) }
            val canvas = android.graphics.Canvas(base)
            canvas.drawColor(0x99000000.toInt()) // the dim behind a dialog
            canvas.drawBitmap(over, (theirs[0] - mine[0]) * scale, (theirs[1] - mine[1]) * scale, null)
            over.recycle()
            saveScreenPicture(base, at, screen, cover, sink)
        }
    }
}

/** PixelCopy of a window (sees hardware-drawn content); falls back to drawing its views. Calls [done] on the main thread. */
internal fun RecoveryActivity.copyWindowInto(win: android.view.Window, decor: View, into: android.graphics.Bitmap, scale: Float, done: () -> Unit) {
    fun drawViews() {
        try {
            val c = android.graphics.Canvas(into)
            c.scale(scale, scale)
            decor.draw(c)
        } catch (_: Throwable) {
        }
    }
    if (android.os.Build.FINGERPRINT == "robolectric") {
        drawViews()
        done()
        return
    }
    try {
        android.view.PixelCopy.request(win, into, { result ->
            if (result != android.view.PixelCopy.SUCCESS) drawViews()
            done()
        }, phoneStatusHandler)
    } catch (_: Throwable) {
        drawViews()
        done()
    }
}

internal fun RecoveryActivity.saveScreenPicture(bitmap: android.graphics.Bitmap, at: Long, screen: String, cover: Boolean, sink: ((Int, String, ByteArray) -> Unit)?) {
    val ctx = applicationContext
    val journal = offloadJournal
    val tokenSource = phoneStatusTokenForTest
    val clientFactory = phoneStatusClientForTest
    try {
        // Same single thread as the status file, so the two never race to create the Drive folder.
        phoneStatusExecutor.execute {
            try {
                // Switched off after the capture: drop it unsent.
                if (!ScreenPictures.enabled(ctx)) {
                    bitmap.recycle()
                    return@execute
                }
                val jpeg = java.io.ByteArrayOutputStream().use { out ->
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, ScreenPictures.JPEG_QUALITY, out)
                    out.toByteArray()
                }
                bitmap.recycle()
                val name = ScreenPictures.fileName(at, screen, cover)
                if (sink != null) {
                    sink(ScreenPictures.takeSlot(ctx), name, jpeg)
                    ScreenPictures.recordResult(ctx, at, saved = true, problem = null)
                    return@execute
                }
                val token = if (tokenSource != null) tokenSource() else refreshDriveTokenSync()
                if (token.isNullOrBlank()) {
                    ScreenPictures.recordResult(ctx, at, saved = false, problem = "Connect Google Drive in Transfers first")
                } else {
                    val client = clientFactory?.invoke(token)
                        ?: DriveOffload(token, journal, tokenRefresher = { refreshDriveTokenSync() })
                    // Switched off while this one waited: drop it unsent.
                    if (!ScreenPictures.enabled(ctx)) return@execute
                    client.writeScreenPicture(ScreenPictures.takeSlot(ctx), name, jpeg) { ScreenPictures.enabled(ctx) }
                    ScreenPictures.recordResult(ctx, at, saved = true, problem = null)
                }
            } catch (_: DriveOffload.ScreenPicturesOffException) {
                // Switched off mid-save: nothing was sent, nothing to report.
            } catch (_: DriveOffload.SharedDestinationException) {
                ScreenPictures.recordResult(ctx, at, saved = false, problem = "Not sent: the Drive folder or a picture is shared")
            } catch (e: DriveOffload.DriveException) {
                ScreenPictures.recordResult(ctx, at, saved = false, problem = "Drive error (${e.kind.name.lowercase(Locale.US)})")
            } catch (t: Throwable) {
                ScreenPictures.recordResult(ctx, at, saved = false, problem = "Could not save (${t.javaClass.simpleName})")
            } finally {
                screenPictureBusy.set(false)
            }
        }
    } catch (_: java.util.concurrent.RejectedExecutionException) {
        bitmap.recycle()
        screenPictureBusy.set(false)
    }
}

internal fun RecoveryActivity.appBuild(): Long = try {
    packageManager.getPackageInfo(packageName, 0).longVersionCode
} catch (_: Exception) {
    0L
}
