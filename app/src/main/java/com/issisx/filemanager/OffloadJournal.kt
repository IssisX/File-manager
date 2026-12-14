package com.issisx.filemanager

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Durable transfer queue and verified-receipt journal. Never stores OAuth tokens or secrets. */
class OffloadJournal(
    context: Context,
    databaseName: String = "drive_offload.db"
) : SQLiteOpenHelper(context.applicationContext, databaseName, null, DB_VERSION) {

    companion object {
        const val DB_VERSION = 3
        /** Sentinel stored for v1/v2 migrated transfers whose Drive destination folder and mirror setting were not recorded. */
        const val UNKNOWN_DEST_ID = "legacy:unknown"
    }

    enum class Status { QUEUED, UPLOADING, PAUSED, FAILED, VERIFIED, REMOVED }

    data class Entry(
        val account: String,
        val path: String,
        val bytes: Long,
        val modified: Long,
        val sha: String,
        val remote: String,
        val session: String,
        val verified: Boolean,
        val removed: Boolean,
        val status: Status = when {
            removed -> Status.REMOVED
            verified -> Status.VERIFIED
            else -> Status.PAUSED
        },
        val bytesUploaded: Long = if (verified || removed) bytes else 0L,
        val lastError: String = "",
        val attempts: Int = 0,
        val updatedAt: Long = 0L,
        val accountEmail: String = "",
        val destFolderId: String = "",
        val destFolderName: String = "",
        val mirrorFolders: Boolean = false
    ) {
        val isPending: Boolean get() = !verified && !removed
        val isReadyForRemoval: Boolean get() = verified && !removed
        val hasUnknownDestination: Boolean get() = destFolderId == UNKNOWN_DEST_ID

        fun destinationDisplayName(): String = when {
            hasUnknownDestination -> "Unknown folder"
            destFolderName.isNotBlank() -> destFolderName
            destFolderId.isNotBlank() -> "Selected folder"
            mirrorFolders -> DriveOffload.OFFLOAD_ROOT_FOLDER
            else -> "My Drive"
        }

        fun destinationSummary(): String {
            if (hasUnknownDestination) return "Unknown folder"
            val base = destinationDisplayName()
            return if (mirrorFolders) "$base · keep subfolders" else base
        }
    }

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE transfers(
                account TEXT NOT NULL,
                path TEXT NOT NULL,
                bytes INTEGER NOT NULL,
                modified INTEGER NOT NULL,
                sha TEXT NOT NULL,
                remote TEXT NOT NULL,
                session TEXT NOT NULL,
                verified INTEGER NOT NULL,
                removed INTEGER NOT NULL,
                status TEXT NOT NULL DEFAULT 'PAUSED',
                bytes_uploaded INTEGER NOT NULL DEFAULT 0,
                last_error TEXT NOT NULL DEFAULT '',
                attempts INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL DEFAULT 0,
                account_email TEXT NOT NULL DEFAULT '',
                dest_folder_id TEXT NOT NULL DEFAULT '',
                dest_folder_name TEXT NOT NULL DEFAULT '',
                mirror_folders INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(account,path,bytes,modified,sha,dest_folder_id,mirror_folders)
            )"""
        )
        db.execSQL("CREATE INDEX transfers_account_state ON transfers(account,removed,verified,updated_at DESC)")
        db.execSQL("CREATE TABLE accounts(id TEXT PRIMARY KEY,email TEXT NOT NULL,updated_at INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        if (old < 1 || new != DB_VERSION || old >= new) {
            error("Unsupported offload journal migration $old to $new")
        }
        var version = old
        if (version == 1) {
            db.execSQL("ALTER TABLE transfers ADD COLUMN status TEXT NOT NULL DEFAULT 'PAUSED'")
            db.execSQL("ALTER TABLE transfers ADD COLUMN bytes_uploaded INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE transfers ADD COLUMN last_error TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE transfers ADD COLUMN attempts INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE transfers ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE transfers ADD COLUMN account_email TEXT NOT NULL DEFAULT ''")
            db.execSQL(
                """UPDATE transfers SET
                    status = CASE WHEN removed != 0 THEN 'REMOVED' WHEN verified != 0 THEN 'VERIFIED' ELSE 'PAUSED' END,
                    bytes_uploaded = CASE WHEN removed != 0 OR verified != 0 THEN bytes ELSE 0 END"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS transfers_account_state ON transfers(account,removed,verified,updated_at DESC)")
            db.execSQL("CREATE TABLE IF NOT EXISTS accounts(id TEXT PRIMARY KEY,email TEXT NOT NULL,updated_at INTEGER NOT NULL)")
            version = 2
        }
        if (version == 2) {
            // Non-destructive v2 -> v3 migration: include destination folder & mirror preference in the primary key.
            db.execSQL(
                """CREATE TABLE transfers_v3(
                    account TEXT NOT NULL,
                    path TEXT NOT NULL,
                    bytes INTEGER NOT NULL,
                    modified INTEGER NOT NULL,
                    sha TEXT NOT NULL,
                    remote TEXT NOT NULL,
                    session TEXT NOT NULL,
                    verified INTEGER NOT NULL,
                    removed INTEGER NOT NULL,
                    status TEXT NOT NULL DEFAULT 'PAUSED',
                    bytes_uploaded INTEGER NOT NULL DEFAULT 0,
                    last_error TEXT NOT NULL DEFAULT '',
                    attempts INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL DEFAULT 0,
                    account_email TEXT NOT NULL DEFAULT '',
                    dest_folder_id TEXT NOT NULL DEFAULT '',
                    dest_folder_name TEXT NOT NULL DEFAULT '',
                    mirror_folders INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY(account,path,bytes,modified,sha,dest_folder_id,mirror_folders)
                )"""
            )
            db.execSQL(
                """INSERT INTO transfers_v3(
                    account,path,bytes,modified,sha,remote,session,verified,removed,
                    status,bytes_uploaded,last_error,attempts,updated_at,account_email,
                    dest_folder_id,dest_folder_name,mirror_folders
                )
                SELECT
                    account,path,bytes,modified,sha,remote,session,verified,removed,
                    status,bytes_uploaded,last_error,attempts,updated_at,account_email,
                    '$UNKNOWN_DEST_ID', '', 0
                FROM transfers"""
            )
            db.execSQL("DROP TABLE transfers")
            db.execSQL("ALTER TABLE transfers_v3 RENAME TO transfers")
            db.execSQL("CREATE INDEX IF NOT EXISTS transfers_account_state ON transfers(account,removed,verified,updated_at DESC)")
            db.execSQL("CREATE TABLE IF NOT EXISTS accounts(id TEXT PRIMARY KEY,email TEXT NOT NULL,updated_at INTEGER NOT NULL)")
        }
    }

    private fun read(c: Cursor): Entry {
        val verified = c.getInt(7) != 0
        val removed = c.getInt(8) != 0
        val rawStatus = c.getString(9).orEmpty()
        val parsed = Status.entries.firstOrNull { it.name == rawStatus } ?: when {
            removed -> Status.REMOVED
            verified -> Status.VERIFIED
            else -> Status.PAUSED
        }
        return Entry(
            account = c.getString(0),
            path = c.getString(1),
            bytes = c.getLong(2),
            modified = c.getLong(3),
            sha = c.getString(4),
            remote = c.getString(5),
            session = c.getString(6),
            verified = verified,
            removed = removed,
            status = parsed,
            bytesUploaded = c.getLong(10),
            lastError = c.getString(11).orEmpty(),
            attempts = c.getInt(12),
            updatedAt = c.getLong(13),
            accountEmail = c.getString(14).orEmpty(),
            destFolderId = c.getString(15).orEmpty(),
            destFolderName = c.getString(16).orEmpty(),
            mirrorFolders = c.getInt(17) != 0
        )
    }

    private fun valuesOf(e: Entry): ContentValues {
        val normalizedStatus = when {
            e.removed -> Status.REMOVED
            e.verified -> Status.VERIFIED
            else -> e.status
        }
        val uploaded = when (normalizedStatus) {
            Status.VERIFIED, Status.REMOVED -> e.bytes
            else -> e.bytesUploaded.coerceIn(0L, e.bytes.coerceAtLeast(0L))
        }
        return ContentValues().apply {
            put("account", e.account)
            put("path", e.path)
            put("bytes", e.bytes)
            put("modified", e.modified)
            put("sha", e.sha)
            put("remote", e.remote)
            put("session", e.session)
            put("verified", if (e.verified) 1 else 0)
            put("removed", if (e.removed) 1 else 0)
            put("status", normalizedStatus.name)
            put("bytes_uploaded", uploaded)
            put("last_error", e.lastError.take(300))
            put("attempts", e.attempts)
            put("updated_at", if (e.updatedAt > 0L) e.updatedAt else System.currentTimeMillis())
            put("account_email", e.accountEmail)
            put("dest_folder_id", e.destFolderId.trim())
            put("dest_folder_name", e.destFolderName.trim())
            put("mirror_folders", if (e.mirrorFolders) 1 else 0)
        }
    }

    private val selectColumns =
        "account,path,bytes,modified,sha,remote,session,verified,removed,status,bytes_uploaded,last_error,attempts,updated_at,account_email,dest_folder_id,dest_folder_name,mirror_folders"

    private val defaultOrder =
        "removed ASC, verified ASC, CASE status WHEN 'UPLOADING' THEN 0 WHEN 'QUEUED' THEN 1 WHEN 'PAUSED' THEN 2 WHEN 'FAILED' THEN 3 WHEN 'VERIFIED' THEN 4 ELSE 5 END ASC, updated_at DESC, bytes DESC"

    fun saveAccount(account: DriveOffload.Account) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransactionNonExclusive()
        try {
            val values = ContentValues().apply {
                put("id", account.id)
                put("email", account.email)
                put("updated_at", now)
            }
            db.insertWithOnConflict("accounts", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.execSQL("UPDATE transfers SET account_email=? WHERE account=? AND account_email=''", arrayOf<Any>(account.email, account.id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun accounts(): List<DriveOffload.Account> = readableDatabase.rawQuery(
        "SELECT id,email FROM accounts ORDER BY updated_at DESC",
        null
    ).use { c ->
        buildList { while (c.moveToNext()) add(DriveOffload.Account(c.getString(0), c.getString(1))) }
    }

    /** Transition stale UPLOADING entries (e.g. after process death) to PAUSED so they can be resumed. */
    fun reconcileInterrupted(): Int {
        val values = ContentValues().apply {
            put("status", Status.PAUSED.name)
            put("last_error", "Paused when app closed; resume to continue")
            put("updated_at", System.currentTimeMillis())
        }
        return writableDatabase.update("transfers", values, "status='UPLOADING' AND verified=0 AND removed=0", null)
    }

    fun find(
        account: String,
        item: Recovery.Item,
        sha: String,
        destFolderId: String = "",
        mirrorFolders: Boolean = false
    ): Entry? = readableDatabase.rawQuery(
        "SELECT $selectColumns FROM transfers WHERE account=? AND path=? AND bytes=? AND modified=? AND sha=? AND dest_folder_id=? AND mirror_folders=?",
        arrayOf(
            account,
            item.path,
            item.bytes.toString(),
            item.modified.toString(),
            sha,
            destFolderId.trim(),
            if (mirrorFolders) "1" else "0"
        )
    ).use { if (it.moveToFirst()) read(it) else null }

    fun findByFile(
        account: String,
        item: Recovery.Item,
        destFolderId: String = "",
        mirrorFolders: Boolean = false
    ): Entry? = readableDatabase.rawQuery(
        "SELECT $selectColumns FROM transfers WHERE account=? AND path=? AND bytes=? AND modified=? AND dest_folder_id=? AND mirror_folders=? ORDER BY removed ASC, verified DESC, CASE WHEN sha!='' THEN 0 ELSE 1 END ASC, updated_at DESC LIMIT 1",
        arrayOf(
            account,
            item.path,
            item.bytes.toString(),
            item.modified.toString(),
            destFolderId.trim(),
            if (mirrorFolders) "1" else "0"
        )
    ).use { if (it.moveToFirst()) read(it) else null }

    fun receipts(account: String): List<Entry> = readableDatabase.rawQuery(
        "SELECT $selectColumns FROM transfers WHERE account=? ORDER BY $defaultOrder",
        arrayOf(account)
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    fun allReceipts(): List<Entry> = readableDatabase.rawQuery(
        "SELECT $selectColumns FROM transfers ORDER BY $defaultOrder",
        null
    ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    /** Persist the full batch before uploading starts so interrupted or failed batches survive restarts. */
    fun enqueueBatch(
        account: DriveOffload.Account,
        items: List<Recovery.Item>,
        destFolderId: String = "",
        destFolderName: String = "",
        mirrorFolders: Boolean = false
    ): List<Entry> = enqueueTargets(
        account = account,
        targets = items.map {
            DriveOffload.TransferTarget(
                item = it,
                destinationFolderId = destFolderId,
                destinationFolderName = destFolderName,
                mirrorFolders = mirrorFolders
            )
        }
    )

    /** Persist heterogeneous transfer targets so each item retains its own destination and mirror preference. */
    fun enqueueTargets(
        account: DriveOffload.Account,
        targets: List<DriveOffload.TransferTarget>
    ): List<Entry> {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        val result = ArrayList<Entry>(targets.size)
        db.beginTransactionNonExclusive()
        try {
            val accValues = ContentValues().apply {
                put("id", account.id)
                put("email", account.email)
                put("updated_at", now)
            }
            db.insertWithOnConflict("accounts", null, accValues, SQLiteDatabase.CONFLICT_REPLACE)
            for (target in targets) {
                val item = target.item
                val normDestId = target.destinationFolderId.trim()
                val normDestName = target.destinationFolderName.trim()
                val mirrorInt = if (target.mirrorFolders) "1" else "0"
                val existing = db.rawQuery(
                    "SELECT $selectColumns FROM transfers WHERE account=? AND path=? AND bytes=? AND modified=? AND dest_folder_id=? AND mirror_folders=? ORDER BY removed ASC, verified DESC, CASE WHEN sha!='' THEN 0 ELSE 1 END ASC, updated_at DESC LIMIT 1",
                    arrayOf(account.id, item.path, item.bytes.toString(), item.modified.toString(), normDestId, mirrorInt)
                ).use { if (it.moveToFirst()) read(it) else null }
                val effectiveDestName = normDestName.ifEmpty { existing?.destFolderName.orEmpty() }
                val next = when {
                    existing != null && existing.verified && !existing.removed ->
                        existing.copy(
                            accountEmail = account.email,
                            destFolderName = effectiveDestName,
                            updatedAt = now
                        )
                    existing != null && !existing.removed ->
                        existing.copy(
                            status = Status.QUEUED,
                            lastError = "",
                            accountEmail = account.email,
                            destFolderName = effectiveDestName,
                            updatedAt = now
                        )
                    else -> Entry(
                        account = account.id,
                        path = item.path,
                        bytes = item.bytes,
                        modified = item.modified,
                        sha = "",
                        remote = "",
                        session = "",
                        verified = false,
                        removed = false,
                        status = Status.QUEUED,
                        bytesUploaded = 0L,
                        lastError = "",
                        attempts = 0,
                        updatedAt = now,
                        accountEmail = account.email,
                        destFolderId = normDestId,
                        destFolderName = effectiveDestName,
                        mirrorFolders = target.mirrorFolders
                    )
                }
                check(db.insertWithOnConflict("transfers", null, valuesOf(next), SQLiteDatabase.CONFLICT_REPLACE) != -1L) {
                    "Could not queue transfer"
                }
                result.add(next)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return result
    }

    /** Atomically replace a pre-hash QUEUED placeholder row with its resolved SHA-256 entry for the same destination identity. */
    fun promoteWithSha(resolved: Entry) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            if (resolved.sha.isNotEmpty()) {
                db.delete(
                    "transfers",
                    "account=? AND path=? AND bytes=? AND modified=? AND sha='' AND dest_folder_id=? AND mirror_folders=?",
                    arrayOf(
                        resolved.account,
                        resolved.path,
                        resolved.bytes.toString(),
                        resolved.modified.toString(),
                        resolved.destFolderId.trim(),
                        if (resolved.mirrorFolders) "1" else "0"
                    )
                )
            }
            check(db.insertWithOnConflict("transfers", null, valuesOf(resolved), SQLiteDatabase.CONFLICT_REPLACE) != -1L) {
                "Could not save transfer receipt"
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun save(entry: Entry) {
        check(writableDatabase.insertWithOnConflict("transfers", null, valuesOf(entry), SQLiteDatabase.CONFLICT_REPLACE) != -1L) {
            "Could not save transfer receipt"
        }
    }

    /** Remove a non-verified queued/paused/failed entry from the transfer queue (never touches local files). */
    fun removePending(entry: Entry): Boolean {
        if (entry.verified && !entry.removed) return false
        return writableDatabase.delete(
            "transfers",
            "account=? AND path=? AND bytes=? AND modified=? AND sha=? AND dest_folder_id=? AND mirror_folders=? AND verified=0",
            arrayOf(
                entry.account,
                entry.path,
                entry.bytes.toString(),
                entry.modified.toString(),
                entry.sha,
                entry.destFolderId.trim(),
                if (entry.mirrorFolders) "1" else "0"
            )
        ) > 0
    }

    /** Clear historical entries whose local originals have already been removed. */
    fun clearRemoved(account: String? = null): Int =
        if (account == null) writableDatabase.delete("transfers", "removed=1", null)
        else writableDatabase.delete("transfers", "account=? AND removed=1", arrayOf(account))
}
