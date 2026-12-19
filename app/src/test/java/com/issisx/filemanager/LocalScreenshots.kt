package com.issisx.filemanager

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Environment
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.ShadowStatFs
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Free local screenshots without an emulator: renders the real app screens with Robolectric
 * native graphics at the agent_ui.py viewport sizes (cover 1080x2400, inner 2100x2340, 480dpi)
 * on the same synthetic fixture. Run via tools/local_screens.sh; skipped unless SHOT_DIR is set.
 * Output: $SHOT_DIR/<profile>-<screen>.png. SHOT_SCREENS (comma list) limits which are saved.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [RecoveryActivityUiTest.TestEnvironmentShadow::class])
class LocalScreenshots {
    private lateinit var storage: File
    private val outDir: String? = System.getenv("SHOT_DIR")
    private val only = System.getenv("SHOT_SCREENS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()?.takeIf { it.isNotEmpty() }

    @Before
    fun setUp() {
        Assume.assumeTrue("Set SHOT_DIR (tools/local_screens.sh) to render screenshots", outDir != null)
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
        storage = Environment.getExternalStorageDirectory().canonicalFile.apply { mkdirs() }
        val target = File(storage, "Download/AgentUiFixture")
        File(target, "Reports").mkdirs()
        File(target, "Archives").mkdirs()
        val bytes256 = ByteArray(256) { it.toByte() }
        fun rep(prefix: ByteArray, times: Int) = prefix + ByteArray(256 * times) { bytes256[it % 256] }
        mapOf(
            "report.txt" to "Synthetic UI fixture: project report\n".toByteArray(),
            "notes.txt" to "Separate synthetic notes\n".toByteArray(),
            "sample.bin" to rep(ByteArray(0), 128),
            "Q4_2026_Tax_Invoice_Summary.pdf" to "%PDF-1.4 synthetic fixture\n".repeat(64).toByteArray(),
            "Fold_Demo_Clip_2026.mp4" to rep(ByteArray(0), 256),
            "Project_Backup_Archive.zip" to rep(byteArrayOf(0x50, 0x4b, 3, 4), 96),
            "Whiteboard_Scan.jpg" to rep(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte()), 48),
        ).forEach { (name, data) -> File(target, name).writeBytes(data) }
        // A busy folder (made-up names) so list density shows at phone scale: 60 folders, 60 files.
        val busy = File(storage, "Download/BusyFolder").apply { mkdirs() }
        val words = listOf("Camera", "Backups", "Projects", "Exports", "Scans", "Recordings", "Builds", "Archive", "Notes", "Screens")
        (1..60).forEach { n ->
            val sub = File(busy, "${words[n % words.size]}_${2000 + n}").apply { mkdirs() }
            (0..(n % 4)).forEach { k -> File(sub, "part_$k.bin").writeBytes(ByteArray(1024 * ((n * 37 + k * 11) % 900 + 50))) }
            File(busy, "${words[(n + 3) % words.size]}_export_${n}_final_version.${listOf("mp4", "jpg", "pdf", "zip", "apk")[n % 5]}")
                .writeBytes(ByteArray(1024 * ((n * 53) % 700 + 20)))
        }
        // Made-up project notes, enough for three Claude batches in the Goal planner picker.
        File(storage, "Documents/ZephyrDemo").mkdirs()
        (1..130).forEach { n -> File(storage, "Documents/ZephyrDemo/zephyr_part_$n.txt").writeText("Zephyr project notes part $n") }
        // Made-up project folders for a folder goal: named ones, a nested copy, one found by contents, one loose file.
        listOf("Orion Atlas", "Orion Atlas/build/orion-atlas-old", "orion-atlas-v2", "OrionAtlas_backup_2024", "Projects/Orion Atlas web")
            .forEachIndexed { n, d ->
                val dir = File(storage, "Download/$d").apply { mkdirs() }
                (0..(3 + n * 5)).forEach { k -> File(dir, "part_$k.bin").writeBytes(ByteArray(1024 * (40 + k * 97 + n * 300))) }
            }
        File(storage, "Download/oa-site").mkdirs()
        (1..6).forEach { n -> File(storage, "Download/oa-site/page_$n.txt").writeText(if (n <= 4) "Orion Atlas page $n" else "footer $n") }
        File(storage, "Download/Orion-Atlas-notes.md").writeText("Orion Atlas notes")
        // Same totals the emulator showed: 6.23 GB device, 5.31 GB free.
        val block = 4096L
        val total = (6.23e9 / block).toInt()
        val free = (5.31e9 / block).toInt()
        ShadowStatFs.registerStats(storage.absolutePath, total, free, free)
        Index.downloadModelOverrideForTest = false
    }

    @After
    fun tearDown() {
        DriveTransferService.resetForTest()
        FileCatalog.resetForTest()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        listOf("drive_offload.db", "file_catalog.db", "intelligence.db", "goal_intelligence.db").forEach { ctx.deleteDatabase(it) }
        ctx.getSharedPreferences("anthropic_key", Context.MODE_PRIVATE).edit().clear().apply()
        Index.downloadModelOverrideForTest = true
        ApiKeyStore.keyOverrideForTest = null
        if (::storage.isInitialized) storage.listFiles()?.forEach { it.deleteRecursively() }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun cover() = suite("cover", 1080, 2400)

    @Test
    @Config(qualifiers = "w700dp-h780dp-xxhdpi")
    fun inner() = suite("inner", 2100, 2340)

    /** Cory's Fold at his display and text size (density ~3.1, text ~110%): cover ~310dp wide, inner ~594dp. */
    @Test
    @Config(qualifiers = "w310dp-h760dp-500dpi")
    fun phoneCover() { org.robolectric.RuntimeEnvironment.setFontScale(1.1f); suite("phone-cover", 968, 2133) }

    @Test
    @Config(qualifiers = "w594dp-h691dp-500dpi")
    fun phoneInner() { org.robolectric.RuntimeEnvironment.setFontScale(1.1f); suite("phone-inner", 1856, 1917) }

    private inner class Session(val activity: RecoveryActivity, val w: Int, val h: Int, val profile: String) {
        val decor: View = activity.window.decorView
        fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

        fun idle() = Shadows.shadowOf(activity.mainLooper).idle()
        fun layout() {
            decor.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            decor.layout(0, 0, w, h)
        }

        fun dialog(): Dialog? = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }

        fun views(root: View): List<View> {
            val list = ArrayList<View>()
            fun walk(v: View) {
                if (v.visibility != View.VISIBLE) return
                list.add(v)
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            walk(root)
            return list
        }

        fun texts(root: View = dialog()?.window?.decorView ?: decor) =
            views(root).filterIsInstance<TextView>().map { it.text.toString() }

        fun waitFor(what: String, seconds: Int = 20, pred: () -> Boolean) {
            val deadline = System.currentTimeMillis() + seconds * 1000L
            while (System.currentTimeMillis() < deadline) {
                // Advance the paused main-looper clock with real time so delayed follow-up work runs.
                Shadows.shadowOf(activity.mainLooper).idleFor(java.time.Duration.ofMillis(50)); layout()
                dialog()?.window?.decorView?.let { measureDialog(it) }
                if (pred()) return
                Thread.sleep(50)
            }
            throw AssertionError("[$profile] timed out waiting for $what; visible=${texts()}")
        }

        fun waitText(label: String, seconds: Int = 20) = waitFor("'$label'", seconds) { texts().contains(label) }

        fun tap(label: String) {
            val root = dialog()?.window?.decorView ?: decor
            waitFor("tap target '$label'") {
                views(root).any { (it is TextView && it.text.toString() == label) || it.contentDescription?.toString() == label }
            }
            val hit = views(root).filter { (it is TextView && it.text.toString() == label) || it.contentDescription?.toString() == label }
                .sortedBy { if (it.isClickable) 0 else 1 }.first()
            var v: View? = hit
            while (v != null && !v.isClickable) v = v.parent as? View
            requireNotNull(v) { "No clickable view for $label" }.performClick()
            idle()
        }

        fun item(label: String) {
            val d = dialog() as AlertDialog
            val adapter = d.listView.adapter
            val i = (0 until adapter.count).first { adapter.getItem(it).toString() == label }
            Shadows.shadowOf(d).clickOnItem(i)
            idle()
        }

        fun measureDialog(dv: View): Pair<Int, Int> {
            val attrs = dialog()!!.window!!.attributes
            val dw = if (attrs.width > 0) attrs.width else (w * 0.95).toInt()
            dv.measure(View.MeasureSpec.makeMeasureSpec(dw, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h - dp(48), View.MeasureSpec.AT_MOST))
            dv.layout(0, 0, dv.measuredWidth, dv.measuredHeight)
            return dv.measuredWidth to dv.measuredHeight
        }

        fun shot(name: String) {
            if (only != null && name !in only && name.substringBefore('-') !in only) return
            idle(); layout()
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.drawColor(Color.BLACK)
            // Robolectric does not run drawable state animations (checkboxes); snap them like a settled frame.
            decor.jumpDrawablesToCurrentState()
            decor.draw(c)
            dialog()?.let { d ->
                val dv = d.window!!.decorView
                dv.jumpDrawablesToCurrentState()
                val (dw, dh) = measureDialog(dv)
                c.drawColor(Color.argb(153, 0, 0, 0))
                c.save()
                c.translate(((w - dw) / 2).toFloat(), ((h - dh) / 2).toFloat())
                dv.draw(c)
                c.restore()
            }
            val out = File(outDir!!).apply { mkdirs() }
            FileOutputStream(File(out, "$profile-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            println("SHOT $profile-$name")
        }

        fun scrollMain(fraction: Float) {
            val sv = views(decor).filterIsInstance<ScrollView>().maxByOrNull { it.height } ?: return
            sv.scrollTo(0, (sv.getChildAt(0).height * fraction).toInt())
            idle()
        }
    }

    /** A realistic upload history on the Transfers page: backed up, freed, paused part-way and failed. */
    private fun seedUploads(s: Session) {
        val f = RecoveryActivity::class.java.getDeclaredField("offloadJournal").apply { isAccessible = true }
        val journal = f.get(s.activity) as OffloadJournal
        val email = "someone@example.com"
        val gb = 1L shl 30
        fun e(path: String, bytes: Long, verified: Boolean = true, removed: Boolean = false, dest: String = "Videos (device)",
              mirror: Boolean = true, status: OffloadJournal.Status? = null, sent: Long? = null, error: String = "", unknown: Boolean = false) =
            OffloadJournal.Entry(
                account = "acct-1", path = path, bytes = bytes, modified = 1_700_000_000_000L + bytes % 1000, sha = if (verified || removed) "a".repeat(64) else "",
                remote = if (verified || removed) "1AbCdEfGhIjKlMnOpQrStUvWxYz012345" else "", session = if (verified || removed) "" else "https://upload.example/s",
                verified = verified, removed = removed,
                status = status ?: when { removed -> OffloadJournal.Status.REMOVED; verified -> OffloadJournal.Status.VERIFIED; else -> OffloadJournal.Status.PAUSED },
                bytesUploaded = sent ?: if (verified || removed) bytes else 0L, lastError = error, updatedAt = 1_700_000_000_000L,
                accountEmail = email, destFolderId = if (unknown) OffloadJournal.UNKNOWN_DEST_ID else "folder-1", destFolderName = dest, mirrorFolders = mirror
            )
        listOf(
            e("Download/Projects/Archive/Footage_bundle_2023.zip", (1.64 * gb).toLong()),
            e("DCIM/Screen recordings/Screen_Recording_20230612_113500.mp4", (1.34 * gb).toLong()),
            e("DCIM/Camera/20240521_201329.mp4", (1.31 * gb).toLong(), removed = true, unknown = true),
            e("DCIM/Camera/20240611_093012.mp4", (1.12 * gb).toLong(), verified = false, sent = (0.46 * gb).toLong()),
            e("Download/Old installers/setup_tools_v3.exe", 412L shl 20, verified = false, status = OffloadJournal.Status.FAILED,
                error = "HTTP 403 storageQuotaExceeded"),
            e("Documents/Taxes/2024 return final.pdf", 3L shl 20, dest = "Taxes 2024", mirror = false),
            e("Pictures/Edits/Panorama_lake_full_resolution.jpg", 88L shl 20, dest = "Photos", mirror = false),
            e("Movies/Family/Birthday party long cut.mp4", (2.4 * gb).toLong(), removed = true),
            e("Download/Podcasts/Episode_142_full.mp3", 96L shl 20, dest = "Podcasts"),
            e("DCIM/Camera/20231225_181500.mp4", (0.92 * gb).toLong(), removed = true),
            e("Documents/Work/Quarterly deck v7.pptx", 41L shl 20, dest = "Work", mirror = false),
            e("Music/Recordings/Rehearsal take 3.wav", 610L shl 20, dest = "Music")
        ).forEach { journal.save(it) }
    }

    /** The upload window's Drive folder list and folder-name search, on a fake Drive with sample folders. */
    private fun renderDriveFolderWindow(s: Session, profile: String) {
        if (only != null && "drive" !in only) return
        val transport = DriveOffloadTest.LocalDriveTransport()
        val paperwork = transport.seedFolder("Paperwork")
        transport.seedFolder("Taxes 2025", paperwork)
        transport.seedFolder("Receipts", paperwork)
        transport.seedFolder("Camera backups")
        transport.seedFolder("Projects")
        transport.seedFolder("Taxes archive")
        transport.seedFolder("Taxes team folder", shared = true)
        transport.seedSharedWithMeFolder("Taxes from accountant")
        val journal = OffloadJournal(s.activity, "shots-drive-$profile.db")
        val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val client = DriveOffload(transport.validToken, journal, transport = transport, storageAllowed = { true }, sleepMillis = {})
            // A long address shows the account line wrapping on the cover screen instead of being cut.
            val account = client.account().copy(email = "firstname.middlename.lastname@workplace-example-domain.com")
            val sample = File(storage, "Download/AgentUiFixture/report.txt")
            val item = Recovery.Item(sample, "Download/AgentUiFixture/report.txt", sample.length(), sample.lastModified())
            val dlg = DriveFlowUi.showDestinationBrowserDialog(
                activity = s.activity, account = account, items = listOf(item), extraNotes = emptyList(),
                client = client, journal = journal, ioExecutor = exec, initialMirror = false, initialPromptDelete = true
            ) { _, _, _, _ -> }
            s.waitText("Paperwork")
            s.shot("drive-folders")
            val input = s.views(dlg.window!!.decorView).filterIsInstance<android.widget.EditText>().first { it.hint == DriveFlowUi.FIND_HINT }
            input.setText("taxes")
            s.tap("Find")
            s.waitText("in Paperwork")
            s.shot("drive-search")
            s.tap("Taxes team folder")
            s.waitFor("shared warning") { s.texts().any { it.startsWith(DriveFlowUi.SHARED_DEST_NOTE) } }
            s.shot("drive-shared")
            input.setText("taxes")
            s.tap("Find")
            s.waitText("in Paperwork")
            s.tap("Taxes 2025")
            s.waitFor("destination chosen") { s.texts().any { it.startsWith("Destination: Taxes 2025") } }
            s.shot("drive-chosen")
            dlg.dismiss()
            s.idle()
        } finally {
            exec.shutdownNow()
            journal.close()
            s.activity.deleteDatabase("shots-drive-$profile.db")
        }
    }

    private fun suite(profile: String, w: Int, h: Int) {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create()
            .also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val s = Session(controller.get(), w, h, profile)
            s.waitText("Internal storage")
            // Let the startup folder scan and first index pass settle, like a real launch.
            Thread.sleep(1500)
            s.waitFor("startup scan", 30) { s.texts().none { it.startsWith("Scanning") } }
            s.shot("storage")
            // The Claude light's sheet before any key or use.
            s.tap(ClaudeUi.OFF_DESCRIPTION)
            s.waitText("Claude costs")
            s.shot("claude-costs-nokey")
            s.tap("Close")
            s.scrollMain(1f)
            s.shot("storage-lower")
            s.scrollMain(0f)

            s.tap("Files")
            s.tap("Download")
            s.tap("BusyFolder")
            s.waitFor("busy folder sizes", 30) { s.texts().any { it.startsWith("60 folders") || it == "120 items" } }
            Thread.sleep(800)
            s.shot("files-busy")
            s.tap("Select folder Archive_2007")
            s.shot("files-busy-selected")
            // Same state as Cory's Dec 17 phone screenshot: a finished-result line under the header.
            RecoveryActivity::class.java.getDeclaredMethod("setStatus", String::class.java, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(s.activity, "Deleted 12 of 12 folders (40 nested files) · 2.10 GB", false)
            s.shot("files-busy-selected-result")
            s.tap("Clear selection")
            s.tap("Back")
            s.tap("AgentUiFixture")
            s.waitText("Archives")
            s.shot("files")
            if (s.texts().any { it.contains("Paused") || it.contains("Finding") || it.contains("searchable") }) {
                s.tap("Activity")
                s.waitText("Finding your files")
                s.shot("files-activity")
                s.tap("Close")
            }
            s.tap("Select folder Archives")
            s.tap("Select folder Reports")
            s.shot("files-selected")
            s.tap("List")
            s.waitText("Grid")
            s.shot("files-grid-selected")
            s.tap("Selected item actions")
            s.item("Delete from device…")
            s.waitFor("delete review", 30) { s.texts().any { it.startsWith("Delete folders") } }
            s.shot("files-delete-review")
            s.tap("Cancel")
            s.tap("Clear selection")
            s.shot("files-grid")
            s.tap("Grid")

            renderDriveFolderWindow(s, profile)

            s.tap("Storage")
            s.tap("Largest files")
            s.waitText("More ▾")
            s.shot("largest")

            s.tap("Storage")
            s.tap("Goal planner")
            s.waitText("Build local plan (\$0)")
            // Sonnet, as on the phone: its chip quotes one batch, the same number the batch picker shows for one.
            s.tap(s.texts().first { it.startsWith("Sonnet ~") })
            s.shot("goals")
            s.tap("Organize docs")
            s.tap("Build local plan (\$0)")
            runCatching {
                s.waitFor("goal result", 60) { s.texts().contains("‹ All plans") && s.texts().any { it.contains("Q4_2026_Tax_Invoice_Summary.pdf") } }
                s.shot("goals-result")
                s.tap("Edit goal")
                s.waitText("Rebuild plan (\$0)")
                s.shot("goals-edit")
                s.tap("Cancel")
                s.tap("‹ All plans")
            }.onFailure { println("GOAL RESULT SKIPPED: ${it.message}"); s.shot("goals-result-failed") }

            // A folder goal: whole project folders, not the files inside them.
            runCatching {
                s.views(s.decor).filterIsInstance<EditText>().first { it.contentDescription == "File management goal" }
                    .setText("Find all of my old Orion Atlas project folders, don't show all individual files, just the folders")
                s.tap("Build local plan (\$0)")
                s.waitFor("folder plan", 60) { s.texts().any { it.startsWith("Folders (") } }
                s.shot("goals-folders")
                s.tap("Pick folder Orion Atlas")
                s.tap("Pick folder orion-atlas-v2")
                s.waitFor("picked") { s.texts().any { it.startsWith("2 folders picked") } }
                s.scrollMain(0.35f)
                s.shot("goals-folders-picked")
                s.tap("Delete…")
                s.waitFor("folder delete review", 30) { s.texts().any { it.startsWith("Delete folders") } }
                s.shot("goals-folders-delete-review")
                s.tap("Cancel")
                s.scrollMain(0f)
                s.tap("‹ All plans")
            }.onFailure { println("FOLDER GOAL SKIPPED: ${it.message}"); s.shot("goals-folders-failed") }

            // A delete plan with a Claude key: unchecked deletes, the batch picker, and the Claude row in Activity.
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                ApiKeyStore.keyOverrideForTest = "sk-ant-render"
                s.activity.haikuTransportForTest = object : Haiku.Transport {
                    override fun post(url: String, apiKey: String, payload: String): Pair<Int, String> {
                        entered.countDown()
                        var interrupted = false
                        while (true) {
                            try { release.await(30, TimeUnit.SECONDS); break } catch (_: InterruptedException) { interrupted = true }
                        }
                        if (interrupted) Thread.currentThread().interrupt()
                        val inner = org.json.JSONObject().put("summary", "ok").put("proposals", org.json.JSONArray()).toString()
                        return 200 to org.json.JSONObject().put("stop_reason", "end_turn")
                            .put("content", org.json.JSONArray().put(org.json.JSONObject().put("type", "text").put("text", inner)))
                            .put("usage", org.json.JSONObject().put("input_tokens", 500).put("output_tokens", 20)).toString()
                    }
                }
                s.views(s.decor).filterIsInstance<EditText>().first { it.contentDescription == "File management goal" }
                    .setText("Find old Zephyr project files and delete them")
                s.tap("Build local plan (\$0)")
                s.waitFor("delete plan", 60) { s.texts().contains("Refine with Claude (Batch 1)") }
                s.shot("goals-delete-plan")
                // An upload and a text search running over the planner, as seen on the phone.
                run {
                    val f = RecoveryActivity::class.java.getDeclaredField("liveDriveBanner").apply { isAccessible = true }
                    (f.get(s.activity) as DriveFlowUi.LiveBannerHolder).bind(
                        DriveTransferService.ProgressState(
                            running = true, accountEmail = "someone@example.com", destinationLabel = "Videos (device)",
                            currentIndex = 1, totalItems = 1, currentFileName = "clip.mp4", stage = "Uploading clip.mp4",
                            itemSent = 424L shl 20, itemTotal = 1340L shl 20, batchSent = 424L shl 20, batchTotal = 1340L shl 20,
                            bytesPerSecond = 3_310_000L, etaSeconds = 277L
                        ),
                        visibleOnCurrentPage = true
                    )
                    s.shot("goals-delete-plan-upload")
                    (f.get(s.activity) as DriveFlowUi.LiveBannerHolder).bind(DriveTransferService.ProgressState(), visibleOnCurrentPage = true)
                }
                s.tap("Refine with Claude (Batch 1)")
                s.waitFor("batch picker") { s.dialog()?.let { d -> s.views(d.window!!.decorView).any { it is RadioButton } } == true }
                s.shot("goals-batch-picker")
                s.tap("All 3")
                s.shot("goals-batch-picker-all")
                s.tap("Run Claude")
                s.waitFor("Claude request") { entered.count == 0L }
                s.waitFor("Claude status") { s.texts().any { it.startsWith("Claude batch 1") } }
                s.shot("goals-claude-running")
                s.tap(ClaudeUi.ON_DESCRIPTION)
                s.waitText("Claude is on")
                s.shot("claude-costs-live")
                s.tap("Close")
                s.tap("Activity")
                s.waitText("Claude (paid)")
                s.shot("activity-claude")
                s.tap("Close")
                // Let all three approved batches finish (Stop is covered by the UI tests; here it would pause indexing).
                release.countDown()
                s.waitFor("Claude done", 30) { s.texts().any { it.startsWith("Consolidated") } }
                s.shot("goals-claude-done")
                s.tap(ClaudeUi.OFF_DESCRIPTION)
                s.waitText("Claude costs")
                s.shot("claude-costs")
                s.tap("Close")
                s.tap("‹ All plans")
            } catch (e: Throwable) {
                println("CLAUDE FLOW SKIPPED: ${e.message}"); s.shot("goals-claude-failed")
            } finally {
                release.countDown()
                ApiKeyStore.keyOverrideForTest = null
                s.activity.haikuTransportForTest = null
            }

            s.tap("Storage")
            s.tap("Claude groups")
            s.waitText("Organize with Claude")
            s.shot("groups")
            s.tap("Organize with Claude")
            s.waitText("Claude is optional")
            s.shot("groups-claude-optional")
            s.tap("Not now")

            // With a key: model choice on the page, approval, the live card while Claude answers, and the result.
            run {
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                try {
                    ApiKeyStore.keyOverrideForTest = "sk-ant-render"
                    s.activity.haikuTransportForTest = object : Haiku.Transport {
                        override fun post(url: String, apiKey: String, payload: String): Pair<Int, String> {
                            entered.countDown()
                            var interrupted = false
                            while (true) {
                                try { release.await(30, TimeUnit.SECONDS); break } catch (_: InterruptedException) { interrupted = true }
                            }
                            if (interrupted) Thread.currentThread().interrupt()
                            val request = org.json.JSONObject(
                                org.json.JSONObject(payload).getJSONArray("messages").getJSONObject(0).getString("content")
                            )
                            val n = request.getJSONArray("files").length()
                            val half = (n + 1) / 2
                            val groups = org.json.JSONArray()
                                .put(org.json.JSONObject().put("title", "Large media to offload").put("reason", "Videos and archives, mostly older than a year.")
                                    .put("refs", org.json.JSONArray((1..half).toList())))
                            if (n > half) groups.put(org.json.JSONObject().put("title", "Documents and notes").put("reason", "Text files that mention the same projects.")
                                .put("refs", org.json.JSONArray((half + 1..n).toList())))
                            val inner = org.json.JSONObject().put("groups", groups).toString()
                            return 200 to org.json.JSONObject().put("stop_reason", "end_turn")
                                .put("content", org.json.JSONArray().put(org.json.JSONObject().put("type", "text").put("text", inner)))
                                .put("usage", org.json.JSONObject().put("input_tokens", 9000).put("output_tokens", 900)).toString()
                        }
                    }
                    s.tap("Storage")
                    s.tap("Claude groups")
                    s.tap("Use Haiku")
                    s.waitText("Organize with Haiku")
                    s.shot("groups-keyed")
                    if (s.views(s.decor).none { it is EditText }) s.tap("Search files")
                    s.views(s.decor).filterIsInstance<EditText>().first().setText("qqzzxx nomatch")
                    s.tap("Organize with Haiku")
                    s.waitText("Nothing sent to Claude")
                    s.views(s.decor).filterIsInstance<EditText>().first().setText("")
                    s.shot("groups-failed")
                    s.tap("Organize with Haiku")
                    s.waitText("Run Claude", 60)
                    s.shot("groups-approve")
                    s.tap("Run Claude")
                    s.waitFor("live card", 30) { s.texts().any { it.startsWith("Waiting for Claude") } }
                    s.shot("groups-live")
                    release.countDown()
                    s.waitText("Large media to offload", 30)
                    s.shot("groups-result")
                    // A refused request and one that got no reply, as the list shows them.
                    ClaudeMeter.track(ClaudeMeter.Feature.GROUPS, Haiku.ClaudeModel.SONNET, "40 files") { 401 to "{}" }
                    runCatching {
                        ClaudeMeter.track(ClaudeMeter.Feature.GOAL_PLAN, Haiku.ClaudeModel.HAIKU, "batch 4 · 40 files") {
                            throw java.net.SocketTimeoutException("read")
                        }
                    }
                    s.tap(ClaudeUi.OFF_DESCRIPTION)
                    s.waitText("Claude costs")
                    s.shot("claude-costs-mixed")
                    s.tap("Close")
                } catch (e: Throwable) {
                    println("GROUPS FLOW SKIPPED: ${e.message}"); s.shot("groups-flow-failed")
                } finally {
                    release.countDown()
                    ApiKeyStore.keyOverrideForTest = null
                    s.activity.haikuTransportForTest = null
                }
            }

            s.tap("Storage")
            s.tap("Search inside files")
            s.waitFor("index page") { s.texts().contains("Check for new files") || s.texts().contains("Pause indexing") }
            if (s.texts().contains("Pause indexing")) {
                s.shot("index-running")
                runCatching { s.waitText("Check for new files", 90) }.onFailure {
                    println("INDEX STILL RUNNING")
                    Thread.getAllStackTraces().filter { (t, _) -> t.isAlive && !t.isDaemon || t.name.contains("pool") || t.name.contains("index", true) }
                        .forEach { (t, st) -> println("THREAD ${t.name} ${t.state}\n  " + st.take(14).joinToString("\n  ")) }
                }
            }
            s.shot("index")

            seedUploads(s)
            s.tap("Transfers")
            s.waitText("Uploads (12)")
            s.shot("transfers")
            s.scrollMain(0.45f)
            s.shot("transfers-lower")
            s.views(s.decor).firstOrNull { it.contentDescription?.toString() == "Show details for Episode_142_full.mp3" }?.performClick()
            s.shot("transfers-open")
            s.scrollMain(0f)

            s.tap("Settings")
            s.waitText("Open search index")
            s.shot("settings")
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
