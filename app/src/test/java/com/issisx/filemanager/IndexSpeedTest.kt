package com.issisx.filemanager

import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowEnvironment

/** Indexing order, what gets read at all, and that a pass saves and reuses work. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [IndexSpeedTest.Shadow::class])
class IndexSpeedTest {
    @Implements(android.os.Environment::class)
    class Shadow : ShadowEnvironment() {
        companion object {
            @JvmStatic
            @Implementation
            fun isExternalStorageManager(): Boolean = true
        }
    }

    private lateinit var root: File
    private lateinit var index: Index

    @Before
    fun setUp() {
        ShadowEnvironment.setExternalStorageState(android.os.Environment.MEDIA_MOUNTED)
        root = android.os.Environment.getExternalStorageDirectory().canonicalFile
        root.mkdirs()
        Index.downloadModelOverrideForTest = false
        index = Index(ApplicationProvider.getApplicationContext())
    }

    @After
    fun tearDown() {
        index.dispose()
        root.deleteRecursively()
    }

    @Test
    fun aProjectNameSearchOnlyReturnsTextWithEveryWord() {
        fun indexed(path: String, text: String): Recovery.Item {
            val f = File(root, path).apply { parentFile!!.mkdirs(); writeText(text) }
            val item = Recovery.Item(f, path, f.length(), f.lastModified())
            val db = index.writableDatabase
            db.insert("files", null, android.content.ContentValues().apply {
                put("root", "shared:" + root.canonicalFile.absolutePath); put("id", path); put("name", f.name); put("path", path)
                put("mime", "text/plain"); put("size", item.bytes); put("modified", item.modified); put("state", "indexed"); put("detail", ""); put("model", "")
            })
            db.insert("chunks", null, android.content.ContentValues().apply {
                put("root", "shared:" + root.canonicalFile.absolutePath); put("id", path); put("part", "p1"); put("body", text)
            })
            return item
        }
        val both = indexed("Documents/a.txt", "notes for the phoenix ledger app")
        val one = indexed("Documents/b.txt", "the phoenix bird")
        val other = indexed("Documents/c.txt", "ledger of expenses")
        val snap = Recovery.Snapshot(root, listOf(both, one, other), 0, 0)
        val all = index.sharedContentSearch(snap, "Phoenix Ledger", includeSemantic = false, allTerms = true).first.map { it.path }
        assertEquals(listOf("Documents/a.txt"), all)
        val any = index.sharedContentSearch(snap, "Phoenix Ledger", includeSemantic = false).first.map { it.path }.toSet()
        assertEquals(setOf("Documents/a.txt", "Documents/b.txt", "Documents/c.txt"), any)
    }

    @Test
    fun onlyFilesWithReadableTextAreQueued() {
        assertEquals(Index.Companion.ReadKind.TEXT, Index.readKind("Documents/notes.txt", 400))
        assertEquals(Index.Companion.ReadKind.DOCUMENT, Index.readKind("Download/Tax.PDF", 90_000))
        assertEquals(Index.Companion.ReadKind.SCREEN_IMAGE, Index.readKind("Pictures/Screenshots/Screenshot_1.png", 300_000))
        assertEquals(Index.Companion.ReadKind.SCREEN_IMAGE, Index.readKind("Download/receipt.jpg", 300_000))
        assertEquals(Index.Companion.ReadKind.PHOTO, Index.readKind("DCIM/Camera/IMG_1.jpg", 4_000_000))
        // Never opened: videos, music, apps, empty files, tiny icons, hidden caches and thumbnails.
        assertEquals(Index.Companion.ReadKind.NONE, Index.readKind("Movies/trip.mp4", 1_000_000_000))
        // Text types without a listed extension still count when the phone knows them as text.
        org.robolectric.Shadows.shadowOf(android.webkit.MimeTypeMap.getSingleton()).addExtensionMimeTypeMapping("htm", "text/html")
        assertEquals(Index.Companion.ReadKind.TEXT, Index.readKind("Download/saved_page.htm", 5_000))
        assertEquals(Index.Companion.ReadKind.NONE, Index.readKind("Music/a.mp3", 4_000_000))
        assertEquals(Index.Companion.ReadKind.NONE, Index.readKind("Download/app.apk", 40_000_000))
        assertEquals(Index.Companion.ReadKind.NONE, Index.readKind("Documents/empty.txt", 0))
        assertEquals(Index.Companion.ReadKind.NONE, Index.readKind("Pictures/icon.png", 3_000))
        assertEquals(Index.Companion.ReadKind.NONE, Index.readKind("DCIM/.thumbnails/1.jpg", 40_000))
        assertEquals(Index.Companion.ReadKind.NONE, Index.readKind(".trash/old.pdf", 40_000))
    }

    @Test
    fun cheapAndUsefulFilesComeFirstNewestFirst() {
        fun item(path: String, bytes: Long, modified: Long) = Recovery.Item(File(root, path), path, bytes, modified)
        val ordered = Index.readingOrder(listOf(
            item("DCIM/Camera/IMG_big.jpg", 50_000_000, 10),
            item("Pictures/Screenshots/s.png", 400_000, 5),
            item("Documents/old.pdf", 9_000_000, 1),
            item("Documents/new.pdf", 2_000, 9),
            item("Movies/huge.mp4", 3_000_000_000, 99),
            item("Notes/a.md", 100, 3),
        )).map { it.path }
        assertEquals(listOf("Notes/a.md", "Documents/new.pdf", "Documents/old.pdf", "Pictures/Screenshots/s.png", "DCIM/Camera/IMG_big.jpg"), ordered)
    }

    @Test
    fun passReadsEveryTextFileOnceAndCountsOnlyReadableFiles() {
        val items = ArrayList<Recovery.Item>()
        repeat(300) { i ->
            val f = File(root, "Documents/Notes/note_$i.txt")
            f.parentFile!!.mkdirs()
            f.writeText("Falcon budget note $i " + "tax filing and travel plan ".repeat(80))
            items.add(Recovery.Item(f, "Documents/Notes/note_$i.txt", f.length(), f.lastModified()))
        }
        repeat(500) { i ->
            val f = File(root, "Music/track_$i.mp3")
            f.parentFile!!.mkdirs()
            f.writeBytes(ByteArray(64))
            items.add(Recovery.Item(f, "Music/track_$i.mp3", f.length(), f.lastModified()))
        }
        val snapshot = Recovery.Snapshot(root, items, 0, 0)
        val messages = ArrayList<String>()
        val first = index.scanSharedBatch(snapshot, Int.MAX_VALUE, prepareModel = false) { messages.add(it) }
        assertTrue(first.report, first.report.startsWith("Processed 300 · reused 0"))
        assertTrue(messages.last(), messages.last().startsWith("Indexing file 300 of 300"))
        assertEquals(300, index.sharedIndexedCount(root))
        val hits = index.sharedContentSearch(snapshot, "Falcon budget note 123", includeSemantic = false).first
        assertTrue(hits.any { it.path.endsWith("note_123.txt") })

        val second = index.scanSharedBatch(snapshot, Int.MAX_VALUE, prepareModel = false) { }
        assertTrue(second.report, second.report.startsWith("Processed 0 · reused 300"))
    }

    @Test
    fun stoppingKeepsWhatWasAlreadyRead() {
        val items = (0 until 120).map { i ->
            val f = File(root, "Documents/n_$i.txt")
            f.parentFile!!.mkdirs()
            f.writeText("note $i ".repeat(50))
            Recovery.Item(f, "Documents/n_$i.txt", f.length(), f.lastModified())
        }
        val snapshot = Recovery.Snapshot(root, items, 0, 0)
        val batch = index.scanSharedBatch(snapshot, 50, prepareModel = false) { }
        assertTrue(batch.hasMore)
        assertEquals(50, index.sharedIndexedCount(root))
        val rest = index.scanSharedBatch(snapshot, Int.MAX_VALUE, prepareModel = false) { }
        assertTrue(rest.report, rest.report.startsWith("Processed 70 · reused 50"))
    }

    /** Cory's phone: the file list came from Android's media index (whole-second times, old sizes). */
    @Test
    fun filesListedWithMediaIndexTimesAreStillRead() {
        val items = ArrayList<Recovery.Item>()
        for (i in 0 until 120) {
            val f = File(root, "Documents/Media/m_$i.txt").apply { parentFile!!.mkdirs(); writeText("Invoice $i paid to Falcon. ".repeat(20)) }
            f.setLastModified(1_765_000_000_123L + i)
            // As FileCatalog stores MediaStore rows: date_modified seconds * 1000, size possibly stale.
            items.add(Recovery.Item(f, "Documents/Media/m_$i.txt", if (i % 3 == 0) f.length() - 7 else f.length(), f.lastModified() / 1000L * 1000L))
        }
        val snapshot = Recovery.Snapshot(root, items, 0, 0)
        val first = index.scanSharedBatch(snapshot, Int.MAX_VALUE, prepareModel = false) { }
        assertTrue(first.report, first.report.startsWith("Processed 120 · reused 0"))
        assertEquals(120, index.sharedIndexedCount(root))
        val second = index.scanSharedBatch(snapshot, Int.MAX_VALUE, prepareModel = false) { }
        assertTrue("Unchanged files must be reused, not read again: " + second.report, second.report.startsWith("Processed 0 · reused 120"))

        // Goals and search read saved text through the same catalog list: it must be found...
        assertTrue(index.cachedExcerpts(root, items).containsKey("Documents/Media/m_5.txt"))
        assertTrue(index.sharedContentSearch(snapshot, "Falcon", includeSemantic = false, limit = 500).first.any { it.path.endsWith("m_5.txt") })
        // ...and rejected once the file really changes.
        File(root, "Documents/Media/m_5.txt").appendText(" edited")
        assertTrue(!index.cachedExcerpts(root, items).containsKey("Documents/Media/m_5.txt"))
        assertTrue(index.sharedContentSearch(snapshot, "Falcon", includeSemantic = false, limit = 500).first.none { it.path.endsWith("m_5.txt") })
    }
}
