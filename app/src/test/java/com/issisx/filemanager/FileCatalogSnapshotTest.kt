package com.issisx.filemanager

import android.content.ContentValues
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment

/** The paged catalog read returns exactly the rows one plain query would, across page boundaries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [GoalDrivenManagementTest.TestEnvironmentShadow::class])
class FileCatalogSnapshotTest {
    private lateinit var context: Context
    private lateinit var dbName: String
    private lateinit var catalog: FileCatalog

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShadowEnvironment.setExternalStorageState(android.os.Environment.MEDIA_MOUNTED)
        dbName = "catalog-snapshot-${UUID.randomUUID()}.db"
        catalog = FileCatalog(context, dbName)
    }

    @After
    fun tearDown() {
        FileCatalog.afterSnapshotPageForTest = null
        catalog.close()
        context.deleteDatabase(dbName)
    }

    private fun seed(paths: List<String>) {
        val db = catalog.writableDatabase
        db.beginTransaction()
        try {
            paths.forEachIndexed { i, path ->
                db.insert("files", null, ContentValues().apply {
                    put("path", path); put("parent", path.substringBeforeLast('/', "")); put("name", path.substringAfterLast('/'))
                    put("ext", path.substringAfterLast('.', "")); put("bytes", i.toLong()); put("modified", 1_000L * i); put("verified", 1)
                })
            }
            db.execSQL("UPDATE dirs SET skipped=3")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Test
    fun pagedSnapshotMatchesEveryRowInEachScope() {
        val page = FileCatalog.SNAPSHOT_PAGE
        val paths = ArrayList<String>()
        // More than two pages in one folder, with neighbours that sort right around its path range:
        // "Docs-old" sorts before "Docs/", "Docs0" is the range's exclusive end, "Docsx" after it.
        repeat(page * 2 + 7) { paths.add("Docs/file_%05d.txt".format(it)) }
        repeat(page + 3) { paths.add("Docs/sub/deep_%05d.pdf".format(it)) }
        listOf("Docs-old/a.txt", "Docs0/b.txt", "Docsx/c.txt", "top.txt", "Other/d.jpg").forEach(paths::add)
        // Insert out of order so rowid order and path order differ.
        seed(paths.shuffled(java.util.Random(7)))

        val all = catalog.snapshot()
        assertEquals(paths.size, all.items.size)
        assertEquals(paths.toSet(), all.items.map { it.path }.toSet())
        assertEquals(3L, all.skipped)
        // Bytes and dates travel with their own row.
        val bytesByPath = all.items.associate { it.path to it.bytes }
        all.items.forEach { assertEquals(it.bytes * 1_000L, it.modified) }
        assertEquals(paths.size, bytesByPath.size)

        val recursive = catalog.snapshot(Recovery.SearchScope("Docs", recursive = true)).items.map { it.path }
        assertEquals(paths.filter { it.startsWith("Docs/") }, recursive)
        assertEquals("Ordered by path, as the index read was", recursive.sorted(), recursive)

        val oneFolder = catalog.snapshot(Recovery.SearchScope("Docs", recursive = false)).items.map { it.path }
        assertEquals(paths.filter { it.startsWith("Docs/file_") }.toSet(), oneFolder.toSet())
        assertEquals(page * 2 + 7, oneFolder.size)

        val sub = catalog.snapshot(Recovery.SearchScope("Docs/sub", recursive = true)).items
        assertEquals(page + 3, sub.size)
    }

    @Test
    fun exactPageMultipleAndEmptyScopesEnd() {
        val page = FileCatalog.SNAPSHOT_PAGE
        seed((0 until page * 2).map { "Exact/f_%05d.bin".format(it) })
        assertEquals(page * 2, catalog.snapshot().items.size)
        assertEquals(page * 2, catalog.snapshot(Recovery.SearchScope("Exact", recursive = true)).items.size)
        assertEquals(0, catalog.snapshot(Recovery.SearchScope("Missing", recursive = true)).items.size)
        assertEquals(0, catalog.snapshot(Recovery.SearchScope("Missing", recursive = false)).items.size)
    }

    @Test
    fun aRowRewrittenMidReadIsNotReadTwice() {
        val page = FileCatalog.SNAPSHOT_PAGE
        val paths = (0 until page * 2 + 5).map { "Scan/f_%05d.txt".format(it) }
        seed(paths)
        // After the first page, the running scan re-saves an already-read row: REPLACE gives it a new,
        // higher rowid, so a reader that pages by rowid without one consistent view would meet it again.
        FileCatalog.afterSnapshotPageForTest = {
            FileCatalog.afterSnapshotPageForTest = null
            val writer = Thread {
                catalog.writableDatabase.insertWithOnConflict("files", null, ContentValues().apply {
                    put("path", paths[0]); put("parent", "Scan"); put("name", "f_00000.txt"); put("ext", "txt")
                    put("bytes", 99L); put("modified", 99_000L); put("verified", 1)
                }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
            }
            writer.start()
            writer.join(10_000)
            org.junit.Assert.assertFalse("The scan's write is not blocked by the read", writer.isAlive)
        }
        val all = catalog.snapshot().items.map { it.path }
        assertEquals("Each row once", all.toSet().size, all.size)
        assertEquals(paths.size, all.size)
        assertEquals(paths.size, catalog.snapshot(Recovery.SearchScope("Scan", recursive = false)).items.size)
    }
}
