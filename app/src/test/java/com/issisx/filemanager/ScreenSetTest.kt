package com.issisx.filemanager

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Environment
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowEnvironment
import java.io.File
import java.time.Duration
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * "Every screen": each screen drawn by the app itself, top to bottom, at both sizes, while nothing on the
 * real screen changes; saved to Drive as a bounded set replaced in place.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [RecoveryActivityUiTest.TestEnvironmentShadow::class])
class ScreenSetTest {
    private lateinit var context: Context
    private lateinit var storage: File
    private lateinit var journalDb: String
    private lateinit var journal: OffloadJournal

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
        storage = Environment.getExternalStorageDirectory().canonicalFile.apply { mkdirs() }
        // Made-up files: enough that Files, Largest and the home page have rows.
        for (i in 1..60) File(storage, "Download/report_$i.pdf").apply { parentFile?.mkdirs(); writeText("%PDF-1.4 " + "x".repeat(i * 50)) }
        for (i in 1..20) File(storage, "Documents/Notes/note_$i.txt").apply { parentFile?.mkdirs(); writeText("note $i") }
        journalDb = "screen-set-test-${UUID.randomUUID()}.db"
        journal = OffloadJournal(context, journalDb)
        Index.downloadModelOverrideForTest = false
    }

    @After
    fun tearDown() {
        journal.close()
        context.deleteDatabase(journalDb)
        DriveTransferService.resetForTest()
        FileCatalog.resetForTest()
        listOf("drive_offload.db", "file_catalog.db", "intelligence.db", "goal_intelligence.db").forEach { context.deleteDatabase(it) }
        listOf("screen_pictures", "screen_set", "phone_status").forEach {
            context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
        }
        Index.downloadModelOverrideForTest = true
        UiKit.onDialogStyled = null
        storage.listFiles()?.forEach { it.deleteRecursively() }
    }

    @Test
    fun namesPartsAndDueRules() {
        val files = ScreenSet.STEPS[1]
        assertEquals("Every screen inner 02 Files.jpg", ScreenSet.fileName("inner", files, 1, 1))
        assertEquals("Every screen cover 12 Settings 2 of 3.jpg", ScreenSet.fileName("cover", ScreenSet.STEPS[11], 2, 3))
        ScreenSet.STEPS.forEach { step ->
            assertTrue(step.word, ScreenSet.isSafeName(ScreenSet.fileName("cover", step, 1, 2)))
        }
        assertFalse(ScreenSet.isSafeName("Every screen inner 02 Quokka/Files.jpg"))
        assertFalse(ScreenSet.isSafeName("2026-12-19 14.32.05 Files cover.jpg"))
        assertEquals("inner", ScreenSet.sizeOf("Every screen inner 02 Files.jpg"))

        assertEquals(listOf(0 to 100), ScreenSet.parts(100, 100))
        assertEquals("A sliver joins the last picture", listOf(0 to 110), ScreenSet.parts(110, 100))
        assertEquals(listOf(0 to 100, 100 to 50), ScreenSet.parts(150, 100))
        assertEquals("Capped at ${ScreenSet.MAX_PARTS}", ScreenSet.MAX_PARTS, ScreenSet.parts(10_000, 100).size)

        assertFalse("Off: never due", ScreenSet.due(context, 1, 1_000_000L, force = true))
        ScreenPictures.setEnabled(context, true)
        assertTrue(ScreenSet.due(context, 1, 1_000_000L, force = false))
        ScreenSet.recordStart(context, 1, 1_000_000L)
        assertFalse("Just ran", ScreenSet.due(context, 1, 1_000_000L + 60_000L, force = false))
        assertTrue("New build", ScreenSet.due(context, 2, 1_000_000L + 60_000L, force = false))
        assertTrue("Interval passed", ScreenSet.due(context, 1, 1_000_000L + ScreenSet.INTERVAL_MS, force = false))
        assertTrue("Switched on just now", ScreenSet.due(context, 1, 1_000_000L + 60_000L, force = true))
        val words = ScreenSet.statusWords(context, TimeZone.getTimeZone("UTC"))
        assertTrue(words, PhoneStatus.isSafe(PhoneStatus.HEADER + "\nScreen pictures: $words\n"))
    }

    @Test
    @Config(sdk = [35], qualifiers = "w310dp-h683dp-xhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun everyScreenIsDrawnAtBothSizesWhileTheRealScreenStaysPut() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create()
            .also { it.get().automaticIndexDownloadModelForTest = false }.start().resume().visible()
        val sets = CopyOnWriteArrayList<List<Pair<String, ByteArray>>>()
        try {
            val activity = controller.get()
            val looper = shadowOf(Looper.getMainLooper())
            activity.screenSetSinkForTest = { sets += it }
            activity.screenSetIdleForTest = true
            looper.idleFor(Duration.ofSeconds(8))
            val decor = activity.window.decorView
            val scroll = views(decor).filterIsInstance<ScrollView>().first { it.isShown }
            val child = scroll.getChildAt(0)
            assertTrue("Storage page is taller than the cover screen", child.height > scroll.height)
            scroll.scrollTo(0, 240) // clamped to the page's real scroll range
            val scrolledTo = scroll.scrollY
            assertTrue(scrolledTo > 0)
            val before = signature(activity, decor)
            val configBefore = activity.resources.configuration.screenWidthDp

            ScreenPictures.setEnabled(context, true)
            activity.startScreenSetForTest()
            val deadline = System.currentTimeMillis() + 60_000L
            while (sets.isEmpty() && System.currentTimeMillis() < deadline) {
                looper.idleFor(Duration.ofMillis(500))
                // The real screen never shows a drawn one: after every step it is exactly as it was.
                assertEquals("Real screen after a step", before, signature(activity, decor))
                Thread.sleep(5)
            }
            assertEquals("One set saved", 1, sets.size)
            assertEquals(configBefore, activity.resources.configuration.screenWidthDp)
            assertEquals("Scroll position kept", scrolledTo, scroll.scrollY)

            val set = sets.single()
            System.getenv("SET_DIR")?.let { dir ->
                File(dir).mkdirs()
                set.forEach { (name, jpeg) -> File(dir, name).writeBytes(jpeg) }
            }
            val names = set.map { it.first }
            ScreenSet.STEPS.forEach { step ->
                listOf("cover", "inner").forEach { size ->
                    assertTrue("$size ${step.word} in $names", names.any { it.startsWith("Every screen $size ${"%02d".format(step.index)} ${step.word}") })
                }
            }
            assertTrue("Every name passes the privacy check", names.all { ScreenSet.isSafeName(it) })
            assertTrue("Settings is drawn past the first screen: $names", names.contains("Every screen cover 12 Settings 2 of 2.jpg"))
            set.forEach { (name, jpeg) ->
                val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                assertTrue("$name is a picture", bmp != null && bmp.width in 1..ScreenPictures.MAX_WIDTH_PX)
            }
            val coverStorage = set.first { it.first.startsWith("Every screen cover 01 Storage") }.second
            val innerStorage = set.first { it.first.startsWith("Every screen inner 01 Storage") }.second
            val c = BitmapFactory.decodeByteArray(coverStorage, 0, coverStorage.size)
            val i = BitmapFactory.decodeByteArray(innerStorage, 0, innerStorage.size)
            // Cover Storage scrolls a little past one screen (310x683dp): the sliver joins its one picture.
            assertTrue("Cover Storage drawn to its bottom: ${c.width}x${c.height}", c.height.toFloat() / c.width > 683f / 310f + 0.05f)
            assertTrue("Inner is nearly square: ${i.width}x${i.height}", i.height < i.width * 1.3)
            assertTrue(ScreenSet.settingsLine(context).startsWith("Every screen saved"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w310dp-h683dp-xhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun nothingIsDrawnWhileThePhoneIsInUse() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create()
            .also { it.get().automaticIndexDownloadModelForTest = false }.start().resume().visible()
        val sets = CopyOnWriteArrayList<List<Pair<String, ByteArray>>>()
        try {
            val activity = controller.get()
            val looper = shadowOf(Looper.getMainLooper())
            activity.screenSetSinkForTest = { sets += it }
            activity.screenSetIdleForTest = false
            looper.idleFor(Duration.ofSeconds(8))
            ScreenPictures.setEnabled(context, true)
            activity.startScreenSetForTest()
            looper.idleFor(Duration.ofSeconds(40))
            Thread.sleep(300)
            assertEquals("In use: nothing drawn", 0, sets.size)
            assertEquals(0, activity.screenSetStepsDoneForTest())

            // Switched off mid-run: the run stops and nothing is saved.
            activity.screenSetIdleForTest = true
            looper.idleFor(Duration.ofSeconds(2))
            assertTrue("Started drawing once idle", activity.screenSetStepsDoneForTest() > 0)
            ScreenPictures.setEnabled(context, false)
            looper.idleFor(Duration.ofSeconds(30))
            activity.submitPhoneStatusBarrierForTest {}.get()
            assertEquals("Off: nothing saved", 0, sets.size)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun driveSetReplacesInPlaceSkipsUnchangedAndTrashesLeftovers() {
        val drive = PhoneStatusTest.StatusDriveTransport()
        fun client() = DriveOffload("token", journal, transport = drive, sleepMillis = {})
        val first = listOf(
            "Every screen cover 01 Storage 1 of 2.jpg" to "a1".toByteArray(),
            "Every screen cover 01 Storage 2 of 2.jpg" to "a2".toByteArray(),
            "Every screen inner 01 Storage.jpg" to "b1".toByteArray()
        )
        val r1 = client().writeScreenSet(first, setOf("cover", "inner"))
        assertEquals(3, r1.sent)
        assertEquals(3, drive.files.size)

        // Storage got shorter on cover; inner unchanged; a new screen appeared.
        val second = listOf(
            "Every screen cover 01 Storage.jpg" to "a3".toByteArray(),
            "Every screen inner 01 Storage.jpg" to "b1".toByteArray(),
            "Every screen inner 02 Files.jpg" to "c1".toByteArray()
        )
        val r2 = client().writeScreenSet(second, setOf("cover", "inner"), unchangedNames = setOf("Every screen inner 01 Storage.jpg"))
        assertEquals(2, r2.sent)
        assertEquals(1, r2.unchanged)
        assertEquals("Both old cover parts go to the trash", 2, r2.trashed)
        val live = drive.files.values.filter { !it.trashed }.map { it.name }.toSet()
        assertEquals(second.map { it.first }.toSet(), live)

        // Only the sizes in this set are tidied: a cover-only set leaves inner pictures alone.
        val r3 = client().writeScreenSet(listOf("Every screen cover 01 Storage.jpg" to "a4".toByteArray()), setOf("cover"))
        assertEquals(0, r3.trashed)
        assertEquals(3, drive.files.values.count { !it.trashed })
        assertTrue(drive.files.values.first { it.name == "Every screen cover 01 Storage.jpg" && !it.trashed }.content.startsWith("a4"))
    }

    @Test
    fun driveSetNeverGoesIntoASharedFolderOrSharedFile() {
        val drive = PhoneStatusTest.StatusDriveTransport()
        fun client() = DriveOffload("token", journal, transport = drive, sleepMillis = {})
        client().writeScreenSet(listOf("Every screen cover 02 Files.jpg" to "x".toByteArray()), setOf("cover"))
        drive.files.values.single().shared = true
        val r = client().writeScreenSet(listOf("Every screen cover 02 Files.jpg" to "secret".toByteArray()), setOf("cover"))
        assertEquals("Shared file left alone", 1, r.skippedShared)
        assertFalse(drive.requestBodies.any { it.contains("secret") })

        drive.files.values.single().shared = false
        drive.folders.values.single().shared = true
        try {
            client().writeScreenSet(listOf("Every screen cover 02 Files.jpg" to "secret".toByteArray()), setOf("cover"))
            fail("Shared folder must be refused")
        } catch (_: DriveOffload.SharedDestinationException) {
        }
        assertFalse(drive.requestBodies.any { it.contains("secret") })
        try {
            client().writeScreenSet(listOf("Every screen cover 02 Quokka.pdf" to "x".toByteArray()), setOf("cover"))
            fail("Unsafe name must be refused")
        } catch (_: IllegalArgumentException) {
        }
    }

    private fun views(root: View): List<View> {
        val out = ArrayList<View>()
        fun walk(v: View) {
            out += v
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return out
    }

    /** What the user sees: page, scroll, header and the first texts of the page. */
    private fun signature(activity: RecoveryActivity, decor: View): String {
        val all = views(decor)
        val scroll = all.filterIsInstance<ScrollView>().firstOrNull { it.isShown }
        val texts = all.filterIsInstance<TextView>().filter { it.isShown && it !is EditText }.map { it.text.toString() }
            .filter { t -> t.none { it.isDigit() } } // counts move on their own while the scan runs
            .take(12)
        return "${activity.currentPageForTest()}|${scroll?.scrollY}|${activity.resources.configuration.screenWidthDp}|$texts"
    }
}
