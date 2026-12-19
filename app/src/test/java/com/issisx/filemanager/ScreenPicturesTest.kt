package com.issisx.filemanager

import android.content.Context
import android.os.Environment
import android.os.Looper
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
import java.time.Duration
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Screen pictures: off by default, fixed-word names only, at most 12 kept in Drive, replaced in place. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [RecoveryActivityUiTest.TestEnvironmentShadow::class])
class ScreenPicturesTest {
    private lateinit var context: Context
    private lateinit var journalDb: String
    private lateinit var journal: OffloadJournal

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
        Environment.getExternalStorageDirectory().canonicalFile.mkdirs()
        journalDb = "screen-pictures-test-${UUID.randomUUID()}.db"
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
        context.getSharedPreferences("screen_pictures", Context.MODE_PRIVATE).edit().clear().commit()
        Index.downloadModelOverrideForTest = true
        UiKit.onDialogStyled = null
    }

    @Test
    fun offByDefaultAndNamesHoldOnlyTimeScreenWordAndSize() {
        assertFalse("Pictures show names, so they start off", ScreenPictures.enabled(context))
        assertEquals("Off", ScreenPictures.settingsLine(context))
        val utc = TimeZone.getTimeZone("UTC")
        val name = ScreenPictures.fileName(1_766_150_400_000L, ScreenPictures.screenWord("Files", false, true), cover = false, zone = utc)
        assertEquals("2025-12-19 13.20.00 Files dialog inner.jpg", name)
        assertTrue(ScreenPictures.isSafeName(name))
        // A group page or anything unknown never puts its own text in the name.
        assertEquals("Group", ScreenPictures.screenWord("Files", inGroup = true, dialog = false))
        assertEquals("Other", ScreenPictures.screenWord("Quokka_Private_Folder", inGroup = false, dialog = false))
        assertEquals("Storage", ScreenPictures.screenWord("Home", inGroup = false, dialog = false))
        listOf("2026-12-19 14.32.05 Quokka/Notes inner.jpg", "Zephyr_Budget.jpg", "2026-12-19 14.32.05 Files.jpg")
            .forEach { assertFalse(it, ScreenPictures.isSafeName(it)) }
    }

    @Test
    fun slotsCycleThroughTwelveAndPicturesAreRateLimited() {
        val slots = (1..ScreenPictures.MAX_PICTURES + 2).map { ScreenPictures.takeSlot(context) }
        assertEquals((1..ScreenPictures.MAX_PICTURES).toList() + listOf(1, 2), slots)
        assertTrue(ScreenPictures.due(null, 0L, "Files", 1_000L))
        assertFalse("New screen too soon", ScreenPictures.due("Files", 1_000L, "Goals", 1_000L + ScreenPictures.NEW_SCREEN_GAP_MS - 1))
        assertTrue(ScreenPictures.due("Files", 1_000L, "Goals", 1_000L + ScreenPictures.NEW_SCREEN_GAP_MS))
        assertFalse("Same screen waits longer", ScreenPictures.due("Files", 1_000L, "Files", 1_000L + ScreenPictures.NEW_SCREEN_GAP_MS))
        assertTrue(ScreenPictures.due("Files", 1_000L, "Files", 1_000L + ScreenPictures.SAME_SCREEN_GAP_MS))
        assertEquals(1f, ScreenPictures.scaleFor(700))
        assertEquals(720f / 1856f, ScreenPictures.scaleFor(1856))
    }

    @Test
    fun driveKeepsAtMostTwelvePicturesEachReplacedInPlace() {
        val drive = PhoneStatusTest.StatusDriveTransport()
        val client = DriveOffload("token", journal, transport = drive, sleepMillis = {})
        val ids = (1..ScreenPictures.MAX_PICTURES).map { slot ->
            client.writeScreenPicture(slot, "2026-12-19 14.%02d.00 Files cover.jpg".format(slot), "jpeg-$slot".toByteArray())
        }
        assertEquals(ScreenPictures.MAX_PICTURES, ids.distinct().size)
        // The 13th picture reuses slot 1: same Drive file, new name and content.
        val again = DriveOffload("token", journal, transport = drive, sleepMillis = {})
            .writeScreenPicture(1, "2026-12-19 15.00.00 Goals inner.jpg", "jpeg-13".toByteArray())
        assertEquals(ids[0], again)
        assertEquals("Never more than the maximum", ScreenPictures.MAX_PICTURES, drive.files.size)
        val first = drive.files.getValue(again)
        assertEquals("2026-12-19 15.00.00 Goals inner.jpg", first.name)
        assertEquals("jpeg-13\n", first.content)
        assertEquals(PhoneStatus.FOLDER_NAME, drive.folders.values.single().name)
        assertTrue(drive.files.values.all { it.parent == drive.folders.values.single().id })
    }

    @Test
    fun unsafeNamesAndSlotsAreRefusedBeforeAnyDriveCall() {
        val drive = PhoneStatusTest.StatusDriveTransport()
        val client = DriveOffload("token", journal, transport = drive, sleepMillis = {})
        listOf(
            0 to "2026-12-19 14.32.05 Files cover.jpg",
            13 to "2026-12-19 14.32.05 Files cover.jpg",
            1 to "Quokka_Private_Folder.jpg"
        ).forEach { (slot, name) ->
            try {
                client.writeScreenPicture(slot, name, byteArrayOf(1))
                fail("Should refuse slot $slot $name")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertEquals("Nothing was sent", 0, drive.requestCount.get())
    }

    @Test
    fun sharedFolderOrSharedSlotNeverGetsAPicture() {
        val drive = PhoneStatusTest.StatusDriveTransport()
        val client = DriveOffload("token", journal, transport = drive, sleepMillis = {})
        val name = "2026-12-19 14.00.00 Files cover.jpg"
        client.writeScreenPicture(1, name, "jpeg-1".toByteArray())
        val folder = drive.folders.values.single()

        // A shared slot keeps its sharing when replaced, so it is refused.
        drive.files.values.single().shared = true
        assertRefused { client.writeScreenPicture(1, name, "secret".toByteArray()) }
        assertEquals("jpeg-1\n", drive.files.values.single().content)

        // A shared folder gets nothing, not even a new slot.
        drive.files.values.single().shared = false
        folder.shared = true
        assertRefused { client.writeScreenPicture(2, name, "secret".toByteArray()) }
        assertEquals(1, drive.files.size)
        assertFalse("No picture bytes were sent", drive.requestBodies.any { it.contains("secret") })
    }

    @Test
    fun switchedOffDuringDriveCallsSendsNoPictureNotEvenOnRetry() {
        val drive = PhoneStatusTest.StatusDriveTransport()
        val name = "2026-12-19 14.00.00 Files cover.jpg"
        // Off while the folder's sharing is being checked: the JPEG request never happens.
        val on = java.util.concurrent.atomic.AtomicBoolean(true)
        val pausing = Flipping(drive) { method, url -> if (method == "GET" && url.contains("fields=id,shared")) on.set(false); null }
        try {
            DriveOffload("token", journal, transport = pausing, sleepMillis = {}).writeScreenPicture(1, name, "secret".toByteArray()) { on.get() }
            fail("Should stop")
        } catch (_: DriveOffload.ScreenPicturesOffException) {
        }
        assertFalse("No JPEG request", drive.requestBodies.any { it.contains("secret") })

        // Off while the first upload attempt fails: the retry is not sent.
        on.set(true)
        var uploads = 0
        val failing = Flipping(drive) { method, url ->
            if (method == "POST" && url.contains("/upload/") && url.contains("multipart")) {
                uploads++
                on.set(false)
                DriveOffload.Response(503, "{\"error\":{\"code\":503}}", null, null)
            } else null
        }
        try {
            DriveOffload("token", journal, transport = failing, sleepMillis = {}).writeScreenPicture(2, name, "secret2".toByteArray()) { on.get() }
            fail("Should stop")
        } catch (_: DriveOffload.ScreenPicturesOffException) {
        }
        assertEquals("One attempt, no retry after switching off", 1, uploads)
    }

    @Test
    fun switchedOffDuringTokenRefreshSendsNoPictureAgain() {
        val drive = PhoneStatusTest.StatusDriveTransport()
        val on = java.util.concurrent.atomic.AtomicBoolean(true)
        var uploads = 0
        val expired = Flipping(drive) { method, url ->
            if (method == "POST" && url.contains("/upload/") && url.contains("multipart")) {
                uploads++
                DriveOffload.Response(401, "{\"error\":{\"code\":401}}", null, null)
            } else null
        }
        val client = DriveOffload(
            "token", journal, transport = expired, sleepMillis = {},
            tokenRefresher = { on.set(false); "fresh-token" } // switched off while the token refreshes
        )
        try {
            client.writeScreenPicture(1, "2026-12-19 14.00.00 Files cover.jpg", "secret".toByteArray()) { on.get() }
            fail("Should stop")
        } catch (_: DriveOffload.ScreenPicturesOffException) {
        }
        assertEquals("Not resent after the refresh", 1, uploads)
    }

    /** Passes calls to [inner] unless [hook] answers one itself. */
    private class Flipping(
        val inner: DriveOffload.DriveTransport,
        val hook: (String, String) -> DriveOffload.Response?
    ) : DriveOffload.DriveTransport {
        override fun abortActive() = inner.abortActive()
        override fun execute(
            url: String, method: String, token: String, headers: Map<String, String>, body: ByteArray?,
            streamLength: Long, streamWriter: (((ByteArray, Int, Int) -> Unit) -> Unit)?
        ): DriveOffload.Response = hook(method, url) ?: inner.execute(url, method, token, headers, body, streamLength, streamWriter)
    }

    private fun assertRefused(block: () -> Unit) {
        try {
            block()
            fail("Should refuse a shared destination")
        } catch (_: DriveOffload.SharedDestinationException) {
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w310dp-h760dp-xhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun turningOffDropsAPictureStillWaitingToUpload() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create()
            .also { it.get().automaticIndexDownloadModelForTest = false }.start().resume().visible()
        val saved = CopyOnWriteArrayList<String>()
        try {
            val activity = controller.get()
            activity.screenPictureSinkForTest = { _, name, _ -> saved += name }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
            ScreenPictures.setEnabled(context, true)
            val gate = java.util.concurrent.CountDownLatch(1)
            val barrier = activity.submitPhoneStatusBarrierForTest { gate.await() } // a status save still running
            activity.captureScreenPicture() // taken, queued behind it
            ScreenPictures.setEnabled(context, false)
            gate.countDown()
            barrier.get()
            activity.submitPhoneStatusBarrierForTest {}.get() // the queued picture has had its turn
            assertEquals("Switched off before upload: nothing sent", 0, saved.size)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w310dp-h760dp-xhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun appTakesPicturesOnlyWhenOnAndIncludesTheDialogOnTop() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create()
            .also { it.get().automaticIndexDownloadModelForTest = false }.start().resume().visible()
        val saved = CopyOnWriteArrayList<Triple<Int, String, ByteArray>>()
        try {
            val activity = controller.get()
            activity.screenPictureSinkForTest = { slot, name, jpeg -> saved += Triple(slot, name, jpeg) }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
            activity.captureScreenPicture()
            Thread.sleep(300)
            assertEquals("Off: no pictures", 0, saved.size)

            ScreenPictures.setEnabled(context, true)
            activity.captureScreenPicture()
            waitFor { saved.size == 1 }
            val (slot, name, jpeg) = saved[0]
            assertEquals(1, slot)
            assertTrue(name, ScreenPictures.isSafeName(name) && name.endsWith(" Storage cover.jpg"))
            assertTrue("A real JPEG", jpeg.size > 1_000 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte())
            val bmp = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            assertTrue("Scaled to at most ${ScreenPictures.MAX_WIDTH_PX}px wide: ${bmp.width}", bmp.width in 1..ScreenPictures.MAX_WIDTH_PX)
            assertTrue(ScreenPictures.settingsLine(context).startsWith("Last saved"))

            // A dialog opening schedules its own picture once the 20-second gap is over.
            val dlg = UiKit.dialogBuilder(activity).setMessage("Test dialog").setPositiveButton("OK", null).create()
            dlg.show()
            UiKit.styleDialog(activity, dlg)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ScreenPictures.NEW_SCREEN_GAP_MS + 1_000))
            waitFor { saved.size == 2 }
            assertTrue(saved[1].second, saved[1].second.endsWith(" Storage dialog cover.jpg"))
            assertEquals(2, saved[1].first)
            dlg.dismiss()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun waitFor(check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (!check() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }
        assertTrue("Timed out", check())
    }
}
