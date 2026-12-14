package com.issisx.filemanager

import java.io.File

/**
 * Restart-resumable, safety-verified executor for approved [GoalPlanStore.PlanRecord] actions.
 * Delegates all filesystem mutations to [FileActions] and [StorageToolkit] (unchanged-source checks,
 * no overwrites, no protected Android/data or Android/obb paths) and hands Google Drive offloads
 * to the canonical verified Drive API queue without deleting local copies.
 */
object GoalPlanExecutor {

    data class ExecutionReport(
        val planId: String,
        val planStatus: GoalPlanStore.PlanStatus,
        val moved: Int,
        val renamed: Int,
        val deleted: Int,
        val queuedForDrive: Int,
        val failed: Int,
        val skippedAlreadyDone: Int,
        val freedBytes: Long,
        val driveItems: List<Recovery.Item>,
        val driveSuggestedFolder: String,
        val mediaScanPaths: List<String>,
        val summary: String
    )

    fun executeApproved(
        storageRoot: File,
        planId: String,
        store: GoalPlanStore,
        catalog: FileCatalog? = null,
        storageAllowed: () -> Boolean = { true },
        onProgress: (done: Int, total: Int, message: String) -> Unit = { _, _, _ -> }
    ): ExecutionReport {
        check(storageAllowed()) { "Allow file access before applying plan changes." }
        val base = storageRoot.canonicalFile
        val plan = store.getPlan(planId) ?: error("Goal plan not found")

        val alreadyDone = plan.actions.count {
            it.execStatus == GoalPlanStore.ExecStatus.DONE || it.execStatus == GoalPlanStore.ExecStatus.QUEUED_DRIVE
        }
        val toRun = plan.actions.filter { it.isActionable }
        if (toRun.isEmpty()) {
            val status = if (alreadyDone > 0) GoalPlanStore.PlanStatus.COMPLETED else GoalPlanStore.PlanStatus.READY
            store.updatePlanStatus(planId, status)
            return ExecutionReport(
                planId = planId,
                planStatus = status,
                moved = 0,
                renamed = 0,
                deleted = 0,
                queuedForDrive = 0,
                failed = 0,
                skippedAlreadyDone = alreadyDone,
                freedBytes = 0L,
                driveItems = emptyList(),
                driveSuggestedFolder = "",
                mediaScanPaths = emptyList(),
                summary = if (alreadyDone > 0) "All approved actions in this plan are already complete." else "No approved actions selected."
            )
        }

        store.updatePlanStatus(planId, GoalPlanStore.PlanStatus.RUNNING)

        var moved = 0
        var renamed = 0
        var deleted = 0
        var queuedForDrive = 0
        var failed = 0
        var freedBytes = 0L
        val driveItems = ArrayList<Recovery.Item>()
        var driveSuggestedFolder = ""
        val mediaScanPaths = ArrayList<String>()

        try {
            toRun.forEachIndexed { idx, action ->
                if (Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
                check(storageAllowed()) { "Storage permission unavailable" }

                val fileName = action.sourcePath.substringAfterLast('/')
                onProgress(idx, toRun.size, "${action.actionType.label}: $fileName")

                val expected = Recovery.Item(
                    file = File(base, action.sourcePath),
                    path = action.sourcePath,
                    bytes = action.sourceBytes,
                    modified = action.sourceModified
                )

                store.updateAction(
                    action.copy(
                        execStatus = GoalPlanStore.ExecStatus.RUNNING,
                        execError = ""
                    )
                )

                try {
                    when (action.actionType) {
                        GoalPlanStore.ActionType.MOVE -> {
                            val cleanDir = Haiku.sanitizeRelativeTargetDir(action.targetDir)
                            require(cleanDir.isNotEmpty()) { "Choose a valid destination folder" }
                            ensureRelativeFolder(base, cleanDir)
                            val change = FileActions.move(base, expected, cleanDir)
                            catalog?.let { runCatching { it.recordChange(change) } }
                            store.recordFileMutation(change)
                            mediaScanPaths.add(change.source.file.absolutePath)
                            change.destination?.let { mediaScanPaths.add(it.file.absolutePath) }
                            store.updateAction(
                                action.copy(
                                    execStatus = GoalPlanStore.ExecStatus.DONE,
                                    execResultPath = change.destination?.path.orEmpty(),
                                    execError = ""
                                )
                            )
                            moved++
                        }

                        GoalPlanStore.ActionType.RENAME -> {
                            val change = StorageToolkit.renameFile(base, expected, action.newName)
                            catalog?.let { runCatching { it.recordChange(change) } }
                            store.recordFileMutation(change)
                            mediaScanPaths.add(change.source.file.absolutePath)
                            change.destination?.let { mediaScanPaths.add(it.file.absolutePath) }
                            store.updateAction(
                                action.copy(
                                    execStatus = GoalPlanStore.ExecStatus.DONE,
                                    execResultPath = change.destination?.path.orEmpty(),
                                    execError = ""
                                )
                            )
                            renamed++
                        }

                        GoalPlanStore.ActionType.DELETE -> {
                            val change = FileActions.delete(base, expected)
                            catalog?.let { runCatching { it.recordChange(change) } }
                            store.recordFileMutation(change)
                            mediaScanPaths.add(change.source.file.absolutePath)
                            freedBytes += expected.bytes
                            store.updateAction(
                                action.copy(
                                    execStatus = GoalPlanStore.ExecStatus.DONE,
                                    execResultPath = "",
                                    execError = ""
                                )
                            )
                            deleted++
                        }

                        GoalPlanStore.ActionType.OFFLOAD_DRIVE -> {
                            // Never delete local file here; verify unchanged and pass to canonical Google Drive flow.
                            FileActions.validatedSource(base, expected)
                            driveItems.add(expected)
                            if (driveSuggestedFolder.isEmpty() && action.targetDir.isNotBlank()) {
                                driveSuggestedFolder = action.targetDir
                            }
                            store.updateAction(
                                action.copy(
                                    execStatus = GoalPlanStore.ExecStatus.QUEUED_DRIVE,
                                    execResultPath = action.targetDir,
                                    execError = ""
                                )
                            )
                            queuedForDrive++
                        }

                        GoalPlanStore.ActionType.REVIEW_ONLY -> {
                            store.updateAction(action.copy(execStatus = GoalPlanStore.ExecStatus.SKIPPED))
                        }
                    }
                } catch (ie: InterruptedException) {
                    // Revert this single in-flight action to PENDING so resume retries cleanly.
                    store.updateAction(
                        action.copy(
                            execStatus = GoalPlanStore.ExecStatus.PENDING,
                            execError = "Paused before finishing."
                        )
                    )
                    throw ie
                } catch (e: Exception) {
                    failed++
                    store.updateAction(
                        action.copy(
                            execStatus = GoalPlanStore.ExecStatus.FAILED,
                            execError = e.message?.take(220) ?: e.javaClass.simpleName
                        )
                    )
                }
            }
        } catch (ie: InterruptedException) {
            store.updatePlanStatus(planId, GoalPlanStore.PlanStatus.PAUSED)
            throw ie
        }

        val refreshed = store.getPlan(planId)
        val remainingActionable = refreshed?.actions?.count { it.isActionable } ?: 0
        val finalStatus = when {
            failed > 0 -> GoalPlanStore.PlanStatus.FAILED
            remainingActionable == 0 -> GoalPlanStore.PlanStatus.COMPLETED
            else -> GoalPlanStore.PlanStatus.PAUSED
        }
        store.updatePlanStatus(planId, finalStatus)
        onProgress(toRun.size, toRun.size, "Done")

        val parts = ArrayList<String>()
        if (moved > 0) parts.add("Moved $moved")
        if (renamed > 0) parts.add("Renamed $renamed")
        if (deleted > 0) parts.add("Deleted $deleted")
        if (queuedForDrive > 0) parts.add("Queued $queuedForDrive for Google Drive")
        if (failed > 0) parts.add("$failed could not be applied")
        val summary = if (parts.isEmpty()) "No changes applied." else parts.joinToString(" · ")

        return ExecutionReport(
            planId = planId,
            planStatus = finalStatus,
            moved = moved,
            renamed = renamed,
            deleted = deleted,
            queuedForDrive = queuedForDrive,
            failed = failed,
            skippedAlreadyDone = alreadyDone,
            freedBytes = freedBytes,
            driveItems = driveItems,
            driveSuggestedFolder = driveSuggestedFolder,
            mediaScanPaths = mediaScanPaths.distinct(),
            summary = summary
        )
    }

    /**
     * Creates missing nested directories segment-by-segment using [StorageToolkit.createFolder]
     * so protected paths, symlinks, and file-name collisions are always safely rejected.
     */
    internal fun ensureRelativeFolder(storageRoot: File, relativeDir: String) {
        val clean = Haiku.sanitizeRelativeTargetDir(relativeDir)
        require(clean.isNotEmpty()) { "Invalid destination folder" }
        val base = storageRoot.canonicalFile
        var current = ""
        for (segment in clean.split('/')) {
            val next = if (current.isEmpty()) segment else "$current/$segment"
            val dirFile = File(base, next)
            if (dirFile.exists()) {
                require(dirFile.isDirectory && dirFile.canonicalFile == dirFile.absoluteFile) {
                    "Cannot use '$next': a file already exists at that path"
                }
            } else {
                StorageToolkit.createFolder(base, current, segment)
            }
            current = next
        }
    }
}
