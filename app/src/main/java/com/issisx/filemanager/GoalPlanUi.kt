package com.issisx.filemanager

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView

/**
 * Plain-language UI renderer for Goal-driven file management ("Goals" page) and inline action editing.
 */
object GoalPlanUi {

    private val QUICK_GOALS = listOf(
        "Organize tax, invoice, and receipt documents across folders",
        "Recover storage space safely",
        "Archive large videos and photos to Google Drive",
        "Find exact duplicate copies across folders"
    )

    data class Callbacks(
        val onDraftGoalChanged: (String) -> Unit,
        val onScopeChanged: (String) -> Unit,
        val onModelChanged: (Haiku.ClaudeModel) -> Unit,
        val onBuildLocalPlan: (goalText: String, scopeFolder: String) -> Unit,
        val onOpenPlan: (planId: String) -> Unit,
        val onClosePlan: () -> Unit,
        val onDeletePlan: (planId: String) -> Unit,
        val onRefineWithClaude: (planId: String, model: Haiku.ClaudeModel) -> Unit,
        val onUpdateAction: (GoalPlanStore.PlanAction) -> Unit,
        val onToggleGroup: (planId: String, actionIds: List<String>, included: Boolean) -> Unit,
        val onApplyApproved: (planId: String) -> Unit,
        val onOpenSettings: () -> Unit,
        val onBuildAndRefineWithClaude: ((goalText: String, scopeFolder: String, model: Haiku.ClaudeModel) -> Unit)? = null
    )

    fun render(
        activity: Activity,
        container: LinearLayout,
        activePlan: GoalPlanStore.PlanRecord?,
        savedPlans: List<GoalPlanStore.PlanRecord>,
        draftGoal: String,
        scopeFolder: String,
        knownFolders: List<String>,
        selectedModel: Haiku.ClaudeModel,
        apiKeyConfigured: Boolean,
        intelCount: Int,
        busy: Boolean,
        callbacks: Callbacks
    ) {
        if (activePlan == null) {
            renderComposerAndPlans(
                activity, container, savedPlans, draftGoal, scopeFolder, knownFolders,
                selectedModel, apiKeyConfigured, intelCount, busy, callbacks
            )
        } else {
            renderPlanDetail(
                activity, container, activePlan, selectedModel, apiKeyConfigured, busy, callbacks
            )
        }
    }

    private fun renderComposerAndPlans(
        activity: Activity,
        container: LinearLayout,
        savedPlans: List<GoalPlanStore.PlanRecord>,
        draftGoal: String,
        scopeFolder: String,
        knownFolders: List<String>,
        selectedModel: Haiku.ClaudeModel,
        apiKeyConfigured: Boolean,
        intelCount: Int,
        busy: Boolean,
        callbacks: Callbacks
    ) {
        val composer = UiKit.card(activity)
        container.addView(composer, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 10) })

        val head = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(
            UiKit.iconBadge(activity, R.drawable.ic_ai_outline, UiKit.ACCENT, 36),
            LinearLayout.LayoutParams(UiKit.dp(activity, 36), UiKit.dp(activity, 36)).apply { marginEnd = UiKit.dp(activity, 10) }
        )
        val headText = UiKit.vertical(activity)
        headText.addView(UiKit.label(activity, "Goal planner", 16f, UiKit.INK, bold = true))
        headText.addView(
            UiKit.label(
                activity,
                "Describe what you want to organize or free up. Run locally on this device ($0) or refine with paid Claude AI.",
                12.5f,
                UiKit.MUTED
            )
        )
        head.addView(headText, LinearLayout.LayoutParams(0, -2, 1f))
        composer.addView(head, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 12) })

        val goalInput = EditText(activity).apply {
            hint = "Example: Gather tax receipts across folders into Documents/Taxes 2026"
            setText(draftGoal)
            setHintTextColor(UiKit.MUTED)
            setTextColor(UiKit.INK)
            textSize = 14f
            minLines = 2
            maxLines = 4
            minHeight = UiKit.dp(activity, 64)
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = UiKit.round(activity, UiKit.RAISED, 10, UiKit.LINE)
            setPadding(UiKit.dp(activity, 14), UiKit.dp(activity, 10), UiKit.dp(activity, 14), UiKit.dp(activity, 10))
            contentDescription = "File management goal"
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    callbacks.onDraftGoalChanged(s?.toString().orEmpty())
                }
            })
        }
        composer.addView(goalInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 8) })

        // Quick preset chips
        val presetScroll = HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false }
        val presetRow = UiKit.horizontal(activity)
        QUICK_GOALS.forEachIndexed { idx, preset ->
            val shortLabel = when (idx) {
                0 -> "Organize documents"
                1 -> "Recover space safely"
                2 -> "Archive large media"
                else -> "Find duplicates"
            }
            presetRow.addView(
                UiKit.chip(activity, shortLabel, selected = false) {
                    goalInput.setText(preset)
                    goalInput.setSelection(preset.length)
                    callbacks.onDraftGoalChanged(preset)
                },
                LinearLayout.LayoutParams(-2, -2).apply { if (idx > 0) marginStart = UiKit.dp(activity, 6) }
            )
        }
        presetScroll.addView(presetRow)
        composer.addView(presetScroll, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 10) })

        // Scope picker row
        val scopeRow = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        val scopeDisplay = if (scopeFolder.isEmpty()) "Scope: All of Internal storage" else "Scope: /$scopeFolder"
        scopeRow.addView(
            UiKit.label(activity, scopeDisplay, 12.5f, UiKit.MUTED).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
            },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = UiKit.dp(activity, 8) }
        )
        scopeRow.addView(
            UiKit.button(activity, "Change scope", primary = false, enabled = !busy) {
                val options = (listOf("All of Internal storage") + knownFolders.distinct().sorted().take(25)).toTypedArray()
                val dlg = UiKit.dialogBuilder(activity)
                    .setTitle("Choose scope")
                    .setItems(options) { _, which ->
                        callbacks.onScopeChanged(if (which == 0) "" else options[which])
                    }
                    .create()
                dlg.show()
                UiKit.styleDialog(activity, dlg)
            },
            LinearLayout.LayoutParams(-2, UiKit.dp(activity, 48))
        )
        composer.addView(scopeRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 12) })

        // 1. Strictly on-device ($0, zero AI tokens) section — completely separate from paid Claude models
        val localBox = UiKit.vertical(activity).apply {
            background = UiKit.round(activity, UiKit.RAISED, 10, UiKit.LINE)
            setPadding(UiKit.dp(activity, 12), UiKit.dp(activity, 10), UiKit.dp(activity, 12), UiKit.dp(activity, 12))
        }
        val localHead = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        localHead.addView(
            UiKit.label(activity, "On-device discovery (No AI)", 13f, UiKit.INK, bold = true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        localHead.addView(UiKit.badge(activity, "$0 · Local", UiKit.SUCCESS, UiKit.SUCCESS_BG))
        localBox.addView(localHead)
        localBox.addView(
            UiKit.label(
                activity,
                "Matches filenames, SHA-256 duplicates, and indexed text on your phone. Sends nothing to Anthropic.",
                11.5f,
                UiKit.MUTED
            ).apply { setPadding(0, UiKit.dp(activity, 4), 0, UiKit.dp(activity, 10)) }
        )
        localBox.addView(
            UiKit.button(activity, "Build local plan ($0)", primary = true, enabled = !busy) {
                val text = goalInput.text.toString().trim()
                if (text.isEmpty()) {
                    goalInput.error = "Describe what you want to organize or recover"
                    return@button
                }
                callbacks.onBuildLocalPlan(text, scopeFolder)
            },
            LinearLayout.LayoutParams(-1, UiKit.dp(activity, 48))
        )
        composer.addView(localBox, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 10) })

        // 2. Clearly separated Paid Claude AI section (Haiku, Sonnet, Opus are all paid per-token API models)
        val paidBox = UiKit.vertical(activity).apply {
            background = UiKit.round(activity, UiKit.BG, 10, UiKit.LINE)
            setPadding(UiKit.dp(activity, 12), UiKit.dp(activity, 10), UiKit.dp(activity, 12), UiKit.dp(activity, 12))
        }
        val paidHead = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        paidHead.addView(
            UiKit.label(activity, "Optional Claude AI refinement", 13f, UiKit.INK, bold = true),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = UiKit.dp(activity, 8) }
        )
        paidHead.addView(UiKit.badge(activity, "Paid API", UiKit.ACCENT, UiKit.ACCENT_BG))
        paidBox.addView(paidHead, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 6) })

        var activePaidModel = selectedModel
        fun paidCtaLabel(m: Haiku.ClaudeModel): String =
            if (apiKeyConfigured) "Build & refine with ${m.shortName} (Paid API)"
            else "Add API key for paid ${m.shortName}…"

        lateinit var paidButton: android.widget.Button
        addModelSelector(
            activity = activity,
            parent = paidBox,
            selectedModel = selectedModel,
            disabled = busy,
            subtitle = "Haiku, Sonnet, and Opus use your Anthropic API key and bill per token (you approve estimated cost before sending).",
            onSelect = { chosen ->
                activePaidModel = chosen
                paidButton.text = paidCtaLabel(chosen)
                callbacks.onModelChanged(chosen)
            }
        )
        paidButton = UiKit.button(
            activity,
            paidCtaLabel(selectedModel),
            primary = false,
            raised = true,
            enabled = !busy
        ) {
            if (!apiKeyConfigured) {
                callbacks.onOpenSettings()
                return@button
            }
            val text = goalInput.text.toString().trim()
            if (text.isEmpty()) {
                goalInput.error = "Describe what you want to organize or recover"
                return@button
            }
            val handler = callbacks.onBuildAndRefineWithClaude
            if (handler != null) {
                handler(text, scopeFolder, activePaidModel)
            } else {
                callbacks.onBuildLocalPlan(text, scopeFolder)
            }
        }
        paidBox.addView(
            paidButton,
            LinearLayout.LayoutParams(-1, UiKit.dp(activity, 48)).apply { topMargin = UiKit.dp(activity, 10) }
        )
        composer.addView(paidBox)

        if (intelCount > 0) {
            composer.addView(
                UiKit.label(
                    activity,
                    "${UiKit.plural(intelCount, "file")} already analyzed and remembered on this device for faster reuse.",
                    11.5f,
                    UiKit.MUTED
                ).apply { setPadding(0, UiKit.dp(activity, 8), 0, 0) }
            )
        }

        // Saved & resumable plans list
        container.addView(
            UiKit.label(activity, "Saved plans", 14.5f, UiKit.INK, bold = true).apply {
                setPadding(UiKit.dp(activity, 2), UiKit.dp(activity, 6), 0, UiKit.dp(activity, 6))
            }
        )
        if (savedPlans.isEmpty()) {
            container.addView(
                UiKit.emptyCard(
                    activity,
                    R.drawable.ic_folder_outline,
                    "No saved plans yet",
                    "Enter a goal above to inspect files across folders, review evidence and savings, and apply only what you approve."
                )
            )
            return
        }

        for (plan in savedPlans) {
            val card = UiKit.card(activity)
            container.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 8) })

            val top = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
            top.addView(
                UiKit.label(activity, plan.goalText, 14.5f, UiKit.INK, bold = true).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = UiKit.dp(activity, 8) }
            )
            val (badgeInk, badgeBg) = statusColors(plan.status)
            top.addView(UiKit.badge(activity, plan.status.label, badgeInk, badgeBg))
            card.addView(top)

            val metaParts = ArrayList<String>()
            metaParts.add(UiKit.plural(plan.actions.size, "item"))
            if (plan.doneCount > 0) metaParts.add("${plan.doneCount} done")
            if (plan.estimatedRecoverableBytes > 0L) {
                metaParts.add("Saves ~${UiKit.formatBytes(activity, plan.estimatedRecoverableBytes)}")
            }
            metaParts.add(if (plan.usedAi) Haiku.ClaudeModel.fromId(plan.modelId).shortName else "Local ($0)")
            card.addView(
                UiKit.label(activity, metaParts.joinToString(" · "), 12f, UiKit.MUTED).apply {
                    setPadding(0, UiKit.dp(activity, 4), 0, UiKit.dp(activity, 8))
                }
            )

            val btns = UiKit.horizontal(activity)
            btns.addView(
                UiKit.button(
                    activity,
                    if (plan.doneCount > 0 && plan.includedActionableCount > 0) "Resume plan" else "Open plan",
                    primary = true,
                    enabled = !busy
                ) { callbacks.onOpenPlan(plan.id) },
                LinearLayout.LayoutParams(0, UiKit.dp(activity, 48), 1f)
            )
            btns.addView(
                UiKit.button(activity, "Remove", primary = false, enabled = !busy, dangerText = true) {
                    callbacks.onDeletePlan(plan.id)
                },
                LinearLayout.LayoutParams(-2, UiKit.dp(activity, 48)).apply { marginStart = UiKit.dp(activity, 8) }
            )
            card.addView(btns)
        }
    }

    private fun renderPlanDetail(
        activity: Activity,
        container: LinearLayout,
        plan: GoalPlanStore.PlanRecord,
        selectedModel: Haiku.ClaudeModel,
        apiKeyConfigured: Boolean,
        busy: Boolean,
        callbacks: Callbacks
    ) {
        // Top nav row
        val navRow = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        navRow.addView(
            UiKit.button(activity, "‹ All plans", primary = false, enabled = !busy) { callbacks.onClosePlan() },
            LinearLayout.LayoutParams(-2, UiKit.dp(activity, 48))
        )
        navRow.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        val (stInk, stBg) = statusColors(plan.status)
        navRow.addView(UiKit.badge(activity, plan.status.label, stInk, stBg))
        container.addView(navRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 8) })

        // Summary, savings & coverage card
        val summaryCard = UiKit.card(activity)
        container.addView(summaryCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 10) })

        summaryCard.addView(UiKit.label(activity, plan.goalText, 16f, UiKit.INK, bold = true))
        val scopeLabel = if (plan.scopeFolder.isEmpty()) "All of Internal storage" else "/${plan.scopeFolder}"
        summaryCard.addView(
            UiKit.label(activity, "Scope: $scopeLabel", 12f, UiKit.MUTED).apply {
                setPadding(0, UiKit.dp(activity, 2), 0, UiKit.dp(activity, 6))
            }
        )
        if (plan.aiSummary.isNotBlank()) {
            summaryCard.addView(
                UiKit.label(activity, plan.aiSummary, 13f, UiKit.INK).apply {
                    setPadding(0, 0, 0, UiKit.dp(activity, 10))
                }
            )
        }

        // Metrics pills
        val metricsRow = UiKit.horizontal(activity)
        val savingsBox = UiKit.vertical(activity).apply {
            background = UiKit.round(activity, UiKit.RAISED, 10, UiKit.LINE)
            setPadding(UiKit.dp(activity, 10), UiKit.dp(activity, 8), UiKit.dp(activity, 10), UiKit.dp(activity, 8))
        }
        savingsBox.addView(UiKit.label(activity, "Estimated savings", 11.5f, UiKit.MUTED))
        savingsBox.addView(
            UiKit.label(
                activity,
                if (plan.estimatedRecoverableBytes > 0L) UiKit.formatBytes(activity, plan.estimatedRecoverableBytes) else "Organize only",
                15f,
                if (plan.estimatedRecoverableBytes > 0L) UiKit.ACCENT else UiKit.INK,
                bold = true
            )
        )
        val savingsDetail = buildString {
            val parts = ArrayList<String>()
            if (plan.estimatedDirectDeleteBytes > 0L) parts.add("${UiKit.formatBytes(activity, plan.estimatedDirectDeleteBytes)} delete")
            if (plan.estimatedOffloadBytes > 0L) parts.add("${UiKit.formatBytes(activity, plan.estimatedOffloadBytes)} Drive")
            if (plan.estimatedMoveBytes > 0L) parts.add("${UiKit.formatBytes(activity, plan.estimatedMoveBytes)} to organize")
            append(if (parts.isEmpty()) "No space change selected" else parts.joinToString(" · "))
        }
        savingsBox.addView(UiKit.label(activity, savingsDetail, 11f, UiKit.MUTED))

        val covBox = UiKit.vertical(activity).apply {
            background = UiKit.round(activity, UiKit.RAISED, 10, UiKit.LINE)
            setPadding(UiKit.dp(activity, 10), UiKit.dp(activity, 8), UiKit.dp(activity, 10), UiKit.dp(activity, 8))
        }
        covBox.addView(UiKit.label(activity, "Coverage", 11.5f, UiKit.MUTED))
        covBox.addView(
            UiKit.label(
                activity,
                "${plan.analyzedFiles} of ${plan.totalCatalogFiles} files",
                15f,
                UiKit.INK,
                bold = true
            )
        )
        covBox.addView(
            UiKit.label(
                activity,
                "${UiKit.plural(plan.distinctDirectories, "folder")} · ${plan.reusedIntelFiles} cached",
                11f,
                UiKit.MUTED
            )
        )
        metricsRow.addView(savingsBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        metricsRow.addView(covBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { marginStart = UiKit.dp(activity, 8) })
        summaryCard.addView(metricsRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 8) })

        val detailsText = buildString {
            append(plan.coverageSummary).append("\n")
            append("Text content available: ").append(UiKit.plural(plan.indexedFiles, "file")).append('\n')
            append("Reused cached intelligence: ").append(UiKit.plural(plan.reusedIntelFiles, "file")).append('\n')
            append("Batches completed: ").append(plan.batchesCompleted).append(" of ").append(plan.batchCount).append("\n")
            append("Cost / usage: ").append(plan.aiUsageSummary)
        }
        summaryCard.addView(
            UiKit.expandableDetails(
                activity,
                detailsText,
                labelClosed = "Coverage & cost details ▾",
                labelOpen = "Coverage & cost details ▴",
                copyLabel = "Goal plan coverage"
            )
        )

        if (!GoalPlanner.parseIntent(plan.goalText).duplicateOnly) {
            // Optional Claude refinement card
            val aiCard = UiKit.card(activity)
            container.addView(aiCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 10) })
            aiCard.addView(UiKit.label(activity, "Optional Claude refinement", 14.5f, UiKit.INK, bold = true))
            aiCard.addView(
                UiKit.label(
                    activity,
                    "Local analysis already ran at $0. You can refine or analyze another batch with Claude — you approve the exact request and cost before anything is sent.",
                    12f,
                    UiKit.MUTED
                ).apply { setPadding(0, UiKit.dp(activity, 3), 0, UiKit.dp(activity, 10)) }
            )
            var currentModel = selectedModel
            fun labelFor(m: Haiku.ClaudeModel): String = when {
                !apiKeyConfigured -> "Add API key in Settings"
                plan.batchesCompleted == 0 -> "Refine with ${m.shortName} (Batch 1)"
                else -> "Analyze next batch with ${m.shortName} (${plan.batchesCompleted + 1}/${maxOf(plan.batchCount, plan.batchesCompleted + 1)})"
            }
            lateinit var batchBtn: android.widget.Button
            addModelSelector(activity, aiCard, selectedModel, busy) { chosen ->
                currentModel = chosen
                batchBtn.text = labelFor(chosen)
                callbacks.onModelChanged(chosen)
            }

            batchBtn = UiKit.button(activity, labelFor(currentModel), primary = false, enabled = !busy) {
                if (!apiKeyConfigured) callbacks.onOpenSettings()
                else callbacks.onRefineWithClaude(plan.id, currentModel)
            }
            aiCard.addView(
                batchBtn,
                LinearLayout.LayoutParams(-1, UiKit.dp(activity, 48)).apply { topMargin = UiKit.dp(activity, 10) }
            )
        }

        // Proposed actions (editable)
        val doneSummary = if (plan.doneCount > 0) " · ${plan.doneCount} completed" else ""
        container.addView(
            UiKit.label(
                activity,
                "Proposed actions (${plan.actions.size}$doneSummary)",
                14.5f,
                UiKit.INK,
                bold = true
            ).apply { setPadding(UiKit.dp(activity, 2), UiKit.dp(activity, 4), 0, UiKit.dp(activity, 6)) }
        )

        if (plan.actions.isEmpty()) {
            container.addView(
                UiKit.emptyCard(
                    activity,
                    R.drawable.ic_file_outline,
                    "No matching files found locally",
                    if (GoalPlanner.parseIntent(plan.goalText).duplicateOnly) "No exact duplicate candidates in the analyzed scope. Try another scope." else "Try a broader goal, change scope, or run an optional Claude batch to inspect more files."
                )
            )
        } else {
            val grouped = LinkedHashMap<String, MutableList<GoalPlanStore.PlanAction>>()
            for (a in plan.actions) {
                grouped.getOrPut(a.title) { mutableListOf() }.add(a)
            }
            for ((groupTitle, groupActions) in grouped) {
                val gCard = UiKit.card(activity)
                container.addView(gCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 10) })

                val gHead = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
                val gHeadText = UiKit.vertical(activity)
                gHeadText.addView(UiKit.label(activity, groupTitle, 14.5f, UiKit.INK, bold = true))
                val gBytes = groupActions.sumOf { it.sourceBytes }
                val batches = groupActions.map { it.sourceBatch }.distinct().sorted()
                val sourceTag = if (batches == listOf(0)) "Local ($0)" else "Claude batch ${batches.filter { it > 0 }.joinToString(",")}"
                gHeadText.addView(
                    UiKit.label(
                        activity,
                        "${UiKit.plural(groupActions.size, "file")} · ${UiKit.formatBytes(activity, gBytes)} · $sourceTag",
                        12f,
                        UiKit.MUTED
                    )
                )
                gHead.addView(gHeadText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = UiKit.dp(activity, 8) })

                val editableInGroup = groupActions.filter {
                    it.execStatus != GoalPlanStore.ExecStatus.DONE && it.execStatus != GoalPlanStore.ExecStatus.QUEUED_DRIVE
                }
                if (editableInGroup.size > 1) {
                    val allChecked = editableInGroup.all { it.included }
                    gHead.addView(
                        UiKit.button(activity, if (allChecked) "Uncheck all" else "Check all", primary = false, enabled = !busy) {
                            callbacks.onToggleGroup(plan.id, editableInGroup.map { it.id }, !allChecked)
                        },
                        LinearLayout.LayoutParams(-2, UiKit.dp(activity, 48))
                    )
                }
                gCard.addView(gHead, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 8) })

                groupActions.forEachIndexed { idx, action ->
                    if (idx > 0) {
                        gCard.addView(
                            UiKit.divider(activity),
                            LinearLayout.LayoutParams(-1, UiKit.dp(activity, 1)).apply {
                                topMargin = UiKit.dp(activity, 6)
                                bottomMargin = UiKit.dp(activity, 6)
                            }
                        )
                    }
                    renderActionRow(activity, gCard, action, busy, callbacks.onUpdateAction)
                }
            }
        }

        // Bottom review & execute card
        val execCard = UiKit.card(activity, strokeColor = UiKit.ACCENT)
        container.addView(execCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 16) })

        val actionable = plan.actions.filter { it.isActionable }
        val moveN = actionable.count { it.actionType == GoalPlanStore.ActionType.MOVE }
        val renN = actionable.count { it.actionType == GoalPlanStore.ActionType.RENAME }
        val driveN = actionable.count { it.actionType == GoalPlanStore.ActionType.OFFLOAD_DRIVE }
        val delN = actionable.count { it.actionType == GoalPlanStore.ActionType.DELETE }

        val breakdown = buildList {
            if (moveN > 0) add("$moveN move")
            if (renN > 0) add("$renN rename")
            if (driveN > 0) add("$driveN Drive archive")
            if (delN > 0) add("$delN delete")
        }.joinToString(" · ").ifEmpty { "Select actions above to apply" }

        execCard.addView(UiKit.label(activity, "Ready to apply: ${UiKit.plural(actionable.size, "action")}", 14.5f, UiKit.INK, bold = true))
        execCard.addView(
            UiKit.label(activity, breakdown, 12.5f, if (delN > 0) UiKit.DANGER else UiKit.MUTED).apply {
                setPadding(0, UiKit.dp(activity, 2), 0, UiKit.dp(activity, 10))
            }
        )

        val ctaText = when {
            actionable.isEmpty() && plan.doneCount > 0 -> "Plan completed (${plan.doneCount} done)"
            actionable.isEmpty() -> "No actions selected"
            plan.doneCount > 0 -> "Resume remaining (${actionable.size})"
            else -> "Review & apply (${actionable.size})"
        }
        execCard.addView(
            UiKit.button(activity, ctaText, primary = true, enabled = !busy && actionable.isNotEmpty()) {
                callbacks.onApplyApproved(plan.id)
            },
            LinearLayout.LayoutParams(-1, UiKit.dp(activity, 48))
        )
    }

    private fun renderActionRow(
        activity: Activity,
        parent: LinearLayout,
        action: GoalPlanStore.PlanAction,
        busy: Boolean,
        onUpdateAction: (GoalPlanStore.PlanAction) -> Unit
    ) {
        val locked = action.execStatus == GoalPlanStore.ExecStatus.DONE ||
            action.execStatus == GoalPlanStore.ExecStatus.QUEUED_DRIVE

        val row = UiKit.horizontal(activity).apply { gravity = Gravity.TOP }
        val check = CheckBox(activity).apply {
            isChecked = action.included
            isEnabled = !busy && !locked
            minWidth = UiKit.dp(activity, 48)
            minHeight = UiKit.dp(activity, 48)
            buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
            contentDescription = "Include ${action.sourcePath}"
            setOnCheckedChangeListener { _, checked ->
                if (checked != action.included) {
                    onUpdateAction(action.copy(included = checked, userEdited = true))
                }
            }
        }
        row.addView(check, LinearLayout.LayoutParams(UiKit.dp(activity, 48), UiKit.dp(activity, 48)))

        val body = UiKit.vertical(activity)
        val badgeRow = UiKit.FlowRow(activity, horizontalGapDp = 6, verticalGapDp = 6)
        val (actInk, actBg) = actionColors(action.actionType)
        badgeRow.addView(UiKit.badge(activity, action.actionType.label, actInk, actBg))

        val (confInk, confBg) = when (action.confidence) {
            GoalPlanStore.Confidence.HIGH -> UiKit.SUCCESS to UiKit.SUCCESS_BG
            GoalPlanStore.Confidence.MEDIUM -> UiKit.ACCENT to UiKit.ACCENT_BG
            GoalPlanStore.Confidence.LOW -> UiKit.MUTED to UiKit.RAISED
        }
        badgeRow.addView(UiKit.badge(activity, action.confidence.label, confInk, confBg))

        if (action.execStatus != GoalPlanStore.ExecStatus.PENDING) {
            val (exInk, exBg) = execColors(action.execStatus)
            badgeRow.addView(UiKit.badge(activity, action.execStatus.label, exInk, exBg))
        }
        body.addView(badgeRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 6) })

        val fileName = action.sourcePath.substringAfterLast('/')
        val folderPath = action.sourcePath.substringBeforeLast('/', "Internal storage")
        body.addView(UiKit.label(activity, fileName, 14f, UiKit.INK, bold = true))
        body.addView(
            UiKit.label(
                activity,
                "$folderPath · ${UiKit.formatBytes(activity, action.sourceBytes)}",
                12f,
                UiKit.MUTED
            )
        )
        body.addView(
            UiKit.label(
                activity,
                "→ ${action.targetSummary()}",
                12.5f,
                if (action.actionType == GoalPlanStore.ActionType.DELETE) UiKit.DANGER else UiKit.ACCENT,
                bold = true
            ).apply { setPadding(0, UiKit.dp(activity, 2), 0, UiKit.dp(activity, 4)) }
        )
        body.addView(UiKit.label(activity, "Why: ${action.evidence}", 12f, UiKit.INK))
        body.addView(
            UiKit.label(activity, "Note: ${action.uncertainty}", 11.5f, UiKit.MUTED).apply {
                setPadding(0, UiKit.dp(activity, 2), 0, 0)
            }
        )

        if (action.execResultPath.isNotBlank() && action.execStatus == GoalPlanStore.ExecStatus.DONE) {
            body.addView(
                UiKit.label(activity, "Applied → /${action.execResultPath}", 12f, UiKit.SUCCESS, bold = true).apply {
                    setPadding(0, UiKit.dp(activity, 3), 0, 0)
                }
            )
        }
        if (action.execError.isNotBlank()) {
            body.addView(
                UiKit.label(activity, "Issue: ${action.execError}", 12f, UiKit.DANGER).apply {
                    setPadding(0, UiKit.dp(activity, 3), 0, 0)
                }
            )
        }

        if (!locked) {
            body.addView(
                UiKit.button(activity, "Edit action", primary = false, enabled = !busy) {
                    showEditActionDialog(activity, action, onUpdateAction)
                },
                LinearLayout.LayoutParams(-2, UiKit.dp(activity, 48)).apply { topMargin = UiKit.dp(activity, 8) }
            )
        }

        row.addView(body, LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(row)
    }

    fun addModelSelector(
        activity: Activity,
        parent: LinearLayout,
        selectedModel: Haiku.ClaudeModel,
        disabled: Boolean,
        subtitle: String? = null,
        onSelect: (Haiku.ClaudeModel) -> Unit
    ) {
        parent.addView(
            UiKit.label(activity, "Claude model (Haiku is economical default)", 12.5f, UiKit.INK, bold = true).apply {
                setPadding(0, 0, 0, UiKit.dp(activity, if (subtitle != null) 2 else 6))
            }
        )
        if (!subtitle.isNullOrBlank()) {
            parent.addView(
                UiKit.label(activity, subtitle, 11.5f, UiKit.MUTED).apply {
                    setPadding(0, 0, 0, UiKit.dp(activity, 8))
                }
            )
        }
        val chipRow = UiKit.horizontal(activity)
        val guidanceLabel = UiKit.label(activity, selectedModel.costGuidance, 11.5f, UiKit.MUTED)
        val buttons = ArrayList<Pair<Haiku.ClaudeModel, android.widget.Button>>()

        fun refreshChips(current: Haiku.ClaudeModel) {
            guidanceLabel.text = current.costGuidance
            for ((m, b) in buttons) {
                UiKit.applyChipStyle(activity, b, m == current)
            }
        }

        Haiku.ClaudeModel.entries.forEachIndexed { idx, model ->
            val label = when (model) {
                Haiku.ClaudeModel.HAIKU -> "Haiku · 1×"
                Haiku.ClaudeModel.SONNET -> "Sonnet · 20×"
                Haiku.ClaudeModel.OPUS -> "Opus · 40×"
            }
            val chip = UiKit.chip(activity, label, selected = model == selectedModel) {
                if (!disabled) {
                    refreshChips(model)
                    onSelect(model)
                }
            }.apply {
                textSize = 12f
                setPadding(UiKit.dp(activity, 6), 0, UiKit.dp(activity, 6), 0)
            }
            UiKit.applyEnabledState(chip, !disabled)
            buttons.add(model to chip)
            chipRow.addView(
                chip,
                LinearLayout.LayoutParams(0, UiKit.dp(activity, 48), 1f).apply {
                    if (idx > 0) marginStart = UiKit.dp(activity, 6)
                }
            )
        }
        parent.addView(chipRow)
        parent.addView(
            guidanceLabel.apply { setPadding(0, UiKit.dp(activity, 6), 0, 0) }
        )
    }

    fun showEditActionDialog(
        activity: Activity,
        action: GoalPlanStore.PlanAction,
        onSave: (GoalPlanStore.PlanAction) -> Unit
    ) {
        val body = UiKit.vertical(activity).apply {
            setPadding(UiKit.dp(activity, 18), UiKit.dp(activity, 12), UiKit.dp(activity, 18), UiKit.dp(activity, 12))
            setBackgroundColor(UiKit.SURFACE)
        }
        body.addView(UiKit.label(activity, action.sourcePath, 13f, UiKit.MUTED).apply {
            setPadding(0, 0, 0, UiKit.dp(activity, 8))
        })

        val radioGroup = RadioGroup(activity)
        val radioByType = LinkedHashMap<GoalPlanStore.ActionType, Int>()
        GoalPlanStore.ActionType.entries.forEach { t ->
            val id = View.generateViewId()
            radioByType[t] = id
            radioGroup.addView(RadioButton(activity).apply {
                this.id = id
                text = t.label
                setTextColor(UiKit.INK)
                textSize = 14f
                minHeight = UiKit.dp(activity, 48)
                buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
                isChecked = t == action.actionType
            })
        }
        body.addView(radioGroup)

        val targetLabel = UiKit.label(activity, "Destination folder (relative to Internal storage)", 12f, UiKit.MUTED).apply {
            setPadding(0, UiKit.dp(activity, 10), 0, UiKit.dp(activity, 4))
        }
        val targetInput = UiKit.styledInput(activity, "e.g. Documents/Taxes 2026", action.targetDir)
        val renameLabel = UiKit.label(activity, "New file name", 12f, UiKit.MUTED).apply {
            setPadding(0, UiKit.dp(activity, 10), 0, UiKit.dp(activity, 4))
        }
        val renameInput = UiKit.styledInput(
            activity,
            "New filename",
            action.newName.ifEmpty { action.sourcePath.substringAfterLast('/') }
        )

        fun updateFields(type: GoalPlanStore.ActionType) {
            val showTarget = type == GoalPlanStore.ActionType.MOVE || type == GoalPlanStore.ActionType.OFFLOAD_DRIVE
            val showRename = type == GoalPlanStore.ActionType.RENAME
            targetLabel.text = if (type == GoalPlanStore.ActionType.OFFLOAD_DRIVE) "Google Drive folder label" else "Destination folder (relative to Internal storage)"
            targetLabel.visibility = if (showTarget) View.VISIBLE else View.GONE
            targetInput.visibility = if (showTarget) View.VISIBLE else View.GONE
            renameLabel.visibility = if (showRename) View.VISIBLE else View.GONE
            renameInput.visibility = if (showRename) View.VISIBLE else View.GONE
        }
        updateFields(action.actionType)
        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            val picked = radioByType.entries.firstOrNull { it.value == checkedId }?.key ?: GoalPlanStore.ActionType.REVIEW_ONLY
            updateFields(picked)
        }

        body.addView(targetLabel)
        body.addView(targetInput)
        body.addView(renameLabel)
        body.addView(renameInput)

        val includeBox = CheckBox(activity).apply {
            text = "Include this action when applying plan"
            isChecked = action.included
            setTextColor(UiKit.INK)
            textSize = 13f
            minHeight = UiKit.dp(activity, 48)
            buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
        }
        body.addView(includeBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiKit.dp(activity, 8) })

        val dialog = UiKit.dialogBuilder(activity)
            .setTitle("Edit action")
            .setView(ScrollView(activity).apply { addView(body) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save", null)
            .create()
        dialog.show()
        UiKit.styleDialog(activity, dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val chosenType = radioByType.entries.firstOrNull { it.value == radioGroup.checkedRadioButtonId }?.key
                ?: GoalPlanStore.ActionType.REVIEW_ONLY
            var targetDir = ""
            var newName = ""
            when (chosenType) {
                GoalPlanStore.ActionType.MOVE -> {
                    val clean = Haiku.sanitizeRelativeTargetDir(targetInput.text.toString())
                    if (clean.isEmpty()) {
                        targetInput.error = "Enter a valid destination folder"
                        return@setOnClickListener
                    }
                    targetDir = clean
                }
                GoalPlanStore.ActionType.OFFLOAD_DRIVE -> {
                    targetDir = Haiku.sanitizeRelativeTargetDir(targetInput.text.toString())
                }
                GoalPlanStore.ActionType.RENAME -> {
                    val candidate = renameInput.text.toString().trim()
                    try {
                        newName = StorageToolkit.validateSingleName(candidate, "File name")
                    } catch (e: Exception) {
                        renameInput.error = e.message ?: "Invalid file name"
                        return@setOnClickListener
                    }
                }
                else -> Unit
            }
            val nextStatus = if (action.execStatus == GoalPlanStore.ExecStatus.FAILED) {
                GoalPlanStore.ExecStatus.PENDING
            } else {
                action.execStatus
            }
            onSave(
                action.copy(
                    actionType = chosenType,
                    targetDir = targetDir,
                    newName = newName,
                    included = if (chosenType == GoalPlanStore.ActionType.REVIEW_ONLY) false else includeBox.isChecked,
                    execStatus = nextStatus,
                    execError = "",
                    userEdited = true,
                    keepPath = if (chosenType == GoalPlanStore.ActionType.DELETE) action.keepPath else "",
                    keepBytes = if (chosenType == GoalPlanStore.ActionType.DELETE) action.keepBytes else -1L,
                    keepModified = if (chosenType == GoalPlanStore.ActionType.DELETE) action.keepModified else -1L,
                    keepSha256 = if (chosenType == GoalPlanStore.ActionType.DELETE) action.keepSha256 else ""
                )
            )
            dialog.dismiss()
        }
    }

    private fun statusColors(status: GoalPlanStore.PlanStatus): Pair<Int, Int> = when (status) {
        GoalPlanStore.PlanStatus.READY -> UiKit.ACCENT to UiKit.ACCENT_BG
        GoalPlanStore.PlanStatus.RUNNING -> UiKit.ACCENT to UiKit.ACCENT_BG
        GoalPlanStore.PlanStatus.PAUSED -> UiKit.INK to UiKit.RAISED
        GoalPlanStore.PlanStatus.COMPLETED -> UiKit.SUCCESS to UiKit.SUCCESS_BG
        GoalPlanStore.PlanStatus.FAILED -> UiKit.DANGER to UiKit.DANGER_BG
    }

    private fun actionColors(type: GoalPlanStore.ActionType): Pair<Int, Int> = when (type) {
        GoalPlanStore.ActionType.DELETE -> UiKit.DANGER to UiKit.DANGER_BG
        GoalPlanStore.ActionType.MOVE -> UiKit.ACCENT to UiKit.ACCENT_BG
        GoalPlanStore.ActionType.RENAME -> UiKit.ACCENT to UiKit.ACCENT_BG
        GoalPlanStore.ActionType.OFFLOAD_DRIVE -> UiKit.SUCCESS to UiKit.SUCCESS_BG
        GoalPlanStore.ActionType.REVIEW_ONLY -> UiKit.MUTED to UiKit.RAISED
    }

    private fun execColors(status: GoalPlanStore.ExecStatus): Pair<Int, Int> = when (status) {
        GoalPlanStore.ExecStatus.DONE -> UiKit.SUCCESS to UiKit.SUCCESS_BG
        GoalPlanStore.ExecStatus.QUEUED_DRIVE -> UiKit.SUCCESS to UiKit.SUCCESS_BG
        GoalPlanStore.ExecStatus.FAILED -> UiKit.DANGER to UiKit.DANGER_BG
        GoalPlanStore.ExecStatus.RUNNING -> UiKit.ACCENT to UiKit.ACCENT_BG
        else -> UiKit.MUTED to UiKit.RAISED
    }
}
