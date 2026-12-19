package com.issisx.filemanager

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID

/**
 * Durable local SQLite store for reusable file intelligence and restart-safe goal plans.
 * Keyed by exact (path, bytes, modified) so modified files automatically invalidate stale intelligence.
 */
class GoalPlanStore(
    context: Context,
    databaseName: String = "goal_intelligence.db"
) : SQLiteOpenHelper(context.applicationContext, databaseName, null, 4) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    enum class ActionType(val label: String) {
        MOVE("Move"),
        RENAME("Rename"),
        OFFLOAD_DRIVE("Archive to Drive"),
        DELETE("Delete"),
        REVIEW_ONLY("Review only");

        companion object {
            fun fromName(raw: String?): ActionType =
                entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: REVIEW_ONLY
        }
    }

    enum class Confidence(val label: String) {
        HIGH("High confidence"),
        MEDIUM("Medium confidence"),
        LOW("Needs review");

        companion object {
            fun fromName(raw: String?): Confidence =
                entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: MEDIUM
        }
    }

    enum class PlanStatus(val label: String) {
        READY("Ready to review"),
        RUNNING("Running"),
        PAUSED("Paused"),
        COMPLETED("Completed"),
        FAILED("Needs attention");

        companion object {
            fun fromName(raw: String?): PlanStatus =
                entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: READY
        }
    }

    enum class ExecStatus(val label: String) {
        PENDING("Pending"),
        RUNNING("In progress"),
        DONE("Done"),
        QUEUED_DRIVE("Sent to Drive"),
        SKIPPED("Skipped"),
        FAILED("Failed");

        companion object {
            fun fromName(raw: String?): ExecStatus =
                entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: PENDING
        }
    }

    data class FileIntel(
        val path: String,
        val bytes: Long,
        val modified: Long,
        val topic: String,
        val projectTag: String,
        val category: String,
        val summary: String,
        val excerpt: String,
        val evidenceSource: String,
        val uncertainty: String,
        val confidence: Confidence,
        val modelUsed: String,
        val updatedAt: Long = System.currentTimeMillis()
    )

    data class PlanAction(
        val id: String = UUID.randomUUID().toString(),
        val planId: String,
        val ordinal: Int,
        val title: String,
        val actionType: ActionType,
        val targetDir: String,
        val newName: String,
        val topic: String,
        val projectTag: String,
        val sourcePath: String,
        val sourceBytes: Long,
        val sourceModified: Long,
        val evidence: String,
        val uncertainty: String,
        val confidence: Confidence,
        val sourceBatch: Int,
        val included: Boolean = true,
        val execStatus: ExecStatus = ExecStatus.PENDING,
        val execResultPath: String = "",
        val execError: String = "",
        val updatedAt: Long = System.currentTimeMillis(),
        val userEdited: Boolean = false,
        val keepPath: String = "",
        val keepBytes: Long = -1L,
        val keepModified: Long = -1L,
        val keepSha256: String = "",
        /**
         * Above zero, this row is a whole folder found for a "find my project folders" goal:
         * [sourcePath] is the folder, [sourceBytes] its total size, [sourceModified] its newest file,
         * and this is how many files it holds. Folder rows never run through the plan executor;
         * they hand off to the reviewed folder move/delete flow.
         */
        val folderFiles: Int = 0
    ) {
        val isFolder: Boolean get() = folderFiles > 0

        val isActionable: Boolean
            get() = included && !isFolder && actionType != ActionType.REVIEW_ONLY &&
                (execStatus == ExecStatus.PENDING || execStatus == ExecStatus.FAILED)

        val isMutableLocal: Boolean
            get() = actionType == ActionType.MOVE || actionType == ActionType.RENAME || actionType == ActionType.DELETE

        fun targetSummary(): String = when (actionType) {
            ActionType.MOVE -> if (targetDir.isEmpty()) "Internal storage" else "/$targetDir"
            ActionType.RENAME -> newName.ifEmpty { "(rename)" }
            ActionType.OFFLOAD_DRIVE -> if (targetDir.isBlank()) "Google Drive" else "Google Drive · $targetDir"
            ActionType.DELETE -> "Delete from device"
            ActionType.REVIEW_ONLY -> "No file change"
        }
    }

    data class PlanRecord(
        val id: String = UUID.randomUUID().toString(),
        val goalText: String,
        val scopeFolder: String,
        val modelId: String,
        val usedAi: Boolean,
        val status: PlanStatus,
        val totalCatalogFiles: Int,
        val candidateFiles: Int,
        val analyzedFiles: Int,
        val indexedFiles: Int,
        val reusedIntelFiles: Int,
        val batchCount: Int,
        val batchesCompleted: Int,
        val coverageSummary: String,
        val aiSummary: String,
        val aiUsageSummary: String,
        val createdAt: Long = System.currentTimeMillis(),
        val updatedAt: Long = System.currentTimeMillis(),
        val actions: List<PlanAction> = emptyList()
    ) {
        val estimatedDirectDeleteBytes: Long
            get() = actions.filter { it.included && it.actionType == ActionType.DELETE && it.execStatus != ExecStatus.DONE }
                .sumOf { it.sourceBytes }

        val estimatedOffloadBytes: Long
            get() = actions.filter { it.included && it.actionType == ActionType.OFFLOAD_DRIVE && it.execStatus != ExecStatus.DONE }
                .sumOf { it.sourceBytes }

        val estimatedMoveBytes: Long
            get() = actions.filter { it.included && it.actionType == ActionType.MOVE && it.execStatus != ExecStatus.DONE }
                .sumOf { it.sourceBytes }

        val estimatedRecoverableBytes: Long
            get() = estimatedDirectDeleteBytes + estimatedOffloadBytes

        val includedActionableCount: Int
            get() = actions.count { it.isActionable }

        val doneCount: Int
            get() = actions.count { it.execStatus == ExecStatus.DONE || it.execStatus == ExecStatus.QUEUED_DRIVE }

        val failedCount: Int
            get() = actions.count { it.execStatus == ExecStatus.FAILED }

        val distinctDirectories: Int
            get() = actions.map { it.sourcePath.substringBeforeLast('/', "") }.toSet().size

        /** A plan that lists whole folders instead of files. */
        val isFolderPlan: Boolean
            get() = actions.isNotEmpty() && actions.all { it.isFolder }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE file_intel(
                path TEXT NOT NULL,
                bytes INTEGER NOT NULL,
                modified INTEGER NOT NULL,
                topic TEXT NOT NULL DEFAULT '',
                project_tag TEXT NOT NULL DEFAULT '',
                category TEXT NOT NULL DEFAULT '',
                summary TEXT NOT NULL DEFAULT '',
                excerpt TEXT NOT NULL DEFAULT '',
                evidence_source TEXT NOT NULL DEFAULT '',
                uncertainty TEXT NOT NULL DEFAULT '',
                confidence TEXT NOT NULL DEFAULT 'MEDIUM',
                model_used TEXT NOT NULL DEFAULT 'local',
                updated_at INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(path, bytes, modified)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX intel_topic ON file_intel(topic, project_tag)")
        db.execSQL("CREATE INDEX intel_path ON file_intel(path)")

        db.execSQL(
            """
            CREATE TABLE goal_plans(
                id TEXT PRIMARY KEY,
                goal_text TEXT NOT NULL,
                scope_folder TEXT NOT NULL DEFAULT '',
                model_id TEXT NOT NULL,
                used_ai INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL DEFAULT 'READY',
                total_catalog_files INTEGER NOT NULL DEFAULT 0,
                candidate_files INTEGER NOT NULL DEFAULT 0,
                analyzed_files INTEGER NOT NULL DEFAULT 0,
                indexed_files INTEGER NOT NULL DEFAULT 0,
                reused_intel_files INTEGER NOT NULL DEFAULT 0,
                batch_count INTEGER NOT NULL DEFAULT 1,
                batches_completed INTEGER NOT NULL DEFAULT 0,
                coverage_summary TEXT NOT NULL DEFAULT '',
                ai_summary TEXT NOT NULL DEFAULT '',
                ai_usage_summary TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE goal_plan_actions(
                id TEXT PRIMARY KEY,
                plan_id TEXT NOT NULL,
                ordinal INTEGER NOT NULL DEFAULT 0,
                title TEXT NOT NULL,
                action_type TEXT NOT NULL,
                target_dir TEXT NOT NULL DEFAULT '',
                new_name TEXT NOT NULL DEFAULT '',
                topic TEXT NOT NULL DEFAULT '',
                project_tag TEXT NOT NULL DEFAULT '',
                source_path TEXT NOT NULL,
                source_bytes INTEGER NOT NULL,
                source_modified INTEGER NOT NULL,
                evidence TEXT NOT NULL DEFAULT '',
                uncertainty TEXT NOT NULL DEFAULT '',
                confidence TEXT NOT NULL DEFAULT 'MEDIUM',
                source_batch INTEGER NOT NULL DEFAULT 1,
                included INTEGER NOT NULL DEFAULT 1,
                exec_status TEXT NOT NULL DEFAULT 'PENDING',
                exec_result_path TEXT NOT NULL DEFAULT '',
                exec_error TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL DEFAULT 0,
                user_edited INTEGER NOT NULL DEFAULT 0,
                keep_path TEXT NOT NULL DEFAULT '',
                keep_bytes INTEGER NOT NULL DEFAULT -1,
                keep_modified INTEGER NOT NULL DEFAULT -1,
                keep_sha256 TEXT NOT NULL DEFAULT '',
                folder_files INTEGER NOT NULL DEFAULT 0,
                FOREIGN KEY(plan_id) REFERENCES goal_plans(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX plan_actions_plan ON goal_plan_actions(plan_id, ordinal)")
        db.execSQL("CREATE UNIQUE INDEX plan_actions_unique_file ON goal_plan_actions(plan_id, source_path, source_bytes, source_modified)")
        createClaudeCheckedTable(db)
    }

    /** Files already sent to Claude for a plan, named in its reply or not, so later paid batches skip them. */
    private fun createClaudeCheckedTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS goal_plan_claude_checked(
                plan_id TEXT NOT NULL,
                path TEXT NOT NULL,
                batch INTEGER NOT NULL,
                PRIMARY KEY(plan_id, path),
                FOREIGN KEY(plan_id) REFERENCES goal_plans(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE goal_plan_actions ADD COLUMN user_edited INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE goal_plan_actions ADD COLUMN keep_path TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE goal_plan_actions ADD COLUMN keep_bytes INTEGER NOT NULL DEFAULT -1")
            db.execSQL("ALTER TABLE goal_plan_actions ADD COLUMN keep_modified INTEGER NOT NULL DEFAULT -1")
            db.execSQL("ALTER TABLE goal_plan_actions ADD COLUMN keep_sha256 TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 3) createClaudeCheckedTable(db)
        if (oldVersion < 4) db.execSQL("ALTER TABLE goal_plan_actions ADD COLUMN folder_files INTEGER NOT NULL DEFAULT 0")
    }

    fun markClaudeChecked(planId: String, paths: Collection<String>, batch: Int) {
        if (paths.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            paths.forEach { path ->
                db.execSQL(
                    "INSERT OR REPLACE INTO goal_plan_claude_checked(plan_id, path, batch) VALUES(?,?,?)",
                    arrayOf<Any>(planId, path, batch)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun claudeCheckedPaths(planId: String): Set<String> =
        readableDatabase.rawQuery("SELECT path FROM goal_plan_claude_checked WHERE plan_id=?", arrayOf(planId)).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }

    // -------------------------------------------------------------------------
    // Reusable file intelligence persistence
    // -------------------------------------------------------------------------

    fun saveIntel(entries: Collection<FileIntel>) {
        if (entries.isEmpty()) return
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            for (e in entries) {
                // Remove stale intelligence for older versions of the same path before storing current version.
                db.delete(
                    "file_intel",
                    "path=? AND (bytes!=? OR modified!=?)",
                    arrayOf(e.path, e.bytes.toString(), e.modified.toString())
                )
                db.insertWithOnConflict(
                    "file_intel",
                    null,
                    ContentValues().apply {
                        put("path", e.path)
                        put("bytes", e.bytes)
                        put("modified", e.modified)
                        put("topic", e.topic)
                        put("project_tag", e.projectTag)
                        put("category", e.category)
                        put("summary", e.summary)
                        put("excerpt", e.excerpt.take(600))
                        put("evidence_source", e.evidenceSource)
                        put("uncertainty", e.uncertainty)
                        put("confidence", e.confidence.name)
                        put("model_used", e.modelUsed)
                        put("updated_at", e.updatedAt)
                    },
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getIntelForItems(items: Collection<Recovery.Item>, byPath: Map<String, Recovery.Item>? = null): Map<String, FileIntel> {
        if (items.isEmpty()) return emptyMap()
        val cachedTotal = intelCount()
        if (cachedTotal <= 0) return emptyMap()
        // [byPath], when given, holds exactly [items] by path (a snapshot's shared map).
        val expected = byPath ?: items.associateBy { it.path }
        val result = HashMap<String, FileIntel>(minOf(cachedTotal, expected.size))
        val db = readableDatabase
        if (expected.size > cachedTotal * 2) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
            db.rawQuery(
                """
                SELECT path,bytes,modified,topic,project_tag,category,summary,excerpt,evidence_source,uncertainty,confidence,model_used,updated_at
                FROM file_intel
                """.trimIndent(),
                null
            ).use { c ->
                var row = 0
                while (c.moveToNext()) {
                    if ((++row and 255) == 0 && Thread.currentThread().isInterrupted) {
                        throw InterruptedException("Cancelled")
                    }
                    val path = c.getString(0)
                    val item = expected[path] ?: continue
                    val b = c.getLong(1)
                    val m = c.getLong(2)
                    // The catalog decides membership (same version, give or take MediaStore's whole-second
                    // rounding), but the saved text is reused only if it describes the file as it is now.
                    if (!sameFileVersion(b, m, item.bytes, item.modified)) continue
                    if (GoalPlanner.liveMeta(item) != (b to m)) continue
                    result[path] = FileIntel(
                        path = path,
                        bytes = b,
                        modified = m,
                        topic = c.getString(3),
                        projectTag = c.getString(4),
                        category = c.getString(5),
                        summary = c.getString(6),
                        excerpt = c.getString(7),
                        evidenceSource = c.getString(8),
                        uncertainty = c.getString(9),
                        confidence = Confidence.fromName(c.getString(10)),
                        modelUsed = c.getString(11),
                        updatedAt = c.getLong(12)
                    )
                }
            }
            return result
        }
        expected.keys.chunked(400).forEach { batch ->
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
            val placeholders = batch.joinToString(",") { "?" }
            db.rawQuery(
                """
                SELECT path,bytes,modified,topic,project_tag,category,summary,excerpt,evidence_source,uncertainty,confidence,model_used,updated_at
                FROM file_intel WHERE path IN ($placeholders)
                """.trimIndent(),
                batch.toTypedArray()
            ).use { c ->
                while (c.moveToNext()) {
                    val path = c.getString(0)
                    val item = expected[path] ?: continue
                    val b = c.getLong(1)
                    val m = c.getLong(2)
                    // The catalog decides membership (same version, give or take MediaStore's whole-second
                    // rounding), but the saved text is reused only if it describes the file as it is now.
                    if (!sameFileVersion(b, m, item.bytes, item.modified)) continue
                    if (GoalPlanner.liveMeta(item) != (b to m)) continue
                    result[path] = FileIntel(
                        path = path,
                        bytes = b,
                        modified = m,
                        topic = c.getString(3),
                        projectTag = c.getString(4),
                        category = c.getString(5),
                        summary = c.getString(6),
                        excerpt = c.getString(7),
                        evidenceSource = c.getString(8),
                        uncertainty = c.getString(9),
                        confidence = Confidence.fromName(c.getString(10)),
                        modelUsed = c.getString(11),
                        updatedAt = c.getLong(12)
                    )
                }
            }
        }
        return result
    }

    fun searchIntel(tokens: Set<String>, limit: Int = 120): List<FileIntel> {
        if (tokens.isEmpty()) return emptyList()
        val out = ArrayList<FileIntel>()
        readableDatabase.rawQuery(
            """
            SELECT path,bytes,modified,topic,project_tag,category,summary,excerpt,evidence_source,uncertainty,confidence,model_used,updated_at
            FROM file_intel ORDER BY updated_at DESC LIMIT 800
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                val haystack = (c.getString(3) + " " + c.getString(4) + " " + c.getString(5) + " " + c.getString(6) + " " + c.getString(0))
                    .lowercase(java.util.Locale.ROOT)
                if (tokens.any { it.length >= 2 && haystack.contains(it) }) {
                    out.add(
                        FileIntel(
                            path = c.getString(0),
                            bytes = c.getLong(1),
                            modified = c.getLong(2),
                            topic = c.getString(3),
                            projectTag = c.getString(4),
                            category = c.getString(5),
                            summary = c.getString(6),
                            excerpt = c.getString(7),
                            evidenceSource = c.getString(8),
                            uncertainty = c.getString(9),
                            confidence = Confidence.fromName(c.getString(10)),
                            modelUsed = c.getString(11),
                            updatedAt = c.getLong(12)
                        )
                    )
                    if (out.size >= limit) break
                }
            }
        }
        return out
    }

    fun intelCount(): Int =
        readableDatabase.rawQuery("SELECT count(*) FROM file_intel", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    fun recordFileMutation(change: FileActions.Change) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val src = change.source
            val dst = change.destination
            if (dst == null) {
                db.delete("file_intel", "path=?", arrayOf(src.path))
            } else {
                db.execSQL(
                    "UPDATE OR REPLACE file_intel SET path=?, bytes=?, modified=?, updated_at=? WHERE path=? AND bytes=? AND modified=?",
                    arrayOf<Any>(dst.path, dst.bytes, dst.modified, System.currentTimeMillis(), src.path, src.bytes, src.modified)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun recordFolderMutation(sourceFolder: String, destinationFolder: String?) {
        if (sourceFolder.isEmpty()) return
        val db = writableDatabase
        val srcPrefix = "$sourceFolder/"
        db.beginTransactionNonExclusive()
        try {
            if (destinationFolder == null) {
                db.delete("file_intel", "path>=? AND path<?", arrayOf(srcPrefix, sourceFolder + "0"))
            } else {
                val dstPrefix = "$destinationFolder/"
                val now = System.currentTimeMillis()
                val updates = ArrayList<Triple<String, Long, Long>>()
                db.rawQuery(
                    "SELECT path,bytes,modified FROM file_intel WHERE path>=? AND path<?",
                    arrayOf(srcPrefix, sourceFolder + "0")
                ).use { c ->
                    while (c.moveToNext()) {
                        val p = c.getString(0)
                        if (p.startsWith(srcPrefix)) updates.add(Triple(p, c.getLong(1), c.getLong(2)))
                    }
                }
                for ((oldPath, b, m) in updates) {
                    val newPath = dstPrefix + oldPath.substring(srcPrefix.length)
                    db.execSQL(
                        "UPDATE OR REPLACE file_intel SET path=?, updated_at=? WHERE path=? AND bytes=? AND modified=?",
                        arrayOf<Any>(newPath, now, oldPath, b, m)
                    )
                }
            }
            markFolderRowsDone(db, sourceFolder, destinationFolder)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * A folder found by a folder plan was moved or deleted through the reviewed folder flow: show it
     * as done (with where it went) so the plan never offers a folder that is gone. Covers the folder
     * itself and any found folder inside it.
     */
    private fun markFolderRowsDone(db: SQLiteDatabase, sourceFolder: String, destinationFolder: String?) {
        val srcPrefix = "$sourceFolder/"
        val rows = ArrayList<Pair<String, String>>()
        db.rawQuery(
            "SELECT id,source_path FROM goal_plan_actions WHERE folder_files>0 AND exec_status IN ('PENDING','FAILED') AND (source_path=? OR (source_path>=? AND source_path<?))",
            arrayOf(sourceFolder, srcPrefix, sourceFolder + "0")
        ).use { c ->
            while (c.moveToNext()) {
                val p = c.getString(1)
                if (p == sourceFolder || p.startsWith(srcPrefix)) rows.add(c.getString(0) to p)
            }
        }
        val now = System.currentTimeMillis()
        for ((id, p) in rows) {
            val result = destinationFolder?.let { dst -> if (p == sourceFolder) dst else "$dst/${p.substring(srcPrefix.length)}" }.orEmpty()
            db.execSQL(
                "UPDATE goal_plan_actions SET exec_status='DONE', exec_result_path=?, exec_error='', included=0, updated_at=? WHERE id=?",
                arrayOf<Any>(result, now, id)
            )
        }
    }

    // -------------------------------------------------------------------------
    // Goal plan persistence, consolidation, and restart recovery
    // -------------------------------------------------------------------------

    fun savePlan(plan: PlanRecord) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            // Update in place: a REPLACE deletes the row first, and ON DELETE CASCADE would then wipe the
            // plan's child rows (e.g. the files Claude already checked), so later batches would resend them.
            val values = planValues(plan)
            if (db.update("goal_plans", values, "id=?", arrayOf(plan.id)) == 0) {
                db.insertOrThrow("goal_plans", null, values)
            }
            db.delete("goal_plan_actions", "plan_id=?", arrayOf(plan.id))
            plan.actions.forEachIndexed { idx, action ->
                db.insertWithOnConflict(
                    "goal_plan_actions",
                    null,
                    actionValues(action.copy(planId = plan.id, ordinal = idx)),
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Consolidates newly analyzed batch actions into an existing plan without losing
     * prior batches, user edits, or already-completed actions.
     */
    fun consolidateBatch(
        planId: String,
        newActions: List<PlanAction>,
        updatedPlan: PlanRecord
    ): PlanRecord {
        val existing = getPlan(planId) ?: return updatedPlan.also { savePlan(it) }
        val byFileKey = LinkedHashMap<Triple<String, Long, Long>, PlanAction>()
        existing.actions.forEach { a ->
            byFileKey[Triple(a.sourcePath, a.sourceBytes, a.sourceModified)] = a
        }
        for (incoming in newActions) {
            val key = Triple(incoming.sourcePath, incoming.sourceBytes, incoming.sourceModified)
            val prior = byFileKey[key]
            if (prior == null) {
                val safeIncluded = if (incoming.actionType == ActionType.DELETE) false else incoming.included
                byFileKey[key] = incoming.copy(planId = planId, included = safeIncluded)
            } else if (prior.execStatus == ExecStatus.DONE || prior.execStatus == ExecStatus.QUEUED_DRIVE) {
                // Never overwrite an already-executed or durably queued action.
                continue
            } else if (prior.userEdited) {
                // Preserve explicit user edits across AI refinement passes.
                continue
            } else {
                // Never silently inherit approval when refinement escalates an action to destructive DELETE.
                val escalatedToDelete = incoming.actionType == ActionType.DELETE && prior.actionType != ActionType.DELETE
                val nextIncluded = when {
                    escalatedToDelete -> false
                    incoming.actionType == ActionType.REVIEW_ONLY -> false
                    else -> prior.included && incoming.included
                }
                byFileKey[key] = incoming.copy(
                    id = prior.id,
                    planId = planId,
                    included = nextIncluded,
                    execStatus = prior.execStatus,
                    userEdited = false,
                    keepPath = if (incoming.actionType == ActionType.DELETE && incoming.keepPath.isEmpty()) prior.keepPath else incoming.keepPath,
                    keepBytes = if (incoming.actionType == ActionType.DELETE && incoming.keepPath.isEmpty()) prior.keepBytes else incoming.keepBytes,
                    keepModified = if (incoming.actionType == ActionType.DELETE && incoming.keepPath.isEmpty()) prior.keepModified else incoming.keepModified,
                    keepSha256 = if (incoming.actionType == ActionType.DELETE && incoming.keepPath.isEmpty()) prior.keepSha256 else incoming.keepSha256
                )
            }
        }
        val merged = byFileKey.values.mapIndexed { idx, a -> a.copy(ordinal = idx) }
        val finalPlan = updatedPlan.copy(
            id = planId,
            updatedAt = System.currentTimeMillis(),
            actions = merged
        )
        savePlan(finalPlan)
        return finalPlan
    }

    fun updateAction(action: PlanAction) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertWithOnConflict("goal_plan_actions", null, actionValues(action.copy(updatedAt = System.currentTimeMillis())), SQLiteDatabase.CONFLICT_REPLACE)
            db.execSQL("UPDATE goal_plans SET updated_at=? WHERE id=?", arrayOf<Any>(System.currentTimeMillis(), action.planId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun updatePlanStatus(planId: String, status: PlanStatus) {
        writableDatabase.execSQL(
            "UPDATE goal_plans SET status=?, updated_at=? WHERE id=?",
            arrayOf<Any>(status.name, System.currentTimeMillis(), planId)
        )
    }

    fun deletePlan(planId: String) {
        writableDatabase.delete("goal_plans", "id=?", arrayOf(planId))
    }

    /** Reconciles any in-flight RUNNING rows after an unexpected process death/restart. */
    fun reconcileInterrupted() {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            db.execSQL(
                "UPDATE goal_plan_actions SET exec_status=?, exec_error=?, updated_at=? WHERE exec_status=?",
                arrayOf<Any>(
                    ExecStatus.PENDING.name,
                    "Interrupted before completion; verify and resume.",
                    now,
                    ExecStatus.RUNNING.name
                )
            )
            db.execSQL(
                "UPDATE goal_plans SET status=?, updated_at=? WHERE status=?",
                arrayOf<Any>(PlanStatus.PAUSED.name, now, PlanStatus.RUNNING.name)
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getPlan(planId: String): PlanRecord? {
        val db = readableDatabase
        val header = db.rawQuery(
            """
            SELECT id,goal_text,scope_folder,model_id,used_ai,status,total_catalog_files,candidate_files,
                   analyzed_files,indexed_files,reused_intel_files,batch_count,batches_completed,
                   coverage_summary,ai_summary,ai_usage_summary,created_at,updated_at
            FROM goal_plans WHERE id=?
            """.trimIndent(),
            arrayOf(planId)
        ).use { c -> if (c.moveToFirst()) readPlanHeader(c) else null } ?: return null
        return header.copy(actions = readActions(db, planId))
    }

    /** Plan count and Claude batches finished across all plans, for the phone status file. */
    fun stats(): Pair<Int, Int> =
        readableDatabase.rawQuery("SELECT count(*), coalesce(sum(batches_completed),0) FROM goal_plans", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) to c.getInt(1) else 0 to 0
        }

    /** How many plans [listPlans] would return, without reading them or their rows. */
    fun planCount(limit: Int = 20): Int =
        readableDatabase.rawQuery("SELECT count(*) FROM (SELECT 1 FROM goal_plans LIMIT ?)", arrayOf(limit.toString())).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    fun listPlans(limit: Int = 20): List<PlanRecord> {
        val db = readableDatabase
        val plans = ArrayList<PlanRecord>()
        db.rawQuery(
            """
            SELECT id,goal_text,scope_folder,model_id,used_ai,status,total_catalog_files,candidate_files,
                   analyzed_files,indexed_files,reused_intel_files,batch_count,batches_completed,
                   coverage_summary,ai_summary,ai_usage_summary,created_at,updated_at
            FROM goal_plans ORDER BY updated_at DESC LIMIT ?
            """.trimIndent(),
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) plans.add(readPlanHeader(c))
        }
        return plans.map { it.copy(actions = readActions(db, it.id)) }
    }

    private fun readPlanHeader(c: android.database.Cursor): PlanRecord = PlanRecord(
        id = c.getString(0),
        goalText = c.getString(1),
        scopeFolder = c.getString(2),
        modelId = c.getString(3),
        usedAi = c.getInt(4) != 0,
        status = PlanStatus.fromName(c.getString(5)),
        totalCatalogFiles = c.getInt(6),
        candidateFiles = c.getInt(7),
        analyzedFiles = c.getInt(8),
        indexedFiles = c.getInt(9),
        reusedIntelFiles = c.getInt(10),
        batchCount = c.getInt(11),
        batchesCompleted = c.getInt(12),
        coverageSummary = c.getString(13),
        aiSummary = c.getString(14),
        aiUsageSummary = c.getString(15),
        createdAt = c.getLong(16),
        updatedAt = c.getLong(17)
    )

    private fun readActions(db: SQLiteDatabase, planId: String): List<PlanAction> {
        val out = ArrayList<PlanAction>()
        db.rawQuery(
            """
            SELECT id,plan_id,ordinal,title,action_type,target_dir,new_name,topic,project_tag,
                   source_path,source_bytes,source_modified,evidence,uncertainty,confidence,
                   source_batch,included,exec_status,exec_result_path,exec_error,updated_at,
                   user_edited,keep_path,keep_bytes,keep_modified,keep_sha256,folder_files
            FROM goal_plan_actions WHERE plan_id=? ORDER BY ordinal ASC
            """.trimIndent(),
            arrayOf(planId)
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    PlanAction(
                        id = c.getString(0),
                        planId = c.getString(1),
                        ordinal = c.getInt(2),
                        title = c.getString(3),
                        actionType = ActionType.fromName(c.getString(4)),
                        targetDir = c.getString(5),
                        newName = c.getString(6),
                        topic = c.getString(7),
                        projectTag = c.getString(8),
                        sourcePath = c.getString(9),
                        sourceBytes = c.getLong(10),
                        sourceModified = c.getLong(11),
                        evidence = c.getString(12),
                        uncertainty = c.getString(13),
                        confidence = Confidence.fromName(c.getString(14)),
                        sourceBatch = c.getInt(15),
                        included = c.getInt(16) != 0,
                        execStatus = ExecStatus.fromName(c.getString(17)),
                        execResultPath = c.getString(18),
                        execError = c.getString(19),
                        updatedAt = c.getLong(20),
                        userEdited = c.getInt(21) != 0,
                        keepPath = c.getString(22),
                        keepBytes = c.getLong(23),
                        keepModified = c.getLong(24),
                        keepSha256 = c.getString(25),
                        folderFiles = c.getInt(26)
                    )
                )
            }
        }
        return out
    }

    private fun planValues(p: PlanRecord) = ContentValues().apply {
        put("id", p.id)
        put("goal_text", p.goalText)
        put("scope_folder", p.scopeFolder)
        put("model_id", p.modelId)
        put("used_ai", if (p.usedAi) 1 else 0)
        put("status", p.status.name)
        put("total_catalog_files", p.totalCatalogFiles)
        put("candidate_files", p.candidateFiles)
        put("analyzed_files", p.analyzedFiles)
        put("indexed_files", p.indexedFiles)
        put("reused_intel_files", p.reusedIntelFiles)
        put("batch_count", p.batchCount)
        put("batches_completed", p.batchesCompleted)
        put("coverage_summary", p.coverageSummary)
        put("ai_summary", p.aiSummary)
        put("ai_usage_summary", p.aiUsageSummary)
        put("created_at", p.createdAt)
        put("updated_at", p.updatedAt)
    }

    private fun actionValues(a: PlanAction) = ContentValues().apply {
        put("id", a.id)
        put("plan_id", a.planId)
        put("ordinal", a.ordinal)
        put("title", a.title)
        put("action_type", a.actionType.name)
        put("target_dir", a.targetDir)
        put("new_name", a.newName)
        put("topic", a.topic)
        put("project_tag", a.projectTag)
        put("source_path", a.sourcePath)
        put("source_bytes", a.sourceBytes)
        put("source_modified", a.sourceModified)
        put("evidence", a.evidence)
        put("uncertainty", a.uncertainty)
        put("confidence", a.confidence.name)
        put("source_batch", a.sourceBatch)
        put("included", if (a.included) 1 else 0)
        put("exec_status", a.execStatus.name)
        put("exec_result_path", a.execResultPath)
        put("exec_error", a.execError)
        put("updated_at", a.updatedAt)
        put("user_edited", if (a.userEdited) 1 else 0)
        put("keep_path", a.keepPath)
        put("keep_bytes", a.keepBytes)
        put("keep_modified", a.keepModified)
        put("keep_sha256", a.keepSha256)
        put("folder_files", a.folderFiles)
    }
}

/**
 * Two size/time pairs may describe the same file version. The catalog's MediaStore rows keep times in
 * whole seconds while saved intel and plan actions keep the file's real time, so a pair that differs
 * only by that rounding still matches. This is a membership check, not proof: anything that trusts saved
 * content must also compare with the file's live metadata.
 */
internal fun sameFileVersion(bytes: Long, modified: Long, otherBytes: Long, otherModified: Long): Boolean =
    bytes == otherBytes && (
        modified == otherModified ||
            ((modified % 1000L == 0L || otherModified % 1000L == 0L) && modified / 1000L == otherModified / 1000L)
        )
