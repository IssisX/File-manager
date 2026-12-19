package com.issisx.filemanager

import com.issisx.filemanager.RecoveryActivity.TaskLane

internal fun RecoveryActivity.reloadGoalPlans() {
    savedGoalPlans = goalStore.listPlans(20)
    savedGoalPlanCount = savedGoalPlans.size
    goalIntelCount = goalStore.intelCount()
    activeGoalPlan = activeGoalPlanId?.let { goalStore.getPlan(it) }
    if (activeGoalPlanId != null && activeGoalPlan == null) {
        activeGoalPlanId = null
    }
}

internal fun RecoveryActivity.goalsPage() {
    reloadGoalPlans()
    val knownFolders = (homeFolders.map { it.path } + listOf("Documents", "Download", "Pictures", "DCIM", "Movies", "Music"))
        .filter { it.isNotBlank() }
        .distinct()
    GoalPlanUi.render(
        activity = this,
        container = content,
        activePlan = activeGoalPlan,
        savedPlans = savedGoalPlans,
        draftGoal = draftGoalText,
        scopeFolder = goalScopeFolder,
        knownFolders = knownFolders,
        selectedModel = keys.selectedModel(),
        apiKeyConfigured = keys.configured(),
        intelCount = goalIntelCount,
        busy = laneBusy(TaskLane.ANALYSIS) || laneBusy(TaskLane.MUTATION),
        callbacks = GoalPlanUi.Callbacks(
            onDraftGoalChanged = { draftGoalText = it },
            onScopeChanged = {
                goalScopeFolder = it
                render(false)
            },
            onModelChanged = { model ->
                keys.saveModel(model)
                setStatus("Paid Claude tier saved")
            },
            onBuildLocalPlan = { goalText, scope ->
                draftGoalText = goalText
                goalScopeFolder = scope
                buildLocalGoalPlan(goalText, scope)
            },
            onOpenPlan = { planId ->
                activeGoalPlanId = planId
                reloadGoalPlans()
                render()
            },
            onClosePlan = {
                activeGoalPlanId = null
                activeGoalPlan = null
                reloadGoalPlans()
                render()
            },
            onDeletePlan = { planId ->
                goalStore.deletePlan(planId)
                if (activeGoalPlanId == planId) {
                    activeGoalPlanId = null
                    activeGoalPlan = null
                }
                reloadGoalPlans()
                setStatus("Removed saved goal plan")
                render(false)
            },
            onRefineWithClaude = { planId, model ->
                refineGoalPlanWithClaude(planId, model)
            },
            onUpdateAction = { updated ->
                goalStore.updateAction(updated)
                reloadGoalPlans()
                render(false)
            },
            onToggleGroup = { planId, actionIds, included ->
                val current = goalStore.getPlan(planId)
                if (current != null) {
                    val idSet = actionIds.toSet()
                    current.actions.filter { it.id in idSet }.forEach { a ->
                        goalStore.updateAction(a.copy(included = included, userEdited = true))
                    }
                    reloadGoalPlans()
                    render(false)
                }
            },
            onApplyApproved = { planId ->
                confirmAndApplyGoalPlan(planId)
            },
            onOpenSettings = { preferences() },
            onBuildAndRefineWithClaude = { goalText, scope, model ->
                draftGoalText = goalText
                goalScopeFolder = scope
                keys.saveModel(model)
                buildLocalGoalPlan(goalText, scope, autoRefineModel = model)
            },
            onEditGoal = { planId, goalText ->
                val old = goalStore.getPlan(planId)
                if (old != null) {
                    draftGoalText = goalText
                    buildLocalGoalPlan(goalText, old.scopeFolder, replacesPlanId = planId)
                }
            },
            // Found folders go through the same reviewed flow as folders picked in Files.
            onFolderAction = { planId, paths, delete ->
                // The goal's exclusions ("except backups") are checked again on each folder's live contents.
                val goal = goalStore.getPlan(planId)?.goalText
                // Only a goal with exclusions needs the live check; others use the normal folder review as is.
                val keep: ((List<Recovery.Item>) -> Recovery.Item?)? =
                    if (goal != null && GoalPlanner.parseIntent(goal).exclusions.isNotEmpty()) { live -> GoalPlanner.firstExcludedFile(goal, live) } else null
                if (goal == null) setStatus("This plan is gone; build it again")
                else if (delete) confirmSelectionMutation(paths, emptyList(), null, keep, strictMove = true)
                else if (mutationReady()) pickScope("", "Move to") { destination ->
                    confirmSelectionMutation(paths, emptyList(), destination, keep, strictMove = true)
                }
            },
            onOpenFolder = { path ->
                folder = path
                page = "Files"
                openedGroup = null
                groupParent = null
                limit = 80
                render()
            }
        )
    )
}

internal fun RecoveryActivity.buildLocalGoalPlan(
    goalText: String,
    scopeFolder: String,
    autoRefineModel: Haiku.ClaudeModel? = null,
    replacesPlanId: String? = null
) {
    if (laneBusy(TaskLane.ANALYSIS) || !allowed()) return
    val initialMsg = if (autoRefineModel != null) {
        "Checking files on this phone before the Claude cost estimate…"
    } else {
        "Building local plan ($0)…"
    }
    runLaneTaskWithNext(TaskLane.ANALYSIS, initialMsg) { progress ->
        beforeGoalLocalPlanHookForTest?.invoke()
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val rootDir = storageRoot()
        val scope = Recovery.SearchScope(scopeFolder, recursive = true)
        val started = android.os.SystemClock.elapsedRealtime()
        val pendingDirs = files.pending(scope)
        var snap = files.snapshot(scope)
        var effectivePending = pendingDirs
        if (snap.items.isEmpty()) {
            snap = Recovery.scan(rootDir, scopeFolder) { msg -> progress(msg) }
            effectivePending = 0L
        }
        val listed = android.os.SystemClock.elapsedRealtime()
        val plan = GoalPlanner.buildLocalPlan(
            goalText = goalText,
            scopeFolder = scopeFolder,
            storageRoot = rootDir,
            snapshot = snap,
            index = analysisIndex,
            store = goalStore,
            selectedModel = autoRefineModel ?: keys.selectedModel(),
            pendingCatalogDirs = effectivePending,
            progress = { msg -> progress(msg) }
        )
        // Counts and times only (no names): read from logcat by the robot run.
        android.util.Log.i("FmTiming", "goal plan files=${snap.items.size} listMs=${listed - started} " +
            "planMs=${android.os.SystemClock.elapsedRealtime() - listed} actions=${plan.actions.size}")
        // An edited goal replaces its old plan, unless that plan already changed files: then it
        // stays in the list as the record of what was done.
        val replaced = replacesPlanId?.let { goalStore.getPlan(it) }?.takeIf { old ->
            old.actions.none { it.execStatus != GoalPlanStore.ExecStatus.PENDING && it.execStatus != GoalPlanStore.ExecStatus.SKIPPED && it.execStatus != GoalPlanStore.ExecStatus.FAILED }
        }
        replaced?.let { goalStore.deletePlan(it.id) }
        return@runLaneTaskWithNext {
            activeGoalPlanId = plan.id
            setStatus(
                if (plan.isFolderPlan) "Local plan ready ($0) · ${UiKit.plural(plan.actions.size, "folder")} found"
                else "Local plan ready ($0) · ${UiKit.plural(plan.actions.size, "item")} across ${UiKit.plural(plan.distinctDirectories, "folder")}"
            )
            page = "Goals"
            render()
            // Folder plans list whole folders; Claude's per-file batches don't apply to them.
            if (autoRefineModel != null && keys.configured() && !GoalPlanner.parseIntent(goalText).duplicateOnly &&
                !plan.isFolderPlan && !GoalPlanner.isFolderGoal(GoalPlanner.parseIntent(goalText))) {
                refineGoalPlanWithClaude(plan.id, autoRefineModel)
            }
        }
    }
}

internal fun RecoveryActivity.refineGoalPlanWithClaude(planId: String, model: Haiku.ClaudeModel) {
    if (laneBusy(TaskLane.ANALYSIS) || !allowed()) return
    if (!keys.configured()) {
        preferences()
        return
    }
    runLaneTaskWithNext(TaskLane.ANALYSIS, "Preparing Claude batch…") { progress ->
        val rootDir = storageRoot()
        val plan = goalStore.getPlan(planId) ?: error("Goal plan not found")
        val scope = Recovery.SearchScope(plan.scopeFolder, recursive = true)
        var snap = files.snapshot(scope)
        if (snap.items.isEmpty()) {
            snap = Recovery.scan(rootDir, plan.scopeFolder) { msg -> progress(msg) }
        }
        val batch = GoalPlanner.prepareNextAiBatch(
            planId = planId,
            storageRoot = rootDir,
            snapshot = snap,
            index = analysisIndex,
            store = goalStore,
            model = model
        )
        return@runLaneTaskWithNext { showClaudeBatchPicker(planId, model, batch, snap) }
    }
}
