package com.issisx.filemanager

import android.app.AlertDialog
import android.provider.Settings
import android.view.View
import android.view.WindowInsets
import android.widget.ListView
import com.issisx.filemanager.RecoveryActivity.Companion.SET_BACKDROP
import com.issisx.filemanager.RecoveryActivity.SavedScreen
import com.issisx.filemanager.RecoveryActivity.ScreenSetRun
import java.util.Locale

/** Starts a set when one is due (new build, switched on, or [ScreenSet.INTERVAL_MS] since the last). */
internal fun RecoveryActivity.startScreenSet(force: Boolean) {
    if (screenSetRun != null || !inForeground || !uiReady || isFinishing || !granted()) return
    val build = appBuild()
    val now = System.currentTimeMillis()
    if (!ScreenSet.due(this, build, now, force)) return
    val decor = window?.decorView ?: return
    if (decor.width <= 0 || decor.height <= 0) return
    ScreenSet.recordStart(this, build, now)
    screenSetRun = ScreenSetRun(build, ScreenSet.sizes(this, decor.width, decor.height), android.os.SystemClock.uptimeMillis())
    // Ask every screen's data to load (as opening it would), then draw once it has had time to arrive.
    if (largestItems.isEmpty()) refreshCatalogView()
    loadLocalReceipts(reconcile = false)
    refreshIndexOverview()
    reloadGoalPlans()
    if (listingPath != folder && loadingPath != folder) loadDirectory(folder)
    phoneStatusHandler.removeCallbacks(screenSetStep)
    phoneStatusHandler.postDelayed(screenSetStep, ScreenSet.PRIME_MS)
}

/** Left the app mid-set: keep what is drawn so far and carry on at the next open. */
internal fun RecoveryActivity.pauseScreenSet() {
    phoneStatusHandler.removeCallbacks(screenSetStart)
    phoneStatusHandler.removeCallbacks(screenSetStep)
    val run = screenSetRun ?: return
    if (run.finished || run.pausedAt != 0L) return
    run.pausedAt = android.os.SystemClock.elapsedRealtime()
    run.pausedAtUptime = android.os.SystemClock.uptimeMillis()
}

/** True when a paused set carries on; false when there is none (or it is too old and is dropped). */
internal fun RecoveryActivity.resumeScreenSet(): Boolean {
    val run = screenSetRun ?: return false
    if (run.finished || run.pausedAt == 0L) return false
    if (android.os.SystemClock.elapsedRealtime() - run.pausedAt > ScreenSet.RESUME_WITHIN_MS ||
        run.build != appBuild() || !ScreenPictures.enabled(this)
    ) {
        cancelScreenSet()
        return false
    }
    // Time away doesn't count toward the run's limit.
    run.startedAt += android.os.SystemClock.uptimeMillis() - run.pausedAtUptime
    run.pausedAt = 0L
    run.pausedAtUptime = 0L
    phoneStatusHandler.removeCallbacks(screenSetStep)
    phoneStatusHandler.postDelayed(screenSetStep, ScreenSet.START_DELAY_MS)
    return true
}

internal fun RecoveryActivity.cancelScreenSet() {
    phoneStatusHandler.removeCallbacks(screenSetStart)
    phoneStatusHandler.removeCallbacks(screenSetStep)
    val run = screenSetRun ?: return
    if (run.finished) return // already drawn; the save checks the switch before every picture it sends
    run.cancelled = true
    screenSetRun = null
}

/** Only while nobody is using the phone: no touch for a moment, no dialog, no keyboard, window in front. */
internal fun RecoveryActivity.screenSetIdle(): Boolean {
    screenSetIdleForTest?.let { return it }
    if (!hasWindowFocus() || UiKit.topDialog() != null) return false
    if (window?.decorView?.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true) return false
    return android.os.SystemClock.uptimeMillis() - lastTouchAt >= ScreenSet.IDLE_MS
}

internal fun RecoveryActivity.runScreenSetStep() {
    val run = screenSetRun ?: return
    if (!inForeground || run.pausedAt != 0L) return // carries on from resumeScreenSet()
    if (!ScreenPictures.enabled(this) || isFinishing) {
        cancelScreenSet()
        return
    }
    if (android.os.SystemClock.uptimeMillis() - run.startedAt > ScreenSet.RUN_TIMEOUT_MS) {
        cancelScreenSet()
        ScreenSet.recordResult(this, System.currentTimeMillis(), 0, emptyList(), "Not finished: the app was in use", run.longestMs)
        return
    }
    if (!screenSetIdle()) {
        phoneStatusHandler.postDelayed(screenSetStep, 1_000L)
        return
    }
    val step = ScreenSet.STEPS[run.next % ScreenSet.STEPS.size]
    val size = run.sizes[run.next / ScreenSet.STEPS.size]
    val started = android.os.SystemClock.uptimeMillis()
    val parts = try {
        check(screenSetFailForTest?.invoke(size.word, step.word) != true) { "Drawing failed (test)" }
        captureSetStep(step, size)
    } catch (_: Throwable) {
        null
    }
    run.longestMs = maxOf(run.longestMs, android.os.SystemClock.uptimeMillis() - started)
    run.next++
    if (parts.isNullOrEmpty()) run.failedSteps.incrementAndGet() else encodeSetParts(run, size, step, parts)
    if (run.next < run.total) phoneStatusHandler.postDelayed(screenSetStep, ScreenSet.STEP_GAP_MS)
    else finishScreenSet(run)
}

/**
 * Draws one screen at [size], top to bottom, into screen-sized pictures, then puts the real screen
 * back exactly as it was. All of it happens inside this one main-thread step, so no frame of the
 * drawn screen ever reaches the display.
 */
internal fun RecoveryActivity.captureSetStep(step: ScreenSet.Step, size: ScreenSet.Size): List<android.graphics.Bitmap> {
    val decor = window.decorView
    val realW = decor.width
    val realH = decor.height
    val list = activeFileView()
    val showList = listPanel.visibility == View.VISIBLE
    val saved = SavedScreen(
        page, openedGroup, groupParent, sortMenuOpen, folderSortMenuOpen, searchOpen, searchOpenPage,
        pendingScrollY, pendingListFirst, pendingListOffset, scroll.scrollY, showList,
        list.firstVisiblePosition, list.getChildAt(0)?.top ?: 0
    )
    val scale = ScreenSet.scaleFor(size.widthPx)
    // The search box moves between rows at the other size, which drops focus: give it back after.
    val focused = currentFocus
    try {
        return ScreenSet.withScreenSize(resources, size.widthDp, size.heightDp) {
            applyResponsiveMetrics()
            val pageName = step.page
            if (pageName != null) drawSetPage(pageName, size, decor, scale)
            else drawSetDialog(
                when (step.word) {
                    "Settings" -> preferences(snapshot = true)
                    ClaudeUi.SHEET_WORD -> showClaudeSheet(snapshot = true)
                    else -> showActivitySheet(snapshot = true)
                },
                size, scale
            )
        }
    } finally {
        applyResponsiveMetrics()
        restoreScreen(saved, decor, realW, realH, rerender = step.page != null)
        if (focused != null && focused.isAttachedToWindow && !focused.isFocused) focused.requestFocus()
    }
}

internal fun RecoveryActivity.drawSetPage(pageName: String, size: ScreenSet.Size, decor: View, scale: Float): List<android.graphics.Bitmap> {
    page = pageName
    openedGroup = null
    groupParent = null
    sortMenuOpen = false
    folderSortMenuOpen = false
    render(resetScroll = false, snapshot = true)
    val showList = listPanel.visibility == View.VISIBLE
    if (showList) activeFileView().setSelection(0) else scroll.scrollTo(0, 0)
    ScreenSet.layoutExactly(decor, size.widthPx, size.heightPx)
    var total = size.heightPx
    if (showList) {
        // A list of thousands has no bottom to reach: its first screens, with the bar below it.
        val lv = activeFileView()
        val n = lv.adapter?.count ?: 0
        if (n > 0 && lv.lastVisiblePosition < n - 1) total = size.heightPx * ScreenSet.LIST_SCREENS
    } else {
        val child = scroll.getChildAt(0)
        if (child != null) total = size.heightPx + maxOf(0, child.measuredHeight - scroll.height)
    }
    total = minOf(total, size.heightPx * ScreenSet.MAX_PARTS)
    if (total != size.heightPx) ScreenSet.layoutExactly(decor, size.widthPx, total)
    return ScreenSet.drawParts(decor, size.widthPx, total, size.heightPx, scale)
}

/** A dialog built but never shown: drawn full length on the dimmed backdrop a real one has. */
internal fun RecoveryActivity.drawSetDialog(dialog: AlertDialog, size: ScreenSet.Size, scale: Float): List<android.graphics.Bitmap> {
    val d = dialog.window?.decorView ?: return emptyList()
    val margin = dp(16)
    val width = if (UiKit.isWideScreen(this)) dp(minOf(560, size.widthDp - 48)) else size.widthPx - 2 * margin
    d.measure(
        View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
    )
    d.layout(0, 0, d.measuredWidth, d.measuredHeight)
    // Never shown, so tick boxes are still mid-animation from unticked: finish them so the picture is true.
    d.jumpDrawablesToCurrentState()
    val dh = d.measuredHeight
    val fits = dh + 2 * margin <= size.heightPx
    val total = if (fits) size.heightPx else dh + 2 * margin
    val top = if (fits) (size.heightPx - dh) / 2 else margin
    return ScreenSet.drawParts(d, size.widthPx, total, size.heightPx, scale, SET_BACKDROP, (size.widthPx - width) / 2, top)
}

internal fun RecoveryActivity.restoreScreen(saved: SavedScreen, decor: View, width: Int, height: Int, rerender: Boolean) {
    page = saved.page
    openedGroup = saved.openedGroup
    groupParent = saved.groupParent
    sortMenuOpen = saved.sortMenuOpen
    folderSortMenuOpen = saved.folderSortMenuOpen
    searchOpen = saved.searchOpen
    searchOpenPage = saved.searchOpenPage
    if (rerender) render(resetScroll = false, snapshot = true)
    pendingScrollY = saved.pendingScrollY
    pendingListFirst = saved.pendingListFirst
    pendingListOffset = saved.pendingListOffset
    if (width <= 0 || height <= 0) return
    ScreenSet.layoutExactly(decor, width, height)
    if (saved.showList) {
        val lv = activeFileView()
        if (lv is ListView) lv.setSelectionFromTop(saved.listFirst, saved.listTop) else lv.setSelection(saved.listFirst)
        ScreenSet.layoutExactly(decor, width, height)
    } else {
        scroll.scrollTo(0, saved.scrollY)
    }
    decor.requestLayout()
    decor.invalidate()
}

/** JPEGs are made on the status thread, off the main thread; the bitmaps are freed as they go. */
internal fun RecoveryActivity.encodeSetParts(run: ScreenSetRun, size: ScreenSet.Size, step: ScreenSet.Step, parts: List<android.graphics.Bitmap>) {
    try {
        phoneStatusExecutor.execute {
            try {
                if (run.cancelled || !ScreenPictures.enabled(applicationContext)) return@execute
                // All parts of a screen or none: a half-encoded screen counts as not drawn.
                val encoded = parts.mapIndexed { i, bmp ->
                    val jpeg = java.io.ByteArrayOutputStream().use { out ->
                        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, ScreenPictures.JPEG_QUALITY, out)
                        out.toByteArray()
                    }
                    check(jpeg.isNotEmpty()) { "JPEG encode failed" }
                    ScreenSet.fileName(size.word, step, i + 1, parts.size) to jpeg
                }
                run.pictures.addAll(encoded)
            } catch (_: Throwable) {
                run.failedSteps.incrementAndGet()
            } finally {
                parts.forEach { it.recycle() }
            }
        }
    } catch (_: java.util.concurrent.RejectedExecutionException) {
        parts.forEach { it.recycle() }
    }
}

internal fun RecoveryActivity.finishScreenSet(run: ScreenSetRun) {
    run.finished = true
    val ctx = applicationContext
    val sink = screenSetSinkForTest
    val tokenSource = phoneStatusTokenForTest
    val clientFactory = phoneStatusClientForTest
    val journal = offloadJournal
    val sizes = run.sizes.map { it.word }
    try {
        // Queued after every picture's JPEG on the same thread, so the set is complete here.
        phoneStatusExecutor.execute {
            val at = System.currentTimeMillis()
            try {
                if (!ScreenPictures.enabled(ctx)) return@execute
                val pictures = synchronized(run.pictures) { run.pictures.toList() }
                if (pictures.isEmpty()) {
                    ScreenSet.recordResult(ctx, at, 0, sizes, "No screen could be drawn", run.longestMs)
                    return@execute
                }
                val hashes = pictures.associate { (name, bytes) -> name to ScreenSet.hash(bytes) }
                val failed = run.failedSteps.get()
                val before = ScreenSet.savedHashes(ctx)
                val result = if (sink != null) {
                    sink(pictures)
                    DriveOffload.ScreenSetResult(pictures.size, 0, 0, 0, hashes.keys)
                } else {
                    val token = if (tokenSource != null) tokenSource() else refreshDriveTokenSync()
                    if (token.isNullOrBlank()) {
                        ScreenSet.recordResult(ctx, at, 0, sizes, "Connect Google Drive in Transfers first", run.longestMs)
                        return@execute
                    }
                    val client = clientFactory?.invoke(token)
                        ?: DriveOffload(token, journal, tokenRefresher = { refreshDriveTokenSync() })
                    val unchanged = hashes.filter { (name, h) -> before[name] == h }.keys
                    // Only a full set may tidy away screens it has no picture of; a partial one keeps them.
                    client.writeScreenSet(pictures, sizes.toSet(), unchanged, complete = failed == 0) { ScreenPictures.enabled(ctx) }
                }
                // Remember only what Drive really holds now: a skipped (shared) picture is not "unchanged" next time.
                val notSaved = hashes.keys - result.savedNames
                ScreenSet.saveHashes(ctx, before - notSaved + hashes.filterKeys { it in result.savedNames })
                val problems = listOfNotNull(
                    if (failed > 0) "$failed of ${run.total} screens could not be drawn" else null,
                    if (result.skippedShared > 0) "${result.skippedShared} picture${if (result.skippedShared == 1) "" else "s"} not sent: shared in Drive" else null
                )
                ScreenSet.recordResult(ctx, at, result.savedNames.size, sizes, problems.joinToString("; ").ifEmpty { null }, run.longestMs)
            } catch (_: DriveOffload.ScreenPicturesOffException) {
                // Switched off mid-save: nothing more was sent.
            } catch (_: DriveOffload.SharedDestinationException) {
                ScreenSet.recordResult(ctx, at, 0, sizes, "Not sent: the Drive folder is shared", run.longestMs)
            } catch (e: DriveOffload.DriveException) {
                ScreenSet.recordResult(ctx, at, 0, sizes, "Drive error (${e.kind.name.lowercase(Locale.US)})", run.longestMs)
            } catch (t: Throwable) {
                ScreenSet.recordResult(ctx, at, 0, sizes, "Could not save (${t.javaClass.simpleName})", run.longestMs)
            } finally {
                ui { if (screenSetRun === run) screenSetRun = null }
            }
        }
    } catch (_: java.util.concurrent.RejectedExecutionException) {
        screenSetRun = null
    }
}
