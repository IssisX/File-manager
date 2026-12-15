package com.issisx.filemanager

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView

/** Consolidated, plain-language Settings dialog with technical diagnostics tucked under Details. */
object SettingsUi {

    fun show(
        activity: Activity,
        keys: ApiKeyStore,
        isBusy: () -> Boolean,
        onStatus: (String) -> Unit,
        onOpenIndex: () -> Unit,
        onIndexBatch: () -> Unit,
        onKeyChanged: () -> Unit
    ) {
        val outer = UiKit.vertical(activity).apply {
            setPadding(UiKit.dp(activity, 16), UiKit.dp(activity, 12), UiKit.dp(activity, 16), UiKit.dp(activity, 12))
            setBackgroundColor(UiKit.BG)
        }
        fun addCard(): LinearLayout = UiKit.card(activity).also {
            outer.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 10) })
        }

        // 0. Installed app version & build number at top of Settings
        val pkg = activity.packageManager.getPackageInfo(activity.packageName, 0)
        val versionLabel = pkg.versionName?.takeIf { it.isNotBlank() } ?: "—"
        val versionCard = addCard()
        versionCard.addView(UiKit.label(activity, "File Manager", 15f, UiKit.INK, bold = true))
        versionCard.addView(
            UiKit.label(activity, "Version $versionLabel · Build ${pkg.longVersionCode}", 13f, UiKit.MUTED).apply {
                setPadding(0, UiKit.dp(activity, 2), 0, 0)
            }
        )

        // 1. Google Drive defaults
        val driveCard = addCard()
        driveCard.addView(UiKit.label(activity, "Google Drive", 15f, UiKit.INK, bold = true))
        driveCard.addView(
            UiKit.label(activity, "Defaults applied when you choose a folder for new uploads.", 12f, UiKit.MUTED).apply {
                setPadding(0, UiKit.dp(activity, 3), 0, UiKit.dp(activity, 6))
            }
        )
        val mirrorBox = CheckBox(activity).apply {
            text = "Keep source subfolders by default"
            isChecked = DriveDestinationStore.mirrorFolders(activity)
            setTextColor(UiKit.INK)
            textSize = 13f
            minHeight = UiKit.dp(activity, 48)
            buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
            setOnCheckedChangeListener { _, checked -> DriveDestinationStore.setMirrorFolders(activity, checked) }
        }
        val moveBox = CheckBox(activity).apply {
            text = "Offer to delete local copies after backup is verified"
            isChecked = DriveDestinationStore.promptDeleteAfterVerify(activity)
            setTextColor(UiKit.INK)
            textSize = 13f
            minHeight = UiKit.dp(activity, 48)
            buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
            setOnCheckedChangeListener { _, checked -> DriveDestinationStore.setPromptDeleteAfterVerify(activity, checked) }
        }
        driveCard.addView(mirrorBox)
        driveCard.addView(moveBox)

        // 2. Search inside files
        val dialogRef = arrayOfNulls<AlertDialog>(1)
        val idxCard = addCard()
        idxCard.addView(UiKit.label(activity, "Search inside files", 15f, UiKit.INK, bold = true))
        idxCard.addView(
            UiKit.label(
                activity,
                "Index PDFs, documents, code, and text in images on this device for faster search.",
                12f,
                UiKit.MUTED
            ).apply { setPadding(0, UiKit.dp(activity, 3), 0, UiKit.dp(activity, 10)) }
        )
        val idxBtns = UiKit.horizontal(activity)
        idxBtns.addView(
            UiKit.button(activity, "Open search index", primary = true) {
                dialogRef[0]?.dismiss()
                onOpenIndex()
            },
            LinearLayout.LayoutParams(0, UiKit.dp(activity, 48), 1f)
        )
        idxBtns.addView(
            UiKit.button(activity, "Index next 250", primary = false) {
                dialogRef[0]?.dismiss()
                onIndexBatch()
            },
            LinearLayout.LayoutParams(0, UiKit.dp(activity, 48), 1f).apply { marginStart = UiKit.dp(activity, 8) }
        )
        idxCard.addView(idxBtns)

        // 3. Optional AI organization & goal planning
        val aiCard = addCard()
        aiCard.addView(UiKit.label(activity, "AI goal planner & grouping (optional)", 15f, UiKit.INK, bold = true))
        aiCard.addView(
            UiKit.label(
                activity,
                if (keys.configured()) "Anthropic API key saved securely on this device. Local analysis runs first at $0."
                else "Local planning works at $0 without a key. Add an Anthropic API key for optional Claude refinement.",
                12f,
                UiKit.MUTED
            ).apply { setPadding(0, UiKit.dp(activity, 3), 0, UiKit.dp(activity, 10)) }
        )
        GoalPlanUi.addModelSelector(
            activity = activity,
            parent = aiCard,
            selectedModel = keys.selectedModel(),
            disabled = false
        ) { chosen ->
            keys.saveModel(chosen)
            onStatus("Claude model set to ${chosen.displayName}")
            onKeyChanged()
        }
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
            LinearLayout.LayoutParams(0, UiKit.dp(activity, 48), 1f)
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
                LinearLayout.LayoutParams(0, UiKit.dp(activity, 48), 1f).apply { marginStart = UiKit.dp(activity, 8) }
            )
        }
        aiCard.addView(aiBtns)

        // 4. Expandable technical diagnostics
        val appCard = addCard()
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
    }
}
