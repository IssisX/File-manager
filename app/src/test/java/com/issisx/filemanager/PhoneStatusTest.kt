package com.issisx.filemanager

import android.content.Context
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** The phone status file: counts only, never file or folder names, one file in Drive updated in place. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [RecoveryActivityUiTest.TestEnvironmentShadow::class])
class PhoneStatusTest {
    private lateinit var context: Context
    private lateinit var storage: File
    private lateinit var journalDb: String
    private lateinit var journal: OffloadJournal

    // Made-up names that must never reach the status file.
    private val secretNames = listOf("Quokka_Private_Folder", "Zephyr_Budget_Report.pdf", "Wombat_Notes.txt", "Acme_Taxes")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
        storage = Environment.getExternalStorageDirectory().canonicalFile.apply { mkdirs() }
        File(storage, "Download/Quokka_Private_Folder").mkdirs()
        File(storage, "Download/Quokka_Private_Folder/Zephyr_Budget_Report.pdf").writeText("%PDF-1.4 budget")
        File(storage, "Documents/Acme_Taxes").mkdirs()
        File(storage, "Documents/Acme_Taxes/Wombat_Notes.txt").writeText("Wombat notes")
        journalDb = "phone-status-test-${UUID.randomUUID()}.db"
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
        context.getSharedPreferences("local_crash", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("phone_status", Context.MODE_PRIVATE).edit().clear().commit()
        Index.downloadModelOverrideForTest = true
        storage.listFiles()?.forEach { it.deleteRecursively() }
    }

    private fun assertNoNames(text: String) {
        val lower = text.lowercase()
        (secretNames + listOf("quokka", "zephyr", "wombat", "acme", "budget", "download", "documents", "storage", "emulated", "sk-ant"))
            .forEach { assertFalse("Status must not contain '$it':\n$text", lower.contains(it.lowercase())) }
        assertFalse("No path separators:\n$text", text.contains('/') || text.contains('\\'))
        assertTrue("Passes the upload privacy check:\n$text", PhoneStatus.isSafe(text))
    }

    @Test
    fun statusFromARealScanHasCountsButNoFileOrFolderNames() {
        // A crash report that, like a real one, names an operation; only exception types may be kept.
        context.getSharedPreferences("local_crash", Context.MODE_PRIVATE).edit()
            .putString(
                "last",
                "File Manager com.issisx.filemanager\nOperation: Files / Quokka_Private_Folder\n" +
                    "Exception: java.lang.IllegalStateException\njava.lang.IllegalStateException\n" +
                    "com.issisx.filemanager.FileCatalog.populate:120\njava.io.FileNotFoundException\n" +
                    "java.io.FileInputStream.open0:-2\n"
            )
            .putLong("lastAt", 1_700_000_000_000L)
            .commit()
        ApiKeyStore.keyOverrideForTest = "sk-ant-test-key"
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create()
            .also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        val uploads = StatusDriveTransport()
        try {
            val activity = controller.get()
            var text = ""
            val deadline = System.currentTimeMillis() + 20_000L
            while (System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                text = activity.phoneStatusText()
                if (text.contains("Files found: 2 ") && text.contains("File scan: finished")) break
                Thread.sleep(50)
            }
            println("PHONE STATUS SAMPLE\n$text")
            assertTrue("Counts the real files:\n$text", text.contains("Files found: 2 "))
            assertTrue("Keeps the crash types:\n$text", text.contains("Last crash: java.lang.IllegalStateException caused by java.io.FileNotFoundException at "))
            assertTrue("Says where it crashed, code only:\n$text", text.contains("Crash where: FileCatalog.populate:120\n"))
            assertTrue("Says the screen, never the folder:\n$text", text.contains("Crash build: not saved (older app), screen Files\n"))
            assertTrue("Says a Claude key is saved without showing it:\n$text", text.contains("Claude key saved yes"))
            assertNoNames(text)

            // The same text goes to Drive through the app's own save path.
            activity.phoneStatusTokenForTest = { "token" }
            activity.phoneStatusClientForTest = { token -> DriveOffload(token, journal, transport = uploads, sleepMillis = {}) }
            activity.writePhoneStatus()
            val saveDeadline = System.currentTimeMillis() + 10_000L
            while (uploads.files.isEmpty() && System.currentTimeMillis() < saveDeadline) Thread.sleep(25)
            val saved = uploads.files.values.single()
            assertEquals(PhoneStatus.FILE_NAME, saved.name)
            assertNoNames(saved.content)
            uploads.requestBodies.forEach { body ->
                secretNames.forEach { name -> assertFalse("Drive request must not contain '$name'", body.contains(name, ignoreCase = true)) }
            }
            val settleDeadline = System.currentTimeMillis() + 5_000L
            while (!PhoneStatus.settingsLine(context).startsWith("Last saved") && System.currentTimeMillis() < settleDeadline) Thread.sleep(25)
            assertTrue(PhoneStatus.settingsLine(context), PhoneStatus.settingsLine(context).startsWith("Last saved"))
            assertTrue("Settings shows which account it went to: ${PhoneStatus.settingsLine(context)}",
                PhoneStatus.settingsLine(context).contains("to tester@example.com"))
            assertFalse("The account is never in the file", saved.content.contains("example.com"))
        } finally {
            ApiKeyStore.keyOverrideForTest = null
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun switchedOffSendsNothingToDriveUntilTurnedOn() {
        PhoneStatus.setEnabled(context, false)
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create()
            .also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        val drive = StatusDriveTransport()
        try {
            val activity = controller.get()
            activity.phoneStatusTokenForTest = { "token" }
            activity.phoneStatusClientForTest = { token -> DriveOffload(token, journal, transport = drive, sleepMillis = {}) }
            activity.writePhoneStatus()
            Thread.sleep(300)
            assertEquals("Off means no Drive calls at all", 0, drive.requestCount.get())
            assertEquals("Off", PhoneStatus.settingsLine(context))

            PhoneStatus.setEnabled(context, true)
            activity.writePhoneStatus()
            val deadline = System.currentTimeMillis() + 10_000L
            while (drive.files.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(25)
            assertEquals("Turned on: the file is saved", 1, drive.files.size)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun statusFileIsCreatedOnceThenUpdatedInPlace() {
        val drive = StatusDriveTransport()
        val client = DriveOffload("token", journal, transport = drive, sleepMillis = {})
        val first = PhoneStatus.HEADER + "\nWritten: 2026-12-17 14:00 UTC-06:00\nFiles found: 10\n"
        val second = PhoneStatus.HEADER + "\nWritten: 2026-12-17 14:05 UTC-06:00\nFiles found: 12\n"

        val id1 = client.writeStatusFile(first)
        val id2 = DriveOffload("token", journal, transport = drive, sleepMillis = {}).writeStatusFile(second)

        assertEquals("Same file, updated in place", id1, id2)
        assertEquals(1, drive.files.size)
        val folder = drive.folders.values.single()
        assertEquals(PhoneStatus.FOLDER_NAME, folder.name)
        assertEquals("Folder sits in My Drive", null, folder.parent)
        val file = drive.files.getValue(id1)
        assertEquals(PhoneStatus.FILE_NAME, file.name)
        assertEquals(folder.id, file.parent)
        assertEquals(second, file.content)
        assertEquals("Second save is a content update", 1, drive.mediaUpdates.get())

        // If the user trashes it, the next save makes a fresh one.
        file.trashed = true
        val id3 = client.writeStatusFile(first)
        assertTrue(id3 != id1)
        assertEquals(first, drive.files.getValue(id3).content)
    }

    @Test
    fun textThatCouldHoldAPathIsNeverUploaded() {
        val drive = StatusDriveTransport()
        val client = DriveOffload("token", journal, transport = drive, sleepMillis = {})
        listOf(
            PhoneStatus.HEADER + "\nFiles found: /storage/emulated/0/Download/x.pdf\n",
            PhoneStatus.HEADER + "\nnot a label line\n",
            "Some other header\nFiles found: 2\n"
        ).forEach { bad ->
            try {
                client.writeStatusFile(bad)
                fail("Should refuse: $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertEquals("Nothing was sent", 0, drive.requestCount.get())
    }

    @Test
    fun crashWhereKeepsTopFrameAndFirstAppFramesOnly() {
        val report = "File Manager com.issisx.filemanager\nBuild: 100031\nOperation: Goals / Quokka\n" +
            "Exception: java.lang.ClassCastException\njava.lang.ClassCastException\n" +
            "android.widget.FrameLayout.onMeasure:194\nandroid.view.View.measure:28283\n" +
            "com.issisx.filemanager.GoalPlanUi.render\$lambda\$4:120\ncom.issisx.filemanager.RecoveryActivity.<init>:9\n" +
            "com.issisx.filemanager.UiKit.row:3\ncom.issisx.filemanager.UiKit.row:4\n"
        assertEquals(
            listOf("android.widget.FrameLayout.onMeasure:194", "GoalPlanUi.render\$lambda\$4:120", "RecoveryActivity.init:9", "UiKit.row:3"),
            PhoneStatus.crashFrames(report)
        )
        assertEquals(100031L, PhoneStatus.crashBuild(report))
        assertEquals("Goals", PhoneStatus.crashScreen(report))
        assertEquals(emptyList<String>(), PhoneStatus.crashFrames(null))
    }

    @Test
    fun crashTypesKeepOnlyExceptionClassNames() {
        val report = "File Manager com.issisx.filemanager\nOperation: Search / Quokka\nException: java.lang.OutOfMemoryError\n" +
            "java.lang.OutOfMemoryError\ncom.issisx.filemanager.Index.read:88\n"
        assertEquals(listOf("java.lang.OutOfMemoryError"), PhoneStatus.crashTypes(report))
        assertEquals(emptyList<String>(), PhoneStatus.crashTypes(null))
        // A report cut at 12,000 characters can end mid stack line; that fragment is not a crash type.
        val cut = (report + "com.issisx.filemanager.Index.read:88\n".repeat(400)).take(11_986) + "com.issisx.f.X"
        assertEquals(12_000, cut.length)
        assertEquals(listOf("java.lang.OutOfMemoryError"), PhoneStatus.crashTypes(cut))
        assertEquals(listOf("Index.read:88"), PhoneStatus.crashFrames(cut))
        assertEquals(null, PhoneStatus.crashBuild(report))
        assertEquals("Search", PhoneStatus.crashScreen(report))
        assertEquals(null, PhoneStatus.crashScreen("Operation: Quokka_Private_Folder / sort\n"))
        assertEquals("Pixel 9 Pro Fold", PhoneStatus.safeWord("Pixel 9 Pro Fold"))
        assertEquals("abc", PhoneStatus.safeWord("a/b\\c"))
    }

    /** A small in-memory Drive for the status file calls only. */
    internal class StatusDriveTransport : DriveOffload.DriveTransport {
        data class Folder(val id: String, val name: String, val fmPath: String, val parent: String?, var shared: Boolean = false)
        data class StoredFile(val id: String, var name: String, val parent: String?, val kind: String?, var content: String, var trashed: Boolean = false, var shared: Boolean = false)

        val folders = ConcurrentHashMap<String, Folder>()
        val files = ConcurrentHashMap<String, StoredFile>()
        val requestBodies = CopyOnWriteArrayList<String>()
        val requestCount = AtomicInteger(0)
        val mediaUpdates = AtomicInteger(0)
        private val seq = AtomicInteger(1)

        override fun abortActive() = Unit

        private fun json(code: Int, body: Any) = DriveOffload.Response(code, body.toString(), null, null)

        override fun execute(
            url: String,
            method: String,
            token: String,
            headers: Map<String, String>,
            body: ByteArray?,
            streamLength: Long,
            streamWriter: (((ByteArray, Int, Int) -> Unit) -> Unit)?
        ): DriveOffload.Response {
            requestCount.incrementAndGet()
            val text = body?.toString(Charsets.UTF_8).orEmpty()
            requestBodies += text
            val uri = URI(url)
            val path = uri.path.orEmpty()
            val params = uri.rawQuery.orEmpty().split("&").filter { it.contains('=') }
                .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
            return when {
                method == "GET" && path == "/drive/v3/about" ->
                    json(200, JSONObject().put("user", JSONObject().put("permissionId", "acct-1").put("emailAddress", "tester@example.com")))
                method == "GET" && path == "/drive/v3/files/generateIds" ->
                    json(200, JSONObject().put("ids", JSONArray().put("gen_${seq.getAndIncrement()}")))
                method == "GET" && path == "/drive/v3/files" -> {
                    val q = params.getValue("q")
                    val value = Regex("value='([^']*)'").find(q)!!.groupValues[1]
                    val ids = if (q.contains("application/vnd.google-apps.folder")) {
                        folders.values.filter { it.fmPath == value && it.parent == null }.map { it.id }
                    } else {
                        val parent = Regex("'([^']*)' in parents").find(q)!!.groupValues[1]
                        files.values.filter { !it.trashed && it.parent == parent && it.kind == value }.map { it.id }
                    }
                    val all = params["fields"].orEmpty().contains("name")
                    json(200, JSONObject().put("files", JSONArray().apply {
                        (if (all) ids else ids.take(1)).forEach {
                            put(JSONObject().put("id", it).put("name", files[it]?.name ?: folders[it]?.name)
                                .put("shared", files[it]?.shared ?: folders[it]?.shared ?: false))
                        }
                    }))
                }
                method == "POST" && path.startsWith("/drive/v3/files/") && headers["X-HTTP-Method-Override"] == "PATCH" -> {
                    val f = files[path.substringAfterLast('/')] ?: return json(404, JSONObject().put("error", JSONObject().put("code", 404)))
                    if (JSONObject(text).optBoolean("trashed")) f.trashed = true
                    json(200, JSONObject().put("id", f.id))
                }
                method == "GET" && path.startsWith("/drive/v3/files/") -> {
                    val f = folders[path.substringAfterLast('/')] ?: return json(404, JSONObject().put("error", JSONObject().put("code", 404)))
                    json(200, JSONObject().put("id", f.id).put("shared", f.shared))
                }
                method == "POST" && path == "/drive/v3/files" -> {
                    val meta = JSONObject(text)
                    val f = Folder(meta.getString("id"), meta.getString("name"), meta.getJSONObject("appProperties").getString("fm_path"), meta.optJSONArray("parents")?.optString(0))
                    folders[f.id] = f
                    json(200, JSONObject().put("id", f.id))
                }
                method == "POST" && path == "/upload/drive/v3/files" && params["uploadType"] == "multipart" -> {
                    val boundary = headers.getValue("Content-Type").substringAfter("boundary=")
                    val parts = text.split("--$boundary").map { it.trim('\r', '\n') }.filter { it.isNotEmpty() && it != "--" }
                    val meta = JSONObject(parts[0].substringAfter("\r\n\r\n"))
                    val content = parts[1].substringAfter("\r\n\r\n") + "\n"
                    val f = StoredFile(meta.getString("id"), meta.getString("name"), meta.getJSONArray("parents").getString(0),
                        meta.getJSONObject("appProperties").optString("fm_kind"), content)
                    files[f.id] = f
                    json(200, JSONObject().put("id", f.id))
                }
                method == "POST" && path.startsWith("/upload/drive/v3/files/") && params["uploadType"] == "multipart" -> {
                    // In-place update of name and content (screen pictures).
                    assertEquals("PATCH", headers["X-HTTP-Method-Override"])
                    val f = files[path.substringAfterLast('/')] ?: return json(404, JSONObject().put("error", JSONObject().put("code", 404)))
                    val boundary = headers.getValue("Content-Type").substringAfter("boundary=")
                    val parts = text.split("--$boundary").map { it.trim('\r', '\n') }.filter { it.isNotEmpty() && it != "--" }
                    f.name = JSONObject(parts[0].substringAfter("\r\n\r\n")).getString("name")
                    f.content = parts[1].substringAfter("\r\n\r\n") + "\n"
                    mediaUpdates.incrementAndGet()
                    json(200, JSONObject().put("id", f.id))
                }
                method == "POST" && path.startsWith("/upload/drive/v3/files/") && params["uploadType"] == "media" -> {
                    assertEquals("PATCH", headers["X-HTTP-Method-Override"])
                    val f = files[path.substringAfterLast('/')] ?: return json(404, JSONObject().put("error", JSONObject().put("code", 404)))
                    f.content = text
                    mediaUpdates.incrementAndGet()
                    json(200, JSONObject().put("id", f.id))
                }
                else -> {
                    assertNotNull("Unexpected Drive call $method $url", null)
                    json(500, "{}")
                }
            }
        }
    }
}
