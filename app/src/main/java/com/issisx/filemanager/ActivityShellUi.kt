package com.issisx.filemanager

import android.content.Context.INPUT_METHOD_SERVICE
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.ListView
import java.io.File

internal fun RecoveryActivity.applyResponsiveMetrics() {
    if (!uiReady) return
    val hPad = UiKit.horizontalContentPadding(this, 12)
    val wide = UiKit.isWideScreen(this)
    header.setPadding(hPad, 0, hPad, 0)
    // The search field joins the header once there is room for it beside the title (Fold inner
    // screen at a large display size is ~590dp), instead of costing a row of its own.
    val inlineSearch = UiKit.headerFitsSearch(this)
    if (inlineSearch && searchBar.parent !== header) {
        root.removeView(searchBar)
        header.addView(searchBar, header.indexOfChild(searchToggle), LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 1.7f))
    } else if (!inlineSearch && searchBar.parent === header) {
        header.removeView(searchBar)
        root.addView(searchBar, root.indexOfChild(header) + 1, LinearLayout.LayoutParams(-1, -2))
    }
    searchBar.setPadding(if (inlineSearch) dp(8) else hPad, 0, if (inlineSearch) dp(4) else hPad, if (inlineSearch) 0 else dp(4))
    (liveDriveBanner.root.layoutParams as? LinearLayout.LayoutParams)?.apply {
        setMargins(hPad, dp(4), hPad, dp(2))
        liveDriveBanner.root.layoutParams = this
    }
    statusStrip.setPadding(dp(10), 0, dp(2), 0)
    (statusStrip.layoutParams as? LinearLayout.LayoutParams)?.apply {
        setMargins(hPad, dp(4), hPad, dp(2))
        statusStrip.layoutParams = this
    }
    normalContent.setPadding(hPad, dp(6), hPad, dp(12))
    listControls.setPadding(hPad, dp(2), hPad, 0)
    fileList.setPadding(hPad, 0, hPad, dp(8))
    fileColumns.setPadding(hPad, 0, hPad, dp(8))
    fileGrid.columnWidth = dp(if (wide) 196 else 152)
    fileGrid.horizontalSpacing = dp(if (wide) 10 else 8)
    fileGrid.setPadding(hPad, dp(4), hPad, dp(8))
    listFooterBar.setPadding(hPad, dp(4), hPad, dp(6))
    selectionBar.setPadding(hPad, 0, hPad, 0)
    navBar.setPadding(hPad, 0, hPad, 0)
}

internal fun RecoveryActivity.switch(name: String) {
    // An idle one-off message belongs to the page it came from. Pause and finish notices stay:
    // they describe the whole app and the pause one carries Resume.
    if (name != page && !anyLaneBusy() && !searching && !contentSearching && !analyzing &&
        !statusMessage.startsWith(WorkStatus.PAUSED) && !statusMessage.startsWith(WorkStatus.FINISHED)) {
        statusMessage = ""
        statusUsesAi = false
    }
    page = name
    limit = 80
    openedGroup = null
    groupParent = null
    sortMenuOpen = false
    folderSortMenuOpen = false
    render()
    if (name == "Largest") refreshCatalogView()
    if (name == "Drive") loadLocalReceipts(reconcile = false)
    if (name == "Index") refreshIndexOverview()
}

internal fun RecoveryActivity.openSearchField() {
    searchOpen = true
    searchOpenPage = page
    searchBar.visibility = View.VISIBLE
    searchToggle.visibility = View.GONE
    query.requestFocus()
    (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
        ?.showSoftInput(query, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
}

/**
 * [snapshot]: drawing a screen for the "every screen" set (see [captureSetStep]). It leaves scroll
 * positions, the crash-report screen and screen-picture timing alone; everything else is as usual.
 */
internal fun RecoveryActivity.render(resetScroll: Boolean = true, snapshot: Boolean = false) {
    if (!snapshot) {
        scheduleScreenPicture()
        CrashReport.operation = page + if (page == "Search") " / ${searchSort.name}" else ""
    }
    title.text = openedGroup?.name ?: when (page) {
        "Files" -> "Files"
        "Search" -> "Search"
        "Groups" -> "Claude groups"
        "Largest" -> "Largest files"
        "Copies" -> "Duplicate files"
        "Cleanup" -> "Cleanup"
        "Drive" -> "Transfers"
        "Index" -> "Search inside files"
        "Goals" -> "Goal planner"
        else -> "Storage"
    }
    // List pages that already filter one set of files give that room to the list instead.
    val pageHasSearch = openedGroup == null && page !in setOf("Drive", "Index", "Goals", "Largest", "Copies", "Cleanup")
    if (searchOpenPage != page) { searchOpen = false; searchOpenPage = page }
    // Typed words belong to the page they were typed on. Leaving it clears the box, so an old search
    // word doesn't sit on Storage or become what Claude groups organizes.
    // Drawing other pages for the "every screen" set is not leaving this one.
    if (!snapshot) {
        if (renderedPage != null && renderedPage != page && page != "Search" && query.text.isNotEmpty()) {
            query.text.clear()
            draftQuery = ""
        }
        renderedPage = page
    }
    val inlineSearch = UiKit.headerFitsSearch(this)
    val showField = pageHasSearch && (inlineSearch || searchOpen || page == "Search" || query.text.isNotEmpty())
    searchBar.visibility = if (showField) View.VISIBLE else View.GONE
    searchToggle.visibility = if (pageHasSearch && !showField) View.VISIBLE else View.GONE
    query.hint = when {
        page == "Files" && folder.isNotEmpty() -> "Search ${folder.substringAfterLast('/')}"
        page == "Groups" -> "Describe files to organize"
        else -> "Search all files"
    }
    tabs.forEach { (name, b) ->
        val active = when (name) {
            "Files" -> page in setOf("Files", "Search")
            "Drive" -> page == "Drive"
            else -> page !in setOf("Files", "Search", "Drive")
        }
        val indicator = if (active) android.graphics.drawable.LayerDrawable(
            arrayOf(android.graphics.drawable.ColorDrawable(UiKit.ACCENT))
        ).apply {
            setLayerHeight(0, dp(2))
            setLayerGravity(0, Gravity.TOP)
        } else null
        b.background = RippleDrawable(
            ColorStateList.valueOf(0x24ffffff), indicator, UiKit.round(this, Color.WHITE, 0)
        )
        b.setTextColor(if (active) UiKit.ACCENT else UiKit.MUTED)
        b.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        b.isSelected = active
    }
    updateSelectionBar()
    refreshLiveDriveBanner()
    refreshWork()

    val showList = openedGroup != null || page in setOf("Files", "Search", "Largest")
    if (!resetScroll && !snapshot) {
        if (!showList && pendingScrollY == 0 && scroll.scrollY > 0) {
            pendingScrollY = scroll.scrollY
        } else if (showList && pendingListFirst < 0 && listEntries.isNotEmpty()) {
            captureListScroll()
        }
    }
    scroll.visibility = if (showList) View.GONE else View.VISIBLE
    listPanel.visibility = if (showList) View.VISIBLE else View.GONE
    // Two columns only on tablet widths; the Fold inner screen gets one column of table rows.
    val wideList = showList && !gridMode && twoColumnList()
    fileList.visibility = if (gridMode || wideList) View.GONE else View.VISIBLE
    fileGrid.visibility = if (gridMode) View.VISIBLE else View.GONE
    if (isFileColumnsInitializedForUi()) fileColumns.visibility = if (wideList) View.VISIBLE else View.GONE
    backButton.visibility = if (openedGroup != null || page !in setOf("Home", "Files") || (folder.isNotEmpty() && page == "Files")) View.VISIBLE else View.GONE
    if (isOverflowButtonInitializedForUi()) {
        overflowButton.visibility = if (page == "Files" && openedGroup == null) View.VISIBLE else View.GONE
    }

    listFooterBar.removeAllViews()
    listFooterBar.visibility = View.GONE
    content = if (showList) listControls else normalContent
    listEntries = emptyList()
    liveDriveCard = null
    homeLive = null
    content.removeAllViews()

    if (!granted() && page != "Home") {
        content.addView(
            UiKit.emptyCard(
                this,
                R.drawable.ic_storage_outline,
                "File access required",
                "Allow all-files access in Android Settings to view and manage your files.",
                ctaLabel = "Allow file access",
                onCta = { allowed() }
            )
        )
    } else if (openedGroup != null) {
        groupsPage()
    } else {
        when (page) {
            "Files" -> browse()
            "Search" -> searchPage()
            "Groups" -> groupsPage()
            "Largest" -> largestPage()
            "Copies" -> copiesPage()
            "Cleanup" -> cleanupPage()
            "Drive" -> drivePage()
            "Index" -> indexPage()
            "Goals" -> goalsPage()
            else -> home()
        }
    }
    publishFileEntries()

    if (snapshot) return
    if (resetScroll) {
        pendingListFirst = -1
        pendingScrollY = 0
        if (showList) activeFileView().setSelection(0) else scroll.post { scroll.scrollTo(0, 0) }
    } else if (showList && pendingListFirst >= 0 && listEntries.isNotEmpty()) {
        val first = pendingListFirst
        val offset = pendingListOffset
        val active = activeFileView()
        val position = first.coerceIn(0, listEntries.lastIndex)
        fun restoreSelection() {
            if (listEntries.isNotEmpty() && active === activeFileView()) {
                if (active is ListView) active.setSelectionFromTop(position, offset) else active.setSelection(position)
            }
        }
        // Apply before any later rebuild can recapture the old top row.
        restoreSelection()
        pendingListFirst = -1
        active.post { restoreSelection() }
    } else if (!showList && pendingScrollY > 0) {
        val y = pendingScrollY
        scroll.post {
            val child = scroll.getChildAt(0)
            if (child != null) {
                val maxScroll = (child.height - scroll.height).coerceAtLeast(0)
                pendingScrollY = 0
                if (maxScroll > 0) scroll.scrollTo(0, y.coerceAtMost(maxScroll))
            }
        }
    }
}
