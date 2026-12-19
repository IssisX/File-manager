package com.issisx.filemanager

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment

/**
 * Launch checks only folders that changed since the saved list was made, and a check plus the listing it
 * queues leaves the catalog exactly as a full listing would. Reopening and updating the app keep the list.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [GoalDrivenManagementTest.TestEnvironmentShadow::class])
class FileCatalogScanTest {
    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var dbName: String
    private lateinit var catalog: FileCatalog
    private val old = System.currentTimeMillis() - 3_600_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShadowEnvironment.setExternalStorageState(android.os.Environment.MEDIA_MOUNTED)
        root = android.os.Environment.getExternalStorageDirectory().canonicalFile
        root.listFiles()?.forEach { it.deleteRecursively() }
        dbName = "catalog-scan-${UUID.randomUUID()}.db"
        catalog = FileCatalog(context, dbName)
    }

    @After
    fun tearDown() {
        catalog.close()
        context.deleteDatabase(dbName)
        root.listFiles()?.forEach { it.deleteRecursively() }
    }

    /** 3 x 4 folders of 5 files, plus a flat folder; every folder's time set an hour back, like a settled phone. */
    private fun tree() {
        for (a in 0 until 3) for (b in 0 until 4) {
            val dir = File(root, "Top$a/Mid$b").apply { mkdirs() }
            for (k in 0 until 5) File(dir, "f$k.dat").writeBytes(ByteArray(k + 1))
        }
        val flat = File(root, "Flat").apply { mkdirs() }
        for (k in 0 until 40) File(flat, "img$k.jpg").writeBytes(ByteArray(10))
        settle()
    }

    private fun settle() {
        root.walkBottomUp().filter { it.isDirectory }.forEach { it.setLastModified(old) }
    }

    private fun walk() = catalog.populate({}, {})

    private fun disk(): Map<String, Long> = root.walkTopDown().filter { it.isFile }
        .associate { it.relativeTo(root).invariantSeparatorsPath to it.length() }

    private fun saved(): Map<String, Long> = catalog.snapshot().items.associate { it.path to it.bytes }

    private fun pendingFolders(): Set<String> =
        catalog.readableDatabase.rawQuery("SELECT path FROM dirs WHERE pending=1", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }

    @Test
    fun unchangedPhoneQueuesNothingOnReopen() {
        tree()
        walk()
        assertEquals(disk(), saved())
        val revision = catalog.revision()
        val check = catalog.checkForChanges(relist = 0)
        assertEquals("Every saved folder is checked", 3 + 12 + 1 + 1, check.folders)
        assertEquals("Nothing changed, so nothing is listed again", 0, check.changedFolders)
        assertTrue(pendingFolders().isEmpty())
        walk()
        assertEquals("An empty check must not look like a catalog change to text search", revision, catalog.revision())
        assertEquals(disk(), saved())
    }

    @Test
    fun checkQueuesOnlyChangedFoldersAndCatchesEveryKindOfChange() {
        tree()
        walk()
        // Made while the app was closed: new file, deleted file, renamed file, new folder, deleted folder.
        File(root, "Top0/Mid1/new.dat").writeBytes(ByteArray(7))
        File(root, "Top1/Mid2/f0.dat").delete()
        File(root, "Top2/Mid3/f1.dat").renameTo(File(root, "Top2/Mid3/renamed.dat"))
        File(root, "Top1/Fresh/Deep").mkdirs()
        File(root, "Top1/Fresh/Deep/inside.dat").writeBytes(ByteArray(3))
        File(root, "Top2/Mid0").deleteRecursively()
        val check = catalog.checkForChanges(relist = 0)
        // The deleted folder can't be read, so it is queued too; listing its parent removes it.
        assertEquals(setOf("Top0/Mid1", "Top1/Mid2", "Top2/Mid3", "Top1", "Top2", "Top2/Mid0"), pendingFolders())
        assertEquals(6, check.changedFolders)
        walk()
        assertEquals(disk(), saved())
        assertFalse(saved().keys.any { it.startsWith("Top2/Mid0/") })
        assertTrue(pendingFolders().isEmpty())
        // The folders just listed were changed seconds ago, so they are listed once more next time; then settle.
        settle()
        catalog.checkForChanges(relist = 0)
        walk()
        assertEquals(0, catalog.checkForChanges(relist = 0).changedFolders)
    }

    @Test
    fun folderChangedDuringItsListingIsListedAgainNextTime() {
        tree()
        // Fresh folder times (just now) are saved as unknown: a change in the same millisecond can't be missed.
        File(root, "Flat").setLastModified(System.currentTimeMillis())
        walk()
        assertEquals(setOf("Flat"), catalog.checkForChanges(relist = 0).let { pendingFolders() })
    }

    @Test
    fun unreadableFolderKeepsItsFilesAndIsTriedAgain() {
        org.junit.Assume.assumeFalse("root reads every folder", System.getProperty("user.name") == "root")
        tree()
        walk()
        val before = saved().count { it.key.startsWith("Top0/Mid0/") }
        val dir = File(root, "Top0/Mid0")
        dir.setReadable(false)
        try {
            File(root, "Top0").setLastModified(old + 1_000) // the parent looks changed; the child can't be read
            dir.setLastModified(old + 1_000)
            catalog.checkForChanges(relist = 0)
            walk()
            assertEquals("A failed read is not a deletion", before, saved().count { it.key.startsWith("Top0/Mid0/") })
        } finally {
            dir.setReadable(true)
        }
        assertTrue("Tried again on the next check", "Top0/Mid0" in catalog.checkForChanges(relist = 0).let { pendingFolders() })
    }

    @Test
    fun folderWithEntriesThatCouldNotBeReadIsListedAgain() {
        org.junit.Assume.assumeFalse("root reads every entry", System.getProperty("user.name") == "root")
        tree()
        val dir = File(root, "Top1/Mid1")
        // Names can be read but not the entries' details: every entry is uncertain.
        dir.setExecutable(false)
        try {
            walk()
        } finally {
            dir.setExecutable(true)
            settle()
        }
        assertTrue("Top1/Mid1" in catalog.checkForChanges(relist = 0).let { pendingFolders() })
        walk()
        assertEquals(disk(), saved())
    }

    @Test
    fun fullRescanStillListsEveryFolder() {
        tree()
        walk()
        catalog.requestRefresh()
        assertEquals(17, pendingFolders().size)
        walk()
        assertEquals(disk(), saved())
    }

    @Test
    fun updateFromTheOldCatalogKeepsEveryFileAndListsEachFolderOnce() {
        tree()
        catalog.close()
        context.deleteDatabase(dbName)
        // The catalog as the previous app version saved it (schema 2): files kept, some folders mid-scan.
        object : SQLiteOpenHelper(context, dbName, null, 2) {
            override fun onCreate(db: SQLiteDatabase) {
                db.execSQL("CREATE TABLE files(path TEXT PRIMARY KEY,parent TEXT NOT NULL,name TEXT NOT NULL,ext TEXT NOT NULL,bytes INTEGER NOT NULL,modified INTEGER NOT NULL,verified INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE dirs(path TEXT PRIMARY KEY,parent TEXT NOT NULL DEFAULT '',pending INTEGER NOT NULL,priority INTEGER NOT NULL DEFAULT 0,skipped INTEGER NOT NULL DEFAULT 0,revision INTEGER NOT NULL DEFAULT 0)")
                db.execSQL("CREATE INDEX dir_queue ON dirs(pending,priority DESC,path)")
                db.execSQL("CREATE TABLE state(key TEXT PRIMARY KEY,value INTEGER NOT NULL)")
                db.execSQL("INSERT INTO state VALUES('seeded',1),('completed',1700000000000)")
                for ((path, bytes) in disk()) db.insert("files", null, ContentValues().apply {
                    put("path", path); put("parent", path.substringBeforeLast('/', "")); put("name", path.substringAfterLast('/').lowercase())
                    put("ext", path.substringAfterLast('.', "")); put("bytes", bytes); put("modified", File(root, path).lastModified()); put("verified", 1)
                })
                val folders = root.walkTopDown().filter { it.isDirectory }.map { it.relativeTo(root).invariantSeparatorsPath }.toList()
                folders.forEachIndexed { i, p ->
                    db.execSQL("INSERT INTO dirs(path,parent,pending) VALUES(?,?,?)", arrayOf<Any>(p, p.substringBeforeLast('/', ""), if (i % 2 == 0) 1 else 0))
                }
            }
            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }.apply { writableDatabase; close() }
        catalog = FileCatalog(context, dbName)
        assertEquals("Every saved file survives the update", disk(), saved())
        val check = catalog.checkForChanges(relist = 0)
        assertEquals("Folders without a saved time are listed once", 17, pendingFolders().size)
        assertTrue(check.changedFolders > 0)
        walk()
        assertEquals(disk(), saved())
        assertEquals("After that one listing, reopening lists nothing", 0, catalog.checkForChanges(relist = 0).changedFolders)
    }

    @Test
    fun fileEditedInPlaceWithoutAMediaEventIsCaughtWhenItsFolderTurnComes() {
        tree()
        walk()
        // Same name, same folder, new size: the folder's own time doesn't move and no media index event comes.
        File(root, "Flat/img7.jpg").writeBytes(ByteArray(4321))
        settle()
        var checks = 0
        while (saved()["Flat/img7.jpg"] != 4321L && checks < 10) {
            val check = catalog.checkForChanges(relist = 5)
            assertEquals(0, check.changedFolders)
            assertEquals(5, check.relisted)
            walk()
            checks++
        }
        assertEquals("Caught once every folder had its turn (17 folders, 5 a time)", 4321L, saved()["Flat/img7.jpg"])
        assertTrue(checks <= 4)
        assertEquals(disk(), saved())
    }

    @Test
    fun defaultTurnListsAShareOfFoldersEachOpen() {
        tree()
        walk()
        val check = catalog.checkForChanges()
        assertEquals("Small phones list every folder (the minimum is ${FileCatalog.ROTATE_MIN})", 17, check.relisted)
        walk()
        assertEquals(disk(), saved())
    }

    @Test
    fun aFolderTheAppQueuedIsListedWithoutACheck() {
        tree()
        walk()
        File(root, "Top0/Mid0/moved_in.dat").writeBytes(ByteArray(9))
        catalog.recordChange(FileActions.Change(Recovery.Item(File(root, "Top0/Mid0/f0.dat"), "Top0/Mid0/f0.dat", 1, File(root, "Top0/Mid0/f0.dat").lastModified()), null))
        walk()
        assertTrue(saved().containsKey("Top0/Mid0/moved_in.dat"))
    }
}
