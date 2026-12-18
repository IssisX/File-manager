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
        val onBuildAndRefineWithClaude: ((goalText: String, scopeFolder: String, model: Haiku.ClaudeModel) -> Unit)? = null,
        /** Rebuild this plan from an edited goal, same scope. */
        val onEditGoal: ((planId: String, goalText: String) -> Unit)? = null,
        /** Hand whole folders to the reviewed folder flow: move (pick a destination) or delete. */
        val onFolderAction: ((planId: String, folders: List<String>, delete: Boolean) -> Unit)? = null,
        /** Open a found folder in Files. */
        val onOpenFolder: ((path: String) -> Unit)? = null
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
        val wide = UiKit.isWideScreen(activity)
        val composer = UiKit.card(activity)
        val workspace = if (wide) UiKit.horizontal(activity).apply {
            gravity = Gravity.TOP
            addView(composer, LinearLayout.LayoutParams(0, -2, 1.15f))
        } else UiKit.vertical(activity).apply {
            addView(composer, LinearLayout.LayoutParams(-1, -2))
        }
        container.addView(workspace, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 8) })

        val goalInput = EditText(activity).apply {
            hint = "What should change? Try “Gather tax receipts into Documents/Taxes”"
            setText(draftGoal)
            setHintTextColor(UiKit.MUTED)
            setTextColor(UiKit.INK)
            textSize = 13.5f
            minLines = 2
            maxLines = 4
            minHeight = UiKit.dp(activity, 54)
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = UiKit.round(activity, UiKit.RAISED, 5, UiKit.LINE)
            setPadding(UiKit.dp(activity, 12), UiKit.dp(activity, 8), UiKit.dp(activity, 12), UiKit.dp(activity, 8))
            contentDescription = "File management goal"
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    callbacks.onDraftGoalChanged(s?.toString().orEmpty())
                }
            })
        }
        composer.addView(goalInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 4) })

        // Keep every preset discoverable without horizontal scrolling on the cover display.
        val presetLabels = listOf("Organize docs", "Recover space", "Archive media", "Find duplicates")
        QUICK_GOALS.indices.chunked(2).forEach { indices ->
            val presetRow = UiKit.horizontal(activity)
            indices.forEachIndexed { position, idx ->
                val preset = QUICK_GOALS[idx]
                val chip = UiKit.chip(activity, presetLabels[idx], selected = false) {
                    goalInput.setText(preset)
                    goalInput.setSelection(preset.length)
                    callbacks.onDraftGoalChanged(preset)
                }.apply {
                    setPadding(UiKit.dp(activity, 6), 0, UiKit.dp(activity, 6), 0)
                }
                presetRow.addView(
                    chip,
                    LinearLayout.LayoutParams(0, UiKit.dp(activity, UiKit.CONTROL), 1f).apply {
                        if (position > 0) marginStart = UiKit.dp(activity, 6)
                    }
                )
            }
            composer.addView(presetRow, LinearLayout.LayoutParams(-1, -2))
        }

        // Scope picker row
        val scopeRow = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        val scopeDisplay = if (scopeFolder.isEmpty()) "Scope: All of Internal storage" else "Scope: /$scopeFolder"
        scopeRow.addView(
            UiKit.label(activity, scopeDisplay, 12f, UiKit.MUTED).apply {
                maxLines = 1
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
            LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL))
        )
        composer.addView(scopeRow, LinearLayout.LayoutParams(-1, -2))
        composer.addView(UiKit.divider(activity), LinearLayout.LayoutParams(-1, UiKit.dp(activity, 1)))

        // 1. Strictly on-device ($0, zero AI tokens) section — completely separate from paid Claude models
        val localBox = UiKit.vertical(activity).apply { setPadding(0, UiKit.dp(activity, 7), 0, 0) }
        val localHead = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        localHead.addView(
            UiKit.label(activity, "Free plan, made on this phone", 13f, UiKit.INK, bold = true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        localHead.addView(UiKit.badge(activity, "$0 · Local", UiKit.SUCCESS, UiKit.SUCCESS_BG))
        localBox.addView(localHead)
        localBox.addView(
            UiKit.label(
                activity,
                "Uses names, duplicates and available text. Review each change before applying it.",
                11.5f,
                UiKit.MUTED
            ).apply { setPadding(0, UiKit.dp(activity, 3), 0, UiKit.dp(activity, 8)) }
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
            LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL))
        )
        composer.addView(localBox, LinearLayout.LayoutParams(-1, -2))

        // 2. Clearly separated Paid Claude AI section (Haiku, Sonnet, Opus are all paid per-token API models)
        val paidBox = UiKit.card(activity)
        val paidHead = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        paidHead.addView(
            UiKit.label(activity, "Optional: Claude refines it", 13f, UiKit.INK, bold = true),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = UiKit.dp(activity, 8) }
        )
        paidHead.addView(UiKit.badge(activity, "Paid API", UiKit.ACCENT, UiKit.ACCENT_BG))
        paidBox.addView(paidHead, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 4) })

        var activePaidModel = selectedModel
        fun paidCtaLabel(m: Haiku.ClaudeModel): String =
            if (apiKeyConfigured) "Refine with ${m.shortName} (paid)"
            else "Set up ${m.shortName} (paid)…"

        lateinit var paidButton: android.widget.Button
        addModelSelector(
            activity = activity,
            parent = paidBox,
            selectedModel = selectedModel,
            disabled = busy,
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
            LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL))
        )
        // Keep existing work within reach on the cover. The wide layout has its own paid column.
        if (wide) workspace.addView(paidBox, LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginStart = UiKit.dp(activity, 8)
        })

        if (intelCount > 0) {
            composer.addView(
                UiKit.label(
                    activity,
                    "${UiKit.plural(intelCount, "file")} with saved analysis on this phone.",
                    11.5f,
                    UiKit.MUTED
                ).apply { setPadding(0, UiKit.dp(activity, 8), 0, 0) }
            )
        }

        val savedSection = UiKit.vertical(activity)
        container.addView(savedSection, LinearLayout.LayoutParams(-1, -2))
        if (!wide) container.addView(paidBox, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = UiKit.dp(activity, 8)
        })

        // Saved & resumable plans list
        savedSection.addView(
            UiKit.label(activity, "Saved plans", 14.5f, UiKit.INK, bold = true).apply {
                setPadding(UiKit.dp(activity, 2), UiKit.dp(activity, 6), 0, UiKit.dp(activity, 6))
            }
        )
        if (savedPlans.isEmpty()) {
            savedSection.addView(UiKit.label(activity, "No saved plans yet", UiKit.TEXT_META, UiKit.MUTED))
            return
        }

        for (plan in savedPlans) {
            val card = UiKit.card(activity)
            savedSection.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 8) })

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
            metaParts.add(UiKit.plural(plan.actions.size, if (plan.isFolderPlan) "folder" else "item"))
            if (plan.doneCount > 0) metaParts.add("${plan.doneCount} done")
            if (plan.estimatedRecoverableBytes > 0L) {
                metaParts.add("Saves ~${UiKit.formatBytes(activity, plan.estimatedRecoverableBytes)}")
            }
            metaParts.add(if (plan.usedAi) "Claude" else "Local ($0)")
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
                LinearLayout.LayoutParams(0, UiKit.dp(activity, UiKit.CONTROL), 1f)
            )
            btns.addView(
                UiKit.button(activity, "Remove", primary = false, enabled = !busy, dangerText = true) {
                    callbacks.onDeletePlan(plan.id)
                },
                LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL)).apply { marginStart = UiKit.dp(activity, 8) }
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
            LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL))
        )
        navRow.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        val (stInk, stBg) = statusColors(plan.status)
        navRow.addView(UiKit.badge(activity, plan.status.label, stInk, stBg))
        container.addView(navRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 8) })

        // Summary, savings & coverage card
        val summaryCard = UiKit.card(activity)
        container.addView(summaryCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 10) })

        val goalRow = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        goalRow.addView(UiKit.label(activity, plan.goalText, 16f, UiKit.INK, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        callbacks.onEditGoal?.let { onEdit ->
            goalRow.addView(
                UiKit.button(activity, "Edit goal", primary = false, enabled = !busy) {
                    showEditGoalDialog(activity, plan) { text -> onEdit(plan.id, text) }
                }.apply { contentDescription = "Edit goal and rebuild plan" },
                LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL)).apply { marginStart = UiKit.dp(activity, 8) }
            )
        }
        summaryCard.addView(goalRow, LinearLayout.LayoutParams(-1, -2))
        val scopeLabel = if (plan.scopeFolder.isEmpty()) "All of Internal storage" else "/${plan.scopeFolder}"
        summaryCard.addView(
            UiKit.label(activity, "Scope: $scopeLabel", 12f, UiKit.MUTED).apply {
                setPadding(0, UiKit.dp(activity, 2), 0, UiKit.dp(activity, 6))
            }
        )
        val intent = GoalPlanner.parseIntent(plan.goalText)
        if (plan.isFolderPlan || (plan.actions.isEmpty() && GoalPlanner.isFolderGoal(intent) && plan.batchCount == 0)) {
            renderFolderPlan(activity, container, summaryCard, plan, busy, callbacks)
            return
        }
        // A plan saved before folder goals existed still lists single files for a goal that asks for
        // folders. Say so and offer the free rebuild instead of leaving the old rows as the answer.
        val onEditGoal = callbacks.onEditGoal
        if (!plan.usedAi && onEditGoal != null && plan.actions.isNotEmpty() && GoalPlanner.isFolderGoal(intent)) {
            summaryCard.addView(
                UiKit.label(activity, "This plan was made before folder goals and lists single files. Rebuild it to see the folders.", 12.5f, UiKit.ACCENT).apply {
                    setPadding(0, 0, 0, UiKit.dp(activity, 6))
                }
            )
            summaryCard.addView(
                UiKit.button(activity, "Rebuild as folders ($0)", primary = true, enabled = !busy) { onEditGoal(plan.id, plan.goalText) },
                LinearLayout.LayoutParams(-1, UiKit.dp(activity, UiKit.CONTROL)).apply { bottomMargin = UiKit.dp(activity, 8) }
            )
        }
        val planSummary = if (plan.usedAi || intent.duplicateOnly) {
            plan.aiSummary
        } else {
            "Local plan · $0"
        }
        if (planSummary.isNotBlank()) {
            summaryCard.addView(
                UiKit.label(activity, planSummary, 13f, UiKit.INK).apply {
                    setPadding(0, 0, 0, UiKit.dp(activity, 6))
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
        // Savings count only checked actions. A delete, move or Drive plan with nothing checked yet is
        // not a "finds files only" plan, so say what to do instead.
        val uncheckedChanges = plan.actions.any {
            !it.included && it.actionType != GoalPlanStore.ActionType.REVIEW_ONLY &&
                (it.execStatus == GoalPlanStore.ExecStatus.PENDING || it.execStatus == GoalPlanStore.ExecStatus.FAILED)
        }
        savingsBox.addView(
            UiKit.label(
                activity,
                when {
                    plan.estimatedRecoverableBytes > 0L -> UiKit.formatBytes(activity, plan.estimatedRecoverableBytes)
                    uncheckedChanges -> "Nothing checked yet"
                    else -> "No space freed"
                },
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
            append(
                when {
                    parts.isNotEmpty() -> parts.joinToString(" · ")
                    uncheckedChanges -> "Check files below to count them"
                    else -> "This plan only finds files; nothing is deleted or uploaded"
                }
            )
        }
        savingsBox.addView(UiKit.label(activity, savingsDetail, 11f, UiKit.MUTED))

        val covBox = UiKit.vertical(activity).apply {
            background = UiKit.round(activity, UiKit.RAISED, 10, UiKit.LINE)
            setPadding(UiKit.dp(activity, 10), UiKit.dp(activity, 8), UiKit.dp(activity, 10), UiKit.dp(activity, 8))
        }
        covBox.addView(UiKit.label(activity, "Files checked", 11.5f, UiKit.MUTED))
        covBox.addView(
            UiKit.label(
                activity,
                // A local plan checks every file in scope by name; its analyzedFiles is the rows it lists,
                // which read as "40 of 219,420 checked". Claude plans count the files Claude read.
                if (plan.usedAi) "${WorkStatus.count(plan.analyzedFiles.toLong())} of ${WorkStatus.count(plan.totalCatalogFiles.toLong())}"
                else WorkStatus.count(plan.totalCatalogFiles.toLong()),
                15f,
                UiKit.INK,
                bold = true
            )
        )
        covBox.addView(
            UiKit.label(
                activity,
                if (plan.usedAi) "${UiKit.plural(plan.distinctDirectories, "folder")} · ${WorkStatus.count(plan.reusedIntelFiles.toLong())} read inside"
                // analyzedFiles is the rows the plan lists (capped per topic), not every match.
                else "${WorkStatus.count(plan.analyzedFiles.toLong())} in plan · ${UiKit.plural(plan.distinctDirectories, "folder")}",
                11f,
                UiKit.MUTED
            )
        )
        metricsRow.addView(savingsBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        metricsRow.addView(covBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { marginStart = UiKit.dp(activity, 8) })
        summaryCard.addView(metricsRow, LinearLayout.LayoutParams(-1, -2))

        val detailsText = buildString {
            append(plan.coverageSummary).append("\n")
            append("Text content available: ").append(UiKit.plural(plan.indexedFiles, "file")).append('\n')
            append("Read inside earlier: ").append(UiKit.plural(plan.reusedIntelFiles, "file")).append('\n')
            append("Batches completed: ").append(plan.batchesCompleted).append(" of ").append(plan.batchCount).append("\n")
            append("Cost / usage: ").append(plan.aiUsageSummary)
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
                        LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL))
                    )
                }
                gCard.addView(gHead, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 4) })
                if (groupActions.any { it.actionType == GoalPlanStore.ActionType.DELETE }) {
                    gCard.addView(
                        UiKit.label(
                            activity,
                            "Check each file: a name or content match is not proof it is safe to delete.",
                            11.5f,
                            UiKit.DANGER
                        ).apply { setPadding(0, 0, 0, UiKit.dp(activity, 4)) }
                    )
                }

                groupActions.forEachIndexed { idx, action ->
                    if (idx > 0) {
                        gCard.addView(
                            UiKit.divider(activity),
                            LinearLayout.LayoutParams(-1, UiKit.dp(activity, 1)).apply {
                                marginStart = UiKit.dp(activity, 38)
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
            LinearLayout.LayoutParams(-1, UiKit.dp(activity, UiKit.CONTROL))
        )

        container.addView(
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
                plan.batchesCompleted == 0 -> "Refine with Claude (Batch 1)"
                else -> "Analyze next batch with Claude (${plan.batchesCompleted + 1}/${maxOf(plan.batchCount, plan.batchesCompleted + 1)})"
            }
            lateinit var batchBtn: android.widget.Button
            addModelSelector(activity, aiCard, selectedModel, busy, batchFiles = plan.candidateFiles) { chosen ->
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
                LinearLayout.LayoutParams(-1, UiKit.dp(activity, UiKit.CONTROL)).apply { topMargin = UiKit.dp(activity, 10) }
            )
        }
    }

    /**
     * A folder plan: one row per whole folder (name, where it is, files, size, last change), a
     * checkbox to pick it, and Move / Delete for the picked folders. Those go through the same
     * reviewed folder flow as Files (it lists every folder, re-checks contents, then asks again).
     */
    private fun renderFolderPlan(
        activity: Activity,
        container: LinearLayout,
        summaryCard: LinearLayout,
        plan: GoalPlanStore.PlanRecord,
        busy: Boolean,
        callbacks: Callbacks
    ) {
        val folders = plan.actions
        val open = folders.filter { it.execStatus != GoalPlanStore.ExecStatus.DONE }
        val picked = open.filter { it.included }
        val totalBytes = open.sumOf { it.sourceBytes }
        val totalFiles = open.sumOf { it.folderFiles }

        // Two numbers that agree with the list below: what was found, and what is picked.
        val metricsRow = UiKit.horizontal(activity)
        fun metric(title: String, value: String, detail: String, accent: Boolean): LinearLayout =
            UiKit.vertical(activity).apply {
                background = UiKit.round(activity, UiKit.RAISED, 10, UiKit.LINE)
                setPadding(UiKit.dp(activity, 10), UiKit.dp(activity, 8), UiKit.dp(activity, 10), UiKit.dp(activity, 8))
                addView(UiKit.label(activity, title, 11.5f, UiKit.MUTED))
                addView(UiKit.label(activity, value, 15f, if (accent) UiKit.ACCENT else UiKit.INK, bold = true))
                addView(UiKit.label(activity, detail, 11f, UiKit.MUTED))
            }
        val doneCount = folders.size - open.size
        metricsRow.addView(
            metric(
                "Folders found",
                UiKit.plural(folders.size, "folder"),
                when {
                    open.isEmpty() -> "All moved or deleted"
                    doneCount > 0 -> "$doneCount done · ${open.size} left · ${UiKit.formatBytes(activity, totalBytes)}"
                    else -> "${UiKit.formatBytes(activity, totalBytes)} · ${UiKit.plural(totalFiles, "file")} inside"
                },
                accent = false
            ),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        )
        metricsRow.addView(
            metric(
                "Picked",
                if (picked.isEmpty()) "None yet" else UiKit.plural(picked.size, "folder"),
                if (picked.isEmpty()) "Check folders below" else "${UiKit.formatBytes(activity, picked.sumOf { it.sourceBytes })} · ${UiKit.plural(picked.sumOf { it.folderFiles }, "file")}",
                accent = picked.isNotEmpty()
            ),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { marginStart = UiKit.dp(activity, 8) }
        )
        summaryCard.addView(metricsRow, LinearLayout.LayoutParams(-1, -2))
        if (plan.aiSummary.isNotBlank()) {
            summaryCard.addView(
                UiKit.label(activity, plan.aiSummary, 11.5f, UiKit.MUTED).apply { setPadding(0, UiKit.dp(activity, 6), 0, 0) }
            )
        }

        val head = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(
            UiKit.label(activity, "Folders (${folders.size})", 14.5f, UiKit.INK, bold = true)
                .apply { setPadding(UiKit.dp(activity, 2), 0, 0, 0) },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        if (open.size > 1) {
            val allPicked = open.all { it.included }
            head.addView(
                UiKit.button(activity, if (allPicked) "Uncheck all" else "Check all", primary = false, enabled = !busy) {
                    callbacks.onToggleGroup(plan.id, open.map { it.id }, !allPicked)
                },
                LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL))
            )
        }
        container.addView(head, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 4) })

        if (folders.isEmpty()) {
            container.addView(
                UiKit.emptyCard(
                    activity,
                    R.drawable.ic_folder_outline,
                    "No matching folders found",
                    "No folder in this scope is named for this, or holds files about it. Try the whole storage as scope, or a shorter name."
                )
            )
        } else {
            val list = UiKit.card(activity)
            container.addView(list, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 10) })
            folders.forEachIndexed { idx, f ->
                if (idx > 0) {
                    list.addView(UiKit.divider(activity), LinearLayout.LayoutParams(-1, UiKit.dp(activity, 1)).apply {
                        marginStart = UiKit.dp(activity, 38)
                    })
                }
                renderFolderRow(activity, list, f, busy, callbacks)
            }
        }

        // Picked folders go to the reviewed folder flow. Delete is always its own, red, button.
        val execCard = UiKit.card(activity, strokeColor = UiKit.ACCENT)
        container.addView(execCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = UiKit.dp(activity, 16) })
        execCard.addView(
            UiKit.label(
                activity,
                if (picked.isEmpty()) "Pick folders to move or delete" else "${UiKit.plural(picked.size, "folder")} picked · ${UiKit.formatBytes(activity, picked.sumOf { it.sourceBytes })}",
                14.5f, UiKit.INK, bold = true
            )
        )
        execCard.addView(
            UiKit.label(
                activity,
                "Each folder moves or is deleted whole, with everything inside. You see the full list and confirm before anything changes.",
                12f, UiKit.MUTED
            ).apply { setPadding(0, UiKit.dp(activity, 2), 0, UiKit.dp(activity, 8)) }
        )
        val canAct = !busy && picked.isNotEmpty() && callbacks.onFolderAction != null
        val btns = UiKit.horizontal(activity)
        btns.addView(
            UiKit.button(activity, "Move…", primary = true, enabled = canAct) {
                callbacks.onFolderAction?.invoke(plan.id, picked.map { it.sourcePath }, false)
            },
            LinearLayout.LayoutParams(0, UiKit.dp(activity, UiKit.CONTROL), 1f)
        )
        btns.addView(
            UiKit.button(activity, "Delete…", primary = false, enabled = canAct, dangerText = true, raised = true) {
                callbacks.onFolderAction?.invoke(plan.id, picked.map { it.sourcePath }, true)
            },
            LinearLayout.LayoutParams(0, UiKit.dp(activity, UiKit.CONTROL), 1f).apply { marginStart = UiKit.dp(activity, 8) }
        )
        execCard.addView(btns, LinearLayout.LayoutParams(-1, -2))

        container.addView(
            UiKit.expandableDetails(
                activity,
                plan.coverageSummary,
                labelClosed = "How these were found ▾",
                labelOpen = "How these were found ▴",
                copyLabel = "Goal plan coverage"
            )
        )
    }

    private val SHORT_DATE = java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.US)

    /** Checkbox · folder icon · name and "in /parent" · files, size, last change · Open. */
    private fun renderFolderRow(
        activity: Activity,
        parent: LinearLayout,
        f: GoalPlanStore.PlanAction,
        busy: Boolean,
        callbacks: Callbacks
    ) {
        val done = f.execStatus == GoalPlanStore.ExecStatus.DONE
        val name = f.sourcePath.substringAfterLast('/')
        val where = f.sourcePath.substringBeforeLast('/', "").let { if (it.isEmpty()) "Internal storage" else "/$it" }
        val row = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(
            CheckBox(activity).apply {
                isChecked = f.included && !done
                isEnabled = !busy && !done
                buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
                contentDescription = "Pick folder $name"
                setOnCheckedChangeListener { _, checked ->
                    if (checked != f.included) callbacks.onUpdateAction(f.copy(included = checked, userEdited = true))
                }
            },
            LinearLayout.LayoutParams(UiKit.dp(activity, 36), UiKit.dp(activity, UiKit.CONTROL))
        )
        row.addView(
            UiKit.icon(activity, R.drawable.ic_folder_outline, if (done) UiKit.MUTED else UiKit.FOLDER_TINT),
            LinearLayout.LayoutParams(UiKit.dp(activity, 22), UiKit.dp(activity, 22)).apply { marginEnd = UiKit.dp(activity, 8) }
        )
        val body = UiKit.vertical(activity).apply { setPadding(0, UiKit.dp(activity, 5), 0, UiKit.dp(activity, 5)) }
        val line1 = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        line1.addView(
            UiKit.label(activity, UiKit.wrappableName(name), 13.5f, if (done) UiKit.MUTED else UiKit.INK, bold = true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(0f, 1f)
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        if (done) {
            line1.addView(
                UiKit.badge(activity, if (f.execResultPath.isBlank()) "Deleted" else "Moved", UiKit.SUCCESS, UiKit.SUCCESS_BG).apply { textSize = 10.5f },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = UiKit.dp(activity, 6) }
            )
        } else if (f.confidence != GoalPlanStore.Confidence.HIGH) {
            // A folder found by what is inside, not its name: say so on the row itself.
            line1.addView(
                UiKit.badge(activity, "By contents", UiKit.ACCENT, UiKit.ACCENT_BG).apply { textSize = 10.5f },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = UiKit.dp(activity, 6) }
            )
        }
        body.addView(line1)
        // Where it is on its own line (long paths cut at the start), then the numbers, so neither is cut mid-way.
        body.addView(
            UiKit.label(activity, if (done && f.execResultPath.isNotBlank()) "Now in /${f.execResultPath}" else "In $where", 12f,
                if (done) UiKit.SUCCESS else UiKit.MUTED).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.START
                setLineSpacing(0f, 1f)
                contentDescription = "${f.sourcePath}, ${f.evidence}"
            }
        )
        if (!done) {
            val numbers = buildString {
                append(UiKit.plural(f.folderFiles, "file"))
                append(" · ").append(UiKit.formatBytes(activity, f.sourceBytes))
                if (f.sourceModified > 0L) append(" · ").append(SHORT_DATE.format(java.util.Date(f.sourceModified)))
            }
            body.addView(UiKit.label(activity, numbers, 12f, UiKit.INK).apply { setLineSpacing(0f, 1f) })
        }
        if (f.confidence != GoalPlanStore.Confidence.HIGH && !done) {
            body.addView(UiKit.label(activity, f.evidence, 11.5f, UiKit.MUTED).apply { setLineSpacing(0f, 1f) })
        }
        row.addView(body, LinearLayout.LayoutParams(0, -2, 1f))
        if (!done && callbacks.onOpenFolder != null) {
            row.addView(
                UiKit.button(activity, "Open", primary = false, enabled = !busy) { callbacks.onOpenFolder.invoke(f.sourcePath) }
                    .apply { contentDescription = "Open folder $name" },
                LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL)).apply { marginStart = UiKit.dp(activity, 4) }
            )
        }
        parent.addView(row)
    }

    /** Actions whose Why/Note/Edit details are open; kept across re-renders of the plan. */
    private val expandedActions = HashSet<String>()

    /**
     * One compact row per proposed action: checkbox, action and file name on the first line,
     * destination and confidence on the second. Why, Note, source folder and Edit open on tap.
     * Delete groups carry one caution under their header; an Issue always shows.
     */
    private fun renderActionRow(
        activity: Activity,
        parent: LinearLayout,
        action: GoalPlanStore.PlanAction,
        busy: Boolean,
        onUpdateAction: (GoalPlanStore.PlanAction) -> Unit
    ) {
        val locked = action.execStatus == GoalPlanStore.ExecStatus.DONE ||
            action.execStatus == GoalPlanStore.ExecStatus.QUEUED_DRIVE
        val isDelete = action.actionType == GoalPlanStore.ActionType.DELETE

        val row = UiKit.horizontal(activity).apply { gravity = Gravity.TOP }
        val check = CheckBox(activity).apply {
            isChecked = action.included
            isEnabled = !busy && !locked
            buttonTintList = ColorStateList.valueOf(UiKit.ACCENT)
            contentDescription = "Include ${action.sourcePath}"
            setOnCheckedChangeListener { _, checked ->
                if (checked != action.included) {
                    onUpdateAction(action.copy(included = checked, userEdited = true))
                }
            }
        }
        row.addView(check, LinearLayout.LayoutParams(UiKit.dp(activity, 36), UiKit.dp(activity, UiKit.CONTROL)))

        val body = UiKit.vertical(activity).apply {
            setPadding(UiKit.dp(activity, 2), UiKit.dp(activity, 4), 0, UiKit.dp(activity, 4))
        }
        val (actInk, actBg) = actionColors(action.actionType)
        val line1 = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        line1.addView(
            UiKit.badge(activity, action.actionType.label, actInk, actBg).apply {
                textSize = 10.5f
                setPadding(UiKit.dp(activity, 6), UiKit.dp(activity, 1), UiKit.dp(activity, 6), UiKit.dp(activity, 1))
            },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = UiKit.dp(activity, 6) }
        )
        val fileName = action.sourcePath.substringAfterLast('/')
        line1.addView(
            UiKit.label(activity, fileName, 13.5f, UiKit.INK, bold = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setLineSpacing(0f, 1f)
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        if (action.execStatus != GoalPlanStore.ExecStatus.PENDING) {
            val (exInk, exBg) = execColors(action.execStatus)
            line1.addView(
                UiKit.badge(activity, action.execStatus.label, exInk, exBg).apply { textSize = 10.5f },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = UiKit.dp(activity, 6) }
            )
        }
        body.addView(line1)

        val line2 = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        val applied = action.execResultPath.isNotBlank() && action.execStatus == GoalPlanStore.ExecStatus.DONE
        line2.addView(
            UiKit.label(
                activity,
                when {
                    applied -> "Applied → /${action.execResultPath}"
                    // A delete names where the file is, so same-named copies can be told apart before choosing.
                    isDelete -> "In " + action.sourcePath.substringBeforeLast('/', "").let { if (it.isEmpty()) "Internal storage" else "/$it" } +
                        " · ${UiKit.formatBytes(activity, action.sourceBytes)}"
                    else -> "→ ${action.targetSummary()}"
                },
                12f,
                when {
                    applied -> UiKit.SUCCESS
                    isDelete -> UiKit.DANGER
                    else -> UiKit.ACCENT
                }
            ).apply {
                // A delete's folder is never cut: two same-named copies may differ only at the start of the path.
                if (isDelete && !applied) {
                    contentDescription = "Delete source ${action.sourcePath}"
                } else {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.START
                }
                setLineSpacing(0f, 1f)
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        if (isDelete && !applied) line2.gravity = Gravity.TOP
        val confInk = when (action.confidence) {
            GoalPlanStore.Confidence.HIGH -> UiKit.SUCCESS
            GoalPlanStore.Confidence.MEDIUM -> UiKit.ACCENT
            GoalPlanStore.Confidence.LOW -> UiKit.MUTED
        }
        line2.addView(
            UiKit.label(activity, action.confidence.label.substringBefore(' '), 11f, confInk).apply {
                contentDescription = action.confidence.label
                setPadding(UiKit.dp(activity, 8), 0, 0, 0)
            }
        )
        val open = action.id in expandedActions
        val toggle = UiKit.label(activity, if (open) "Why ▴" else "Why ▾", 11.5f, UiKit.MUTED, bold = true).apply {
            setPadding(UiKit.dp(activity, 10), 0, UiKit.dp(activity, 4), 0)
            contentDescription = if (open) "Hide details for $fileName" else "Show why for $fileName"
        }
        line2.addView(toggle)
        body.addView(line2, LinearLayout.LayoutParams(-1, -2).apply { topMargin = UiKit.dp(activity, 1) })

        // An Issue is always shown. The delete caution sits once under the group header.
        if (action.execError.isNotBlank()) {
            body.addView(
                UiKit.label(activity, "Issue: ${action.execError}", 12f, UiKit.DANGER).apply {
                    setPadding(0, UiKit.dp(activity, 2), 0, 0)
                }
            )
        }

        val details = UiKit.vertical(activity).apply {
            visibility = if (open) View.VISIBLE else View.GONE
            setPadding(0, UiKit.dp(activity, 4), 0, 0)
        }
        val folderPath = action.sourcePath.substringBeforeLast('/', "Internal storage")
        details.addView(
            UiKit.label(activity, "From $folderPath · ${UiKit.formatBytes(activity, action.sourceBytes)}", 11.5f, UiKit.MUTED)
        )
        details.addView(
            UiKit.label(activity, "Why: ${action.evidence}", 12f, UiKit.INK).apply {
                setPadding(0, UiKit.dp(activity, 2), 0, 0)
            }
        )
        details.addView(
            UiKit.label(activity, "Note: ${action.uncertainty}", 11.5f, if (isDelete) UiKit.DANGER else UiKit.MUTED).apply {
                setPadding(0, UiKit.dp(activity, 2), 0, 0)
            }
        )
        if (!locked) {
            details.addView(
                UiKit.button(activity, "Edit action", primary = false, enabled = !busy) {
                    showEditActionDialog(activity, action, onUpdateAction)
                },
                LinearLayout.LayoutParams(-2, UiKit.dp(activity, UiKit.CONTROL)).apply { topMargin = UiKit.dp(activity, 2) }
            )
        }
        body.addView(details)

        // Tapping the row (not the checkbox) opens or closes the details in place.
        body.background = UiKit.rippleRound(activity, android.graphics.Color.TRANSPARENT, 4)
        body.setOnClickListener {
            val nowOpen = details.visibility != View.VISIBLE
            if (nowOpen) expandedActions.add(action.id) else expandedActions.remove(action.id)
            details.visibility = if (nowOpen) View.VISIBLE else View.GONE
            toggle.text = if (nowOpen) "Why ▴" else "Why ▾"
            toggle.contentDescription = if (nowOpen) "Hide details for $fileName" else "Show why for $fileName"
        }

        row.addView(body, LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(row)
    }

    /** Chip text: the model and an example price for one full batch, in the batch picker's format (never the per-million rate). */
    fun modelChipLabel(model: Haiku.ClaudeModel, batchFiles: Int): String {
        val usd = Haiku.goalBatchUsd(model, batchFiles)
        return if (usd < 0.001) "${model.shortName} <$0.001" else "${model.shortName} ~${Haiku.usdAmount(usd)}"
    }

    /** Says the chip price is an example for one batch (not a maximum), that the real estimate is approved later, and the rate. */
    fun modelPriceNote(model: Haiku.ClaudeModel, batchFiles: Int): String {
        val files = batchFiles.coerceIn(1, GoalPlanner.DEFAULT_AI_BATCH_SIZE)
        val batch = if (files == 1) "1 file" else "up to $files files"
        return "Paid Anthropic API, not $0. Example: a text-heavy batch of $batch costs " +
            "${Haiku.usdAbout(Haiku.goalBatchUsd(model, files))} with ${model.shortName}; most cost less. Before anything " +
            "is sent you pick how many batches and see the estimate and spending limit for your files. " +
            "Rate: ${model.plainRateLabel()}."
    }

    fun addModelSelector(
        activity: Activity,
        parent: LinearLayout,
        selectedModel: Haiku.ClaudeModel,
        disabled: Boolean,
        batchFiles: Int = GoalPlanner.DEFAULT_AI_BATCH_SIZE,
        onSelect: (Haiku.ClaudeModel) -> Unit
    ) {
        parent.addView(
            UiKit.label(activity, "Claude, paid", 12.5f, UiKit.INK, bold = true).apply {
                setPadding(0, 0, 0, UiKit.dp(activity, 6))
            }
        )
        val chipRow = UiKit.FlowRow(activity, horizontalGapDp = 4, verticalGapDp = 0)
        val files = batchFiles.coerceIn(1, GoalPlanner.DEFAULT_AI_BATCH_SIZE)
        val guidanceLabel = UiKit.label(activity, modelPriceNote(selectedModel, files), 11.5f, UiKit.MUTED)
        val buttons = ArrayList<Pair<Haiku.ClaudeModel, android.widget.Button>>()

        fun refreshChips(current: Haiku.ClaudeModel) {
            guidanceLabel.text = modelPriceNote(current, files)
            for ((m, b) in buttons) {
                UiKit.applyChipStyle(activity, b, m == current)
            }
        }

        Haiku.ClaudeModel.entries.forEach { model ->
            val label = modelChipLabel(model, files)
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
            chipRow.addView(chip)
        }
        parent.addView(chipRow)
        parent.addView(
            guidanceLabel.apply { setPadding(0, UiKit.dp(activity, 6), 0, 0) }
        )
    }

    fun showEditGoalDialog(activity: Activity, plan: GoalPlanStore.PlanRecord, onRebuild: (String) -> Unit) {
        val input = EditText(activity).apply {
            setText(plan.goalText)
            setSelection(text.length)
            setTextColor(UiKit.INK)
            textSize = 14f
            minLines = 2
            maxLines = 5
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = UiKit.round(activity, UiKit.RAISED, 5, UiKit.LINE)
            setPadding(UiKit.dp(activity, 12), UiKit.dp(activity, 8), UiKit.dp(activity, 12), UiKit.dp(activity, 8))
            contentDescription = "Goal"
        }
        val body = UiKit.vertical(activity).apply {
            setPadding(UiKit.dp(activity, 20), UiKit.dp(activity, 4), UiKit.dp(activity, 20), 0)
            addView(input, LinearLayout.LayoutParams(-1, -2))
            addView(UiKit.label(
                activity,
                "The plan is rebuilt on this phone for free with the same scope. Nothing is changed until you review and apply.",
                11.5f,
                UiKit.MUTED
            ).apply { setPadding(0, UiKit.dp(activity, 6), 0, 0) })
        }
        val dialog = UiKit.dialogBuilder(activity)
            .setTitle("Edit goal")
            .setView(body)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Rebuild plan ($0)", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = input.text.toString().trim()
                if (text.isEmpty()) {
                    input.error = "Describe what you want to organize or recover"
                    return@setOnClickListener
                }
                dialog.dismiss()
                onRebuild(text)
            }
        }
        dialog.show()
        UiKit.styleDialog(activity, dialog)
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
                minHeight = UiKit.dp(activity, UiKit.CONTROL)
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
            minHeight = UiKit.dp(activity, UiKit.CONTROL)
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
