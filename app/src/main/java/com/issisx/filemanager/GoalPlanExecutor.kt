package com.issisx.filemanager

import java.io.File
import java.security.MessageDigest

/**
 * Restart-resumable, safety-verified executor for approved [GoalPlanStore.PlanRecord] actions.
 * Delegates all filesystem mutations to [FileActions] and [StorageToolkit] (unchanged-source checks,
 * no overwrites, no protected Android/data or Android/obb paths), re-verifies retained duplicate
 * copies before duplicate deletions, and persists Drive handoff completion only after the
 * canonical Google Drive transfer service has durably accepted the batch.
 */
object GoalPlanExecutor {

    data class DriveHandoff(
        val actionId: String,
        val item: Recovery.Item
    )

    data class ExecutionReport(
        val planId: String,
        val planStatus: GoalPlanStore.PlanStatus,
        val moved: Int,
        val renamed: Int,
        val deleted: Int,
        val pendingDriveHandoff: Int,
        val failed: Int,
        val skippedAlreadyDone: Int,
        val freedBytes: Long,
        val driveHandoffs: List<DriveHandoff>,
        val driveSuggestedFolder: String,
        val mediaScanPaths: List<String>,
        val summary: String
    ) {
        val driveItems: List<Recovery.Item>
            get() = driveHandoffs.map { it.item }
    }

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
        val intent = GoalPlanner.parseIntent(plan.goalText)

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
                pendingDriveHandoff = 0,
                failed = 0,
                skippedAlreadyDone = alreadyDone,
                freedBytes = 0L,
                driveHandoffs = emptyList(),
                driveSuggestedFolder = "",
                mediaScanPaths = emptyList(),
                summary = if (alreadyDone > 0) "All approved actions in this plan are already complete." else "No approved actions selected."
            )
        }

        store.updatePlanStatus(planId, GoalPlanStore.PlanStatus.RUNNING)

        var moved = 0
        var renamed = 0
        var deleted = 0
        var pendingDriveHandoff = 0
        var failed = 0
        var freedBytes = 0L
        val driveHandoffs = ArrayList<DriveHandoff>()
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
                    if (intent.namedSubjects.isNotEmpty()) {
                        val excerpt = store.getIntelForItems(listOf(expected))[expected.path]?.excerpt.orEmpty()
                        require(GoalPlanner.matchesNamedSubject(intent, expected.path + "\n" + excerpt)) {
                            "File does not match the requested project. Rebuild this plan."
                        }
                    }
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
                            verifyDuplicateKeeperIfRequired(base, action, expected)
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
                            // Verify source is unchanged, keep PENDING until canonical Drive transfer batch actually starts.
                            FileActions.validatedSource(base, expected)
                            driveHandoffs.add(DriveHandoff(action.id, expected))
                            if (driveSuggestedFolder.isEmpty() && action.targetDir.isNotBlank()) {
                                driveSuggestedFolder = action.targetDir
                            }
                            store.updateAction(
                                action.copy(
                                    execStatus = GoalPlanStore.ExecStatus.PENDING,
                                    execError = ""
                                )
                            )
                            pendingDriveHandoff++
                        }

                        GoalPlanStore.ActionType.REVIEW_ONLY -> {
                            store.updateAction(action.copy(execStatus = GoalPlanStore.ExecStatus.SKIPPED))
                        }
                    }
                } catch (ie: InterruptedException) {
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

        val finalStatus = recomputeAndSavePlanStatus(planId, store)
        onProgress(toRun.size, toRun.size, "Done")

        val parts = ArrayList<String>()
        if (moved > 0) parts.add("Moved $moved")
        if (renamed > 0) parts.add("Renamed $renamed")
        if (deleted > 0) parts.add("Deleted $deleted")
        if (pendingDriveHandoff > 0) parts.add("Ready to choose Google Drive folder for $pendingDriveHandoff file(s)")
        if (failed > 0) parts.add("$failed could not be applied")
        val summary = if (parts.isEmpty()) "No changes applied." else parts.joinToString(" · ")

        return ExecutionReport(
            planId = planId,
            planStatus = finalStatus,
            moved = moved,
            renamed = renamed,
            deleted = deleted,
            pendingDriveHandoff = pendingDriveHandoff,
            failed = failed,
            skippedAlreadyDone = alreadyDone,
            freedBytes = freedBytes,
            driveHandoffs = driveHandoffs,
            driveSuggestedFolder = driveSuggestedFolder,
            mediaScanPaths = mediaScanPaths.distinct(),
            summary = summary
        )
    }

    /**
     * Persists [GoalPlanStore.ExecStatus.QUEUED_DRIVE] ONLY after the canonical Google Drive transfer
     * service has durably accepted the upload batch.
     */
    fun markDriveBatchQueued(
        planId: String,
        actionIdsByPath: Map<String, String>,
        queuedEntries: List<OffloadJournal.Entry>,
        store: GoalPlanStore
    ): GoalPlanStore.PlanRecord? {
        if (queuedEntries.isEmpty()) return store.getPlan(planId)
        val plan = store.getPlan(planId) ?: return null
        val entriesByPath = queuedEntries.filter { !it.removed }.associateBy { it.path }
        for (action in plan.actions) {
            val entry = entriesByPath[action.sourcePath] ?: continue
            if (actionIdsByPath[action.sourcePath] == action.id &&
                action.actionType == GoalPlanStore.ActionType.OFFLOAD_DRIVE &&
                action.isActionable && action.sourceBytes == entry.bytes && action.sourceModified == entry.modified
            ) {
                store.updateAction(
                    action.copy(
                        execStatus = GoalPlanStore.ExecStatus.QUEUED_DRIVE,
                        execResultPath = entry.destinationDisplayName(),
                        execError = ""
                    )
                )
            }
        }
        recomputeAndSavePlanStatus(planId, store)
        return store.getPlan(planId)
    }

    private fun recomputeAndSavePlanStatus(planId: String, store: GoalPlanStore): GoalPlanStore.PlanStatus {
        val refreshed = store.getPlan(planId) ?: return GoalPlanStore.PlanStatus.READY
        val failedCount = refreshed.actions.count { it.execStatus == GoalPlanStore.ExecStatus.FAILED }
        val remainingActionable = refreshed.actions.count { it.isActionable }
        val doneCount = refreshed.doneCount
        val status = when {
            failedCount > 0 -> GoalPlanStore.PlanStatus.FAILED
            remainingActionable == 0 && doneCount > 0 -> GoalPlanStore.PlanStatus.COMPLETED
            remainingActionable > 0 && doneCount > 0 -> GoalPlanStore.PlanStatus.PAUSED
            remainingActionable > 0 -> GoalPlanStore.PlanStatus.PAUSED
            else -> GoalPlanStore.PlanStatus.READY
        }
        store.updatePlanStatus(planId, status)
        return status
    }

    /**
     * Re-verifies that a duplicate deletion's retained copy still exists at [action.keepPath],
     * matches its recorded size/timestamp, and has the exact same SHA-256 bytes as the deletion target.
     */
    private fun verifyDuplicateKeeperIfRequired(
        base: File,
        action: GoalPlanStore.PlanAction,
        deletionTarget: Recovery.Item
    ) {
        if (action.keepPath.isBlank()) return
        require(action.keepPath != action.sourcePath) {
            "Skipped deletion to protect your last copy: retained copy path matches deletion target."
        }
        val keeperItem = Recovery.Item(
            file = File(base, action.keepPath),
            path = action.keepPath,
            bytes = action.keepBytes,
            modified = action.keepModified
        )
        val keeperFile = try {
            FileActions.validatedSource(base, keeperItem)
        } catch (_: Exception) {
            throw IllegalStateException(
                "Retained copy (${action.keepPath}) was moved, removed, or changed; skipped deletion to protect your last copy."
            )
        }
        val targetFile = FileActions.validatedSource(base, deletionTarget)
        require(keeperFile.canonicalFile != targetFile.canonicalFile) {
            "Skipped deletion to protect your last copy: retained copy resolves to the same file."
        }
        val keeperHash = sha256(keeperFile)
        val targetHash = sha256(targetFile)
        if (action.keepSha256.isNotBlank()) {
            require(keeperHash.equals(action.keepSha256, ignoreCase = true)) {
                "Retained copy (${action.keepPath}) content changed; skipped deletion to protect your last copy."
            }
        }
        require(keeperHash.equals(targetHash, ignoreCase = true)) {
            "Retained copy (${action.keepPath}) no longer matches this file's bytes; skipped deletion."
        }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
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
