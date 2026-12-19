package com.issisx.filemanager

import android.app.AlertDialog
import android.provider.Settings

internal fun RecoveryActivity.preferences(snapshot: Boolean = false): AlertDialog =
    SettingsUi.show(
        activity = this,
        snapshot = snapshot,
        keys = keys,
        isBusy = { isIndexingActive() },
        onStatus = { setStatus(it) },
        onOpenIndex = { switch("Index") },
        onKeyChanged = { render(false) },
        searchSummary = "Names and sizes refresh on launch. Text search runs locally for free. Claude is separate.",
        autoReadOn = !automaticIndexPaused,
        onAutoReadChanged = { on ->
            if (on) {
                setAutomaticIndexPaused(false)
                indexPauseReason = null
                if (statusMessage.startsWith(WorkStatus.PAUSED)) setStatus("")
                requestAutomaticIndex()
            } else pauseDeviceIndexing()
            render(false)
        },
        onScreenPicturesOn = {
            // First picture right away (once it settles), so Settings shows whether saving works,
            // and a full set of every screen once the phone is left alone for a moment.
            lastScreenPictureKey = null
            lastScreenPictureAt = 0L
            scheduleScreenPicture()
            startScreenSet(force = true)
        },
        onScreenPicturesOff = { cancelScreenSet() },
        onOpenClaudeCosts = { showClaudeSheet() }
    )
