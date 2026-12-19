package com.issisx.filemanager

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.view.Gravity
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView

/** Consolidated, plain-language Settings dialog with technical diagnostics tucked under Details. */
object SettingsUi {

    /**
     * Shows Settings. With [snapshot], builds the same dialog without showing it (for the "every screen"
     * pictures, drawn off-screen) and returns it.
     */
    fun show(
        activity: Activity,
        snapshot: Boolean = false,
        keys: ApiKeyStore,
        isBusy: () -> Boolean,
        onStatus: (String) -> Unit,
        onOpenIndex: () -> Unit,
        onIndexBatch: () -> Unit = {},
        onKeyChanged: () -> Unit,
        searchSummary: String = "",
        autoReadOn: Boolean = true,
        onAutoReadChanged: (Boolean) -> Unit = {},
        onScreenPicturesOn: () -> Unit = {},
        onScreenPicturesOff: () -> Unit = {},
        onOpenClaudeCosts: () -> Unit = {}
    ): AlertDialog {
        val outer = UiKit.vertical(activity).apply {
            setPadding(UiKit.dp(activity, 14), 0, UiKit.dp(activity, 14), UiKit.dp(activity, 6))
            setBackgroundColor(UiKit.BG)
        }
        fun addSection(): LinearLayout {
            if (outer.childCount > 0) {
                outer.addView(UiKit.divider(activity), LinearLayout.LayoutParams(-1, UiKit.dp(activity, 1)))
            }
            return UiKit.vertical(activity).apply {
                setPadding(0, UiKit.dp(activity, 7), 0, UiKit.dp(activity, 6))
                outer.addView(this, LinearLayout.LayoutParams(-1, -2))
            }
        }

        // 0. Installed app version & build number at top of Settings
        val pkg = activity.packageManager.getPackageInfo(activity.packageName, 0)
        val versionLabel = pkg.versionName?.takeIf { it.isNotBlank() } ?: "—"
        val versionCard = addSection()
        versionCard.addView(UiKit.label(activity, "File Manager", 15f, UiKit.INK, bold = true))
        versionCard.addView(
            UiKit.label(activity, "Version $versionLabel · Build ${pkg.longVersionCode}", 13f, UiKit.MUTED).apply {
                setPadding(0, UiKit.dp(activity, 2), 0, 0)
            }
        )

        // 1. Google Drive defaults
        val driveCard = addSection()
        driveCard.addView(UiKit.label(activity, "Google Drive", 15f, UiKit.INK, bold = true))
        driveCard.addView(
            UiKit.label(activity, "Defaults for new uploads.", 12f, UiKit.MUTED).apply {
                setPadding(0, UiKit.dp(activity, 3), 0, UiKit.dp(activity, 6))
            }
        )
        val mirrorBox = CheckBox(activity).apply {
            text = "Keep source subfolders by default"
            isChecked = DriveDestinationStore.mirrorFolders(activity)
            setTextColor(UiKit.INK)
            textSize = 13f
            minHeight = UiKit.dp(activity, UiKit.CONTROL)
            buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
            setOnCheckedChangeListener { _, checked -> DriveDestinationStore.setMirrorFolders(activity, checked) }
        }
        val moveBox = CheckBox(activity).apply {
            text = "Offer to delete local copies after backup is verified"
            isChecked = DriveDestinationStore.promptDeleteAfterVerify(activity)
            setTextColor(UiKit.INK)
            textSize = 13f
            minHeight = UiKit.dp(activity, UiKit.CONTROL)
            buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
            setOnCheckedChangeListener { _, checked -> DriveDestinationStore.setPromptDeleteAfterVerify(activity, checked) }
        }
        driveCard.addView(mirrorBox)
        driveCard.addView(moveBox)
        // Phone status file: lets Claude see what the app is doing without screenshots. Counts only, never names.
        fun statusNote() = "Counts, speeds and error types only, never file names. " +
            "Saved to My Drive › ${PhoneStatus.FOLDER_NAME}.\n${PhoneStatus.settingsLine(activity)}"
        val statusNoteLabel = UiKit.label(activity, statusNote(), 12f, UiKit.MUTED).apply {
            setPadding(UiKit.dp(activity, 32), 0, 0, UiKit.dp(activity, 4))
        }
        val statusBox = CheckBox(activity).apply {
            text = "Save a phone status file for Claude"
            isChecked = PhoneStatus.enabled(activity)
            setTextColor(UiKit.INK)
            textSize = 13f
            minHeight = UiKit.dp(activity, UiKit.CONTROL)
            buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
            setOnCheckedChangeListener { _, checked ->
                PhoneStatus.setEnabled(activity, checked)
                statusNoteLabel.text = statusNote()
            }
        }
        driveCard.addView(statusBox)
        driveCard.addView(statusNoteLabel)
        // Screen pictures: off until the user turns them on, because they show names.
        fun pictureNote() = "Nothing to tap: when you leave the app alone for a moment, it draws every screen, top " +
            "to bottom, at cover and inner size. Pictures show your file names and go only to this private Drive " +
            "folder, never a shared one. Off stops new ones; saved ones stay until you delete them." +
            (if (!ScreenPictures.enabled(activity)) ""
            else "\n" + ScreenSet.settingsLine(activity) + "\nScreen you're on: " + ScreenPictures.settingsLine(activity))
        val pictureNoteLabel = UiKit.label(activity, pictureNote(), 12f, UiKit.MUTED).apply {
            setPadding(UiKit.dp(activity, 32), 0, 0, UiKit.dp(activity, 4))
        }
        val pictureBox = CheckBox(activity).apply {
            text = "Save screen pictures for Claude"
            isChecked = ScreenPictures.enabled(activity)
            setTextColor(UiKit.INK)
            textSize = 13f
            minHeight = UiKit.dp(activity, UiKit.CONTROL)
            buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
            setOnCheckedChangeListener { _, checked ->
                ScreenPictures.setEnabled(activity, checked)
                pictureNoteLabel.text = pictureNote()
                if (checked) onScreenPicturesOn() else onScreenPicturesOff()
            }
        }
        driveCard.addView(pictureBox)
        driveCard.addView(pictureNoteLabel)

        // 2. Search inside files — single unified destination (no competing secondary indexing buttons)
        val dialogRef = arrayOfNulls<AlertDialog>(1)
        val idxCard = addSection()
        idxCard.addView(UiKit.label(activity, "Search inside files", 15f, UiKit.INK, bold = true))
        idxCard.addView(
            UiKit.label(
                activity,
                searchSummary.ifBlank { "Reads text from your documents, notes and pictures on this phone, for free." },
                12f,
                UiKit.MUTED
            ).apply { setPadding(0, UiKit.dp(activity, 3), 0, UiKit.dp(activity, 4)) }
        )
        idxCard.addView(CheckBox(activity).apply {
            text = "Read new files automatically"
            isChecked = autoReadOn
            setTextColor(UiKit.INK)
            textSize = 13f
            minHeight = UiKit.dp(activity, UiKit.CONTROL)
            buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
            setOnCheckedChangeListener { _, checked -> onAutoReadChanged(checked) }
        })
        idxCard.addView(
            UiKit.button(activity, "Open search index", primary = false, raised = true) {
                dialogRef[0]?.dismiss()
                onOpenIndex()
            },
            LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL))
        )

        // 3. Optional paid Claude AI organization & goal planning
        val aiCard = addSection()
        aiCard.addView(UiKit.label(activity, "Claude (optional · paid)", 15f, UiKit.INK, bold = true))
        aiCard.addView(
            UiKit.label(
                activity,
                if (keys.configured()) "A Claude key is saved on this phone. Claude runs only for Goal plan refining and Claude groups, after you approve the cost."
                else "Everything else is free on this phone. Add a key only if you want Claude for Goal plan refining or Claude groups.",
                12f,
                UiKit.MUTED
            ).apply { setPadding(0, UiKit.dp(activity, 3), 0, UiKit.dp(activity, 6)) }
        )
        // What Claude has cost, one tap from the full list.
        val spent = ClaudeMeter.totals()
        val spendRow = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        spendRow.addView(
            UiKit.label(
                activity,
                "Spent: ${ClaudeMeter.money(spent.monthUsd)} this month · ${ClaudeMeter.money(spent.allUsd)} all time",
                12.5f,
                UiKit.INK
            ),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        spendRow.addView(
            UiKit.button(activity, "See costs", primary = false, raised = true) {
                dialogRef[0]?.dismiss()
                onOpenClaudeCosts()
            },
            LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL)).apply { marginStart = UiKit.dp(activity, 8) }
        )
        aiCard.addView(spendRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 4) })
        // The Haiku/Sonnet/Opus choice and prices live only in the Goal planner, next to the run they price.
        val input = UiKit.styledInput(
            activity,
            if (keys.configured()) "Replace API key (optional)" else "Anthropic API key",
            password = true
        )
        aiCard.addView(input, LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiKit.dp(activity, 10); bottomMargin = UiKit.dp(activity, 6) })
        aiCard.addView(
            UiKit.label(activity, "You always approve the exact request and estimated cost before anything leaves your device.", 11.5f, UiKit.MUTED).apply {
                setPadding(0, 0, 0, UiKit.dp(activity, 8))
            }
        )
        val aiBtns = UiKit.horizontal(activity)
        aiBtns.addView(
            UiKit.button(activity, "Get API key", primary = false) {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://platform.claude.com/settings/keys")))
            },
            LinearLayout.LayoutParams(0, UiKit.dp(activity, UiKit.CONTROL), 1f)
        )
        if (keys.configured()) {
            aiBtns.addView(
                UiKit.button(activity, "Remove key", primary = false, dangerText = true) {
                    try {
                        keys.clear()
                        dialogRef[0]?.dismiss()
                        onStatus("Removed saved API key")
                        onKeyChanged()
                    } catch (_: Exception) {
                        onStatus("Could not remove saved key")
                    }
                },
                LinearLayout.LayoutParams(0, UiKit.dp(activity, UiKit.CONTROL), 1f).apply { marginStart = UiKit.dp(activity, 8) }
            )
        }
        aiCard.addView(aiBtns)

        // 4. Expandable technical diagnostics
        val appCard = addSection()
        val sha1 = StorageToolkit.apkSigningSha1(activity)
        val lastCrash = CrashReport.last(activity)
        val techDetails = buildString {
            append("Version: ").append(versionLabel).append(" (").append(pkg.longVersionCode).append(")\n")
            append("Package: ").append(activity.packageName)
            if (sha1 != null) append("\nOAuth SHA-1: ").append(sha1)
            if (lastCrash != null) append("\n\nLast crash report:\n").append(lastCrash.take(1500))
        }
        appCard.addView(
            UiKit.expandableDetails(activity, techDetails, labelClosed = "Diagnostics ▾", labelOpen = "Diagnostics ▴", copyLabel = "File Manager diagnostics")
        )

        val dialog = UiKit.dialogBuilder(activity)
            .setTitle("Settings")
            .setView(ScrollView(activity).apply { addView(outer) })
            .setNegativeButton("Close", null)
            .setPositiveButton("Save", null)
            .create()
        if (snapshot) {
            dialog.create()
            return UiKit.styleDialog(activity, dialog, track = false)
        }
        dialogRef[0] = dialog
        dialog.show()
        UiKit.styleDialog(activity, dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (input.text.isBlank()) {
                dialog.dismiss()
                return@setOnClickListener
            }
            if (isBusy()) {
                input.error = "Wait for the current task to finish first"
                return@setOnClickListener
            }
            try {
                val key = input.text.toString().trim()
                keys.save(key)
                check(keys.read() == key) { "Could not verify saved key" }
                input.text.clear()
                dialog.dismiss()
                onStatus("API key saved")
                onKeyChanged()
            } catch (e: Exception) {
                input.error = e.message ?: "Could not save key"
            }
        }
        return dialog
    }
}
