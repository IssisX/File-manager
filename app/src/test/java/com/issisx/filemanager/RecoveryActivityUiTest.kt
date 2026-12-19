package com.issisx.filemanager

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.content.res.Configuration
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.GridView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.fail
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowEnvironment
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rendered-screen inspection & regression tests for RecoveryActivity and DriveFlowUi
 * across narrow phone (360dp) and unfolded foldable (700dp) display widths.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [RecoveryActivityUiTest.TestEnvironmentShadow::class])
class RecoveryActivityUiTest {

    @Implements(android.os.Environment::class)
    class TestEnvironmentShadow : ShadowEnvironment() {
        companion object {
            @JvmStatic
            @Implementation
            fun isExternalStorageManager(): Boolean = true
        }
    }

    private lateinit var tempStorageRoot: File

    @Before
    fun setUp() {
        ShadowEnvironment.setExternalStorageState(android.os.Environment.MEDIA_MOUNTED)
        tempStorageRoot = android.os.Environment.getExternalStorageDirectory().canonicalFile
        tempStorageRoot.mkdirs()
        File(tempStorageRoot, "Documents/alpha_small.txt").apply {
            parentFile?.mkdirs()
            writeBytes("small".toByteArray())
        }
        File(tempStorageRoot, "Documents/zebra_large.bin").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(4096) { it.toByte() })
        }
        File(tempStorageRoot, "DCIM/Camera/shot.jpg").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(1024) { 7 })
        }
        Index.downloadModelOverrideForTest = false
    }

    @After
    fun tearDown() {
        ClaudeMeter.resetForTest()
        DriveTransferService.resetForTest()
        FileCatalog.resetForTest()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.deleteDatabase("drive_offload.db")
        ctx.deleteDatabase("file_catalog.db")
        ctx.deleteDatabase("intelligence.db")
        ctx.deleteDatabase("goal_intelligence.db")
        ctx.getSharedPreferences("anthropic_key", Context.MODE_PRIVATE).edit().clear().apply()
        Index.downloadModelOverrideForTest = true
        if (::tempStorageRoot.isInitialized) {
            tempStorageRoot.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    private fun collectViews(root: View): List<View> {
        val out = ArrayList<View>()
        fun walk(v: View) {
            out.add(v)
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        return out
    }

    private fun visibleTexts(root: View): List<String> {
        val out = ArrayList<String>()
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            if (v is TextView && v.text.isNotBlank()) out.add(v.text.toString())
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        return out
    }

    private fun measureAndLayout(view: View, widthPx: Int, heightPx: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, widthPx, heightPx)
    }

    /** Click the nearest clickable ancestor of the first TextView showing [label] (e.g. a Storage row). */
    private fun clickRow(decor: View, label: String) {
        var row: View? = collectViews(decor).filterIsInstance<TextView>().first { it.text == label }
        while (row != null && !row.isClickable) row = row.parent as? View
        requireNotNull(row) { "No clickable row for $label" }.performClick()
    }

    private fun waitForText(activity: RecoveryActivity, decor: View, widthPx: Int, heightPx: Int, predicate: (List<String>) -> Boolean): List<String> {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, widthPx, heightPx)
            val texts = visibleTexts(decor)
            if (predicate(texts)) return texts
            Thread.sleep(25)
        }
        Shadows.shadowOf(activity.mainLooper).idle()
        measureAndLayout(decor, widthPx, heightPx)
        return visibleTexts(decor)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun narrowScreenRendersCleanHierarchySelectorsAndTouchTargets() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            val texts = waitForText(activity, decor, 720, 1600) { it.contains("Internal storage") }

            assertTrue("Storage hero label required by check_sort_ui.py", texts.contains("Internal storage"))
            assertTrue("Files nav tab required", texts.contains("Files"))
            assertTrue("Storage nav tab required", texts.contains("Storage"))
            assertTrue("Transfers nav tab required", texts.contains("Transfers"))
            // Narrow screens keep the search field behind the header's magnifier.
            assertTrue("Search entry required", texts.contains("Find") || collectViews(decor).any { it.visibility == View.VISIBLE && it.contentDescription == "Search files" })

            // Verify zero dev jargon leaks onto the visible Storage surface.
            val forbidden = listOf("logical bytes", "logical size", "cataloged", "provisional", "SAF", "Android Drive Picker", "DEVELOPER_ERROR")
            for (term in forbidden) {
                assertFalse("Jargon '$term' should not appear on visible surface: $texts", texts.any { it.contains(term, ignoreCase = true) })
            }

            // Verify all visible primary buttons have generous height (no cramped/clipped buttons).
            val visibleButtons = collectViews(decor).filterIsInstance<Button>().filter { it.visibility == View.VISIBLE && it.width > 0 }
            assertTrue("Expected visible buttons", visibleButtons.isNotEmpty())
            for (b in visibleButtons) {
                assertTrue(
                    "Button '${b.text}' height ${b.height}px < 80px (40dp)",
                    b.height >= 80
                )
            }

            // Navigate to Transfers tab and verify clean empty state + no competing transfer copy.
            val transfersBtn = visibleButtons.first { it.text == "Transfers" }
            transfersBtn.performClick()
            val transferTexts = waitForText(activity, decor, 720, 1600) {
                it.any { t -> t.contains("No Google Drive uploads yet") }
            }
            assertTrue("Transfers header visible", transferTexts.contains("Transfers"))
            assertTrue("Empty state headline visible", transferTexts.any { it.contains("No Google Drive uploads yet") })
            assertFalse("No competing SAF picker mention", transferTexts.any { it.contains("Document Picker", ignoreCase = true) })
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun filesBrowseSortGridToggleAndSelectionMatchUiContract() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Files") }

            // Switch to Files tab -> see Documents & DCIM folders + sort/grid controls.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Files" }.performClick()
            val filesTexts = waitForText(activity, decor, 720, 1600) { it.contains("Documents") && it.contains("Name ↑") }
            assertTrue("Sort chip names the field and direction: $filesTexts", filesTexts.contains("Name ↑"))
            assertTrue("View chip names the current view: $filesTexts", filesTexts.contains("List"))
            assertFalse("View chip must name the current view, not the other one: $filesTexts", filesTexts.contains("Grid"))

            // Tap into Documents folder to inspect file rows & selection bar.
            val docsLabel = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Documents" }
            var clickable: View? = docsLabel
            while (clickable != null && !clickable.isClickable) clickable = clickable.parent as? View
            assertNotNull("Documents folder row must be clickable", clickable)
            clickable!!.performClick()

            val docsTexts = waitForText(activity, decor, 720, 1600) {
                it.contains("alpha_small.txt") && it.contains("zebra_large.bin")
            }
            assertTrue("Files inside Documents rendered: $docsTexts", docsTexts.contains("alpha_small.txt"))

            // Open the sort chip -> Size -> chip reads "Size ↓" and the larger file comes first.
            collectViews(decor).filterIsInstance<TextView>().first { it.text == "Name ↑" }.performClick()
            val sortOptionsTexts = waitForText(activity, decor, 720, 1600) { it.contains("Name") && it.contains("Size") && it.contains("Date") && it.contains("Type") }
            assertTrue("Sort fields Name, Size, Date and Type are visible: $sortOptionsTexts", sortOptionsTexts.contains("Size"))
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Size" }.performClick()
            val sortedTexts = waitForText(activity, decor, 720, 1600) { it.contains("Size ↓") }
            assertTrue("Sort chip shows Size descending: $sortedTexts", sortedTexts.contains("Size ↓"))
            val idxLarge = sortedTexts.indexOf("zebra_large.bin")
            val idxSmall = sortedTexts.indexOf("alpha_small.txt")
            assertTrue("Largest file should appear before smaller file ($idxLarge < $idxSmall): $sortedTexts", idxLarge in 0 until idxSmall)
            assertTrue("Rows show the size being sorted by: $sortedTexts", sortedTexts.any { it.contains("B") || it.contains("KB") || it.contains("MB") })

            // Tapping the active field flips direction.
            collectViews(decor).filterIsInstance<TextView>().first { it.text == "Size ↓" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Size") && it.contains("Name") }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Size" }.performClick()
            val flippedTexts = waitForText(activity, decor, 720, 1600) { it.contains("Size ↑") }
            assertTrue(
                "Smaller file should appear before the larger file after flipping size: $flippedTexts",
                flippedTexts.indexOf("alpha_small.txt") in 0 until flippedTexts.indexOf("zebra_large.bin")
            )

            // Select a file via its checkbox contentDescription -> verify "1 selected" bar appears with Upload CTA.
            val check = collectViews(decor).filterIsInstance<CheckBox>().first { it.contentDescription == "Select alpha_small.txt" }
            check.isChecked = true
            val selTexts = waitForText(activity, decor, 720, 1600) { it.any { t -> t.startsWith("1 selected") } }
            assertTrue("Selection bar shows '1 selected': $selTexts", selTexts.any { it.startsWith("1 selected") })
            assertTrue("Direct Drive Upload CTA visible in selection bar: $selTexts", selTexts.contains("Upload"))

            // View chip shows the current view. Tapping it switches to grid and the chip then reads Grid.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "List" }.performClick()
            val gridTexts = waitForText(activity, decor, 720, 1600) { it.contains("Grid") }
            assertTrue("View chip names grid after the switch: $gridTexts", gridTexts.contains("Grid"))
            assertTrue("Selection preserved across the view switch: $gridTexts", gridTexts.any { it.startsWith("1 selected") })
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun pausingFileDiscoveryStaysPausedUntilResumeFinishesIt() {
        val gate = CountDownLatch(1)
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also {
            it.get().automaticIndexDownloadModelForTest = false
        }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            val finished = waitForText(activity, decor, 720, 1600) { it.contains("Rescan storage") && it.contains("zebra_large.bin").not() && it.contains("Largest files") }
            assertTrue("First scan should finish: $finished", finished.contains("Rescan storage"))
            clickRow(decor, "Largest files")
            val beforeAdd = waitForText(activity, decor, 720, 1600) { it.contains("zebra_large.bin") }
            assertFalse(beforeAdd.contains("arrived_after_pause.bin"))
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Storage" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Rescan storage") }

            File(tempStorageRoot, "Documents/arrived_after_pause.bin").writeBytes(ByteArray(64 * 1024))
            activity.beforeCensusWorkForTest = { gate.await(8, TimeUnit.SECONDS) }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Rescan storage" }.performClick()
            val started = waitForText(activity, decor, 720, 1600) { texts ->
                texts.any { it.startsWith("Finding your files") }
            }
            assertTrue("Refresh should be running: $started", started.any { it.startsWith("Finding your files") })
            collectViews(decor).first { it.contentDescription?.toString() == "Activity" && it.isClickable }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val running = ShadowAlertDialog.getLatestAlertDialog()!!
            val runningRoot = running.window!!.decorView
            measureAndLayout(runningRoot, 700, 1200)
            val runningTexts = visibleTexts(runningRoot)
            assertTrue("The automatic scan must be identified on launch", started.contains("Automatic · On device · No Claude"))
            // A saved file list exists, so text search needn't wait for the rescan to end.
            assertFalse("Text search must not wait for a rescan of a saved list: $runningTexts",
                runningTexts.contains("Starts automatically after the file scan"))
            val findingAt = runningTexts.indexOf("Finding your files")
            assertTrue("Finding row is running: $runningTexts", findingAt >= 0 && runningTexts[findingAt + 1] != "Up to date")
            collectViews(runningRoot).filterIsInstance<Button>().first { it.text == "Pause" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            assertFalse(running.isShowing)
            assertTrue(activity.isFindingPausedForTest())

            collectViews(decor).first { it.contentDescription?.toString() == "Activity" && it.isClickable }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val paused = ShadowAlertDialog.getLatestAlertDialog()!!
            val pausedRoot = paused.window!!.decorView
            measureAndLayout(pausedRoot, 700, 1200)
            val pausedTexts = visibleTexts(pausedRoot)
            val pausedAt = pausedTexts.indexOf("Finding your files")
            assertEquals("Paused finding your files", pausedTexts[pausedAt + 1])
            assertTrue(pausedTexts.contains("Resume"))
            paused.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            Shadows.shadowOf(activity.mainLooper).idle()

            clickRow(decor, "Largest files")
            val stillOld = waitForText(activity, decor, 720, 1600) { it.contains("zebra_large.bin") }
            assertFalse("Paused refresh must not see the new file yet: $stillOld", stillOld.contains("arrived_after_pause.bin"))
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Storage" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Largest files") }

            activity.beforeCensusWorkForTest = null
            gate.countDown()
            collectViews(decor).first { it.contentDescription?.toString() == "Activity" && it.isClickable }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val resumeDialog = ShadowAlertDialog.getLatestAlertDialog()!!
            val resumeRoot = resumeDialog.window!!.decorView
            measureAndLayout(resumeRoot, 700, 1200)
            collectViews(resumeRoot).filterIsInstance<Button>().first { it.text == "Resume" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val deadline = System.currentTimeMillis() + 8_000L
            while (activity.isFindingPausedForTest() || activity.isAnalyzingForTest()) {
                if (System.currentTimeMillis() > deadline) break
                Shadows.shadowOf(activity.mainLooper).idle()
                Thread.sleep(40)
            }
            assertFalse(activity.isFindingPausedForTest())
            assertFalse("Discovery did not finish after Resume", activity.isAnalyzingForTest())
            clickRow(decor, "Largest files")
            val found = waitForText(activity, decor, 720, 1600) { it.contains("arrived_after_pause.bin") }
            assertTrue("Resume must refresh and find the new file: $found", found.contains("arrived_after_pause.bin"))
        } finally {
            gate.countDown()
            controller.get().beforeCensusWorkForTest = null
            controller.pause().stop().destroy()
        }
    }

    /** Taps (real touch events) on the compact rows: the icon/checkbox zone selects, the name opens. */
    private fun tapSelectsAndNameOpens(widthPx: Int, heightPx: Int) {
        val dir = File(tempStorageRoot, "TapFixture")
        File(dir, "TapPack/inner_note.txt").apply { parentFile!!.mkdirs(); writeText("inside") }
        File(dir, "tap_me.txt").writeText("row")
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also {
            it.get().automaticIndexDownloadModelForTest = false
        }.start().resume().visible()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, widthPx, heightPx) { it.contains("Files") }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Files" }.performClick()
            waitForText(activity, decor, widthPx, heightPx) { it.contains("TapFixture") }
            clickRow(decor, "TapFixture")
            waitForText(activity, decor, widthPx, heightPx) { it.contains("TapPack") && it.contains("tap_me.txt") }

            fun tapAt(v: View, fx: Float) {
                // Position within the decor, from the layout itself (no window is attached here).
                var x = v.width * fx
                var y = v.height / 2f
                var cur: View = v
                while (cur !== decor) {
                    x += cur.left - (cur.parent as View).scrollX
                    y += cur.top - (cur.parent as View).scrollY
                    cur = cur.parent as View
                }
                val t = android.os.SystemClock.uptimeMillis()
                decor.dispatchTouchEvent(android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, x, y, 0))
                decor.dispatchTouchEvent(android.view.MotionEvent.obtain(t, t + 40, android.view.MotionEvent.ACTION_UP, x, y, 0))
                Shadows.shadowOf(activity.mainLooper).idle()
                measureAndLayout(decor, widthPx, heightPx)
            }

            // Tap the folder icon (not the drawn checkbox): it selects and stays in this folder.
            val folderBox = collectViews(decor).filterIsInstance<CheckBox>().first { it.contentDescription == "Select folder TapPack" }
            val zone = folderBox.parent as View
            val folderIcon = (zone as ViewGroup).getChildAt(1)
            assertTrue("Selection zone must be at least 48dp wide (${zone.width}px)", zone.width >= 96)
            tapAt(folderIcon, 0.5f)
            assertTrue("Tapping the folder icon must select it", folderBox.isChecked)
            assertTrue("Selecting must not open the folder", visibleTexts(decor).contains("tap_me.txt"))
            // Tap the gap between checkbox and icon: still selection, so it toggles back off.
            tapAt(zone, 0.55f)
            assertFalse("Tapping the selection zone again must clear it", folderBox.isChecked)

            // Tap the file's icon: selects the file.
            val fileBox = collectViews(decor).filterIsInstance<CheckBox>().first { it.contentDescription == "Select tap_me.txt" }
            tapAt((fileBox.parent as ViewGroup).getChildAt(1), 0.5f)
            assertTrue("Tapping the file icon must select it", fileBox.isChecked)
            tapAt(fileBox, 0.5f)
            assertFalse("Tapping the checkbox clears it", fileBox.isChecked)

            // With nothing selected, tapping the folder name opens it.
            val name = collectViews(decor).filterIsInstance<TextView>().first { it.text == "TapPack" }
            tapAt(name, 0.3f)
            waitForText(activity, decor, widthPx, heightPx) { it.contains("inner_note.txt") }
            assertTrue("Tapping the name must open the folder", visibleTexts(decor).contains("inner_note.txt"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    /** Resizing an open Files list across 840dp switches one/two columns at once and keeps the place. */
    @Test
    @Config(sdk = [35], qualifiers = "w700dp-h780dp-xhdpi")
    fun resizingAcross840dpSwitchesListLayoutInPlace() {
        val dir = File(tempStorageRoot, "ResizeList")
        dir.mkdirs()
        repeat(60) { i -> File(dir, "item_%02d.txt".format(i)).writeText("row") }
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also {
            it.get().automaticIndexDownloadModelForTest = false
        }.start().resume().visible()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            var w = 1400
            waitForText(activity, decor, w, 1560) { it.contains("Files") }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Files" }.performClick()
            waitForText(activity, decor, w, 1560) { it.contains("ResizeList") }
            clickRow(decor, "ResizeList")
            waitForText(activity, decor, w, 1560) { it.contains("item_00.txt") }

            fun shown() = collectViews(decor).filterIsInstance<android.widget.AbsListView>().single { it.visibility == View.VISIBLE }
            fun resize(qualifiers: String, px: Int) {
                org.robolectric.RuntimeEnvironment.setQualifiers(qualifiers)
                controller.configurationChange(activity.resources.configuration)
                w = px
                Shadows.shadowOf(activity.mainLooper).idle()
                measureAndLayout(decor, w, 1560)
            }
            assertTrue("700dp: one column", shown() is ListView)
            shown().setSelection(30)
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, w, 1560)
            val before = shown().firstVisiblePosition
            assertTrue("List scrolled before resizing (first=$before)", before > 0)

            resize("w900dp-h780dp-xhdpi", 1800)
            val wide = shown()
            assertTrue("900dp: two columns without another action (got ${wide.javaClass.simpleName})", wide is android.widget.GridView && wide.numColumns == 2)
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, w, 1560)
            assertTrue("Place kept at 900dp (${wide.firstVisiblePosition} vs $before)", kotlin.math.abs(wide.firstVisiblePosition - before) <= 2)

            resize("w700dp-h780dp-xhdpi", 1400)
            assertTrue("Back at 700dp: one column again", shown() is ListView)
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, w, 1560)
            assertTrue("Place kept back at 700dp (${shown().firstVisiblePosition} vs $before)", kotlin.math.abs(shown().firstVisiblePosition - before) <= 2)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w310dp-h760dp-xhdpi")
    fun coverRowsTapIconToSelectAndNameToOpen() = tapSelectsAndNameOpens(620, 1520)

    @Test
    @Config(sdk = [35], qualifiers = "w594dp-h700dp-xhdpi")
    fun innerTableRowsTapIconToSelectAndNameToOpen() = tapSelectsAndNameOpens(1188, 1400)

    @Test
    @Config(sdk = [35], qualifiers = "w700dp-h780dp-xhdpi")
    fun wideListRestoresScrollAfterLeavingAndReturning() {
        val dir = File(tempStorageRoot, "WideScroll")
        dir.mkdirs()
        repeat(40) { i -> File(dir, "item_%02d.txt".format(i)).writeText("row") }
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also {
            it.get().automaticIndexDownloadModelForTest = false
        }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 1400, 1560) { it.contains("Files") }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Files" }.performClick()
            waitForText(activity, decor, 1400, 1560) { it.contains("WideScroll") }
            val folderLabel = collectViews(decor).filterIsInstance<TextView>().first { it.text == "WideScroll" }
            var row: View? = folderLabel
            while (row != null && !row.isClickable) row = row.parent as? View
            row!!.performClick()
            waitForText(activity, decor, 1400, 1560) { it.contains("item_39.txt") }
            measureAndLayout(decor, 1400, 1560)
            val columns = collectViews(decor).filterIsInstance<android.widget.AbsListView>().first { it.visibility == View.VISIBLE }
            columns.setSelection(24)
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 1400, 1560)
            val saved = columns.firstVisiblePosition
            assertTrue("Wide list must scroll before the reload (first=$saved)", saved > 0)
            val bundle = android.os.Bundle()
            controller.saveInstanceState(bundle)
            assertEquals(saved, bundle.getInt("listFirst"))
            controller.pause().stop().destroy()

            val again = Robolectric.buildActivity(RecoveryActivity::class.java).create(bundle).also {
                it.get().automaticIndexDownloadModelForTest = false
            }.start().resume()
            try {
                val decor2 = again.get().window.decorView
                waitForText(again.get(), decor2, 1400, 1560) { it.contains("item_39.txt") }
                Shadows.shadowOf(again.get().mainLooper).idle()
                measureAndLayout(decor2, 1400, 1560)
                val after = collectViews(decor2).filterIsInstance<android.widget.AbsListView>().first { it.visibility == View.VISIBLE }
                val shown = visibleTexts(decor2)
                assertTrue("Recreated Files should still show the scrolled folder: $shown", shown.contains("item_39.txt"))
                val restored = after.firstVisiblePosition
                assertTrue(
                    "Wide list jumped from $saved to $restored",
                    restored > 0 && kotlin.math.abs(restored - saved) <= 2
                )
            } finally {
                again.pause().stop().destroy()
            }
        } finally {
            runCatching { controller.pause().stop().destroy() }
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun settingsDialogTucksTechnicalDiagnosticsBehindExpandableDetails() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Storage") }

            collectViews(decor).filterIsInstance<Button>().first { it.contentDescription == "Settings" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()

            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull("Settings dialog should open", dialog)
            val dlgRoot = dialog!!.window!!.decorView
            measureAndLayout(dlgRoot, 700, 1400)

            val initialTexts = visibleTexts(dlgRoot)
            assertTrue("Plain-language Settings heading shown", initialTexts.contains("Settings"))
            val pkg = activity.packageManager.getPackageInfo(activity.packageName, 0)
            val expectedVersionLine = "Version ${pkg.versionName} · Build ${pkg.longVersionCode}"
            val verIdx = initialTexts.indexOf(expectedVersionLine)
            val driveIdx = initialTexts.indexOf("Google Drive")
            assertTrue("Installed version & build must appear at top of Settings: $initialTexts", verIdx >= 0 && driveIdx > verIdx)
            assertTrue("Diagnostics toggle shown", initialTexts.any { it.contains("Diagnostics") })
            // Technical package/OAuth diagnostics must start collapsed!
            assertFalse("Package details should be hidden until Diagnostics is expanded: $initialTexts", initialTexts.any { it.contains("Package:") })

            // Expand Diagnostics -> technical info becomes visible.
            val diagToggle = collectViews(dlgRoot).filterIsInstance<Button>().first { it.text.contains("Diagnostics") }
            diagToggle.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(dlgRoot, 700, 1400)
            val expandedTexts = visibleTexts(dlgRoot)
            assertTrue("Diagnostics reveals package & version when expanded: $expandedTexts", expandedTexts.any { it.contains("Package: com.issisx.filemanager") })
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun searchSortGridAndSelectionRetainsOrderAndCheckedState() {
        val names = listOf("sortcheck-small.bin", "sortcheck-middle.bin", "sortcheck-large.bin")
        val sizes = listOf(1024, 16384, 65536)
        names.zip(sizes).forEach { (name, sz) ->
            File(tempStorageRoot, "Download/SortCheck/$name").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(sz) { it.toByte() })
            }
        }
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Files") }

            // Navigate Files -> Download -> SortCheck just like tools/check_sort_ui.py.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Files" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Download") }
            fun tapRow(label: String) {
                val tv = collectViews(decor).filterIsInstance<TextView>().first { it.text == label }
                var v: View? = tv
                while (v != null && !v.isClickable) v = v.parent as? View
                assertNotNull("Row '$label' must be clickable", v)
                v!!.performClick()
            }
            tapRow("Download")
            waitForText(activity, decor, 720, 1600) { it.contains("SortCheck") }
            tapRow("SortCheck")
            waitForText(activity, decor, 720, 1600) { texts -> names.all { texts.contains(it) } }

            val searchField = collectViews(decor).filterIsInstance<EditText>().first()
            searchField.setText("sortcheck*")
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Find" }.performClick()

            val searchTexts = waitForText(activity, decor, 720, 1600) { texts ->
                names.all { texts.contains(it) } && texts.contains("Best match")
            }
            assertTrue("All 3 search fixtures visible: $searchTexts", names.all { searchTexts.contains(it) })

            // Open the sort chip -> Size -> verify descending order.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Best match" }.performClick()
            val sortChoices = waitForText(activity, decor, 720, 1600) { it.contains("Size") && it.contains("Folder") }
            assertTrue("Folder sort stays available: $sortChoices", sortChoices.contains("Folder"))
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Size" }.performClick()
            val descTexts = waitForText(activity, decor, 720, 1600) { texts ->
                val iL = texts.indexOf(names[2])
                val iM = texts.indexOf(names[1])
                val iS = texts.indexOf(names[0])
                iL >= 0 && iL < iM && iM < iS
            }
            assertTrue("Descending order confirmed", descTexts.indexOf(names[2]) < descTexts.indexOf(names[0]))

            // Tap the active Size field to flip direction and verify ascending order.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Size ↓" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Size") }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Size" }.performClick()
            val ascTexts = waitForText(activity, decor, 720, 1600) { texts ->
                val iS = texts.indexOf(names[0])
                val iM = texts.indexOf(names[1])
                val iL = texts.indexOf(names[2])
                iS >= 0 && iS < iM && iM < iL
            }
            assertTrue("Ascending order confirmed", ascTexts.indexOf(names[0]) < ascTexts.indexOf(names[2]))

            // View chip shows List. Tap it for grid, select a file, tap Grid to return. Order and selection stay.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "List" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Grid") && names.all { n -> it.contains(n) } }
            val gridCheck = collectViews(decor).filterIsInstance<CheckBox>().first { it.contentDescription == "Select ${names[0]}" }
            gridCheck.isChecked = true
            waitForText(activity, decor, 720, 1600) { it.any { t -> t.startsWith("1 selected") } }

            collectViews(decor).filterIsInstance<Button>().first { it.text == "Grid" }.performClick()
            val restoredTexts = waitForText(activity, decor, 720, 1600) { texts ->
                texts.contains("List") && texts.indexOf(names[0]) in 0 until texts.indexOf(names[2])
            }
            assertTrue("List order restored: $restoredTexts", restoredTexts.indexOf(names[0]) < restoredTexts.indexOf(names[2]))
            val restoredCheck = collectViews(decor).filterIsInstance<CheckBox>().first { it.contentDescription == "Select ${names[0]}" }
            assertTrue("Selection retained after returning to List", restoredCheck.isChecked)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun longSearchLocationKeepsSubfoldersOnScreen() {
        val longName = "VeryLongFolderNameThatWouldPushSubfoldersOffTheCoverScreen"
        File(tempStorageRoot, "$longName/note.txt").apply {
            parentFile?.mkdirs()
            writeText("note")
        }
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also {
            it.get().automaticIndexDownloadModelForTest = false
        }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Files") }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Files" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains(longName) }
            clickRow(decor, longName)
            waitForText(activity, decor, 720, 1600) { it.contains("note.txt") }
            collectViews(decor).filterIsInstance<EditText>().first().setText("note")
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Find" }.performClick()
            val texts = waitForText(activity, decor, 720, 1600) { it.any { t -> t.startsWith("Subfolders:") } }
            assertTrue(texts.any { it.startsWith("Location:") })
            measureAndLayout(decor, 720, 1600)
            fun screenLeft(view: View): Int {
                var x = view.left
                var p = view.parent
                while (p is View) {
                    x += p.left
                    p = p.parent
                }
                return x
            }
            val location = collectViews(decor).filterIsInstance<Button>().first { it.text.startsWith("Location:") }
            val subfolders = collectViews(decor).filterIsInstance<Button>().first { it.text.startsWith("Subfolders:") }
            val locationRight = screenLeft(location) + location.width
            val subLeft = screenLeft(subfolders)
            val subRight = subLeft + subfolders.width
            assertTrue(
                "Subfolders ($subLeft..$subRight) must stay on the 720px cover beside Location ($locationRight)",
                subLeft >= locationRight - 4 && subRight <= 720 && subfolders.width >= 48
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w700dp-h780dp-xhdpi")
    fun unfoldedScreenAppliesResponsiveHorizontalMargins() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            assertTrue(UiKit.isWideScreen(activity))
            val widePad = UiKit.horizontalContentPadding(activity, baseDp = 12, maxContentWidthDp = 640)
            val basePx = UiKit.dp(activity, 12)
            assertTrue("Wide screen should apply centered responsive padding ($widePad > $basePx)", widePad > basePx)

            val decor = activity.window.decorView
            val texts = waitForText(activity, decor, 1400, 1560) { it.contains("Internal storage") }
            assertTrue(texts.contains("Internal storage"))
            assertTrue(texts.contains("Transfers"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun claudeGroupsWithoutKeyExplainPaidOptionAndOfferFreeGoals() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            // Storage lists the free tools before Claude, and labels Claude as paid before it is opened.
            val homeTexts = waitForText(activity, decor, 720, 1600) { it.contains("Claude groups") && it.contains("Search inside files") }
            assertTrue("Free tools come first: $homeTexts", homeTexts.indexOf("Search inside files") < homeTexts.indexOf("Claude groups"))
            assertTrue("Claude row says paid: $homeTexts", homeTexts.contains("Paid · you approve each cost"))
            assertTrue("No key yet: $homeTexts", homeTexts.contains("Not set up"))
            clickRow(decor, "Claude groups")

            val groupTexts = waitForText(activity, decor, 720, 1600) { it.contains("Organize with Claude") && it.contains("Free Goals plan") }
            assertTrue("Groups page names both paths: $groupTexts", groupTexts.contains("Free Goals plan"))

            // Without an API key, Claude explains itself instead of silently opening Settings.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Organize with Claude" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val explain = ShadowAlertDialog.getLatestAlertDialog()!!
            assertEquals("Claude is optional", Shadows.shadowOf(explain).title.toString())
            assertTrue("Explains cost approval", Shadows.shadowOf(explain).message.toString().contains("approve the exact request"))
            explain.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            assertEquals("Use free Goals opens the on-device planner", "Goals", activity.currentPageForTest())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun claudeGroupsShowModelChoiceLiveProgressAndWhyItStopped() {
        File(tempStorageRoot, "Documents/CV.txt").writeText("Resume")
        ApiKeyStore.keyOverrideForTest = "sk-ant-test"
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Claude groups") }
            clickRow(decor, "Claude groups")
            // Wait for the file list so "largest files" has something to send.
            val page = waitForText(activity, decor, 720, 1600) { it.any { t -> t.startsWith("Sonnet ") } }
            assertTrue("Model choice with a price on the page: $page", page.any { it.startsWith("Haiku ~$") } && page.any { it.startsWith("Opus ~$") })
            assertTrue("Default button names the model: $page", page.contains("Organize with Haiku"))
            collectViews(decor).filterIsInstance<Button>().first { it.text.startsWith("Sonnet ") }.performClick()
            val picked = waitForText(activity, decor, 720, 1600) { it.contains("Organize with Sonnet") }
            assertTrue("Picking a model changes the button: $picked", picked.contains("Organize with Sonnet"))

            // 1) Words that match nothing: the reason stays on the page, even with text search running in the strip.
            collectViews(decor).filterIsInstance<EditText>().first().setText("qqzzxxnomatch")
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Organize with Sonnet" }.performClick()
            val noMatch = waitForText(activity, decor, 720, 1600) { it.contains("Nothing sent to Claude") }
            assertTrue("Says why on the page: $noMatch", noMatch.any { it.contains("No files match") && it.contains("Nothing was sent") })
            assertEquals("Stays on the Groups page", "Groups", activity.currentPageForTest())

            // A short word ("CV"-style) still finds files by name.
            collectViews(decor).filterIsInstance<EditText>().first().setText("cv")
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Organize with Sonnet" }.performClick()
            val short = run {
                val deadline = System.currentTimeMillis() + 5_000L
                var d: AlertDialog? = null
                while (System.currentTimeMillis() < deadline) {
                    Shadows.shadowOf(activity.mainLooper).idle()
                    d = ShadowAlertDialog.getLatestAlertDialog()
                    if (d != null && d.isShowing && Shadows.shadowOf(d).title.toString() == "Organize with Sonnet") break
                    Thread.sleep(25)
                }
                d!!
            }
            assertTrue("Short word found the file: ${Shadows.shadowOf(short).message}", short.isShowing)
            short.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            Shadows.shadowOf(activity.mainLooper).idle()

            // 2) Largest files: the approval names the model; while Claude answers the page shows a live card with Stop.
            collectViews(decor).filterIsInstance<EditText>().first().setText("")
            activity.haikuTransportForTest = object : Haiku.Transport {
                override fun post(url: String, apiKey: String, payload: String): Pair<Int, String> {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    return 500 to "{\"error\":{\"message\":\"overloaded\"}}"
                }
            }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Organize with Sonnet" }.performClick()
            val dialog = run {
                val deadline = System.currentTimeMillis() + 5_000L
                var d: AlertDialog? = null
                while (System.currentTimeMillis() < deadline) {
                    Shadows.shadowOf(activity.mainLooper).idle()
                    d = ShadowAlertDialog.getLatestAlertDialog()
                    if (d != null && d.isShowing && Shadows.shadowOf(d).title.toString() == "Organize with Sonnet") break
                    Thread.sleep(25)
                }
                d!!
            }
            assertEquals("Approval names the model", "Organize with Sonnet", Shadows.shadowOf(dialog).title.toString())
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            var started = false
            val startDeadline = System.currentTimeMillis() + 5_000L
            while (!started && System.currentTimeMillis() < startDeadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                started = entered.await(25, TimeUnit.MILLISECONDS)
            }
            assertTrue("Claude request started", started)
            val live = waitForText(activity, decor, 720, 1600) { it.any { t -> t.startsWith("Waiting for Claude") } }
            assertTrue("Live card on the page names the model: $live", live.any { it.startsWith("Waiting for Claude · Sonnet") })
            assertTrue("Live card shows elapsed time: $live", live.any { it.contains(" s · ") })
            assertTrue("Live card can be stopped: $live", live.contains("Stop"))
            assertTrue("Button shows it is busy: $live", live.contains("Organizing…"))
            release.countDown()
            val failed = waitForText(activity, decor, 720, 1600) { it.contains("Claude didn't finish") }
            assertTrue("Request failure stays on the page: $failed", failed.contains("Claude didn't finish"))
            assertFalse("Live card is gone: $failed", failed.any { it.startsWith("Waiting for Claude") })
        } finally {
            release.countDown()
            ApiKeyStore.keyOverrideForTest = null
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w420dp-h800dp-xhdpi")
    fun claudeLightShowsOnOffOnEveryScreenAndTheSheetListsWhatEachRequestCost() {
        ApiKeyStore.keyOverrideForTest = "sk-ant-test"
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            val home = waitForText(activity, decor, 840, 1600) { it.contains("Claude groups") }
            assertTrue("Off at launch, on Storage: $home", home.contains("Claude off"))
            assertFalse(home.contains("Claude on"))

            // A paid run: on from approval until the reply is back, on whatever page is open.
            activity.haikuTransportForTest = object : Haiku.Transport {
                override fun post(url: String, apiKey: String, payload: String): Pair<Int, String> {
                    entered.countDown()
                    // Like the real HTTPS read, the wait isn't cut short by Stop's interrupt.
                    var interrupted = false
                    while (true) {
                        try { release.await(10, TimeUnit.SECONDS); break } catch (_: InterruptedException) { interrupted = true }
                    }
                    if (interrupted) Thread.currentThread().interrupt()
                    val n = org.json.JSONObject(org.json.JSONObject(payload).getJSONArray("messages").getJSONObject(0).getString("content"))
                        .getJSONArray("files").length()
                    val inner = org.json.JSONObject().put("groups", org.json.JSONArray().put(
                        org.json.JSONObject().put("title", "Everything").put("reason", "All files.").put("refs", org.json.JSONArray((1..n).toList()))
                    )).toString()
                    return 200 to org.json.JSONObject().put("stop_reason", "end_turn")
                        .put("content", org.json.JSONArray().put(org.json.JSONObject().put("type", "text").put("text", inner)))
                        .put("usage", org.json.JSONObject().put("input_tokens", 50_000).put("output_tokens", 4_000)).toString()
                }
            }
            clickRow(decor, "Claude groups")
            // Wait for the file list (the model prices need it) so "largest files" has something to send.
            waitForText(activity, decor, 840, 1600) { it.any { t -> t.startsWith("Sonnet ") } && it.contains("Organize with Haiku") }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Organize with Haiku" }.performClick()
            val approval = run {
                val deadline = System.currentTimeMillis() + 15_000L
                var d: AlertDialog? = null
                while (System.currentTimeMillis() < deadline) {
                    Shadows.shadowOf(activity.mainLooper).idle()
                    d = ShadowAlertDialog.getLatestAlertDialog()
                    if (d != null && d.isShowing && Shadows.shadowOf(d).title.toString() == "Organize with Haiku") break
                    Thread.sleep(25)
                }
                d!!
            }
            val approvalTexts = visibleTexts(approval.window!!.decorView)
            assertTrue("Approval shows what Claude already cost: $approvalTexts",
                approvalTexts.any { it.contains("Spent on Claude so far: $0.00 today · $0.00 this month.") })
            approval.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            var started = false
            val startDeadline = System.currentTimeMillis() + 5_000L
            while (!started && System.currentTimeMillis() < startDeadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                started = entered.await(25, TimeUnit.MILLISECONDS)
            }
            assertTrue("Claude request started", started)
            val on = waitForText(activity, decor, 840, 1600) { it.contains("Claude on") }
            assertTrue("On while Claude answers: $on", on.contains("Claude on") && !on.contains("Claude off"))
            // Another page: still on.
            activity.openPageForTest("Files")
            val onFiles = waitForText(activity, decor, 840, 1600) { it.contains("Claude on") }
            assertTrue("Still on in Files: $onFiles", onFiles.contains("Claude on"))

            // The sheet while it runs: says so, with Stop.
            val liveSheet = activity.showClaudeSheet()
            Shadows.shadowOf(activity.mainLooper).idle()
            val liveTexts = visibleTexts(liveSheet.window!!.decorView)
            assertTrue("Sheet says it's on: $liveTexts", liveTexts.contains("Claude is on"))
            assertTrue("Sheet names what runs: $liveTexts", liveTexts.any { it.startsWith("Claude groups · Haiku · ") && it.contains("\nWaiting for Claude's answer · ") })
            assertTrue("Sheet can stop it: $liveTexts", liveTexts.contains("Stop"))
            assertTrue("The request in progress is listed: $liveTexts", liveTexts.any { it.startsWith("3 files\nNow · waiting for the answer") })
            assertFalse("Not 'none yet' while one runs: $liveTexts", liveTexts.any { it.startsWith("None yet") })
            assertTrue("Sheet says what is free: $liveTexts", liveTexts.any { it.startsWith("Finding files, every search") })

            // A Drive check starts and outranks Claude in the strip. The sheet's Stop still stops Claude, and only Claude.
            val driveRelease = CountDownLatch(1)
            activity.holdMutationLaneForTest { driveRelease.await(10, TimeUnit.SECONDS) }
            Shadows.shadowOf(activity.mainLooper).idle()
            assertTrue("Drive check running", activity.isMutationBusyForTest())
            collectViews(liveSheet.window!!.decorView).filterIsInstance<Button>().first { it.text == "Stop" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val stopped = visibleTexts(liveSheet.window!!.decorView)
            assertTrue("Claude itself was stopped: $stopped", stopped.any { it.startsWith("Finishing a request you stopped") })
            assertFalse("No Stop once stopped: $stopped", stopped.contains("Stop"))
            assertTrue("The Drive check keeps running", activity.isMutationBusyForTest())
            driveRelease.countDown()
            liveSheet.dismiss()

            release.countDown()
            val off = waitForText(activity, decor, 840, 1600) { it.contains("Claude off") }
            assertTrue("Off once the reply is back: $off", off.contains("Claude off") && !off.contains("Claude on"))

            // The sheet after: the request and its cost from Anthropic's token counts.
            val sheet = activity.showClaudeSheet()
            Shadows.shadowOf(activity.mainLooper).idle()
            val texts = visibleTexts(sheet.window!!.decorView)
            val usd = Haiku.actualUsd(Haiku.ClaudeModel.HAIKU, 50_000, 4_000)
            assertEquals(0.007, usd, 1e-9)
            assertTrue("Off with nothing charging: $texts", texts.contains("Claude is off") && texts.any { it.startsWith("Nothing is being sent or charged") })
            assertTrue("Today's total: $texts", texts.count { it == "$0.0070" } >= 4) // today, month, all time, the row
            assertTrue("Row names the feature and model: $texts", texts.contains("Claude groups · Haiku"))
            assertTrue("Row shows Anthropic's token counts: $texts", texts.any { it.contains("50,000 in / 4,000 out tokens") })
            assertTrue("Says when counting started: $texts", texts.any { it.startsWith("Counted since ") })
            assertFalse("No Stop when off: $texts", texts.contains("Stop"))
            sheet.dismiss()

            // A refused request is listed as not charged and adds nothing.
            activity.haikuTransportForTest = object : Haiku.Transport {
                override fun post(url: String, apiKey: String, payload: String): Pair<Int, String> =
                    401 to "{\"error\":{\"message\":\"invalid x-api-key\"}}"
            }
            activity.openPageForTest("Groups")
            waitForText(activity, decor, 840, 1600) { it.any { t -> t.startsWith("Sonnet ") } && it.contains("Organize with Haiku") }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Organize with Haiku" }.performClick()
            val second = run {
                val deadline = System.currentTimeMillis() + 15_000L
                var d: AlertDialog? = null
                while (System.currentTimeMillis() < deadline) {
                    Shadows.shadowOf(activity.mainLooper).idle()
                    d = ShadowAlertDialog.getLatestAlertDialog()
                    if (d != null && d !== approval && d.isShowing && Shadows.shadowOf(d).title.toString() == "Organize with Haiku") break
                    Thread.sleep(25)
                }
                d!!
            }
            second.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            waitForText(activity, decor, 840, 1600) { it.contains("Claude didn't finish") }
            val after = activity.showClaudeSheet()
            Shadows.shadowOf(activity.mainLooper).idle()
            val afterTexts = visibleTexts(after.window!!.decorView)
            assertTrue("Refused request listed as not charged: $afterTexts", afterTexts.any { it.contains("Error 401 · key rejected · not charged") })
            assertTrue("Total unchanged: $afterTexts", afterTexts.count { it == "$0.0070" } >= 3)
            after.dismiss()
        } finally {
            release.countDown()
            ApiKeyStore.keyOverrideForTest = null
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w320dp-h700dp-xhdpi")
    fun claudeSheetWithNoKeySaysNotSetUp() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            val home = waitForText(activity, decor, 640, 1400) { it.contains("Claude groups") }
            assertTrue("The cover screen's short form: $home", home.contains("off"))
            val pill = collectViews(decor).filterIsInstance<TextView>().first { it.text == "off" }.parent as View
            assertEquals("Claude is off. Nothing is being charged. Tap for Claude costs.", pill.contentDescription)
            val sheet = activity.showClaudeSheet()
            Shadows.shadowOf(activity.mainLooper).idle()
            val texts = visibleTexts(sheet.window!!.decorView)
            assertTrue("No key: $texts", texts.any { it.startsWith("Not set up: no Claude key is saved") })
            assertTrue("Offers the way to set it up: $texts", texts.contains("Add a Claude key in Settings"))
            assertTrue("Empty list says so: $texts", texts.any { it.startsWith("None yet.") })
            assertTrue("Zero totals: $texts", texts.count { it == "$0.00" } == 3)
            sheet.dismiss()
            // Settings shows the same totals, one tap from the sheet.
            collectViews(decor).first { it.contentDescription == "Settings" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val settings = ShadowAlertDialog.getLatestAlertDialog()
            val st = visibleTexts(settings.window!!.decorView)
            assertTrue("Settings spend line: $st", st.contains("Spent: $0.00 this month · $0.00 all time"))
            collectViews(settings.window!!.decorView).filterIsInstance<Button>().first { it.text == "See costs" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            assertEquals("Claude costs", Shadows.shadowOf(ShadowAlertDialog.getLatestAlertDialog()).title.toString())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun claudeGroupsNeverAttachOldAnalysisToAReplacedFile() {
        ApiKeyStore.keyOverrideForTest = "sk-ant-test"
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Claude groups") }
            clickRow(decor, "Claude groups")
            waitForText(activity, decor, 720, 1600) { it.contains("Organize with Haiku") }
            fun approval(): AlertDialog {
                val deadline = System.currentTimeMillis() + 5_000L
                var d: AlertDialog? = null
                while (System.currentTimeMillis() < deadline) {
                    Shadows.shadowOf(activity.mainLooper).idle()
                    d = ShadowAlertDialog.getLatestAlertDialog()
                    if (d != null && d.isShowing && Shadows.shadowOf(d).title.toString() == "Organize with Haiku") break
                    Thread.sleep(25)
                }
                return d!!
            }
            val replaced = File(tempStorageRoot, "Documents/zebra_large.bin")

            // 1) Replaced while the approval is open: nothing is sent; a fresh request is needed.
            activity.haikuTransportForTest = object : Haiku.Transport {
                override fun post(url: String, apiKey: String, payload: String): Pair<Int, String> = fail("Must not send") as Nothing
            }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Organize with Haiku" }.performClick()
            val first = approval()
            replaced.writeBytes(ByteArray(5000) { 1 })
            first.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            val stale = waitForText(activity, decor, 720, 1600) { it.contains("Nothing sent to Claude") }
            assertTrue("Asks for a fresh request: $stale", stale.any { it.contains("changed after the request was prepared") })

            // 2) Replaced while Claude answers: that file is left out of the groups and the page says so.
            var total = 0
            activity.haikuTransportForTest = object : Haiku.Transport {
                override fun post(url: String, apiKey: String, payload: String): Pair<Int, String> {
                    val request = org.json.JSONObject(org.json.JSONObject(payload).getJSONArray("messages").getJSONObject(0).getString("content"))
                    total = request.getJSONArray("files").length()
                    replaced.writeBytes(ByteArray(6000) { 2 })
                    val inner = org.json.JSONObject().put("groups", org.json.JSONArray().put(
                        org.json.JSONObject().put("title", "Everything").put("reason", "All files.").put("refs", org.json.JSONArray((1..total).toList()))
                    )).toString()
                    return 200 to org.json.JSONObject().put("stop_reason", "end_turn")
                        .put("content", org.json.JSONArray().put(org.json.JSONObject().put("type", "text").put("text", inner)))
                        .put("usage", org.json.JSONObject().put("input_tokens", 500).put("output_tokens", 40)).toString()
                }
            }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Organize with Haiku" }.performClick()
            approval().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            val done = waitForText(activity, decor, 720, 1600) { it.contains("Everything") }
            assertTrue("Says a changed file was left out: $done", done.any { it.contains("1 changed file left out") })
            assertTrue("Group holds only unchanged files: $done", done.any { it.startsWith("${total - 1} file") })

            // 3) Every grouped file changed while Claude answered: the page says so instead of looking untouched.
            activity.haikuTransportForTest = object : Haiku.Transport {
                override fun post(url: String, apiKey: String, payload: String): Pair<Int, String> {
                    val request = org.json.JSONObject(org.json.JSONObject(payload).getJSONArray("messages").getJSONObject(0).getString("content"))
                    val files = request.getJSONArray("files")
                    for (i in 0 until files.length()) File(tempStorageRoot, files.getJSONObject(i).getString("path")).appendBytes(byteArrayOf(9))
                    val inner = org.json.JSONObject().put("groups", org.json.JSONArray().put(
                        org.json.JSONObject().put("title", "Gone").put("reason", "All files.").put("refs", org.json.JSONArray((1..files.length()).toList()))
                    )).toString()
                    return 200 to org.json.JSONObject().put("stop_reason", "end_turn")
                        .put("content", org.json.JSONArray().put(org.json.JSONObject().put("type", "text").put("text", inner)))
                        .put("usage", org.json.JSONObject().put("input_tokens", 500).put("output_tokens", 40)).toString()
                }
            }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Organize with Haiku" }.performClick()
            approval().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            val none = waitForText(activity, decor, 720, 1600) { it.contains("Claude didn't finish") }
            assertTrue("Explains that nothing was kept: $none", none.any { it.contains("every file it grouped changed") })
            assertFalse("No first-use card after a paid run: $none", none.contains("Organize scattered files"))
        } finally {
            ApiKeyStore.keyOverrideForTest = null
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun liveCardUpdatesInPlaceWithDestinationPercentSpeedAndCounts() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val holder = DriveFlowUi.LiveCardHolder(activity)
            val initialChildCount = holder.root.childCount
            val state1 = DriveTransferService.ProgressState(
                running = true,
                accountEmail = "tester@example.com",
                destinationLabel = "Taxes 2026 · keep subfolders",
                currentIndex = 2,
                totalItems = 5,
                currentFileName = "invoice.pdf",
                stage = "Uploading invoice.pdf",
                itemSent = 512 * 1024L,
                itemTotal = 1024 * 1024L,
                batchSent = 2 * 1024 * 1024L,
                batchTotal = 10 * 1024 * 1024L,
                bytesPerSecond = 2 * 1024 * 1024L,
                etaSeconds = 4L
            )
            holder.bind(state1)
            measureAndLayout(holder.root, 680, 500)
            val texts1 = visibleTexts(holder.root)
            assertTrue("Percent shown: $texts1", texts1.any { it.contains("20%") })
            assertTrue("Destination shown: $texts1", texts1.any { it.contains("Taxes 2026 · keep subfolders") })
            assertTrue("File counts shown: $texts1", texts1.any { it.contains("File 2 of 5") && it.contains("invoice.pdf") })
            assertTrue("Speed and ETA shown: $texts1", texts1.any { it.contains("/s") && it.contains("4s left") })

            // Second progress tick updates the same view hierarchy in place without adding/rebuilding children.
            val state2 = state1.copy(batchSent = 8 * 1024 * 1024L, etaSeconds = 1L)
            holder.bind(state2)
            assertEquals("Live card must update in place without rebuilding children", initialChildCount, holder.root.childCount)
            val texts2 = visibleTexts(holder.root)
            assertTrue("Updated percent shown: $texts2", texts2.any { it.contains("80%") })
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w310dp-h760dp-xhdpi")
    fun uploadBannerIsOneSlimLineOnOtherPages() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            var opened = 0
            var paused = 0
            val banner = DriveFlowUi.LiveBannerHolder(activity).apply { attachActions({ opened++ }, { paused++ }) }
            val state = DriveTransferService.ProgressState(
                running = true,
                accountEmail = "tester@example.com",
                destinationLabel = "Videos (device) · keep subfolders",
                currentIndex = 1,
                totalItems = 1,
                currentFileName = "clip.mp4",
                stage = "Uploading clip.mp4",
                itemSent = 424L * 1024 * 1024,
                itemTotal = 1340L * 1024 * 1024,
                batchSent = 424L * 1024 * 1024,
                batchTotal = 1340L * 1024 * 1024,
                bytesPerSecond = 3_310_000L,
                etaSeconds = 277L
            )
            banner.bind(state, visibleOnCurrentPage = true)
            measureAndLayout(banner.root, 580, 400)
            banner.root.measure(
                View.MeasureSpec.makeMeasureSpec(580, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val texts = visibleTexts(banner.root)
            assertTrue("Percent shown: $texts", texts.any { it.contains("31%") })
            // The cover keeps time left; the speed shows where there is room (inner screen).
            assertTrue("Time left shown: $texts", texts.any { it.contains("4m 37s left") })
            assertFalse("Account and file details live on Transfers, not here: $texts", texts.any { it.contains("tester@example.com") || it.contains("clip.mp4") })
            // One 36dp control line plus a 3dp bar and padding: well under the old ~170dp card.
            assertTrue("Banner height ${banner.root.measuredHeight}px must stay under 52dp (104px)", banner.root.measuredHeight <= 104)
            collectViews(banner.root).filterIsInstance<Button>().first { it.text == "Pause" }.performClick()
            banner.root.performClick()
            assertEquals(1, paused)
            assertEquals(1, opened)
            banner.bind(state, visibleOnCurrentPage = false)
            assertEquals(View.GONE, banner.root.visibility)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w310dp-h760dp-xhdpi")
    fun finishedResultClearsFromStripAndStaysInActivity() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val report = "Deleted 3 of 3 files (12 MB)"
            RecoveryActivity::class.java.getDeclaredMethod("showResult", String::class.java)
                .apply { isAccessible = true }.invoke(activity, report)
            fun statusMessage() = RecoveryActivity::class.java.getDeclaredField("statusMessage")
                .apply { isAccessible = true }.get(activity) as String
            assertEquals(report, statusMessage())
            Shadows.shadowOf(activity.mainLooper).idleFor(java.time.Duration.ofMillis(RecoveryActivity.RESULT_LINGER_MS + 500))
            // Other work (e.g. the automatic search pass) may take the strip meanwhile; the result must be gone.
            assertFalse("Result clears from the strip after a moment", statusMessage() == report)
            @Suppress("UNCHECKED_CAST")
            val jobs = RecoveryActivity::class.java.getDeclaredMethod("activityJobs")
                .apply { isAccessible = true }.invoke(activity) as List<Any>
            val details = jobs.map { job -> job.javaClass.getDeclaredField("detail").apply { isAccessible = true }.get(job) as String }
            assertTrue("Activity keeps the last result: $details", details.any { it.startsWith(report) })
            // A long idle message is cut to one line in the strip; Activity shows it whole.
            val longMessage = "Could not open file: no app on this phone can open this kind of file, try sharing it instead"
            RecoveryActivity::class.java.getDeclaredMethod("setStatus", String::class.java, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(activity, longMessage, false)
            @Suppress("UNCHECKED_CAST")
            val jobs2 = RecoveryActivity::class.java.getDeclaredMethod("activityJobs")
                .apply { isAccessible = true }.invoke(activity) as List<Any>
            val details2 = jobs2.map { job -> job.javaClass.getDeclaredField("detail").apply { isAccessible = true }.get(job) as String }
            assertTrue("Activity shows the full idle message: $details2", details2.contains(longMessage))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun integratedDriveFolderBrowserNavigatesCreatesFoldersAndConfirmsSelection() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        val rootDir = Files.createTempDirectory("drive-ui-test-").toFile().canonicalFile
        val dbName = "drive-ui-test-${UUID.randomUUID()}.db"
        val journal = OffloadJournal(controller.get(), dbName)
        val exec = Executors.newSingleThreadExecutor()
        try {
            val activity = controller.get()
            val transport = DriveOffloadTest.LocalDriveTransport()
            val client = DriveOffload(
                initialToken = transport.validToken,
                journal = journal,
                transport = transport,
                storageAllowed = { true },
                sleepMillis = {}
            )
            val account = client.account()
            val taxes = client.createFolder("Taxes 2026", null)
            val receipts = client.createFolder("Receipts", taxes.id)

            val f = File(rootDir, "Download/bill.pdf").apply {
                parentFile?.mkdirs()
                writeBytes("invoice-pdf-bytes".toByteArray())
            }
            val item = Recovery.Item(f, "Download/bill.pdf", f.length(), f.lastModified())

            var confirmedId: String? = null
            var confirmedName: String? = null
            var confirmedMirror: Boolean? = null
            var confirmedDelete: Boolean? = null

            val dialog = DriveFlowUi.showDestinationBrowserDialog(
                activity = activity,
                account = account,
                items = listOf(item),
                extraNotes = emptyList(),
                client = client,
                journal = journal,
                ioExecutor = exec,
                initialMirror = false,
                initialPromptDelete = true
            ) { id, name, mirror, del ->
                confirmedId = id
                confirmedName = name
                confirmedMirror = mirror
                confirmedDelete = del
            }

            // Wait for background listFolders(null) to populate.
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                val dialogTexts = visibleTexts(dialog.window!!.decorView)
                if (dialogTexts.contains("Taxes 2026")) break
                Thread.sleep(20)
            }

            val dlgRoot = dialog.window!!.decorView
            measureAndLayout(dlgRoot, 700, 1400)
            val initialTexts = visibleTexts(dlgRoot)
            assertTrue("Account email visible before upload: $initialTexts", initialTexts.contains("To tester@example.com"))
            val accountLabel = collectViews(dlgRoot).filterIsInstance<TextView>().first { it.text == "To tester@example.com" }
            assertTrue("Account line must wrap, never be cut short", accountLabel.ellipsize == null && accountLabel.maxLines > 1)
            assertTrue("Root folder Taxes 2026 visible: $initialTexts", initialTexts.contains("Taxes 2026"))

            // Tap into "Taxes 2026"
            val taxesLabel = collectViews(dlgRoot).filterIsInstance<TextView>().first { it.text == "Taxes 2026" }
            (taxesLabel.parent as View).performClick()

            val deadline2 = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline2) {
                Shadows.shadowOf(activity.mainLooper).idle()
                if (visibleTexts(dlgRoot).contains("Receipts")) break
                Thread.sleep(20)
            }
            assertTrue("Subfolder Receipts visible after navigation", visibleTexts(dlgRoot).contains("Receipts"))

            // Tap into "Receipts"
            val receiptsLabel = collectViews(dlgRoot).filterIsInstance<TextView>().first { it.text == "Receipts" }
            (receiptsLabel.parent as View).performClick()
            Thread.sleep(80)
            Shadows.shadowOf(activity.mainLooper).idle()

            // Toggle "Keep source subfolders" ON
            val mirrorCheck = collectViews(dlgRoot).filterIsInstance<CheckBox>().first { it.text.contains("Keep source subfolders") }
            mirrorCheck.isChecked = true
            Shadows.shadowOf(activity.mainLooper).idle()

            val preConfirmTexts = visibleTexts(dlgRoot)
            assertTrue(
                "Destination confirmation shows nested breadcrumb & subfolders: $preConfirmTexts",
                preConfirmTexts.any { it.contains("Taxes 2026 / Receipts") && it.contains("source subfolders") }
            )

            // Confirm upload
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            Shadows.shadowOf(activity.mainLooper).idle()

            assertEquals(receipts.id, confirmedId)
            assertEquals("Taxes 2026 / Receipts", confirmedName)
            assertEquals(true, confirmedMirror)
            assertEquals(true, confirmedDelete)

            // Recent destination was recorded in DriveDestinationStore.
            val recent = DriveDestinationStore.lastDestination(activity, account.id)
            assertNotNull(recent)
            assertEquals(receipts.id, recent!!.id)
            assertEquals("Taxes 2026 / Receipts", recent.name)
        } finally {
            exec.shutdownNow()
            journal.close()
            controller.get().deleteDatabase(dbName)
            rootDir.deleteRecursively()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun sharedRecentFolderKeepsUploadOffUntilSharingIsKnownAndWarns() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        val rootDir = Files.createTempDirectory("drive-share-test-").toFile().canonicalFile
        val dbName = "drive-share-test-${UUID.randomUUID()}.db"
        val journal = OffloadJournal(controller.get(), dbName)
        val exec = Executors.newSingleThreadExecutor()
        try {
            val activity = controller.get()
            val transport = DriveOffloadTest.LocalDriveTransport()
            val client = DriveOffload(transport.validToken, journal, transport = transport, storageAllowed = { true }, sleepMillis = {})
            val account = client.account()
            val teamId = transport.seedFolder("Team share", shared = true)
            DriveDestinationStore.recordDestination(activity, account.id, teamId, "Team share")
            val f = File(rootDir, "Download/bill.pdf").apply { parentFile?.mkdirs(); writeBytes("pdf".toByteArray()) }
            val item = Recovery.Item(f, "Download/bill.pdf", f.length(), f.lastModified())
            var confirmedId: String? = null
            val dialog = DriveFlowUi.showDestinationBrowserDialog(
                activity = activity, account = account, items = listOf(item), extraNotes = emptyList(),
                client = client, journal = journal, ioExecutor = exec, initialMirror = false, initialPromptDelete = true
            ) { id, _, _, _ -> confirmedId = id }
            val dlgRoot = dialog.window!!.decorView
            val upload = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            fun waitUntil(what: String, pred: () -> Boolean) {
                val deadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadline) {
                    Shadows.shadowOf(activity.mainLooper).idle()
                    measureAndLayout(dlgRoot, 700, 1400)
                    if (pred()) return
                    Thread.sleep(20)
                }
                fail("Timed out waiting for $what: ${visibleTexts(dlgRoot)}")
            }
            fun tapChip(label: String) {
                collectViews(dlgRoot).filterIsInstance<Button>().first { it.text == label }.performClick()
                Shadows.shadowOf(activity.mainLooper).idle()
            }
            waitUntil("folder list") { visibleTexts(dlgRoot).contains("Team share") }

            // Slow lookup: the recent is chosen, but Upload stays off until sharing is known.
            val gate = java.util.concurrent.CountDownLatch(1)
            transport.folderMetaGate = gate
            tapChip("Team share")
            measureAndLayout(dlgRoot, 700, 1400)
            assertFalse("Upload must wait for the sharing check", upload.isEnabled)
            assertTrue(visibleTexts(dlgRoot).contains("Checking who can see this folder…"))
            upload.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            assertNull("Nothing uploads while sharing is unknown", confirmedId)
            gate.countDown()
            transport.folderMetaGate = null
            waitUntil("shared warning") { visibleTexts(dlgRoot).any { it.startsWith(DriveFlowUi.SHARED_DEST_NOTE) } }
            assertTrue("Upload allowed once the sharing is known and shown", upload.isEnabled)

            // Failed lookup: Upload stays off with a plain reason; Refresh retries.
            tapChip("My Drive")
            transport.failFolderMetaIds.add(teamId)
            tapChip("Team share")
            waitUntil("failed check") { visibleTexts(dlgRoot).contains(DriveFlowUi.SHARING_CHECK_FAILED_NOTE) }
            assertFalse("Upload stays off when sharing could not be checked", upload.isEnabled)
            transport.failFolderMetaIds.clear()
            tapChip("Refresh")
            waitUntil("shared warning after retry") { visibleTexts(dlgRoot).any { it.startsWith(DriveFlowUi.SHARED_DEST_NOTE) } }
            assertTrue(upload.isEnabled)
            upload.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            assertEquals(teamId, confirmedId)

            // The default Offloads shortcut gets the same gate: it already exists, was shared in Drive, and is not a recent.
            val offloads = client.ensureDefaultOffloadRoot()
            transport.setFolderShared(offloads.id, true)
            confirmedId = null
            val dialog2 = DriveFlowUi.showDestinationBrowserDialog(
                activity = activity, account = account, items = listOf(item), extraNotes = emptyList(),
                client = client, journal = journal, ioExecutor = exec, initialMirror = false, initialPromptDelete = true
            ) { id, _, _, _ -> confirmedId = id }
            val root2 = dialog2.window!!.decorView
            val upload2 = dialog2.getButton(AlertDialog.BUTTON_POSITIVE)
            val deadline2 = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline2) {
                Shadows.shadowOf(activity.mainLooper).idle()
                measureAndLayout(root2, 700, 1400)
                if (visibleTexts(root2).contains(DriveOffload.OFFLOAD_ROOT_FOLDER)) break
                Thread.sleep(20)
            }
            transport.failFolderMetaIds.add(offloads.id)
            collectViews(root2).filterIsInstance<Button>().first { it.text == DriveOffload.OFFLOAD_ROOT_FOLDER }.performClick()
            val deadline3 = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline3) {
                Shadows.shadowOf(activity.mainLooper).idle()
                measureAndLayout(root2, 700, 1400)
                if (visibleTexts(root2).contains(DriveFlowUi.SHARING_CHECK_FAILED_NOTE)) break
                Thread.sleep(20)
            }
            assertTrue("Failed check on the Offloads shortcut is shown: ${visibleTexts(root2)}", visibleTexts(root2).contains(DriveFlowUi.SHARING_CHECK_FAILED_NOTE))
            assertFalse("Upload stays off for the Offloads shortcut until sharing is known", upload2.isEnabled)
            transport.failFolderMetaIds.clear()
            collectViews(root2).filterIsInstance<Button>().first { it.text == "Refresh" }.performClick()
            val deadline4 = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline4) {
                Shadows.shadowOf(activity.mainLooper).idle()
                measureAndLayout(root2, 700, 1400)
                if (visibleTexts(root2).any { it.startsWith(DriveFlowUi.SHARED_DEST_NOTE) }) break
                Thread.sleep(20)
            }
            assertTrue("Shared Offloads folder warns: ${visibleTexts(root2)}", visibleTexts(root2).any { it.startsWith(DriveFlowUi.SHARED_DEST_NOTE) })
            assertTrue(upload2.isEnabled)
            dialog2.dismiss()
        } finally {
            exec.shutdownNow()
            journal.close()
            controller.get().deleteDatabase(dbName)
            rootDir.deleteRecursively()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun uploadSelectionReleasesBusyBeforeAuthorizationAndOpensFolderBrowserRepeatedly() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        val dbName = "drive-auth-ui-${UUID.randomUUID()}.db"
        val journal = OffloadJournal(controller.get(), dbName)
        try {
            val activity = controller.get()
            val transport = DriveOffloadTest.LocalDriveTransport()
            transport.seedFolder("Backups 2026", null)
            val authCalls = AtomicInteger(0)

            activity.driveAuthOverrideForTest = { deliverToken ->
                authCalls.incrementAndGet()
                deliverToken(transport.validToken)
            }
            activity.driveClientFactoryForTest = { token ->
                DriveOffload(
                    initialToken = token,
                    journal = journal,
                    transport = transport,
                    storageAllowed = { true },
                    sleepMillis = {}
                )
            }

            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Files") }

            // Navigate Files -> Documents -> select alpha_small.txt
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Files" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Documents") }
            val docsLabel = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Documents" }
            var clickable: View? = docsLabel
            while (clickable != null && !clickable.isClickable) clickable = clickable.parent as? View
            clickable!!.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("alpha_small.txt") }

            val check = collectViews(decor).filterIsInstance<CheckBox>().first { it.contentDescription == "Select alpha_small.txt" }
            check.isChecked = true
            waitForText(activity, decor, 720, 1600) { it.contains("Upload") }

            // Attempt 1: Tap Upload -> preflight finishes -> busy releases -> driveAuthorize runs -> folder browser opens.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Upload" }.performClick()
            val deadline1 = System.currentTimeMillis() + 5_000L
            var browserDlg1: AlertDialog? = null
            while (System.currentTimeMillis() < deadline1) {
                Shadows.shadowOf(activity.mainLooper).idle()
                val latest = ShadowAlertDialog.getLatestAlertDialog()
                if (latest != null && latest.isShowing) {
                    val t = visibleTexts(latest.window!!.decorView)
                    if (t.contains("Backups 2026")) {
                        browserDlg1 = latest
                        break
                    }
                }
                Thread.sleep(25)
            }
            assertEquals("Expected authorization to be reached on first upload attempt", 1, authCalls.get())
            assertNotNull("Expected Google Drive destination browser dialog on first attempt", browserDlg1)
            val statusAfter1 = visibleTexts(decor)
            assertFalse("Must not stall with busy message: $statusAfter1", statusAfter1.any { it.contains("Wait for the current task") })
            browserDlg1!!.dismiss()
            Shadows.shadowOf(activity.mainLooper).idle()

            // Attempt 2: Repeat Upload tap -> must also reach authorization and open the browser cleanly.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Upload" }.performClick()
            val deadline2 = System.currentTimeMillis() + 5_000L
            var browserDlg2: AlertDialog? = null
            while (System.currentTimeMillis() < deadline2) {
                Shadows.shadowOf(activity.mainLooper).idle()
                val latest = ShadowAlertDialog.getLatestAlertDialog()
                if (latest != null && latest != browserDlg1 && latest.isShowing) {
                    val t = visibleTexts(latest.window!!.decorView)
                    if (t.contains("Backups 2026")) {
                        browserDlg2 = latest
                        break
                    }
                }
                Thread.sleep(25)
            }
            assertEquals("Expected authorization to be reached on repeated upload attempt", 2, authCalls.get())
            assertNotNull("Expected Google Drive destination browser dialog on repeated attempt", browserDlg2)
            browserDlg2!!.dismiss()
        } finally {
            journal.close()
            controller.get().deleteDatabase(dbName)
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun driveFolderBrowserPreventsQuickNavigationDuringFolderCreationAndReleasesControls() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        val rootDir = Files.createTempDirectory("drive-create-guard-").toFile().canonicalFile
        val dbName = "drive-create-guard-${UUID.randomUUID()}.db"
        val journal = OffloadJournal(controller.get(), dbName)
        val exec = Executors.newCachedThreadPool()
        try {
            val activity = controller.get()
            val transport = DriveOffloadTest.LocalDriveTransport()
            val client = DriveOffload(
                initialToken = transport.validToken,
                journal = journal,
                transport = transport,
                storageAllowed = { true },
                sleepMillis = {}
            )
            val account = client.account()
            val recentFolder = client.createFolder("Recent Vault", null)
            DriveDestinationStore.recordDestination(activity, account.id, recentFolder.id, recentFolder.name)

            val f = File(rootDir, "Download/doc.pdf").apply {
                parentFile?.mkdirs()
                writeBytes("doc-bytes".toByteArray())
            }
            val item = Recovery.Item(f, "Download/doc.pdf", f.length(), f.lastModified())

            val dialog = DriveFlowUi.showDestinationBrowserDialog(
                activity = activity,
                account = account,
                items = listOf(item),
                extraNotes = emptyList(),
                client = client,
                journal = journal,
                ioExecutor = exec,
                initialMirror = false,
                initialPromptDelete = false
            ) { _, _, _, _ -> }

            val dlgRoot = dialog.window!!.decorView
            val readyDeadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < readyDeadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                val newBtn = collectViews(dlgRoot).filterIsInstance<Button>().firstOrNull { it.text == "+ New folder" }
                if (newBtn != null && newBtn.isEnabled) break
                Thread.sleep(20)
            }

            // Nothing is pre-selected: a recent folder is offered, never chosen for you.
            assertTrue(visibleTexts(dlgRoot).contains("Destination: not chosen yet"))
            assertFalse("Upload waits for a chosen folder", dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
            collectViews(dlgRoot).filterIsInstance<Button>().first { it.text == "Recent Vault" }.performClick()
            val recentDeadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < recentDeadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                val newBtn = collectViews(dlgRoot).filterIsInstance<Button>().firstOrNull { it.text == "+ New folder" }
                if (newBtn != null && newBtn.isEnabled) break
                Thread.sleep(20)
            }
            assertEquals("Upload to Recent Vault", dialog.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())

            // Pause folder creation mid-flight to simulate tapping My Drive / recent chip during creation.
            val enteredCreate = CountDownLatch(1)
            val releaseCreate = CountDownLatch(1)
            transport.onFolderCreateHook = {
                enteredCreate.countDown()
                releaseCreate.await(5, TimeUnit.SECONDS)
            }

            // Open "+ New folder" dialog and submit "Photos 2026".
            collectViews(dlgRoot).filterIsInstance<Button>().first { it.text == "+ New folder" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val createDlg = ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull("Expected New Drive folder dialog", createDlg)
            val createInput = collectViews(createDlg!!.window!!.decorView).filterIsInstance<EditText>().first()
            createInput.setText("Photos 2026")
            createDlg.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            Shadows.shadowOf(activity.mainLooper).idle()

            assertTrue("Expected folder creation API call to be in flight", enteredCreate.await(5, TimeUnit.SECONDS))
            Shadows.shadowOf(activity.mainLooper).idle()

            // While creating, Upload now, + New folder, Refresh, My Drive chip, and Recent Vault chip must be disabled/guarded.
            val myDriveChip = collectViews(dlgRoot).filterIsInstance<Button>().first { it.text == "My Drive" }
            val recentChip = collectViews(dlgRoot).filterIsInstance<Button>().first { it.text == "Recent Vault" }
            val newFolderBtn = collectViews(dlgRoot).filterIsInstance<Button>().first { it.text == "+ New folder" }
            val refreshBtn = collectViews(dlgRoot).filterIsInstance<Button>().first { it.text == "Refresh" }
            val uploadBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)

            assertFalse("My Drive chip must be disabled during folder creation", myDriveChip.isEnabled)
            assertFalse("Recent chip must be disabled during folder creation", recentChip.isEnabled)
            assertFalse("New folder must be disabled during folder creation", newFolderBtn.isEnabled)
            assertFalse("Refresh must be disabled during folder creation", refreshBtn.isEnabled)
            assertFalse("Upload now must be disabled during folder creation", uploadBtn.isEnabled)

            // Even a forced click on quick chips while creating must not supersede creation or wedge controls.
            myDriveChip.callOnClick()
            recentChip.callOnClick()
            Shadows.shadowOf(activity.mainLooper).idle()

            // Complete folder creation -> all controls must re-enable cleanly with the new folder selected!
            releaseCreate.countDown()
            val doneDeadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < doneDeadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                if (uploadBtn.isEnabled && visibleTexts(dlgRoot).any { it.contains("Photos 2026") }) break
                Thread.sleep(20)
            }
            assertTrue("Upload now must be re-enabled after folder creation", uploadBtn.isEnabled)
            assertTrue("New folder must be re-enabled after folder creation", newFolderBtn.isEnabled)
            assertTrue("Refresh must be re-enabled after folder creation", refreshBtn.isEnabled)
            assertTrue("My Drive chip must be re-enabled after folder creation", collectViews(dlgRoot).filterIsInstance<Button>().first { it.text == "My Drive" }.isEnabled)
            assertTrue("Created folder should be selected", visibleTexts(dlgRoot).any { it.contains("Destination: Recent Vault / Photos 2026") })
            dialog.dismiss()
        } finally {
            exec.shutdownNow()
            journal.close()
            controller.get().deleteDatabase(dbName)
            rootDir.deleteRecursively()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun findExistingDriveFolderByNameSelectsItAndUploadsCopy() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        val dbName = "drive-picker-ui-${UUID.randomUUID()}.db"
        val journal = OffloadJournal(controller.get(), dbName)
        try {
            val activity = controller.get()
            val transport = DriveOffloadTest.LocalDriveTransport()
            val parentFolderId = transport.seedFolder("Paperwork")
            val existingFolderId = transport.seedFolder("Taxes Preexisting", parentFolderId)

            DriveTransferService.clientFactory = { req, serviceJournal ->
                DriveOffload(
                    initialToken = req.token,
                    journal = serviceJournal,
                    tokenRefresher = req.tokenRefresher,
                    transport = transport,
                    storageAllowed = { true },
                    sleepMillis = {}
                )
            }
            activity.driveClientFactoryForTest = { token ->
                DriveOffload(
                    initialToken = token,
                    journal = journal,
                    transport = transport,
                    storageAllowed = { true },
                    sleepMillis = {}
                )
            }
            activity.driveAuthOverrideForTest = { deliver -> deliver(transport.validToken) }

            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Files") }

            // Select alpha_small.txt and tap Upload.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Files" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Documents") }
            val docsLabel = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Documents" }
            var clickable: View? = docsLabel
            while (clickable != null && !clickable.isClickable) clickable = clickable.parent as? View
            clickable!!.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("alpha_small.txt") }

            collectViews(decor).filterIsInstance<CheckBox>().first { it.contentDescription == "Select alpha_small.txt" }.isChecked = true
            waitForText(activity, decor, 720, 1600) { it.contains("Upload") }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Upload" }.performClick()

            // Wait for folder browser to open with the folder-name search box.
            var browserDlg: AlertDialog? = null
            val openDeadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < openDeadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                val latest = ShadowAlertDialog.getLatestAlertDialog()
                if (latest != null && latest.isShowing && collectViews(latest.window!!.decorView).any { it is EditText && it.hint == DriveFlowUi.FIND_HINT }) {
                    browserDlg = latest
                    break
                }
                Thread.sleep(25)
            }
            assertNotNull("Expected destination browser with the Drive folder search box", browserDlg)

            assertFalse("A stray tap beside the upload window must not close it", Shadows.shadowOf(browserDlg).isCancelableOnTouchOutside)
            val dlgRoot = browserDlg!!.window!!.decorView
            // Folders made outside the app are listed at once (full Drive access, no Google picker).
            waitForText(activity, dlgRoot, 700, 1400) { it.contains("Paperwork") }
            assertFalse("Upload stays off until a folder is chosen", browserDlg.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
            assertTrue(visibleTexts(dlgRoot).contains("Destination: not chosen yet"))

            val findInput = collectViews(dlgRoot).filterIsInstance<EditText>().first { it.hint == DriveFlowUi.FIND_HINT }
            val findBtn = collectViews(dlgRoot).filterIsInstance<Button>().first { it.text == "Find" }
            assertTrue("Find button meets 40dp height (${findBtn.height}px)", findBtn.height >= 80)
            assertTrue("Search box meets 40dp height (${findInput.height}px)", findInput.height >= 80)

            // An empty search asks for a name and changes nothing.
            findBtn.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            assertNotNull(findInput.error)
            assertFalse(browserDlg.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)

            // Search by part of the name finds the nested folder, labelled with where it sits.
            findInput.setText("taxes")
            findBtn.performClick()
            waitForText(activity, dlgRoot, 700, 1400) { it.contains("in Paperwork") }
            assertTrue(visibleTexts(dlgRoot).contains("Search results"))
            assertEquals("Back", collectViews(dlgRoot).filterIsInstance<Button>().first { it.text == "Back" }.text.toString())
            assertFalse("Search alone chooses nothing", browserDlg.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)

            // Refresh re-reads Drive: a folder made elsewhere after the first search shows up.
            transport.seedFolder("Taxes added elsewhere")
            collectViews(dlgRoot).filterIsInstance<Button>().first { it.text == "Refresh" }.performClick()
            waitForText(activity, dlgRoot, 700, 1400) { it.contains("Taxes added elsewhere") }

            // A search with no hits says so plainly.
            findInput.setText("zzz-none")
            findBtn.performClick()
            waitForText(activity, dlgRoot, 700, 1400) { texts -> texts.any { it.startsWith("No Drive folder name contains") } }

            findInput.setText("taxes")
            findBtn.performClick()
            waitForText(activity, dlgRoot, 700, 1400) { it.contains("in Paperwork") }
            val resultLabel = collectViews(dlgRoot).filterIsInstance<TextView>().first { it.text == "Taxes Preexisting" }
            var resultRow: View? = resultLabel
            while (resultRow != null && !resultRow.isClickable) resultRow = resultRow.parent as? View
            resultRow!!.performClick()
            val pickedDeadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < pickedDeadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                measureAndLayout(dlgRoot, 700, 1400)
                if (visibleTexts(dlgRoot).any { it.contains("Destination: Taxes Preexisting") }) break
                Thread.sleep(25)
            }
            val afterPickTexts = visibleTexts(dlgRoot)
            assertTrue("Selected destination must show Taxes Preexisting: $afterPickTexts", afterPickTexts.any { it.contains("Destination: Taxes Preexisting") })
            assertTrue("Breadcrumb marks the unknown path above a searched folder: $afterPickTexts", afterPickTexts.contains("… › Taxes Preexisting"))
            assertEquals("Upload to Taxes Preexisting", browserDlg.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
            assertEquals("Search box clears once a folder is chosen", "", findInput.text.toString())
            assertEquals("Found folder saved in recents", existingFolderId, DriveDestinationStore.lastDestination(activity, "acct-1")?.id)

            // Confirm Upload now -> verify DriveTransferService intent carries exact destination and runs upload cleanly.
            browserDlg.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            Shadows.shadowOf(activity.mainLooper).idle()

            val startIntent = Shadows.shadowOf(activity.application).nextStartedService
            assertNotNull("Expected DriveTransferService start intent after confirming picked folder", startIntent)
            // The uploaded file leaves the selection, so the bar does not follow you back into Files.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Files" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)
            assertFalse(
                "Selection bar must be gone after the upload starts: ${visibleTexts(decor)}",
                collectViews(decor).any { it is Button && it.contentDescription == "Clear selection" && it.isShown }
            )
            val svcController = Robolectric.buildService(DriveTransferService::class.java, startIntent)
                .create()
                .startCommand(0, 1)
            val runDeadline = System.currentTimeMillis() + 10_000L
            while (DriveTransferService.isRunning() && System.currentTimeMillis() < runDeadline) {
                Thread.sleep(20)
            }
            assertFalse(DriveTransferService.isRunning())
            val result = DriveTransferService.state.lastResult!!
            assertEquals(1, result.verified)
            assertEquals(0, result.failed)

            val serviceJournal = OffloadJournal(activity)
            try {
                val receipt = serviceJournal.allReceipts().first { it.path == "Documents/alpha_small.txt" }
                assertEquals(existingFolderId, receipt.destFolderId)
                assertEquals(existingFolderId, transport.storedParent(receipt.remote))
                assertTrue("Local original file must remain untouched", File(tempStorageRoot, "Documents/alpha_small.txt").exists())
            } finally {
                serviceJournal.close()
                svcController.destroy()
            }
        } finally {
            journal.close()
            controller.get().deleteDatabase(dbName)
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun transfersShowTheFileBeingSentAsUploadingNotPausedOrWaiting() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        fun item(path: String) = Recovery.Item(File(tempStorageRoot, path), path, 1_000L, 0L)
        fun entry(path: String) = OffloadJournal.Entry(
            account = "acct-1", path = path, bytes = 1_000L, modified = 0L, sha = "", remote = "", session = "s",
            verified = false, removed = false, status = OffloadJournal.Status.UPLOADING, bytesUploaded = 400L
        )
        val live = DriveTransferService.ProgressState(
            running = true,
            currentIndex = 1,
            totalItems = 2,
            currentFileName = "big.zip",
            jobTargets = listOf(DriveOffload.TransferTarget(item("Download/big.zip")), DriveOffload.TransferTarget(item("Download/next.zip")))
        )
        val parent = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        DriveFlowUi.renderTransfersPage(
            activity = activity, parent = parent, live = live, driveAccount = null,
            receipts = listOf(entry("Download/big.zip"), entry("Download/next.zip"), entry("Download/old.zip")),
            selectedCount = 0, limit = 10,
            onConnectAccount = {}, onUploadSelected = {}, onResumeEntries = {}, onRemovePending = {},
            onConfirmRemoval = {}, onOpenInDrive = {}, onClearRemoved = {}, onLoadMore = {}
        )
        measureAndLayout(parent, 720, 4000)
        val texts = visibleTexts(parent)
        assertTrue("Current file reads Uploading: $texts", texts.contains("Uploading"))
        assertTrue("Rest of the batch reads Up next: $texts", texts.contains("Up next"))
        assertEquals("Only the interrupted older upload reads Paused: $texts", 1, texts.count { it == "Paused" })
        // Waiting counts next.zip and old.zip, never the file being sent.
        val waitingIdx = texts.indexOf("Waiting")
        assertEquals("2", texts[waitingIdx - 1])
        // Resume and Remove only for the older row; the live batch has none.
        assertEquals(1, collectViews(parent).count { it is Button && it.text == "Resume" })
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun oldFileListPlanForAFolderGoalOffersAFreeRebuildAndCountsFilesChecked() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val goal = "Find all of my old Orion Atlas project folders, don't show all individual files, just the folders"
        val planId = "old-plan"
        val actions = (1..3).map { n ->
            GoalPlanStore.PlanAction(
                planId = planId, ordinal = n, title = "Move", actionType = GoalPlanStore.ActionType.MOVE,
                targetDir = "Documents/Orion Atlas", newName = "", topic = "Orion Atlas", projectTag = "Orion Atlas",
                sourcePath = "Download/Orion Atlas $n/notes_$n.md", sourceBytes = 100L, sourceModified = 0L,
                evidence = "", uncertainty = "", confidence = GoalPlanStore.Confidence.HIGH, sourceBatch = 0
            )
        }
        val plan = GoalPlanStore.PlanRecord(
            id = planId, goalText = goal, scopeFolder = "Download", modelId = Haiku.ClaudeModel.HAIKU.id, usedAi = false,
            status = GoalPlanStore.PlanStatus.READY, totalCatalogFiles = 219_420, candidateFiles = 3, analyzedFiles = 3,
            indexedFiles = 0, reusedIntelFiles = 0, batchCount = 0, batchesCompleted = 0, coverageSummary = "",
            aiSummary = "", aiUsageSummary = "", actions = actions
        )
        var rebuilt: Pair<String, String>? = null
        val container = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        GoalPlanUi.render(
            activity = activity, container = container, activePlan = plan, savedPlans = listOf(plan), draftGoal = "",
            scopeFolder = "", knownFolders = emptyList(), selectedModel = Haiku.ClaudeModel.HAIKU, apiKeyConfigured = false,
            intelCount = 0, busy = false,
            callbacks = GoalPlanUi.Callbacks(
                onDraftGoalChanged = {}, onScopeChanged = {}, onModelChanged = {}, onBuildLocalPlan = { _, _ -> },
                onOpenPlan = {}, onClosePlan = {}, onDeletePlan = {}, onRefineWithClaude = { _, _ -> }, onUpdateAction = {},
                onToggleGroup = { _, _, _ -> }, onApplyApproved = {}, onOpenSettings = {},
                onEditGoal = { id, text -> rebuilt = id to text }
            )
        )
        measureAndLayout(container, 720, 4000)
        val texts = visibleTexts(container)
        // "Files checked" is every file in scope, not the 3 matches ("3 of 219,420" read as 3 checked).
        assertTrue("Files checked shows the scope total: $texts", texts.contains("219,420"))
        assertTrue("Listed rows are said as in the plan: $texts", texts.any { it.startsWith("3 in plan") })
        val rebuild = collectViews(container).filterIsInstance<Button>().first { it.text == "Rebuild as folders (\$0)" }
        rebuild.performClick()
        assertEquals(planId to goal, rebuilt)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun largestFilesShowMoreScrollsToTheRowsItAdded() {
        // More than one page (160) of files, each a different size so the order is fixed.
        (1..200).forEach { n -> File(tempStorageRoot, "Bulk/bulk_$n.bin").apply { parentFile?.mkdirs(); writeBytes(ByteArray(10 + n)) } }
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Rescan storage") && it.contains("Largest files") }
            clickRow(decor, "Largest files")
            waitForText(activity, decor, 720, 1600) { texts -> texts.any { it.startsWith("Show more ·") } }
            val list = collectViews(decor).filterIsInstance<ListView>().first { it.visibility == View.VISIBLE }
            assertEquals(0, list.firstVisiblePosition)
            collectViews(decor).filterIsInstance<Button>().first { it.text.startsWith("Show more ·") }.performClick()
            // All 203 files fit in the next page, so the button goes away once they are in.
            waitForText(activity, decor, 720, 1600) { texts -> texts.none { it.startsWith("Show more") || it.startsWith("Loading more") } }
            // Two more frames: the list moves on the pass after the new rows are laid out.
            repeat(2) {
                Shadows.shadowOf(activity.mainLooper).idle()
                measureAndLayout(decor, 720, 1600)
            }
            val shown = collectViews(decor).filterIsInstance<ListView>().first { it.visibility == View.VISIBLE }
            assertTrue("The list should jump to the new rows, not stay at the top (first=${shown.firstVisiblePosition})", shown.firstVisiblePosition >= 150)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun settingsKeepsOnlyTheClaudeKeyAndLeavesTheModelChoiceToTheGoalPlanner() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Storage") }

            collectViews(decor).filterIsInstance<Button>().first { it.contentDescription == "Settings" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()

            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull("Settings dialog should open", dialog)
            val dlgRoot = dialog!!.window!!.decorView
            measureAndLayout(dlgRoot, 700, 1600)

            val texts = visibleTexts(dlgRoot)
            assertFalse("No model chips in Settings: $texts", texts.any { it.startsWith("Haiku · ") || it.startsWith("Sonnet · ") || it.startsWith("Opus · ") })
            assertTrue("Key controls stay in Settings: $texts", texts.contains("Get API key"))
            assertTrue("Settings points to where the model is picked: $texts", texts.any { it.contains("Goal planner") })
            assertEquals(Haiku.ClaudeModel.HAIKU, ApiKeyStore(activity).selectedModel())
            dialog.dismiss()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun goalPlannerBuildsEditableLocalPlanAppliesSafelyAndPersistsAcrossRestart() {
        File(tempStorageRoot, "Download/tax_w2_2026.txt").apply {
            parentFile?.mkdirs()
            writeText("IRS W2 Wage and Tax Statement 2026")
        }
        File(tempStorageRoot, "Pictures/tax_receipt_2026.txt").apply {
            parentFile?.mkdirs()
            writeText("Tax deductible business expense receipt 2026")
        }

        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Goal planner") }

            // Open Goal planner from Storage screen
            val gpLabel = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Goal planner" }
            var rowView: View? = gpLabel
            while (rowView != null && !rowView.isClickable) rowView = rowView.parent as? View
            assertNotNull("Goal planner row must be clickable", rowView)
            rowView!!.performClick()

            val composerTexts = waitForText(activity, decor, 720, 1600) { it.contains("Build local plan ($0)") }
            assertTrue("Local-first $0 CTA visible: $composerTexts", composerTexts.contains("Build local plan ($0)"))
            assertTrue("Model selector visible in Goal planner: $composerTexts", composerTexts.any { it.startsWith("Haiku ~$") })
            assertTrue("All four presets must be exposed: $composerTexts",
                composerTexts.containsAll(listOf("Organize docs", "Recover space", "Archive media", "Find duplicates")))

            // Enter natural-language goal and run local-first analysis ($0)
            val goalField = collectViews(decor).filterIsInstance<EditText>().first { it.contentDescription == "File management goal" }
            goalField.setText("Gather tax documents across folders into Documents/Taxes 2026")
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Build local plan ($0)" }.performClick()

            val planTexts = waitForText(activity, decor, 720, 1600) { texts ->
                texts.contains("tax_w2_2026.txt") && texts.contains("tax_receipt_2026.txt") && texts.any { it.startsWith("Review & apply") }
            }
            assertTrue("Cross-folder W2 shown: $planTexts", planTexts.contains("tax_w2_2026.txt"))
            assertTrue("Cross-folder receipt shown: $planTexts", planTexts.contains("tax_receipt_2026.txt"))
            val proposedIdx = planTexts.indexOfFirst { it.startsWith("Proposed actions (") }
            val refinementIdx = planTexts.indexOf("Optional Claude refinement")
            assertTrue("Actual proposed actions must appear before optional paid refinement: $planTexts",
                proposedIdx >= 0 && refinementIdx > proposedIdx)
            assertTrue("Target folder shown: $planTexts", planTexts.any { it.contains("Documents/Taxes 2026") })
            // Rows are compact: Why and Note open with a tap on the row.
            assertFalse("Why stays folded until asked: $planTexts", planTexts.any { it.startsWith("Why:") })
            var whyRow: View? = collectViews(decor).first { it.contentDescription?.startsWith("Show why for") == true }
            while (whyRow != null && !whyRow.isClickable) whyRow = whyRow.parent as? View
            whyRow!!.performClick()
            val openTexts = waitForText(activity, decor, 720, 1600) { texts -> texts.any { it.startsWith("Why:") } }
            assertTrue("Evidence shown: $openTexts", openTexts.any { it.startsWith("Why:") })
            assertTrue("Uncertainty shown: $openTexts", openTexts.any { it.startsWith("Note:") })

            // Edit the first action's destination folder inline and verify it updates
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Edit action" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val editDlg = ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull("Edit action dialog should open", editDlg)
            val destField = collectViews(editDlg!!.window!!.decorView).filterIsInstance<EditText>().first { it.visibility == View.VISIBLE }
            destField.setText("Documents/Taxes 2026/Edited")
            editDlg.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            val editedTexts = waitForText(activity, decor, 720, 1600) { texts ->
                texts.any { it.contains("Documents/Taxes 2026/Edited") }
            }
            assertTrue("Edited target folder reflected in plan: $editedTexts", editedTexts.any { it.contains("Documents/Taxes 2026/Edited") })

            // Tap Review & apply -> confirm dialog -> verify files move safely on disk
            collectViews(decor).filterIsInstance<Button>().first { it.text.startsWith("Review & apply") }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val confirmDlg = ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull("Approval confirmation dialog must appear before executing", confirmDlg)
            confirmDlg!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

            val completedTexts = waitForText(activity, decor, 720, 1600) { texts ->
                texts.any { it.contains("Plan completed") || it.contains("Completed") }
            }
            assertTrue("Completed state shown after execution: $completedTexts", completedTexts.any { it.contains("Completed") })
            assertTrue(
                "Both tax files moved safely to their approved destinations",
                (File(tempStorageRoot, "Documents/Taxes 2026/Edited/tax_w2_2026.txt").isFile || File(tempStorageRoot, "Documents/Taxes 2026/tax_w2_2026.txt").isFile) &&
                    (File(tempStorageRoot, "Documents/Taxes 2026/Edited/tax_receipt_2026.txt").isFile || File(tempStorageRoot, "Documents/Taxes 2026/tax_receipt_2026.txt").isFile)
            )
            assertFalse("Original W2 moved away from Download", File(tempStorageRoot, "Download/tax_w2_2026.txt").exists())

            // Simulate restart via savedInstanceState & new Activity -> completed plan persists!
            val savedBundle = android.os.Bundle()
            controller.saveInstanceState(savedBundle).pause().stop().destroy()

            val restarted = Robolectric.buildActivity(RecoveryActivity::class.java).create(savedBundle).also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
            try {
                val rAct = restarted.get()
                val rDecor = rAct.window.decorView
                val rTexts = waitForText(rAct, rDecor, 720, 1600) { texts ->
                    texts.any { it.contains("Gather tax documents") } && texts.any { it.contains("Completed") }
                }
                assertTrue("Persisted goal plan restored across restart: $rTexts", rTexts.any { it.contains("Gather tax documents") })
                assertTrue("Persisted Completed status restored across restart: $rTexts", rTexts.any { it.contains("Completed") })
            } finally {
                restarted.pause().stop().destroy()
            }
        } catch (t: Throwable) {
            runCatching { controller.pause().stop().destroy() }
            throw t
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w310dp-h760dp-xhdpi")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // real text widths, so ellipsizing is real
    fun deleteRowsShowWhereEachSameNamedCopyIsWithoutOpeningWhy() {
        // Made-up names; nothing here comes from a real phone. Same name, same size, and folders that
        // differ only at the start of a long shared tail: the start must still be visible on the cover.
        val tail = "Archive/Shared/Clients/Quarterly reports/Final versions"
        listOf("Download/$tail", "Documents/$tail").forEach { dir ->
            File(tempStorageRoot, "$dir/zephyr_notes.txt").apply {
                parentFile?.mkdirs()
                writeText("Zephyr project notes")
            }
        }
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 620, 1520) { it.contains("Goal planner") }
            var row: View? = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Goal planner" }
            while (row != null && !row.isClickable) row = row.parent as? View
            row!!.performClick()
            waitForText(activity, decor, 620, 1520) { it.contains("Build local plan ($0)") }
            collectViews(decor).filterIsInstance<EditText>().first { it.contentDescription == "File management goal" }
                .setText("Find old Zephyr project files and delete them")
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Build local plan ($0)" }.performClick()
            val texts = waitForText(activity, decor, 620, 1520) { t -> t.count { it == "zephyr_notes.txt" } >= 2 }
            assertFalse("Why stays folded: $texts", texts.any { it.startsWith("Why:") })
            val sources = collectViews(decor).filterIsInstance<TextView>()
                .filter { it.contentDescription?.startsWith("Delete source ") == true }
            assertEquals("Both copies listed", 2, sources.size)
            listOf("Download", "Documents").forEach { top ->
                val label = sources.firstOrNull { it.text.startsWith("In /$top/$tail · ") }
                assertNotNull("Full folder of the $top copy on its row: ${sources.map { it.text }}", label)
                assertTrue("Delete folder may wrap but is never cut", label!!.maxLines == Int.MAX_VALUE && label.ellipsize == null)
                val layout = label.layout
                assertNotNull("Row was laid out", layout)
                // Every character fits on screen: no line is ellipsized and nothing is clipped by maxLines.
                assertTrue("Folder must not be cut at cover width", (0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
                assertEquals(label.text.length, layout.getLineEnd(layout.lineCount - 1))
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun goalPlanEditsItsGoalShowsClaudeWorkWhenTappedAndKeepsAPartialClaudeReply() {
        // Made-up project name; nothing here comes from a real phone.
        (1..4).forEach { n ->
            File(tempStorageRoot, "Download/zephyr_part_$n.txt").apply {
                parentFile?.mkdirs()
                writeText("Zephyr project notes part $n")
            }
        }
        ApiKeyStore.keyOverrideForTest = "sk-ant-test"
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Goal planner") }
            var row: View? = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Goal planner" }
            while (row != null && !row.isClickable) row = row.parent as? View
            row!!.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Build local plan ($0)") }
            collectViews(decor).filterIsInstance<EditText>().first { it.contentDescription == "File management goal" }
                .setText("Find my old Zephyr project files and delete them")
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Build local plan ($0)" }.performClick()
            val planTexts = waitForText(activity, decor, 720, 1600) { it.any { t -> t.startsWith("Proposed actions (") } && it.contains("Edit goal") }
            assertTrue("Plan offers Edit goal: $planTexts", planTexts.contains("Edit goal"))
            assertFalse("Delete plan never says it only finds files: $planTexts", planTexts.any { it.contains("only finds files") })
            if (planTexts.any { it == "Delete" }) {
                assertTrue("Unchecked deletes are called unchecked: $planTexts", planTexts.contains("Nothing checked yet"))
            }

            // 1) Edit the goal: the plan is rebuilt for the new words and the old plan is replaced.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Edit goal" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val editDlg = ShadowAlertDialog.getLatestAlertDialog()!!
            collectViews(editDlg.window!!.decorView).filterIsInstance<EditText>().first { it.contentDescription == "Goal" }
                .setText("Find old Zephyr project files and delete them")
            editDlg.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            val rebuilt = waitForText(activity, decor, 720, 1600) { it.contains("Find old Zephyr project files and delete them") }
            assertTrue("Plan shows the edited goal: $rebuilt", rebuilt.contains("Find old Zephyr project files and delete them"))
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val plans = GoalPlanStore(ctx).let { st -> st.listPlans().also { st.close() } }
            assertEquals("Edited goal replaces the old plan: ${plans.map { it.goalText }}", 1, plans.size)

            // 2) A paid batch: the picker approves once; while Claude works, tapping the strip shows that work.
            activity.haikuTransportForTest = object : Haiku.Transport {
                override fun post(url: String, apiKey: String, payload: String): Pair<Int, String> {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    val inner = org.json.JSONObject().put("summary", "One file clearly matches.").put(
                        "proposals", org.json.JSONArray().put(
                            org.json.JSONObject().put("title", "Zephyr notes").put("action", "DELETE").put("targetDir", "")
                                .put("newName", "").put("topic", "Zephyr").put("projectTag", "zephyr")
                                .put("evidence", "Text names the project.").put("uncertainty", "Check first.")
                                .put("confidence", "HIGH").put("refs", org.json.JSONArray().put(1))
                        )
                    ).toString()
                    return 200 to org.json.JSONObject().put("stop_reason", "end_turn")
                        .put("content", org.json.JSONArray().put(org.json.JSONObject().put("type", "text").put("text", inner)))
                        .put("usage", org.json.JSONObject().put("input_tokens", 500).put("output_tokens", 80)).toString()
                }
            }
            waitForText(activity, decor, 720, 1600) { it.contains("Refine with Claude (Batch 1)") }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Refine with Claude (Batch 1)" }.performClick()
            val picker = run {
                val deadline = System.currentTimeMillis() + 5_000L
                var d: AlertDialog? = null
                while (System.currentTimeMillis() < deadline) {
                    Shadows.shadowOf(activity.mainLooper).idle()
                    d = ShadowAlertDialog.getLatestAlertDialog()
                    if (d != null && d.isShowing && visibleTexts(d.window!!.decorView).any { it.startsWith("1 batch") }) break
                    Thread.sleep(25)
                }
                d!!
            }
            val pickerTexts = visibleTexts(picker.window!!.decorView)
            assertTrue("Picker shows the batch count and cost: $pickerTexts", pickerTexts.any { it.startsWith("1 batch") && it.contains("about") || it.startsWith("1 batch") && it.contains("under") })
            picker.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            // Dialog button clicks are delivered through the main looper.
            var started = false
            val startDeadline = System.currentTimeMillis() + 5_000L
            while (!started && System.currentTimeMillis() < startDeadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                started = entered.await(25, TimeUnit.MILLISECONDS)
            }
            assertTrue("Claude request started", started)
            waitForText(activity, decor, 720, 1600) { it.any { t -> t.startsWith("Refining batch 1") } }
            collectViews(decor).first { it.contentDescription == "Activity" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val sheet = ShadowAlertDialog.getLatestAlertDialog()!!
            measureAndLayout(sheet.window!!.decorView, 700, 1600)
            val sheetTexts = visibleTexts(sheet.window!!.decorView)
            assertTrue("Tapping the strip shows the Claude work first: $sheetTexts", sheetTexts.contains("Claude (paid)"))
            assertTrue("The Claude row can be stopped: $sheetTexts", sheetTexts.contains("Stop"))
            sheet.dismiss()

            release.countDown()
            val done = waitForText(activity, decor, 720, 1600) { it.any { t -> t.startsWith("Consolidated batch 1") } }
            assertTrue("Partial Claude reply is kept: $done", done.any { it.startsWith("Consolidated batch 1") })
            assertFalse("No coverage error: $done", done.any { it.contains("Incomplete plan coverage") })
        } finally {
            release.countDown()
            ApiKeyStore.keyOverrideForTest = null
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun approvingSeveralClaudeBatchesThenStoppingSendsNoMoreAndKeepsWhatWasPaidFor() {
        (1..130).forEach { n ->
            File(tempStorageRoot, "Download/zephyr_part_$n.txt").apply {
                parentFile?.mkdirs()
                writeText("Zephyr project notes part $n")
            }
        }
        ApiKeyStore.keyOverrideForTest = "sk-ant-test"
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Goal planner") }
            var row: View? = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Goal planner" }
            while (row != null && !row.isClickable) row = row.parent as? View
            row!!.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Build local plan ($0)") }
            collectViews(decor).filterIsInstance<EditText>().first { it.contentDescription == "File management goal" }
                .setText("Find my old Zephyr project files and delete them")
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Build local plan ($0)" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Refine with Claude (Batch 1)") }

            activity.haikuTransportForTest = object : Haiku.Transport {
                override fun post(url: String, apiKey: String, payload: String): Pair<Int, String> {
                    calls.incrementAndGet()
                    entered.countDown()
                    // Like a real network read: Stop cannot cut off a request already sent.
                    var interrupted = false
                    while (true) {
                        try { release.await(10, TimeUnit.SECONDS); break } catch (_: InterruptedException) { interrupted = true }
                    }
                    if (interrupted) Thread.currentThread().interrupt()
                    val inner = org.json.JSONObject().put("summary", "ok").put("proposals", org.json.JSONArray()).toString()
                    return 200 to org.json.JSONObject().put("stop_reason", "end_turn")
                        .put("content", org.json.JSONArray().put(org.json.JSONObject().put("type", "text").put("text", inner)))
                        .put("usage", org.json.JSONObject().put("input_tokens", 500).put("output_tokens", 20)).toString()
                }
            }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Refine with Claude (Batch 1)" }.performClick()
            var picker: AlertDialog? = null
            val pickDeadline = System.currentTimeMillis() + 8_000L
            while (System.currentTimeMillis() < pickDeadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                val d = ShadowAlertDialog.getLatestAlertDialog()
                if (d != null && d.isShowing && collectViews(d.window!!.decorView).any { it is RadioButton }) { picker = d; break }
                Thread.sleep(25)
            }
            assertNotNull("Batch picker opened", picker)
            val radios = collectViews(picker!!.window!!.decorView).filterIsInstance<RadioButton>()
            assertEquals("Choices 1, 2 and All: ${radios.map { it.text }}", listOf("1", "2", "All 3"), radios.map { it.text.toString() })
            assertTrue("Starts on one batch", radios.first().isChecked)
            radios.last().performClick()
            measureAndLayout(picker.window!!.decorView, 700, 1600)
            assertTrue("Cost follows the choice: ${visibleTexts(picker.window!!.decorView)}",
                visibleTexts(picker.window!!.decorView).any { it.startsWith("3 batches") })
            picker.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

            var started = false
            val startDeadline = System.currentTimeMillis() + 5_000L
            while (!started && System.currentTimeMillis() < startDeadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                started = entered.await(25, TimeUnit.MILLISECONDS)
            }
            assertTrue("First batch sent", started)
            waitForText(activity, decor, 720, 1600) { it.contains("Stop") }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Stop" }.performClick()
            release.countDown()
            waitForText(activity, decor, 720, 1600) { it.contains("Stopped") }

            assertEquals("Stop sends no further batch", 1, calls.get())
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val store = GoalPlanStore(ctx)
            try {
                val plan = store.listPlans().single()
                assertEquals("The batch already paid for is kept", 1, plan.batchesCompleted)
                assertEquals(60, store.claudeCheckedPaths(plan.id).size)
            } finally {
                store.close()
            }
        } finally {
            release.countDown()
            ApiKeyStore.keyOverrideForTest = null
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun approvedClaudeBatchesPauseBeforeOneThatCouldPassTheShownLimit() {
        (1..130).forEach { n ->
            File(tempStorageRoot, "Download/zephyr_part_$n.txt").apply {
                parentFile?.mkdirs()
                writeText("Zephyr project notes part $n")
            }
        }
        ApiKeyStore.keyOverrideForTest = "sk-ant-test"
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        val calls = AtomicInteger(0)
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Goal planner") }
            clickRow(decor, "Goal planner")
            waitForText(activity, decor, 720, 1600) { it.contains("Build local plan ($0)") }
            collectViews(decor).filterIsInstance<EditText>().first { it.contentDescription == "File management goal" }
                .setText("Find my old Zephyr project files and delete them")
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Build local plan ($0)" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Refine with Claude (Batch 1)") }

            // The first batch costs far more than its estimate (Anthropic counts the tokens, not the app).
            activity.haikuTransportForTest = object : Haiku.Transport {
                override fun post(url: String, apiKey: String, payload: String): Pair<Int, String> {
                    calls.incrementAndGet()
                    val inner = org.json.JSONObject().put("summary", "ok").put("proposals", org.json.JSONArray()).toString()
                    return 200 to org.json.JSONObject().put("stop_reason", "end_turn")
                        .put("content", org.json.JSONArray().put(org.json.JSONObject().put("type", "text").put("text", inner)))
                        .put("usage", org.json.JSONObject().put("input_tokens", 2_000_000).put("output_tokens", 5_000)).toString()
                }
            }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Refine with Claude (Batch 1)" }.performClick()
            var picker: AlertDialog? = null
            val pickDeadline = System.currentTimeMillis() + 8_000L
            while (System.currentTimeMillis() < pickDeadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                val d = ShadowAlertDialog.getLatestAlertDialog()
                if (d != null && d.isShowing && collectViews(d.window!!.decorView).any { it is RadioButton }) { picker = d; break }
                Thread.sleep(25)
            }
            assertNotNull("Batch picker opened", picker)
            // The model chip quotes one full batch, in the same format as the picker's one-batch estimate; this
            // batch has short text, so it can't cost more. Never the bare per-million-token rate ("Sonnet · $2.00").
            measureAndLayout(picker!!.window!!.decorView, 700, 1600)
            val oneBatch = visibleTexts(picker.window!!.decorView).first { it.startsWith("1 batch ·") }
            val pickedModel = oneBatch.substringAfterLast("with ")
            val chipText = collectViews(decor).filterIsInstance<Button>().map { it.text.toString() }
                .first { it.startsWith("$pickedModel ~$") }
            val chipUsd = chipText.substringAfter("~$").toDouble()
            val pickerUsd = Regex("""about \$([0-9.]+)""").find(oneBatch)!!.groupValues[1].toDouble()
            assertTrue("Picker one batch ($oneBatch) within the chip's full-batch price ($chipText)", pickerUsd <= chipUsd)
            assertFalse("Chips never show the per-million rate", collectViews(decor).filterIsInstance<Button>().any { it.text.toString() == "Sonnet · $2.00" })
            collectViews(picker.window!!.decorView).filterIsInstance<RadioButton>().last().performClick()
            measureAndLayout(picker.window!!.decorView, 700, 1600)
            val costLine = visibleTexts(picker.window!!.decorView).first { it.startsWith("3 batches ·") }
            assertTrue("Picker shows the estimate and its limit: $costLine", costLine.contains("(limit about $"))
            picker.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

            val paused = run {
                var texts = emptyList<String>()
                val deadline = System.currentTimeMillis() + 10_000L
                while (System.currentTimeMillis() < deadline) {
                    Shadows.shadowOf(activity.mainLooper).idle()
                    measureAndLayout(decor, 720, 1600)
                    texts = visibleTexts(decor)
                    if (texts.any { it.startsWith("Paused before Claude batch 2") }) break
                    Thread.sleep(25)
                }
                texts
            }
            assertTrue("Stops before a batch that could pass the limit: $paused", paused.any { it.startsWith("Paused before Claude batch 2") })
            assertEquals("Only the first batch was sent", 1, calls.get())
            val store = GoalPlanStore(ApplicationProvider.getApplicationContext())
            try {
                assertEquals("The batch already paid for is kept", 1, store.listPlans().single().batchesCompleted)
            } finally {
                store.close()
            }
        } finally {
            ApiKeyStore.keyOverrideForTest = null
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun goalPlanDriveHandoffStaysPendingUntilServiceCommitsQueue() {
        val clip = File(tempStorageRoot, "DCIM/archive_clip.mp4").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(2048) { it.toByte() })
        }
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val planId = "ui-drive-handoff-plan"
        val preStore = GoalPlanStore(ctx)
        preStore.savePlan(
            GoalPlanStore.PlanRecord(
                id = planId,
                goalText = "Archive clip to Google Drive",
                scopeFolder = "",
                modelId = Haiku.ClaudeModel.HAIKU.id,
                usedAi = false,
                status = GoalPlanStore.PlanStatus.READY,
                totalCatalogFiles = 1,
                candidateFiles = 1,
                analyzedFiles = 1,
                indexedFiles = 0,
                reusedIntelFiles = 0,
                batchCount = 1,
                batchesCompleted = 0,
                coverageSummary = "1 file",
                aiSummary = "Archive to Drive",
                aiUsageSummary = "Local ($0)",
                actions = listOf(
                    GoalPlanStore.PlanAction(
                        id = "act-drive-1",
                        planId = planId,
                        ordinal = 0,
                        title = "Archive clip",
                        actionType = GoalPlanStore.ActionType.OFFLOAD_DRIVE,
                        targetDir = "Media Archive",
                        newName = "",
                        topic = "Media",
                        projectTag = "media",
                        sourcePath = "DCIM/archive_clip.mp4",
                        sourceBytes = clip.length(),
                        sourceModified = clip.lastModified(),
                        evidence = "Large video candidate",
                        uncertainty = "Local copy kept until verified",
                        confidence = GoalPlanStore.Confidence.MEDIUM,
                        sourceBatch = 0,
                        included = true
                    )
                )
            )
        )
        preStore.close()

        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        val dbName = "goal-drive-ui-${UUID.randomUUID()}.db"
        val journal = OffloadJournal(controller.get(), dbName)
        try {
            val activity = controller.get()
            val transport = DriveOffloadTest.LocalDriveTransport()
            transport.seedFolder("Media Vault", null)
            DriveTransferService.clientFactory = { req, serviceJournal ->
                DriveOffload(
                    initialToken = req.token,
                    journal = serviceJournal,
                    tokenRefresher = req.tokenRefresher,
                    transport = transport,
                    storageAllowed = { true },
                    sleepMillis = {}
                )
            }

            activity.driveAuthOverrideForTest = { deliver -> deliver(transport.validToken) }
            activity.driveClientFactoryForTest = { token ->
                DriveOffload(
                    initialToken = token,
                    journal = journal,
                    transport = transport,
                    storageAllowed = { true },
                    sleepMillis = {}
                )
            }

            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Goal planner") }

            // Open Goal planner -> Open saved plan
            val gpLabel = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Goal planner" }
            var rowView: View? = gpLabel
            while (rowView != null && !rowView.isClickable) rowView = rowView.parent as? View
            rowView!!.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Open plan") }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Open plan" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.any { t -> t.startsWith("Review & apply") } }

            // Attempt 1: Confirm apply -> Drive destination browser opens -> user CANCELS!
            collectViews(decor).filterIsInstance<Button>().first { it.text.startsWith("Review & apply") }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val confirmDlg1 = ShadowAlertDialog.getLatestAlertDialog()!!
            confirmDlg1.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

            var driveDlg1: AlertDialog? = null
            val deadline1 = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline1) {
                Shadows.shadowOf(activity.mainLooper).idle()
                val latest = ShadowAlertDialog.getLatestAlertDialog()
                if (latest != null && latest != confirmDlg1 && latest.isShowing && visibleTexts(latest.window!!.decorView).contains("Media Vault")) {
                    driveDlg1 = latest
                    break
                }
                Thread.sleep(25)
            }
            assertNotNull("Drive folder browser should open for Drive offload action", driveDlg1)
            driveDlg1!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            Shadows.shadowOf(activity.mainLooper).idle()

            // Action MUST still be PENDING (retryable) after cancelling Drive destination selection!
            val checkStore1 = GoalPlanStore(ctx)
            try {
                val afterCancel = checkStore1.getPlan(planId)!!
                assertEquals(
                    "Cancelled Drive picker must leave action PENDING, not QUEUED_DRIVE",
                    GoalPlanStore.ExecStatus.PENDING,
                    afterCancel.actions.first().execStatus
                )
                assertTrue("Action must remain actionable for retry", afterCancel.actions.first().isActionable)
            } finally {
                checkStore1.close()
            }

            // Attempt 2: Retry apply -> Drive browser opens -> user confirms Upload now!
            waitForText(activity, decor, 720, 1600) { it.any { t -> t.startsWith("Review & apply") || t.startsWith("Resume remaining") } }
            collectViews(decor).filterIsInstance<Button>().first {
                it.text.startsWith("Review & apply") || it.text.startsWith("Resume remaining")
            }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val confirmDlg2 = ShadowAlertDialog.getLatestAlertDialog()!!
            confirmDlg2.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

            var driveDlg2: AlertDialog? = null
            val deadline2 = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline2) {
                Shadows.shadowOf(activity.mainLooper).idle()
                val latest = ShadowAlertDialog.getLatestAlertDialog()
                if (latest != null && latest != confirmDlg2 && latest.isShowing && visibleTexts(latest.window!!.decorView).contains("Media Vault")) {
                    driveDlg2 = latest
                    break
                }
                Thread.sleep(25)
            }
            assertNotNull("Drive folder browser should open on retry", driveDlg2)
            // Nothing is pre-chosen; the person taps My Drive (the old default).
            assertFalse(driveDlg2!!.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
            collectViews(driveDlg2.window!!.decorView).filterIsInstance<Button>().first { it.text == "My Drive" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            assertEquals("Upload to My Drive", driveDlg2.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
            driveDlg2.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            Shadows.shadowOf(activity.mainLooper).idle()

            // Android accepted an in-memory service request, but no journal write has happened yet.
            GoalPlanStore(ctx).use { checkStore ->
                val beforeQueue = checkStore.getPlan(planId)!!
                assertEquals(GoalPlanStore.ExecStatus.PENDING, beforeQueue.actions.first().execStatus)
                assertTrue(beforeQueue.actions.first().isActionable)
            }
            OffloadJournal(ctx).use { serviceJournal ->
                assertFalse(serviceJournal.allReceipts().any { it.path == "DCIM/archive_clip.mp4" })
            }

            val startIntent = Shadows.shadowOf(activity.application).nextStartedService
            assertNotNull("Expected DriveTransferService start intent", startIntent)
            val svcController = Robolectric.buildService(DriveTransferService::class.java, startIntent)
                .create()
                .startCommand(0, 1)
            try {
                val runDeadline = System.currentTimeMillis() + 10_000L
                while (DriveTransferService.isRunning() && System.currentTimeMillis() < runDeadline) {
                    Thread.sleep(20)
                }
                assertFalse("Transfer service did not finish", DriveTransferService.isRunning())
                OffloadJournal(ctx).use { serviceJournal ->
                    val receipt = serviceJournal.allReceipts().first { it.path == "DCIM/archive_clip.mp4" }
                    assertEquals(clip.length(), receipt.bytes)
                    assertEquals(clip.lastModified(), receipt.modified)
                    assertFalse(receipt.removed)
                }
                GoalPlanStore(ctx).use { checkStore ->
                    val afterQueue = checkStore.getPlan(planId)!!
                    assertEquals(GoalPlanStore.ExecStatus.QUEUED_DRIVE, afterQueue.actions.first().execStatus)
                    assertEquals(GoalPlanStore.PlanStatus.COMPLETED, afterQueue.status)
                }
                assertTrue("Local original must remain untouched", clip.exists())
            } finally {
                svcController.destroy()
            }
        } finally {
            journal.close()
            controller.get().deleteDatabase(dbName)
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun cancelledAutomaticProvisioningReleasesInteractiveWorkerWhileNetworkIsBlocked() {
        val interactive = Executors.newSingleThreadExecutor()
        val downloads = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val downloadFinished = CountDownLatch(1)
        try {
            val automatic = interactive.submit {
                Index.awaitModelProvisioning(downloads) {
                    entered.countDown()
                    // Model a socket read that ignores interruption until the network responds.
                    while (true) {
                        try {
                            release.await()
                            break
                        } catch (_: InterruptedException) { }
                    }
                    downloadFinished.countDown()
                }
            }
            assertTrue("Download must have started", entered.await(5, TimeUnit.SECONDS))
            assertTrue(automatic.cancel(true))
            val operation = interactive.submit(java.util.concurrent.Callable { "file operation completed" })
            assertEquals("file operation completed", operation.get(5, TimeUnit.SECONDS))
            assertEquals("Network remains blocked", 1L, downloadFinished.count)
        } finally {
            release.countDown()
            downloads.shutdownNow()
            interactive.shutdownNow()
            assertTrue(downloads.awaitTermination(5, TimeUnit.SECONDS))
            assertTrue(interactive.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun automaticModelDownloadHasABoundedWait() {
        val downloads = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        try {
            val result = runCatching {
                Index.awaitModelProvisioning(downloads, timeoutMillis = 50) { release.await() }
            }
            assertTrue("Blocked optional download must return control to the indexer",
                result.exceptionOrNull() is IllegalStateException)
        } finally {
            release.countDown()
            downloads.shutdownNow()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun searchWordIsClearedWhenLeavingTheSearchPage() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Claude groups") }
            val field = collectViews(decor).filterIsInstance<EditText>().first()
            fun search(word: String) {
                field.setText(word)
                collectViews(decor).filterIsInstance<Button>().first { it.text == "Find" }.performClick()
                val found = waitForText(activity, decor, 720, 1600) { it.contains("alpha_small.txt") }
                assertTrue("Search shows the file: $found", found.contains("alpha_small.txt"))
                assertEquals("Search", activity.currentPageForTest())
            }

            search("alpha")
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Storage" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            assertEquals("Storage starts with an empty box", "", field.text.toString())
            assertEquals("Field hides again on the narrow screen", View.GONE, (field.parent as View).visibility)

            // The old word must not become what Claude groups organizes either.
            search("alpha")
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Storage" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            clickRow(decor, "Claude groups")
            Shadows.shadowOf(activity.mainLooper).idle()
            assertEquals("Groups", activity.currentPageForTest())
            assertEquals("Claude groups starts with an empty box", "", field.text.toString())

        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun storageFillsInDuringTheScanWithoutRebuildingThePage() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val block = org.robolectric.shadows.ShadowStatFs.BLOCK_SIZE.toLong()
        org.robolectric.shadows.ShadowStatFs.registerStats(tempStorageRoot.absolutePath, 1000, 600, 600)
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also {
            it.get().automaticIndexDownloadModelForTest = false
            it.get().beforeCensusWorkForTest = { gate.await(8, TimeUnit.SECONDS) }
        }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)
            // Opened, scan started, nothing counted yet: the folders card says it is working, not "none found".
            val waiting = visibleTexts(decor)
            assertTrue("Folders card waits for the scan: $waiting", waiting.contains("Calculating folder sizes…"))
            assertFalse("No 'none found' while the scan runs: $waiting", waiting.contains("No folders found yet."))
            val rescan = collectViews(decor).filterIsInstance<Button>().first { it.text.startsWith("Finding your files") }
            assertFalse("Rescan waits for the running scan", rescan.isEnabled)
            val heading = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Largest folders" }
            val freeBefore = "${UiKit.formatBytes(activity, 600 * block)} free"
            assertTrue("Free space shown at launch: $waiting", waiting.contains(freeBefore))

            // A big copy from a computer while Storage is open: the scan's end must show the new free space.
            org.robolectric.shadows.ShadowStatFs.registerStats(tempStorageRoot.absolutePath, 1000, 300, 300)
            activity.beforeCensusWorkForTest = null
            gate.countDown()
            val deadline = System.currentTimeMillis() + 8_000L
            while (activity.isAnalyzingForTest() && System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                Thread.sleep(25)
            }
            assertFalse("Scan should finish", activity.isAnalyzingForTest())
            val done = waitForText(activity, decor, 720, 1600) { it.contains("3 files found") }
            assertTrue("Scan counts the files: $done", done.contains("3 files found"))
            assertTrue("Folder rows fill in: $done", done.contains("Documents") && done.contains("DCIM"))
            assertFalse("Spinner row goes away: $done", done.contains("Calculating folder sizes…"))
            val largestRow = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Largest files" }.parent.parent as ViewGroup
            val largestTexts = visibleTexts(largestRow) - setOf("Largest files", "Ranked by size", "›")
            assertEquals("Largest files shows its total once known: $largestTexts", 1, largestTexts.size)
            assertTrue("Storage updated in place, not rebuilt", collectViews(decor).any { it === heading })
            assertTrue("Same Rescan button", collectViews(decor).any { it === rescan })
            assertTrue("Rescan usable again", rescan.isEnabled)
            assertEquals("Rescan storage", rescan.text.toString())
            val freeAfter = "${UiKit.formatBytes(activity, 300 * block)} free"
            assertTrue("Free space follows the scan: $done", done.contains(freeAfter) && !done.contains(freeBefore))
            assertTrue("Percent used follows too: $done", done.contains("70% used"))
        } finally {
            gate.countDown()
            controller.get().beforeCensusWorkForTest = null
            controller.pause().stop().destroy()
            org.robolectric.shadows.ShadowStatFs.reset()
        }
    }

    @Test
    fun refreshWritesOnlyChangedAndUnverifiedFiles() {
        val catalog = FileCatalog.get(ApplicationProvider.getApplicationContext<Context>())
        catalog.populate({}, {})
        val db = catalog.writableDatabase
        db.execSQL("CREATE TABLE observed_inserts(path TEXT)")
        db.execSQL("CREATE TRIGGER count_inserts AFTER INSERT ON files BEGIN INSERT INTO observed_inserts VALUES(NEW.path); END")
        fun written() = db.rawQuery("SELECT path FROM observed_inserts ORDER BY path", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        try {
            catalog.requestRefresh()
            catalog.populate({}, {})
            assertTrue("Unchanged files should not be rewritten", written().isEmpty())
            File(tempStorageRoot, "Documents/alpha_small.txt").appendText(" new")
            db.execSQL("UPDATE files SET verified=0 WHERE path='Documents/zebra_large.bin'")
            catalog.requestRefresh()
            catalog.populate({}, {})
            assertEquals(listOf("Documents/alpha_small.txt", "Documents/zebra_large.bin"), written())
        } finally {
            db.execSQL("DROP TRIGGER count_inserts")
            db.execSQL("DROP TABLE observed_inserts")
        }
    }

    @Test
    fun startupRefreshesCompletedCatalogAndIndexesContentsWithoutSettings() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val catalog = FileCatalog.get(ctx)
        catalog.populate({}, {})
        assertEquals(0L, catalog.summary().pending)
        val newFile = File(tempStorageRoot, "Documents/new_startup.txt")
        newFile.writeText("unmistakable startup indexing evidence")
        assertFalse(catalog.snapshot().items.any { it.path == "Documents/new_startup.txt" })

        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create()
        controller.get().automaticIndexDownloadModelForTest = false
        val reader = Index(ctx)
        try {
            val activity = controller.start().resume().get()
            val deadline = System.currentTimeMillis() + 15_000L
            var found = false
            while (System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                val snapshot = catalog.snapshot()
                if (snapshot.items.any { it.path == "Documents/new_startup.txt" }) {
                    val hits = reader.sharedSearch(tempStorageRoot, "unmistakable", 20).first
                    if (hits.any { it.path == "Documents/new_startup.txt" }) {
                        found = true
                        break
                    }
                }
                Thread.sleep(25)
            }
            assertTrue("Startup must refresh existing catalog and make new content searchable without any settings action", found)
            val finished = waitForText(activity, activity.window.decorView, 720, 1600) { texts ->
                texts.any { it.startsWith(WorkStatus.FINISHED) }
            }
            assertTrue("Startup must leave a truthful completion status: $finished",
                finished.any { it.startsWith(WorkStatus.FINISHED) })
        } finally {
            reader.dispose()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun liveFoldToUnfoldReflowsLayoutAdaptsGridAndPreservesState() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Free up space") && it.contains("Largest folders") }

            fun screenLeft(view: View): Int {
                var x = view.left
                var p = view.parent
                while (p is View) {
                    x += p.left
                    p = p.parent
                }
                return x
            }

            // Folded (360dp): Free up space and Largest folders stack vertically (same left X).
            val foldedLeftHeading = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Free up space" }
            val foldedRightHeading = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Largest folders" }
            assertEquals("Folded Storage sections should stack vertically", screenLeft(foldedLeftHeading), screenLeft(foldedRightHeading))
            val grid = collectViews(decor).filterIsInstance<GridView>().first()
            assertEquals("Folded GridView columnWidth should be 152dp", UiKit.dp(activity, 152), grid.requestedColumnWidth)

            // Live unfold via onConfigurationChanged (720dp wide): must reflow in place without Activity recreation!
            val unfoldedConfig = Configuration(activity.resources.configuration).apply {
                screenWidthDp = 720
                smallestScreenWidthDp = 720
                screenHeightDp = 780
            }
            @Suppress("DEPRECATION")
            activity.resources.updateConfiguration(unfoldedConfig, activity.resources.displayMetrics)
            activity.onConfigurationChanged(unfoldedConfig)
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 1440, 1560)

            assertTrue("Unfolded configuration must detect wide screen", UiKit.isWideScreen(activity))
            val unfoldedLeft = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Free up space" }
            val unfoldedRight = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Largest folders" }
            assertTrue(
                "Unfolded Storage must place Largest folders beside Free up space (${screenLeft(unfoldedRight)} > ${screenLeft(unfoldedLeft)})",
                screenLeft(unfoldedRight) > screenLeft(unfoldedLeft) + 200
            )
            assertEquals("Unfolded GridView columnWidth should adapt to 196dp", UiKit.dp(activity, 196), grid.requestedColumnWidth)

            // Refold back to 360dp -> cleanly returns to single-column vertical stack.
            val refoldedConfig = Configuration(activity.resources.configuration).apply {
                screenWidthDp = 360
                smallestScreenWidthDp = 360
                screenHeightDp = 800
            }
            @Suppress("DEPRECATION")
            activity.resources.updateConfiguration(refoldedConfig, activity.resources.displayMetrics)
            activity.onConfigurationChanged(refoldedConfig)
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)

            val refoldedLeft = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Free up space" }
            val refoldedRight = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Largest folders" }
            assertEquals("Refolded Storage should return to vertical stack", screenLeft(refoldedLeft), screenLeft(refoldedRight))
            assertEquals("Refolded GridView columnWidth should return to 152dp", UiKit.dp(activity, 152), grid.requestedColumnWidth)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun fileListAndGridRecycleViewsAccuratelyWithoutStaleCheckboxOrFakeCalculatingCopy() {
        File(tempStorageRoot, "EmptyBox").mkdirs()
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            // Wait until initial scan completes so analyzing == false.
            waitForText(activity, decor, 720, 1600) { it.contains("Rescan storage") }

            collectViews(decor).filterIsInstance<Button>().first { it.text == "Files" }.performClick()
            val rootTexts = waitForText(activity, decor, 720, 1600) {
                it.contains("EmptyBox") && it.contains("Documents") && it.contains("0 files")
            }
            assertTrue("A fully scanned folder with zero files must show the confirmed count: $rootTexts", rootTexts.contains("0 files"))
            assertFalse("Idle empty folder must not show 'Calculating size…': $rootTexts", rootTexts.contains("Calculating size…"))

            // Verify ListView adapter recycles folder views (getViewTypeCount == 2) without duplicating views.
            val fileListView = collectViews(decor).filterIsInstance<ListView>().first()
            val adapter = fileListView.adapter
            assertEquals("Adapter must separate Folder and File view types", 2, adapter.viewTypeCount)
            val firstFolderView = adapter.getView(0, null, fileListView)
            val recycledFolderView = adapter.getView(1, firstFolderView, fileListView)
            assertTrue("Folder row convertView must be reused in place", firstFolderView === recycledFolderView)

            // Open Documents to verify File row & Grid tile ViewHolder recycling and accurate checkbox state.
            val docsLabel = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Documents" }
            var clickable: View? = docsLabel
            while (clickable != null && !clickable.isClickable) clickable = clickable.parent as? View
            clickable!!.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("alpha_small.txt") && it.contains("zebra_large.bin") }

            // Select first file only, then recycle its view to bind second file -> second file must NOT appear checked!
            val firstFileRow = adapter.getView(0, null, fileListView)
            val firstCheck = collectViews(firstFileRow).filterIsInstance<CheckBox>().first()
            firstCheck.isChecked = true
            val recycledFileRow = adapter.getView(1, firstFileRow, fileListView)
            assertTrue("File row convertView must be reused in place", firstFileRow === recycledFileRow)
            val secondCheck = collectViews(recycledFileRow).filterIsInstance<CheckBox>().first()
            assertFalse("Recycled file row must not inherit checked state from another file", secondCheck.isChecked)

            // GridView adapter must also reuse GridTileHolder in place.
            val fileGridView = collectViews(decor).filterIsInstance<GridView>().first()
            val gridAdapter = fileGridView.adapter
            val firstTile = gridAdapter.getView(0, null, fileGridView)
            val recycledTile = gridAdapter.getView(1, firstTile, fileGridView)
            assertTrue("Grid tile convertView must be reused in place", firstTile === recycledTile)
            val recycledGridCheck = collectViews(recycledTile).filterIsInstance<CheckBox>().first()
            assertFalse("Recycled grid tile must reflect unselected state of item 1", recycledGridCheck.isChecked)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun goalPlannerModelSwitchPreservesDraftInputAndWrapsActionBadgesOnFoldedWidth() {
        File(tempStorageRoot, "Download/invoice_march.txt").apply {
            parentFile?.mkdirs()
            writeText("March 2026 invoice billing statement")
        }
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Goal planner") }

            val gpLabel = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Goal planner" }
            var rowView: View? = gpLabel
            while (rowView != null && !rowView.isClickable) rowView = rowView.parent as? View
            rowView!!.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Build local plan ($0)") }

            // Enter text and switch Claude model -> goalInput EditText instance and draft text must stay intact!
            val goalInputBefore = collectViews(decor).filterIsInstance<EditText>().first { it.contentDescription == "File management goal" }
            goalInputBefore.setText("Organize invoice statements into Documents/Billing")
            val sonnetChip = collectViews(decor).filterIsInstance<Button>().first { it.text.startsWith("Sonnet ~$") }
            sonnetChip.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)

            val goalInputAfter = collectViews(decor).filterIsInstance<EditText>().first { it.contentDescription == "File management goal" }
            assertTrue("Switching Claude model must update chips in place without rebuilding goalInput", goalInputBefore === goalInputAfter)
            assertEquals("Draft goal text must survive model switch", "Organize invoice statements into Documents/Billing", goalInputAfter.text.toString())
            assertTrue("Selected model chip must retain RippleDrawable feedback", sonnetChip.background is RippleDrawable)
            assertTrue("Selected model chip must mark isSelected", sonnetChip.isSelected)

            // Build local plan -> verify action badges inside UiKit.FlowRow never overflow or clip horizontally on 360dp.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Build local plan ($0)" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("invoice_march.txt") }

            val flowRows = collectViews(decor).filterIsInstance<UiKit.FlowRow>().filter { it.visibility == View.VISIBLE }
            assertTrue("Expected FlowRow badge containers in Goal plan cards", flowRows.isNotEmpty())
            for (fr in flowRows) {
                assertTrue("FlowRow must have measured width > 0", fr.width > 0)
                for (i in 0 until fr.childCount) {
                    val child = fr.getChildAt(i)
                    if (child.visibility == View.VISIBLE) {
                        assertTrue(
                            "Badge '${(child as? TextView)?.text}' right=${child.right} exceeds FlowRow width=${fr.width}",
                            child.right <= fr.width
                        )
                    }
                }
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun foldedControlsAndDriveBrowserMeet48dpTouchTargetsWithoutOverflow() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        val dbName = "touch-target-test-${UUID.randomUUID()}.db"
        val journal = OffloadJournal(controller.get(), dbName)
        val exec = Executors.newSingleThreadExecutor()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Largest files") }

            // Check Largest files page (48dp chips & balanced action row on 360dp).
            val largestRowLabel = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Largest files" }
            var lr: View? = largestRowLabel
            while (lr != null && !lr.isClickable) lr = lr.parent as? View
            lr!!.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("More ▾") }
            // Row checkboxes are excluded: their tap target is the wider icon zone (tapped in the row tests).
            val largestButtons = collectViews(decor).filterIsInstance<Button>().filter { it.visibility == View.VISIBLE && it.width > 0 && it !is CheckBox }
            for (b in largestButtons) {
                assertTrue("Button '${b.text}' height ${b.height}px < 80px (40dp)", b.height >= 80)
                assertTrue("Button '${b.text}' must preserve RippleDrawable", b.background is RippleDrawable)
            }

            // Check Drive destination browser dialog buttons on folded width (360dp).
            val transport = DriveOffloadTest.LocalDriveTransport()
            val client = DriveOffload(transport.validToken, journal, transport = transport, storageAllowed = { true }, sleepMillis = {})
            val account = client.account()
            val sample = File(tempStorageRoot, "Documents/alpha_small.txt")
            val item = Recovery.Item(sample, "Documents/alpha_small.txt", sample.length(), sample.lastModified())
            val dialog = DriveFlowUi.showDestinationBrowserDialog(
                activity = activity,
                account = account,
                items = listOf(item),
                extraNotes = emptyList(),
                client = client,
                journal = journal,
                ioExecutor = exec,
                initialMirror = false,
                initialPromptDelete = true
            ) { _, _, _, _ -> }
            val dlgRoot = dialog.window!!.decorView
            measureAndLayout(dlgRoot, 700, 1400)
            for (label in listOf("Up", "+ New folder", "Refresh", "Find")) {
                val btn = collectViews(dlgRoot).filterIsInstance<Button>().first { it.text == label }
                assertTrue("Drive browser '$label' height ${btn.height}px < 80px (40dp)", btn.height >= 80)
                assertTrue("Drive browser '$label' must have positive width (${btn.width}px)", btn.width > 0)
            }
            dialog.dismiss()
        } finally {
            exec.shutdownNow()
            journal.close()
            controller.get().deleteDatabase(dbName)
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun honestLoadingAndErrorStatesAvoidInfiniteSpinners() {
        // Clear all files to verify idle empty Storage shows calm message instead of spinner.
        tempStorageRoot.listFiles()?.forEach { it.deleteRecursively() }
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            val idleTexts = waitForText(activity, decor, 720, 1600) { texts ->
                texts.contains("No folders found yet.") &&
                    texts.contains("Rescan storage") &&
                    texts.any { it.startsWith(WorkStatus.FINISHED) }
            }
            assertTrue("Empty idle Storage must show 'No folders found yet.': $idleTexts", idleTexts.contains("No folders found yet."))
            val visibleSpinners = collectViews(decor).filterIsInstance<ProgressBar>()
                .filter { it.visibility == View.VISIBLE && it.isShown && it.isIndeterminate }
            assertTrue("Idle empty Storage must not show indeterminate loading spinners", visibleSpinners.isEmpty())

            // Verify IndexUi renders honest error + Retry instead of infinite loading when overview fails.
            val container = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            var retried = false
            IndexUi.renderIndexPage(
                activity = activity,
                parent = container,
                overview = null,
                overviewLoading = false,
                overviewError = "Could not read search database",
                busy = false,
                latestReport = "",
                showIssues = false,
                safTreeUri = null,
                safHits = emptyList(),
                safSearchPerformed = false,
                onRefreshOverview = { retried = true },
                onIndexDeviceFiles = {},
                onToggleIssues = {},
                onChooseExternalFolder = {},
                onIndexExternalFolder = { _, _ -> },
                onSearchExternalFolder = {},
                onCompareExternalModes = {},
                onOpenExternalHit = { _, _ -> }
            )
            measureAndLayout(container, 720, 1600)
            val errTexts = visibleTexts(container)
            assertTrue("Error headline must show on overview failure: $errTexts", errTexts.contains("Not available"))
            assertTrue("Error detail must show: $errTexts", errTexts.contains("Could not read search database"))
            assertFalse("Health card must not say 'Checking indexed files…' on error: $errTexts", errTexts.contains("Checking indexed files…"))
            assertTrue("Zero indeterminate spinners on failed index load", collectViews(container).filterIsInstance<ProgressBar>().none { it.isIndeterminate })
            collectViews(container).filterIsInstance<Button>().first { it.text == "Retry" }.performClick()
            assertTrue("Retry CTA must invoke onRefreshOverview", retried)

            val emptyIndex = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            IndexUi.renderIndexPage(
                activity = activity,
                parent = emptyIndex,
                overview = StorageToolkit.IndexOverview("Text-only", false, 0, 0, 0, 0, "", emptyList()),
                overviewLoading = false,
                overviewError = null,
                busy = false,
                latestReport = "",
                showIssues = true,
                safTreeUri = null,
                safHits = emptyList(),
                safSearchPerformed = false,
                onRefreshOverview = {},
                onIndexDeviceFiles = {},
                onToggleIssues = {},
                onChooseExternalFolder = {},
                onIndexExternalFolder = { _, _ -> },
                onSearchExternalFolder = {},
                onCompareExternalModes = {},
                onOpenExternalHit = { _, _ -> }
            )
            measureAndLayout(emptyIndex, 720, 1600)
            val emptyTexts = visibleTexts(emptyIndex)
            assertTrue("An empty index must not claim to be ready", emptyTexts.contains("0 files"))
            assertTrue("Zero records must not claim successful extraction", emptyTexts.contains("No searchable text yet. You can still search by name."))
            assertFalse("Do not advertise complete file coverage", emptyTexts.contains("All supported files extracted cleanly."))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun duplicatesAndCleanupReenableControlsAndAllowSecondTapWithoutLeavingScreen() {
        val dupBytes = ByteArray(1_048_576 + 128) { i -> ((i * 31) and 0xFF).toByte() }
        File(tempStorageRoot, "Download/dup_one.bin").apply {
            parentFile?.mkdirs()
            writeBytes(dupBytes)
        }
        File(tempStorageRoot, "Documents/dup_two.bin").apply {
            parentFile?.mkdirs()
            writeBytes(dupBytes)
        }

        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Rescan storage") && it.contains("Exact duplicates") }

            fun tapRow(label: String) {
                val tv = collectViews(decor).filterIsInstance<TextView>().first { it.text == label }
                var v: View? = tv
                while (v != null && !v.isClickable) v = v.parent as? View
                assertNotNull("Row '$label' must be clickable", v)
                v!!.performClick()
            }

            fun awaitButtonEnabled(label: String): Button {
                val deadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadline) {
                    Shadows.shadowOf(activity.mainLooper).idle()
                    measureAndLayout(decor, 720, 1600)
                    val btn = collectViews(decor).filterIsInstance<Button>().firstOrNull {
                        it.visibility == View.VISIBLE && it.text == label && it.isEnabled
                    }
                    if (btn != null) return btn
                    Thread.sleep(25)
                }
                val snap = collectViews(decor).filterIsInstance<Button>()
                    .filter { it.visibility == View.VISIBLE }
                    .map { "${it.text}(enabled=${it.isEnabled})" }
                throw AssertionError("Timed out waiting for enabled button '$label'; visible=$snap")
            }

            // 1. Open Exact duplicates -> wait for initial duplicate scan to complete on Copies.
            tapRow("Exact duplicates")
            waitForText(activity, decor, 720, 1600) { texts ->
                texts.contains("Scan for duplicates") && texts.any { it.contains("duplicate copies") }
            }
            val scanBtn1 = awaitButtonEnabled("Scan for duplicates")
            assertTrue("Scan for duplicates must re-enable after scan completes", scanBtn1.isEnabled)

            // 2. Without leaving Copies, tap "Scan for duplicates" a SECOND time.
            scanBtn1.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)
            assertTrue(
                "Second tap on Scan for duplicates must start scan immediately without leaving screen",
                visibleTexts(decor).contains("Scanning duplicates…")
            )
            waitForText(activity, decor, 720, 1600) { texts ->
                texts.contains("Scan for duplicates") && texts.any { it.contains("duplicate copies") }
            }
            val scanBtn2 = awaitButtonEnabled("Scan for duplicates")
            assertTrue("Scan for duplicates must be enabled again after second scan", scanBtn2.isEnabled)

            // 3. Navigate back to Storage and open Cleanup suggestions -> wait for analysis completion.
            activity.onBackPressed()
            waitForText(activity, decor, 720, 1600) { it.contains("Cleanup suggestions") }
            tapRow("Cleanup suggestions")
            waitForText(activity, decor, 720, 1600) { texts ->
                texts.contains("Refresh") && texts.contains("Find duplicates") && texts.any { it.contains("files checked") }
            }
            val refreshBtn1 = awaitButtonEnabled("Refresh")
            val findDupBtn1 = awaitButtonEnabled("Find duplicates")
            assertTrue("Cleanup Refresh must re-enable after analysis finishes", refreshBtn1.isEnabled)
            assertTrue("Cleanup Find duplicates must re-enable after analysis finishes", findDupBtn1.isEnabled)

            // 4. Without leaving Cleanup, tap "Refresh" a SECOND time.
            refreshBtn1.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)
            assertTrue(
                "Second tap on Refresh must start analysis immediately without leaving Cleanup",
                visibleTexts(decor).contains("Reviewing…")
            )
            waitForText(activity, decor, 720, 1600) { texts ->
                texts.contains("Refresh") && texts.contains("Find duplicates") && texts.any { it.contains("files checked") }
            }
            val refreshBtn2 = awaitButtonEnabled("Refresh")
            val findDupBtn2 = awaitButtonEnabled("Find duplicates")
            assertTrue("Cleanup Refresh must be enabled after second run", refreshBtn2.isEnabled)
            assertTrue("Cleanup Find duplicates must be enabled after second run", findDupBtn2.isEnabled)

            // 5. Verify "Find duplicates" from Cleanup still triggers scan and finishes with Scan enabled.
            findDupBtn2.performClick()
            waitForText(activity, decor, 720, 1600) { texts ->
                texts.contains("Scan for duplicates") && texts.any { it.contains("duplicate copies") }
            }
            assertTrue("Scan for duplicates enabled after launching from Cleanup", awaitButtonEnabled("Scan for duplicates").isEnabled)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun indexAndExternalFolderSearchReenableControlsAndAllowSecondTapWithoutLeavingScreen() {
        File(tempStorageRoot, "Documents/quarterly_note.txt").apply {
            parentFile?.mkdirs()
            writeText("Quarterly storage audit notes for 2026")
        }
        val externalFile = Files.createTempFile("ext-invoice-", ".txt").toFile().apply {
            writeText("Acme Consulting Invoice 2026 alpha budget total 4200")
        }

        val authority = "com.issisx.filemanager.testdocs"
        val treeUri = Uri.parse("content://$authority/tree/root-folder")
        val docId = "doc-invoice-1"
        val docName = "invoice_2026.txt"

        InMemoryDocsProvider.file = externalFile
        InMemoryDocsProvider.docId = docId
        InMemoryDocsProvider.docName = docName

        val providerController = Robolectric.buildContentProvider(InMemoryDocsProvider::class.java).create(authority)
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Rescan storage") && it.contains("Search inside files") }

            fun awaitEnabledButton(label: String, timeoutMillis: Long = 10_000L): Button {
                val deadline = System.currentTimeMillis() + timeoutMillis
                while (System.currentTimeMillis() < deadline) {
                    Shadows.shadowOf(activity.mainLooper).idle()
                    measureAndLayout(decor, 720, 1600)
                    val btn = collectViews(decor).filterIsInstance<Button>().firstOrNull {
                        it.visibility == View.VISIBLE && it.text == label && it.isEnabled
                    }
                    if (btn != null) return btn
                    Thread.sleep(25)
                }
                val snap = collectViews(decor).filterIsInstance<Button>()
                    .filter { it.visibility == View.VISIBLE }
                    .map { "${it.text}(enabled=${it.isEnabled})" }
                throw AssertionError("Timed out waiting for enabled button '$label' after ${timeoutMillis}ms; visible=$snap; busy=${activity.isBusyForTest()}; page=${activity.currentPageForTest()}")
            }

            // Open Storage -> Search inside files (its own row, no menu)
            clickRow(decor, "Search inside files")
            Shadows.shadowOf(activity.mainLooper).idle()

            waitForText(activity, decor, 720, 1600) { it.contains("Check for new files") && it.contains("Choose folder…") }

            // 1. Run "Check for new files" twice WITHOUT leaving Index screen.
            awaitEnabledButton("Check for new files").performClick()
            waitForText(activity, decor, 720, 1600) { texts -> texts.any { it.startsWith("Last check") } }
            val idxNextAgain = awaitEnabledButton("Check for new files")
            assertTrue("Check for new files must re-enable after run", idxNextAgain.isEnabled)
            assertTrue("Choose folder… must re-enable after run", awaitEnabledButton("Choose folder…").isEnabled)

            idxNextAgain.performClick()
            waitForText(activity, decor, 720, 1600) { texts ->
                texts.any { it.contains("0 files read") && it.contains("unchanged") }
            }
            assertTrue("Check for new files must stay enabled after second tap", awaitEnabledButton("Check for new files").isEnabled)

            // 2. Attach external folder via Choose folder… and persist tree permission.
            awaitEnabledButton("Choose folder…").performClick()
            val pickerLaunch = Shadows.shadowOf(activity).nextStartedActivityForResult
            assertNotNull("Expected ACTION_OPEN_DOCUMENT_TREE launch", pickerLaunch)
            Shadows.shadowOf(activity).receiveResult(
                pickerLaunch!!.intent,
                Activity.RESULT_OK,
                Intent().setData(treeUri)
            )
            waitForText(activity, decor, 720, 1600) { it.contains("Search attached folder…") && it.contains("Index folder") }

            // 3. Index the attached folder -> verify ALL external controls re-enable cleanly.
            awaitEnabledButton("Index folder").performClick()
            val externalTexts = waitForText(activity, decor, 720, 1600) { texts ->
                texts.any { it.contains("External folder · 1 file read") }
            }
            assertTrue("Attached folder results must be identified separately: $externalTexts",
                externalTexts.any { it.contains("External folder · 1 file read") })
            for (label in listOf("Change folder…", "Index folder", "Full rescan", "Compare modes", "Search attached folder…")) {
                assertTrue("Button '$label' must re-enable after indexing external folder", awaitEnabledButton(label).isEnabled)
            }

            // 4. First "Search attached folder…" (keyword search) -> verify hit appears and button re-enables.
            awaitEnabledButton("Search attached folder…").performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val searchDlg1 = ShadowAlertDialog.getLatestAlertDialog()!!
            val dlgRoot1 = searchDlg1.window!!.decorView
            collectViews(dlgRoot1).filterIsInstance<EditText>().first().setText("Consulting")
            collectViews(dlgRoot1).filterIsInstance<CheckBox>().first().isChecked = false
            searchDlg1.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

            waitForText(activity, decor, 720, 1600) { texts ->
                texts.contains(docName) && texts.any { it.contains("1 match") }
            }
            val searchBtn2 = awaitEnabledButton("Search attached folder…")
            assertTrue("Search attached folder… must re-enable after search completes", searchBtn2.isEnabled)
            assertTrue("Full rescan must re-enable after search completes", awaitEnabledButton("Full rescan").isEnabled)

            // 5. SECOND tap on "Search attached folder…" WITHOUT leaving Index -> must open dialog and run again!
            searchBtn2.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val searchDlg2 = ShadowAlertDialog.getLatestAlertDialog()!!
            assertTrue("Second Search attached folder dialog must open cleanly", searchDlg2 !== searchDlg1)
            val dlgRoot2 = searchDlg2.window!!.decorView
            collectViews(dlgRoot2).filterIsInstance<EditText>().first().setText("budget")
            collectViews(dlgRoot2).filterIsInstance<CheckBox>().first().isChecked = false
            searchDlg2.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

            waitForText(activity, decor, 720, 1600) { texts ->
                texts.contains(docName) && texts.any { it.contains("4200") }
            }
            val searchBtn3 = awaitEnabledButton("Search attached folder…")
            assertTrue("Search attached folder… must re-enable after second search", searchBtn3.isEnabled)

            // 6. Error path on "Search attached folder…" (semantic checked without local encoder) -> must still re-enable!
            searchBtn3.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val searchDlg3 = ShadowAlertDialog.getLatestAlertDialog()!!
            val dlgRoot3 = searchDlg3.window!!.decorView
            collectViews(dlgRoot3).filterIsInstance<EditText>().first().setText("budget")
            collectViews(dlgRoot3).filterIsInstance<CheckBox>().first().isChecked = true
            searchDlg3.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

            waitForText(activity, decor, 720, 1600) { texts ->
                texts.any { it.contains("Index files to initialize the local encoder") }
            }
            assertTrue(
                "Search attached folder… must still re-enable after failed search without leaving Index",
                awaitEnabledButton("Search attached folder…").isEnabled
            )
            assertTrue("Check for new files must still re-enable after failed search", awaitEnabledButton("Check for new files").isEnabled)
        } finally {
            externalFile.delete()
            providerController.shutdown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun indexCompletionWhileOnGoalPlannerRestoresControlsWithoutReopening() {
        File(tempStorageRoot, "Download/tax_report_2026.txt").apply {
            parentFile?.mkdirs()
            writeText("IRS tax deduction report 2026")
        }
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also {
            it.get().automaticIndexDownloadModelForTest = false
        }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Rescan storage") && it.contains("Search inside files") }

            fun awaitEnabledButton(label: String, timeoutMillis: Long = 10_000L): Button {
                val deadline = System.currentTimeMillis() + timeoutMillis
                while (System.currentTimeMillis() < deadline) {
                    Shadows.shadowOf(activity.mainLooper).idle()
                    measureAndLayout(decor, 720, 1600)
                    val btn = collectViews(decor).filterIsInstance<Button>().firstOrNull {
                        it.visibility == View.VISIBLE && it.text == label && it.isEnabled
                    }
                    if (btn != null) return btn
                    Thread.sleep(25)
                }
                val snap = collectViews(decor).filterIsInstance<Button>()
                    .filter { it.visibility == View.VISIBLE }
                    .map { "${it.text}(enabled=${it.isEnabled})" }
                throw AssertionError("Timed out waiting for enabled button '$label' after ${timeoutMillis}ms; visible=$snap; busy=${activity.isBusyForTest()}; page=${activity.currentPageForTest()}")
            }

            // Open Storage -> Search inside files (its own row, no menu)
            clickRow(decor, "Search inside files")
            Shadows.shadowOf(activity.mainLooper).idle()

            waitForText(activity, decor, 720, 1600) { it.contains("Check for new files") }
            val indexBtn = awaitEnabledButton("Check for new files")

            // Tap Check for new files to start indexing in background...
            indexBtn.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()

            // ...and immediately navigate to Goal planner before indexing finishes!
            activity.onBackPressed() // return to Home
            Shadows.shadowOf(activity.mainLooper).idle()
            val gpLabel = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Goal planner" }
            var gpRow: View? = gpLabel
            while (gpRow != null && !gpRow.isClickable) gpRow = gpRow.parent as? View
            gpRow!!.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)

            assertEquals("Goals", activity.currentPageForTest())

            // Wait for background indexing to complete while user stays on Goal planner
            val deadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < deadline && activity.isBusyForTest()) {
                Shadows.shadowOf(activity.mainLooper).idle()
                Thread.sleep(25)
            }
            assertFalse("Indexing task should complete", activity.isBusyForTest())
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)

            // Verify user is still on Goal planner and controls are re-enabled without reopening
            assertEquals("Goals", activity.currentPageForTest())
            val buildBtn = awaitEnabledButton("Build local plan ($0)")
            assertTrue("Build local plan must be enabled on Goal planner after indexing completes", buildBtn.isEnabled)
            val scopeBtn = awaitEnabledButton("Change scope")
            assertTrue("Change scope must be enabled on Goal planner after indexing completes", scopeBtn.isEnabled)

            // Prove that tapping Build local plan on the same screen works immediately
            val goalField = collectViews(decor).filterIsInstance<EditText>().first { it.contentDescription == "File management goal" }
            goalField.setText("Gather tax documents into Documents/Taxes 2026")
            buildBtn.performClick()

            val planTexts = waitForText(activity, decor, 720, 1600) { texts ->
                texts.contains("tax_report_2026.txt") && texts.any { it.startsWith("Review & apply") }
            }
            assertTrue("Goal plan was generated successfully from the same screen: $planTexts", planTexts.contains("tax_report_2026.txt"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun concurrentFileDeletionSucceedsWhileGoalPlanningRunsAndStopInterruptsGoalPlanner() {
        // Reproduce Screenshot 2: two APK files in /Download/LuckyPatcher/Modified/SmartThings while
        // Goal Planning (ANALYSIS lane) is actively running in the background.
        val apk1 = File(tempStorageRoot, "Download/LuckyPatcher/Modified/SmartThings/SmartThings.MultiPatch.apk").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(4096) { 0x41 })
        }
        val apk2 = File(tempStorageRoot, "Download/LuckyPatcher/Modified/SmartThings/SmartThings.dexKill.apk").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(4096) { 0x42 })
        }
        File(tempStorageRoot, "Download/financial_watchdog_notes.txt").apply {
            parentFile?.mkdirs()
            writeText("Financial Watchdog old project notes")
        }

        val goalStarted = CountDownLatch(1)
        val allowGoalFinish = CountDownLatch(1)
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also {
            it.get().automaticIndexDownloadModelForTest = false
            it.get().beforeGoalLocalPlanHookForTest = {
                goalStarted.countDown()
                allowGoalFinish.await(15, TimeUnit.SECONDS)
            }
        }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Goal planner") && it.contains("Files") }

            fun tapRow(label: String) {
                val tv = collectViews(decor).filterIsInstance<TextView>().first { it.text == label }
                var v: View? = tv
                while (v != null && !v.isClickable) v = v.parent as? View
                assertNotNull("Row '$label' must be clickable", v)
                v!!.performClick()
            }

            fun awaitDialog(previous: AlertDialog?, timeoutMs: Long = 5_000L): AlertDialog {
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    Shadows.shadowOf(activity.mainLooper).idle()
                    val dlg = ShadowAlertDialog.getLatestAlertDialog()
                    if (dlg != null && dlg !== previous && dlg.isShowing) return dlg
                    Thread.sleep(20)
                }
                throw AssertionError("Timed out waiting for dialog")
            }

            // 1. Open Goal planner and kick off a long-running local goal plan (held open by latch).
            tapRow("Goal planner")
            waitForText(activity, decor, 720, 1600) { it.contains("Build local plan ($0)") }
            val goalField = collectViews(decor).filterIsInstance<EditText>().first { it.contentDescription == "File management goal" }
            goalField.setText("Gather up my old \"financial Watchdog\" project files and get rid of them. No other projects.")
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Build local plan ($0)" }.performClick()
            assertTrue("Goal planner analysis task should start", goalStarted.await(5, TimeUnit.SECONDS))
            Shadows.shadowOf(activity.mainLooper).idle()
            assertTrue("ANALYSIS lane must be active", activity.isLaneBusyForTest("ANALYSIS"))

            // 2. While Goal planner is still running, navigate to Files -> Download -> LuckyPatcher -> Modified -> SmartThings.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Files" }.performClick()
            for (dirName in listOf("Download", "LuckyPatcher", "Modified", "SmartThings")) {
                waitForText(activity, decor, 720, 1600) { it.contains(dirName) }
                tapRow(dirName)
            }
            waitForText(activity, decor, 720, 1600) {
                it.contains("SmartThings.MultiPatch.apk") && it.contains("SmartThings.dexKill.apk")
            }

            // 3. Select both APKs and delete them via selection bar More ▾ -> Delete from device… -> Delete permanently.
            collectViews(decor).filterIsInstance<CheckBox>().first { it.contentDescription == "Select SmartThings.MultiPatch.apk" }.isChecked = true
            collectViews(decor).filterIsInstance<CheckBox>().first { it.contentDescription == "Select SmartThings.dexKill.apk" }.isChecked = true
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)
            assertTrue("Selection bar must show 2 selected", visibleTexts(decor).any { it.startsWith("2 selected") })

            val selBarMore = collectViews(decor).filterIsInstance<Button>().last { it.visibility == View.VISIBLE && it.text == "More ▾" }
            selBarMore.performClick()
            val menuDlg = awaitDialog(null)
            val toastAfterMore = org.robolectric.shadows.ShadowToast.getTextOfLatestToast()
            assertFalse(
                "Unrelated file deletion must NEVER show blocking toast while Goal Planner runs (got: $toastAfterMore)",
                toastAfterMore?.contains("Please wait for the current task") == true
            )
            // Click "Delete from device…" (last item in menu)
            val menuShadow = Shadows.shadowOf(menuDlg)
            val deleteIdx = (0 until menuShadow.items.size).first { menuShadow.items[it].toString().contains("Delete from device") }
            menuShadow.clickOnItem(deleteIdx)

            val confirmDlg = awaitDialog(menuDlg)
            confirmDlg.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

            val doneDlg = awaitDialog(confirmDlg)
            doneDlg.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            Shadows.shadowOf(activity.mainLooper).idle()

            assertFalse("First APK must be deleted while Goal Planning is still running", apk1.exists())
            assertFalse("Second APK must be deleted while Goal Planning is still running", apk2.exists())
            assertTrue("Goal Planning ANALYSIS lane must STILL be running independently", activity.isLaneBusyForTest("ANALYSIS"))

            // 4. Return to Goal planner and tap Stop -> ANALYSIS lane stops promptly and controls re-enable!
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Storage" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Goal planner") }
            tapRow("Goal planner")
            waitForText(activity, decor, 720, 1600) { it.contains("Stop") }
            collectViews(decor).filterIsInstance<Button>().first { it.visibility == View.VISIBLE && it.text == "Stop" }.performClick()

            val stopDeadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < stopDeadline && activity.isLaneBusyForTest("ANALYSIS")) {
                Shadows.shadowOf(activity.mainLooper).idle()
                Thread.sleep(25)
            }
            assertFalse("Tapping Stop on Goal planner must interrupt ANALYSIS lane", activity.isLaneBusyForTest("ANALYSIS"))
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)
            val buildBtn = collectViews(decor).filterIsInstance<Button>().first { it.text == "Build local plan ($0)" }
            assertTrue("Build local plan button must re-enable immediately after Stop", buildBtn.isEnabled)
        } finally {
            allowGoalFinish.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun batchFolderSelectionSupportsListGridMoveDeleteRenameAndDriveUpload() {
        val alphaFile = File(tempStorageRoot, "Download/AlphaPack/sub/doc_a.txt").apply {
            parentFile?.mkdirs()
            writeText("Alpha pack content")
        }
        val betaFile = File(tempStorageRoot, "Download/BetaPack/doc_b.txt").apply {
            parentFile?.mkdirs()
            writeText("Beta pack content")
        }
        val gammaFile = File(tempStorageRoot, "Download/GammaPack/doc_g.txt").apply {
            parentFile?.mkdirs()
            writeText("Gamma pack content")
        }
        val looseFile = File(tempStorageRoot, "Download/loose_note.txt").apply {
            parentFile?.mkdirs()
            writeText("Loose note content")
        }
        File(tempStorageRoot, "Download/ArchiveTarget").mkdirs()

        val transport = DriveOffloadTest.LocalDriveTransport()
        val journal = OffloadJournal(ApplicationProvider.getApplicationContext())
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also {
            val act = it.get()
            act.automaticIndexDownloadModelForTest = false
            act.driveAuthOverrideForTest = { deliver -> deliver(transport.validToken) }
            act.driveClientFactoryForTest = { token ->
                DriveOffload(
                    initialToken = token,
                    journal = journal,
                    transport = transport,
                    storageAllowed = { true },
                    sleepMillis = {}
                )
            }
        }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Files") }

            fun tapRow(label: String) {
                val tv = collectViews(decor).filterIsInstance<TextView>().first { it.text == label }
                var v: View? = tv
                while (v != null && !v.isClickable) v = v.parent as? View
                assertNotNull("Row '$label' must be clickable", v)
                v!!.performClick()
            }

            fun awaitDialog(previous: AlertDialog?, timeoutMs: Long = 5_000L): AlertDialog {
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    Shadows.shadowOf(activity.mainLooper).idle()
                    val dlg = ShadowAlertDialog.getLatestAlertDialog()
                    if (dlg != null && dlg !== previous && dlg.isShowing) return dlg
                    Thread.sleep(20)
                }
                throw AssertionError("Timed out waiting for dialog")
            }

            // Open Files -> Download
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Files" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Download") }
            tapRow("Download")
            waitForText(activity, decor, 720, 1600) {
                it.contains("AlphaPack") && it.contains("BetaPack") && it.contains("GammaPack") && it.contains("ArchiveTarget")
            }

            // 1. LIST MODE: select TWO folders (AlphaPack + BetaPack) and batch MOVE them into ArchiveTarget.
            // Folder move must be metadata-only (zero byte hashing before confirmation).
            val moveDigestCalls = AtomicInteger(0)
            FileActions.digestHookForTest = {
                moveDigestCalls.incrementAndGet()
                throw AssertionError("Folder move must not read/hash file bytes")
            }
            collectViews(decor).filterIsInstance<CheckBox>().first { it.contentDescription == "Select folder AlphaPack" }.isChecked = true
            collectViews(decor).filterIsInstance<CheckBox>().first { it.contentDescription == "Select folder BetaPack" }.isChecked = true
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)
            assertTrue(
                "Selection bar must report 2 folders selected: ${visibleTexts(decor)}",
                visibleTexts(decor).any { it.startsWith("2 folders selected") || it.startsWith("2 folders · ") }
            )

            collectViews(decor).filterIsInstance<Button>().last { it.visibility == View.VISIBLE && it.text == "More ▾" }.performClick()
            val moveMenu = awaitDialog(null)
            Shadows.shadowOf(moveMenu).clickOnItem(0) // "Move to folder…"

            val pickDest1 = awaitDialog(moveMenu)
            val pickShadow1 = Shadows.shadowOf(pickDest1)
            val archiveIdx = (0 until pickShadow1.items.size).first { pickShadow1.items[it].toString() == "ArchiveTarget" }
            pickShadow1.clickOnItem(archiveIdx)

            val pickDest2 = awaitDialog(pickDest1)
            Shadows.shadowOf(pickDest2).clickOnItem(0) // "Use this folder"

            val confirmMove = awaitDialog(pickDest2)
            assertEquals("Batch folder move inspection must not hash files", 0, moveDigestCalls.get())
            confirmMove.getButton(AlertDialog.BUTTON_POSITIVE).performClick() // "Move"

            val doneMove = awaitDialog(confirmMove)
            doneMove.getButton(AlertDialog.BUTTON_POSITIVE).performClick() // "Done"
            Shadows.shadowOf(activity.mainLooper).idle()
            FileActions.digestHookForTest = null

            assertFalse("AlphaPack should be moved out of Download", alphaFile.exists())
            assertFalse("BetaPack should be moved out of Download", betaFile.exists())
            assertTrue("AlphaPack nested file must exist inside ArchiveTarget", File(tempStorageRoot, "Download/ArchiveTarget/AlphaPack/sub/doc_a.txt").isFile)
            assertTrue("BetaPack nested file must exist inside ArchiveTarget", File(tempStorageRoot, "Download/ArchiveTarget/BetaPack/doc_b.txt").isFile)

            // 2. GRID MODE: the view chip reads List while the list is showing. Tap it, then select GammaPack + loose_note.txt and DELETE.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "List" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("GammaPack") && it.contains("loose_note.txt") }
            collectViews(decor).filterIsInstance<CheckBox>().first { it.contentDescription == "Select folder GammaPack" }.isChecked = true
            collectViews(decor).filterIsInstance<CheckBox>().first { it.contentDescription == "Select loose_note.txt" }.isChecked = true
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)
            assertTrue(
                "Selection bar must report mixed folder + file selection: ${visibleTexts(decor)}",
                visibleTexts(decor).any { it.contains("1 folder, 1 file") }
            )

            collectViews(decor).filterIsInstance<Button>().last { it.visibility == View.VISIBLE && it.text == "More ▾" }.performClick()
            val delMenu = awaitDialog(doneMove)
            val delMenuShadow = Shadows.shadowOf(delMenu)
            val delIdx = (0 until delMenuShadow.items.size).first { delMenuShadow.items[it].toString().contains("Delete from device") }
            delMenuShadow.clickOnItem(delIdx)

            val confirmDel = awaitDialog(delMenu)
            confirmDel.getButton(AlertDialog.BUTTON_POSITIVE).performClick() // "Delete permanently"

            val doneDel = awaitDialog(confirmDel)
            doneDel.getButton(AlertDialog.BUTTON_POSITIVE).performClick() // "Done"
            Shadows.shadowOf(activity.mainLooper).idle()

            assertFalse("GammaPack must be deleted", gammaFile.exists())
            assertFalse("GammaPack folder must be deleted", File(tempStorageRoot, "Download/GammaPack").exists())
            assertFalse("Standalone loose_note.txt must be deleted", looseFile.exists())

            // 3. The view chip now reads Grid. Tap it to return to the list, enter ArchiveTarget, RENAME AlphaPack -> AlphaRenamed.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Grid" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("ArchiveTarget") }
            tapRow("ArchiveTarget")
            waitForText(activity, decor, 720, 1600) { it.contains("AlphaPack") && it.contains("BetaPack") }

            collectViews(decor).filterIsInstance<CheckBox>().first { it.contentDescription == "Select folder AlphaPack" }.isChecked = true
            Shadows.shadowOf(activity.mainLooper).idle()
            collectViews(decor).filterIsInstance<Button>().last { it.visibility == View.VISIBLE && it.text == "More ▾" }.performClick()
            val renMenu = awaitDialog(doneDel)
            val renMenuShadow = Shadows.shadowOf(renMenu)
            val renIdx = (0 until renMenuShadow.items.size).first { del -> renMenuShadow.items[del].toString().contains("Rename folder") }
            renMenuShadow.clickOnItem(renIdx)

            val renDlg = awaitDialog(renMenu)
            collectViews(renDlg.window!!.decorView).filterIsInstance<EditText>().first().setText("AlphaRenamed")
            renDlg.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("AlphaRenamed") }
            assertTrue("Renamed folder must keep nested file", File(tempStorageRoot, "Download/ArchiveTarget/AlphaRenamed/sub/doc_a.txt").isFile)

            // 4. Select BOTH AlphaRenamed and BetaPack -> tap Upload -> Drive destination dialog opens with 2 nested files!
            // Folder upload preflight must also be metadata-only before opening destination picker.
            val uploadDigestCalls = AtomicInteger(0)
            FileActions.digestHookForTest = {
                uploadDigestCalls.incrementAndGet()
                throw AssertionError("Folder upload preflight must not read/hash file bytes")
            }
            collectViews(decor).filterIsInstance<CheckBox>().first { it.contentDescription == "Select folder AlphaRenamed" }.isChecked = true
            collectViews(decor).filterIsInstance<CheckBox>().first { it.contentDescription == "Select folder BetaPack" }.isChecked = true
            Shadows.shadowOf(activity.mainLooper).idle()
            collectViews(decor).filterIsInstance<Button>().first { it.visibility == View.VISIBLE && it.text == "Upload" }.performClick()

            val driveDlg = awaitDialog(renDlg)
            assertEquals("Batch folder upload inspection must not hash files", 0, uploadDigestCalls.get())
            val driveTexts = visibleTexts(driveDlg.window!!.decorView)
            assertTrue(
                "Drive destination browser must receive all nested files from both selected folders: $driveTexts",
                driveTexts.any { it.contains("2 files") }
            )
            driveDlg.dismiss()
        } finally {
            FileActions.digestHookForTest = null
            journal.close()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun haikuPricingIsSeparatedFromZeroDollarLocalPlanAndLargeCatalogBuildsFast() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also {
            it.get().automaticIndexDownloadModelForTest = false
        }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Goal planner") }

            val gpLabel = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Goal planner" }
            var rowView: View? = gpLabel
            while (rowView != null && !rowView.isClickable) rowView = rowView.parent as? View
            rowView!!.performClick()

            val texts = waitForText(activity, decor, 720, 1600) {
                it.contains("Free plan, made on this phone") && it.contains("Optional: Claude refines it")
            }
            assertTrue("On-device section must carry '$0 · Local' badge: $texts", texts.contains("$0 · Local"))
            assertTrue("On-device CTA must be 'Build local plan ($0)': $texts", texts.contains("Build local plan ($0)"))
            assertTrue("Claude section must carry 'Paid API' badge: $texts", texts.contains("Paid API"))
            assertTrue(
                "Haiku cost guidance must explicitly warn that Haiku is a paid Anthropic API (not $0): $texts",
                texts.any { it.contains("Paid Anthropic API") && it.contains("not $0") }
            )
            assertFalse(
                "No label may pair Haiku with $0 or zero cost: $texts",
                texts.any { it.contains("Haiku", ignoreCase = true) && (it.contains("zero cost", ignoreCase = true) || it.contains("Haiku ($0)", ignoreCase = true)) }
            )

            // Paid Claude CTA updates live when switching Haiku -> Sonnet without an API key configured
            val paidBtn = collectViews(decor).filterIsInstance<Button>().first { it.text == "Set up Haiku (paid)…" }
            collectViews(decor).filterIsInstance<Button>().first { it.text.startsWith("Sonnet ~$") }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            assertEquals("Paid CTA must update with the tier", "Set up Sonnet (paid)…", paidBtn.text.toString())

            // Verify 50,000-file catalog local plan completes fast (< 3 seconds) with zero regex bottlenecks
            val syntheticRoot = File(tempStorageRoot, "Synthetic50k")
            File(syntheticRoot, "Projects/Taxes_2026").mkdirs()
            val largeCatalog = ArrayList<Recovery.Item>(50_000)
            for (i in 0 until 50_000) {
                val rel = if (i % 500 == 0) "Projects/Taxes_2026/invoice_statement_$i.pdf"
                else "Media/Archive_${i / 250}/clip_recording_$i.mp4"
                val f = File(syntheticRoot, rel)
                if (i % 500 == 0) f.writeBytes(ByteArray(64))
                largeCatalog.add(Recovery.Item(f, rel, if (i % 500 == 0) 64L else 40_960L + (i % 1024), f.lastModified().takeIf { it > 0L } ?: 1_750_000_000_000L))
            }
            val perfStoreDb = "perf-goal-store-${UUID.randomUUID()}.db"
            val perfStore = GoalPlanStore(activity, perfStoreDb)
            try {
                val t0 = System.nanoTime()
                val fastBuild = GoalPlanner.buildLocalPlan(
                    goalText = "Gather tax invoice statements into Documents/Taxes 2026",
                    scopeFolder = "",
                    storageRoot = syntheticRoot,
                    snapshot = Recovery.Snapshot(syntheticRoot, largeCatalog, 0L, 10L),
                    index = null,
                    store = perfStore,
                    selectedModel = Haiku.ClaudeModel.HAIKU
                )
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                assertTrue("50k-file local plan took ${elapsedMs}ms (must be < 3000ms)", elapsedMs < 3_000L)
                assertEquals("Expected bounded 40-item topic cluster across 50k files", 40, fastBuild.actions.size)
            } finally {
                perfStore.close()
                activity.deleteDatabase(perfStoreDb)
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun gridListButtonLivesInFileToolbarLoadMoreSitsBelowFilesAndGridTilesStayReadable() {
        // Seed >165 files (>160 initial catalog page) so Largest files renders pagination ("Load more") in the footer
        val bulkDir = File(tempStorageRoot, "BulkMedia").apply { mkdirs() }
        for (i in 1..175) {
            File(bulkDir, "vacation_4k_highlight_reel_episode_%03d.mp4".format(i)).writeBytes(ByteArray(256 + i))
        }
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also {
            it.get().automaticIndexDownloadModelForTest = false
        }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Rescan storage") && it.contains("Largest files") }

            fun screenTop(view: View): Int {
                var y = view.top
                var p = view.parent
                while (p is View) {
                    y += p.top
                    p = p.parent
                }
                return y
            }

            // 1. Open Files: Grid/List button must NOT be in the top header bar alongside Settings; it must sit in the file toolbar.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Files" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("BulkMedia") && it.contains("List") }

            val settingsBtn = collectViews(decor).filterIsInstance<Button>().first { it.contentDescription == "Settings" }
            val topHeaderBar = settingsBtn.parent as ViewGroup
            assertTrue(
                "Top header bar must never contain Grid or List toggle",
                collectViews(topHeaderBar).filterIsInstance<Button>().none { it.text == "Grid" || it.text == "List" }
            )
            val gridBtn = collectViews(decor).filterIsInstance<Button>().first { it.visibility == View.VISIBLE && it.text == "List" }
            assertTrue(
                "View chip must sit inside the file toolbar below the search bar (${screenTop(gridBtn)} > ${screenTop(settingsBtn) + 80})",
                screenTop(gridBtn) > screenTop(settingsBtn) + 80
            )

            // Switch to Grid inside BulkMedia and verify 2-line filename + size visibility without clipping
            val bulkLabel = collectViews(decor).filterIsInstance<TextView>().first { it.text == "BulkMedia" }
            var bulkRow: View? = bulkLabel
            while (bulkRow != null && !bulkRow.isClickable) bulkRow = bulkRow.parent as? View
            bulkRow!!.performClick()
            waitForText(activity, decor, 720, 1600) { texts -> texts.any { it.startsWith("vacation_4k_") } }

            collectViews(decor).filterIsInstance<Button>().first { it.visibility == View.VISIBLE && it.text == "List" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)

            val fileGrid = collectViews(decor).filterIsInstance<GridView>().first { it.visibility == View.VISIBLE }
            assertEquals("GridView must be visible in Grid mode", View.VISIBLE, fileGrid.visibility)
            val sampleTile = fileGrid.adapter.getView(0, null, fileGrid)
            val colWidthPx = UiKit.dp(activity, 152)
            sampleTile.measure(
                View.MeasureSpec.makeMeasureSpec(colWidthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            sampleTile.layout(0, 0, sampleTile.measuredWidth, sampleTile.measuredHeight)
            val tileLabels = collectViews(sampleTile).filterIsInstance<TextView>()
            val nameView = tileLabels.first { it.text.toString().replace("\u200B", "").startsWith("vacation_4k_") }
            val detailView = tileLabels.first { tv ->
                val txt = tv.text.toString()
                tv !== nameView && txt != "MP4" && txt.any { it.isDigit() }
            }
            assertEquals("Grid tile filename must allow 2 readable lines", 2, nameView.maxLines)
            assertTrue("Grid tile size/detail must fit inside tile height without clipping", detailView.bottom <= sampleTile.measuredHeight)

            // 2. Open Storage -> Largest files: verify duplicate 'Largest files' body heading is gone and 'Load more' sits BELOW the file list/grid
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Storage" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Largest files") }
            val largestRowLabel = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Largest files" }
            var lr: View? = largestRowLabel
            while (lr != null && !lr.isClickable) lr = lr.parent as? View
            lr!!.performClick()

            waitForText(activity, decor, 720, 1600) { texts -> texts.any { it.startsWith("Show more") } }
            val largestHeadingCount = visibleTexts(decor).count { it == "Largest files" }
            assertEquals("Only the single top app bar title should say 'Largest files' (no duplicate sub-heading)", 1, largestHeadingCount)

            val loadMoreBtn = collectViews(decor).filterIsInstance<Button>().first { it.visibility == View.VISIBLE && it.text.toString().startsWith("Show more") }
            val activeFileContainer = if (fileGrid.visibility == View.VISIBLE) fileGrid else collectViews(decor).filterIsInstance<ListView>().first()
            assertTrue(
                "Load more footer (${screenTop(loadMoreBtn)}) must sit BELOW the visible file container (${screenTop(activeFileContainer)})",
                screenTop(loadMoreBtn) >= screenTop(activeFileContainer)
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun unifiedDeviceIndexingHasSingleEntryPointAndStaysPausedAfterStopOrPause() {
        File(tempStorageRoot, "Documents/indexing_sample.txt").apply {
            parentFile?.mkdirs()
            writeText("Unified indexing verification content 2026")
        }
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also {
            it.get().automaticIndexDownloadModelForTest = false
        }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Rescan storage") }

            // 1. Settings dialog must NOT expose a competing 'Index next 250' button — only 'Open search index'.
            collectViews(decor).filterIsInstance<Button>().first { it.contentDescription == "Settings" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val settingsDlg = ShadowAlertDialog.getLatestAlertDialog()!!
            val settingsRoot = settingsDlg.window!!.decorView
            measureAndLayout(settingsRoot, 700, 1400)
            val settingsTexts = visibleTexts(settingsRoot)
            assertTrue("Settings dialog must expose 'Open search index': $settingsTexts", settingsTexts.contains("Open search index"))
            assertFalse("Settings must not have duplicate 'Index next 250' action: $settingsTexts", settingsTexts.contains("Index next 250"))

            // Open Search inside files directly from Settings dialog
            collectViews(settingsRoot).filterIsInstance<Button>().first { it.text == "Open search index" }.performClick()
            val indexTexts = waitForText(activity, decor, 720, 1600) { it.contains("Check for new files") }
            assertFalse("Index screen must not show legacy 'Index next 250': $indexTexts", indexTexts.contains("Index next 250"))
            assertFalse("Index screen must not show competing 'Index folder…': $indexTexts", indexTexts.contains("Index folder…"))
            assertTrue(
                "External SAF section must explain why removable SD/USB folders are separate: $indexTexts",
                indexTexts.contains("SD card or USB folder")
            )

            // 2. Hitting Stop/Pause must keep indexing paused and NEVER auto-restart background indexing right after Stop.
            val pauseContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            var pauseClicked = false
            IndexUi.renderIndexPage(
                activity = activity,
                parent = pauseContainer,
                overview = null,
                overviewLoading = true,
                overviewError = null,
                busy = true,
                latestReport = "",
                showIssues = false,
                safTreeUri = null,
                safHits = emptyList(),
                safSearchPerformed = false,
                onRefreshOverview = {},
                onIndexDeviceFiles = {},
                onToggleIssues = {},
                onChooseExternalFolder = {},
                onIndexExternalFolder = { _, _ -> },
                onSearchExternalFolder = {},
                onCompareExternalModes = {},
                onOpenExternalHit = { _, _ -> },
                paused = false,
                activeProgress = "Indexing device files: 12 / 100",
                onPauseIndexing = { pauseClicked = true }
            )
            measureAndLayout(pauseContainer, 720, 1600)
            val pauseBtn = collectViews(pauseContainer).filterIsInstance<Button>().first { it.text == "Pause indexing" }
            pauseBtn.performClick()
            assertTrue("Pause indexing button must invoke onPauseIndexing", pauseClicked)

            // Trigger global Stop via stopButton while on Goal planner -> automaticIndexPaused must lock to true!
            val latch = java.util.concurrent.CountDownLatch(1)
            val started = java.util.concurrent.CountDownLatch(1)
            activity.beforeGoalLocalPlanHookForTest = {
                started.countDown()
                latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
            }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Storage" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Goal planner") }
            val gpLabel = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Goal planner" }
            var gpRow: View? = gpLabel
            while (gpRow != null && !gpRow.isClickable) gpRow = gpRow.parent as? View
            gpRow!!.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Build local plan ($0)") }

            val goalField = collectViews(decor).filterIsInstance<EditText>().first { it.contentDescription == "File management goal" }
            goalField.setText("Organize documents")
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Build local plan ($0)" }.performClick()
            assertTrue("Goal planning task started", started.await(3, java.util.concurrent.TimeUnit.SECONDS))
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)

            // Tap Stop in the progress bar -> must pause automatic indexing and NOT kick off background indexing after Stop!
            val stopBtn = collectViews(decor).filterIsInstance<Button>().first { it.visibility == View.VISIBLE && it.text == "Stop" }
            stopBtn.performClick()
            latch.countDown()
            Shadows.shadowOf(activity.mainLooper).idle()
            Thread.sleep(80)
            Shadows.shadowOf(activity.mainLooper).idle()

            assertTrue("Automatic indexing must remain paused after hitting Stop", activity.isAutomaticIndexPausedForTest())
            assertFalse("Indexing must not auto-restart behind the user's Stop tap", activity.isIndexingActiveForTest())
        } finally {
            controller.get().beforeGoalLocalPlanHookForTest = null
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun pausedIndexingSurvivesRelaunchUntilExplicitResume() {
        val docs = File(tempStorageRoot, "Documents").apply { mkdirs() }
        File(docs, "initial.txt").writeText("initial_before_pause_token")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val catalog = FileCatalog.get(context)
        val reader = Index(context)
        val controller1 = Robolectric.buildActivity(RecoveryActivity::class.java)
            .create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        var controller2: org.robolectric.android.controller.ActivityController<RecoveryActivity>? = null
        try {
            val activity1 = controller1.get()
            val decor1 = activity1.window.decorView
            waitForText(activity1, decor1, 720, 1600) { texts ->
                texts.any { it.startsWith(WorkStatus.FINISHED) }
            }

            // Pause via Stop while on Goal planner (same user path that locks automaticIndexPaused).
            val latch = CountDownLatch(1)
            val started = CountDownLatch(1)
            activity1.beforeGoalLocalPlanHookForTest = {
                started.countDown()
                latch.await(3, TimeUnit.SECONDS)
            }
            val gpLabel = collectViews(decor1).filterIsInstance<TextView>().first { it.text == "Goal planner" }
            var gpRow: View? = gpLabel
            while (gpRow != null && !gpRow.isClickable) gpRow = gpRow.parent as? View
            gpRow!!.performClick()
            waitForText(activity1, decor1, 720, 1600) { it.contains("Build local plan ($0)") }
            collectViews(decor1).filterIsInstance<EditText>()
                .first { it.contentDescription == "File management goal" }
                .setText("Organize documents")
            collectViews(decor1).filterIsInstance<Button>().first { it.text == "Build local plan ($0)" }.performClick()
            assertTrue("Goal planning task started", started.await(3, TimeUnit.SECONDS))
            Shadows.shadowOf(activity1.mainLooper).idle()
            measureAndLayout(decor1, 720, 1600)
            collectViews(decor1).filterIsInstance<Button>().first { it.visibility == View.VISIBLE && it.text == "Stop" }.performClick()
            latch.countDown()
            Shadows.shadowOf(activity1.mainLooper).idle()
            assertTrue("Pause must be active before relaunch", activity1.isAutomaticIndexPausedForTest())
            controller1.pause().stop().destroy()

            // Add a brand-new file while app is closed, then recreate/relaunch Activity.
            File(docs, "after_pause_secret.txt").writeText("never_auto_index_while_paused_token")
            controller2 = Robolectric.buildActivity(RecoveryActivity::class.java)
                .create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
            val activity2 = controller2.get()
            val decor2 = activity2.window.decorView
            assertTrue("Pause preference must survive Activity recreation/relaunch", activity2.isAutomaticIndexPausedForTest())

            // Wait for startup folder scan to discover the new file in catalog.
            val scanDeadline = System.currentTimeMillis() + 8_000L
            var discovered = false
            while (System.currentTimeMillis() < scanDeadline) {
                Shadows.shadowOf(activity2.mainLooper).idle()
                if (catalog.snapshot().items.any { it.path == "Documents/after_pause_secret.txt" }) {
                    discovered = true
                    break
                }
                Thread.sleep(25)
            }
            assertTrue("Startup scan must still discover new files in FileCatalog", discovered)
            Thread.sleep(200)
            Shadows.shadowOf(activity2.mainLooper).idle()
            assertTrue("Indexing must remain paused after startup scan finishes", activity2.isAutomaticIndexPausedForTest())
            assertFalse("Background indexing must not start automatically while paused", activity2.isIndexingActiveForTest())
            val hitsWhilePaused = reader.sharedSearch(tempStorageRoot, "never_auto_index_while_paused_token", 10).first
            assertTrue("New file must NOT be auto-indexed while paused: $hitsWhilePaused", hitsWhilePaused.isEmpty())

            // Explicit Resume from Search inside files clears persisted pause and indexes the new file.
            collectViews(decor2).filterIsInstance<Button>().first { it.contentDescription == "Settings" }.performClick()
            Shadows.shadowOf(activity2.mainLooper).idle()
            val settingsRoot = ShadowAlertDialog.getLatestAlertDialog()!!.window!!.decorView
            collectViews(settingsRoot).filterIsInstance<Button>().first { it.text == "Open search index" }.performClick()
            waitForText(activity2, decor2, 720, 1600) { it.contains("Resume indexing") }
            collectViews(decor2).filterIsInstance<Button>().first { it.text == "Resume indexing" }.performClick()

            val indexDeadline = System.currentTimeMillis() + 8_000L
            var indexedAfterResume = false
            while (System.currentTimeMillis() < indexDeadline) {
                Shadows.shadowOf(activity2.mainLooper).idle()
                val hits = reader.sharedSearch(tempStorageRoot, "never_auto_index_while_paused_token", 10).first
                if (hits.any { it.path == "Documents/after_pause_secret.txt" }) {
                    indexedAfterResume = true
                    break
                }
                Thread.sleep(25)
            }
            assertTrue("Explicit Resume indexing must index files added while paused", indexedAfterResume)
            assertFalse("Pause flag must clear after explicit Resume", activity2.isAutomaticIndexPausedForTest())
        } finally {
            reader.dispose()
            controller1.get().beforeGoalLocalPlanHookForTest = null
            controller2?.pause()?.stop()?.destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun manualIndexingFollowsUpOnFilesDiscoveredMidPass() {
        val docs = File(tempStorageRoot, "Documents").apply { mkdirs() }
        File(docs, "first_batch.txt").writeText("alpha_first_batch_token")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val catalog = FileCatalog.get(context)
        val reader = Index(context)
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java)
            .create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { texts ->
                texts.any { it.startsWith(WorkStatus.FINISHED) }
            }

            collectViews(decor).filterIsInstance<Button>().first { it.contentDescription == "Settings" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val settingsRoot = ShadowAlertDialog.getLatestAlertDialog()!!.window!!.decorView
            collectViews(settingsRoot).filterIsInstance<Button>().first { it.text == "Open search index" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Check for new files") }

            // Simulate folder discovery finishing AFTER manual indexing captured its initial snapshot.
            activity.duringIndexBatchHookForTest = {
                File(docs, "late_discovered.txt").writeText("late_discovery_preserved_token")
                catalog.requestRefresh()
                catalog.populate({}, {})
            }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Check for new files" }.performClick()

            val deadline = System.currentTimeMillis() + 8_000L
            var foundLateFile = false
            while (System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                val hits = reader.sharedSearch(tempStorageRoot, "late_discovery_preserved_token", 10).first
                if (hits.any { it.path == "Documents/late_discovered.txt" }) {
                    foundLateFile = true
                    break
                }
                Thread.sleep(25)
            }
            assertTrue("Files discovered mid-manual-indexing must be picked up by follow-up indexing", foundLateFile)
        } finally {
            reader.dispose()
            controller.get().duringIndexBatchHookForTest = null
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun catalogReadsKeepWorkingWhileTheScanRuns() {
        // On a 245k-file phone the scan runs for minutes. Folder sizes, search and Largest read the same
        // catalog and must not wait for it to finish (they did when the scan locked the whole database helper).
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val catalog = FileCatalog.get(ctx)
        catalog.requestRefresh()
        val inScan = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val scan = pool.submit {
                catalog.populate({}, {
                    inScan.countDown()
                    release.await(10, TimeUnit.SECONDS)
                })
            }
            assertTrue("Scan reached a commit point", inScan.await(5, TimeUnit.SECONDS))
            val read = pool.submit<Int> { catalog.folderTotals("", includeCompletedZero = true).size + catalog.summary().count.toInt() }
            val finished = try { read.get(3, TimeUnit.SECONDS); true } catch (_: java.util.concurrent.TimeoutException) { false }
            release.countDown()
            scan.get(10, TimeUnit.SECONDS)
            assertTrue("Catalog reads must not wait for the running scan", finished)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun filesRootShowsKnownFolderSizesWhileFreshOnesLoad() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        val release = CountDownLatch(1)
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            // Storage already knows the top folders' sizes once the scan is done.
            waitForText(activity, decor, 720, 1600) { it.contains("Rescan storage") && it.contains("Largest files") }
            activity.beforeFolderTotalsForTest = { release.await(10, TimeUnit.SECONDS) }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Files" }.performClick()
            val texts = waitForText(activity, decor, 720, 1600) { it.contains("Documents") && it.contains("DCIM") }
            assertFalse("Root folders must not read 'Size unknown' while sizes reload: $texts", texts.contains("Size unknown"))
            assertTrue("Documents shows its known count at once: $texts", texts.contains("2 files"))
        } finally {
            release.countDown()
            controller.get().beforeFolderTotalsForTest = null
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun filesShowsTheFolderAtOnceEvenWhenFolderSizesAreSlow() {
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java).create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        val release = CountDownLatch(1)
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Files") }
            activity.beforeFolderTotalsForTest = { release.await(10, TimeUnit.SECONDS) }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Files" }.performClick()
            val texts = waitForText(activity, decor, 720, 1600) { it.contains("Documents") && it.contains("DCIM") }
            assertTrue("Folder list shows while sizes are still loading: $texts", texts.contains("Documents") && texts.contains("DCIM"))
            assertFalse("No loading placeholder once the list is shown: $texts", texts.any { it.contains("Opening folder") })
        } finally {
            release.countDown()
            controller.get().beforeFolderTotalsForTest = null
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun pauseTakesEffectAtOnceEvenWhenReadingIsStuckInASlowStep() {
        File(tempStorageRoot, "Documents").apply { mkdirs() }.let { File(it, "a.txt").writeText("pause_probe_token") }
        val release = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.CountDownLatch(1)
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java)
            .create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { texts -> texts.any { it.startsWith(WorkStatus.FINISHED) } }
            collectViews(decor).filterIsInstance<Button>().first { it.contentDescription == "Settings" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val settingsRoot = ShadowAlertDialog.getLatestAlertDialog()!!.window!!.decorView
            collectViews(settingsRoot).filterIsInstance<Button>().first { it.text == "Open search index" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Check for new files") }

            // A step that ignores interrupts, like a slow model download on the phone.
            activity.duringIndexBatchHookForTest = {
                entered.countDown()
                while (true) {
                    try { if (release.await(50, java.util.concurrent.TimeUnit.MILLISECONDS)) break } catch (_: InterruptedException) {}
                }
            }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Check for new files" }.performClick()
            assertTrue("Reading reached the slow step", entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            waitForText(activity, decor, 720, 1600) { it.contains("Pause indexing") }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Pause indexing" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)
            assertFalse("Pause must not leave the strip saying it is still running",
                visibleTexts(decor).any { it.startsWith(WorkStatus.SEARCHABLE) && !it.contains("Paused") })
            // Still stuck in the slow step, yet the app already shows it paused.
            assertEquals(1L, release.count)
            waitForText(activity, decor, 720, 1600) { it.contains("Resume indexing") }
        } finally {
            release.countDown()
            controller.get().duringIndexBatchHookForTest = null
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun sparseLargestFilesFilterDoesNotAutoPaginateWithoutScrolling() {
        val dl = File(tempStorageRoot, "Download").apply { mkdirs() }
        // 1 largest audio file (guaranteed in initial 160-item page) + 199 non-audio files -> 200 total
        File(dl, "voice_memo.mp3").writeBytes(ByteArray(4096) { 1 })
        for (i in 1..199) {
            File(dl, "blob_%03d.bin".format(i)).writeBytes(ByteArray(128 + i) { 2 })
        }
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java)
            .create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { texts ->
                texts.any { it.contains("200") } && texts.contains("Largest files")
            }

            // Open Largest files
            val largestLabel = collectViews(decor).filterIsInstance<TextView>().first { it.text == "Largest files" }
            var rowView: View? = largestLabel
            while (rowView != null && !rowView.isClickable) rowView = rowView.parent as? View
            rowView!!.performClick()

            waitForText(activity, decor, 720, 1600) { texts ->
                texts.any { it.startsWith("Show more · 160 of ") }
            }

            // Switch to sparse Audio filter (1 matching item on screen) WITHOUT scrolling in List mode.
            // The type filter is one chip that opens a short list (no second row of chips).
            collectViews(decor).filterIsInstance<TextView>().first { it.text == "All types ▾" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val typeDialog = ShadowAlertDialog.getLatestAlertDialog()!!
            typeDialog.listView.performItemClick(null, StorageToolkit.MediaCategory.AUDIO.ordinal, 0L)
            Shadows.shadowOf(activity.mainLooper).idle()
            waitForText(activity, decor, 720, 1600) { texts ->
                texts.any { it.contains("1 audio") } && texts.contains("Audio ▾")
            }
            // Largest files gives the search bar's room to the list.
            // isShown is false for every view in this setup, so walk the parents' visibility instead.
            fun visibleUpTree(v: View): Boolean {
                var cur: View? = v
                while (cur != null) {
                    if (cur.visibility != View.VISIBLE) return false
                    cur = cur.parent as? View
                }
                return true
            }
            val searchBars = collectViews(decor).filterIsInstance<android.widget.EditText>().filter { it.hint == "Search all files" }
            assertTrue("The search bar exists on this screen's layout", searchBars.isNotEmpty())
            assertTrue("Search bar hidden on Largest files", searchBars.none(::visibleUpTree))
            repeat(3) {
                measureAndLayout(decor, 720, 1600)
                Thread.sleep(60)
                Shadows.shadowOf(activity.mainLooper).idle()
            }
            val fileList = collectViews(decor).filterIsInstance<ListView>().first()
            assertEquals("ListView must lay out the 1 matching audio file", 1, fileList.childCount)
            val listTexts = visibleTexts(decor)
            assertTrue(
                "Sparse Audio filter in List mode must NOT auto-fetch more pages on layout: $listTexts",
                listTexts.any { it.startsWith("Show more · 160 of ") }
            )

            // Switch to Grid mode (still 1 matching tile, NO scrolling) -> must STILL stay at 160 loaded.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "List" }.performClick()
            repeat(3) {
                measureAndLayout(decor, 720, 1600)
                Thread.sleep(60)
                Shadows.shadowOf(activity.mainLooper).idle()
            }
            val fileGrid = collectViews(decor).filterIsInstance<GridView>().first()
            assertEquals("GridView must lay out the 1 matching audio tile", 1, fileGrid.childCount)
            val gridTexts = visibleTexts(decor)
            assertTrue(
                "Sparse Audio filter in Grid mode must NOT auto-fetch more pages on layout: $gridTexts",
                gridTexts.any { it.startsWith("Show more · 160 of ") }
            )

            // Explicit tap on Load more button still fetches the next page.
            collectViews(decor).filterIsInstance<Button>()
                .first { it.visibility == View.VISIBLE && it.text.toString().startsWith("Show more · 160 of ") }
                .performClick()
            val afterLoadMore = waitForText(activity, decor, 720, 1600) { texts ->
                texts.none { it.startsWith("Show more · ") }
            }
            assertTrue(
                "Explicit Load more tap must load the remaining files: $afterLoadMore",
                afterLoadMore.none { it.startsWith("Show more · ") }
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35])
    fun goalPlannerPreservesUnicodeNumberCategoriesInNarrowNamedScope() {
        assertEquals(listOf("project", "m²"), GoalPlanner.subjectTokens("Project m²"))
        assertEquals(listOf("phase", "ⅳ"), GoalPlanner.subjectTokens("Phase Ⅳ"))

        val m2Dir = File(tempStorageRoot, "Documents/Project m²").apply { mkdirs() }
        val mDir = File(tempStorageRoot, "Documents/Project m").apply { mkdirs() }
        val m2File = File(m2Dir, "floorplan.txt").apply { writeText("area metrics") }
        val mFile = File(mDir, "unrelated.txt").apply { writeText("generic note") }

        val m2Item = Recovery.Item(m2File, "Documents/Project m²/floorplan.txt", m2File.length(), m2File.lastModified())
        val mItem = Recovery.Item(mFile, "Documents/Project m/unrelated.txt", mFile.length(), mFile.lastModified())

        val intent = GoalPlanner.parseIntent("Organize \"Project m²\" into Archive/AreaPlans")
        assertTrue("Exact Unicode superscript subject must be permitted", GoalPlanner.permitsScope(intent, m2Item))
        assertFalse(
            "Goal scoped to 'Project m²' must NOT admit files from 'Project m'",
            GoalPlanner.permitsScope(intent, mItem)
        )

        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "goal_unicode_scope_${UUID.randomUUID()}.db"
        val store = GoalPlanStore(context, dbName)
        val idx = Index(context)
        try {
            val plan = GoalPlanner.buildLocalPlan(
                goalText = "Organize \"Project m²\" into Archive/AreaPlans",
                scopeFolder = "",
                storageRoot = tempStorageRoot,
                snapshot = Recovery.Snapshot(tempStorageRoot, listOf(m2Item, mItem), 0L, 10L),
                index = idx,
                store = store,
                selectedModel = Haiku.ClaudeModel.HAIKU
            )
            val actionPaths = plan.actions.map { it.sourcePath }
            assertTrue("Plan must include Documents/Project m²/floorplan.txt: $actionPaths", actionPaths.contains(m2Item.path))
            assertFalse(
                "Plan for 'Project m²' must NEVER include mutation for Documents/Project m/unrelated.txt: $actionPaths",
                actionPaths.contains(mItem.path)
            )
        } finally {
            idx.dispose()
            store.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun resumeThenPauseWhileWaitingNeverStartsIndexing() {
        val docs = File(tempStorageRoot, "Documents").apply { mkdirs() }
        File(docs, "seed.txt").writeText("seed_initial_token")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val catalog = FileCatalog.get(context)
        val reader = Index(context)
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java)
            .create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { texts ->
                texts.any { it.startsWith(WorkStatus.FINISHED) }
            }

            // Open Search inside files and add an unindexed file to catalog.
            collectViews(decor).filterIsInstance<Button>().first { it.contentDescription == "Settings" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val settingsRoot = ShadowAlertDialog.getLatestAlertDialog()!!.window!!.decorView
            collectViews(settingsRoot).filterIsInstance<Button>().first { it.text == "Open search index" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Check for new files") }

            File(docs, "queued_after_pause.txt").writeText("must_not_index_after_pause_token")
            catalog.requestRefresh()
            catalog.populate({}, {})

            // 1. Hold indexWorker busy so tapping Resume queues the INDEX task while waiting.
            val blocker1Started = CountDownLatch(1)
            val blocker1Release = CountDownLatch(1)
            activity.submitIndexWorkerBarrierForTest {
                blocker1Started.countDown()
                blocker1Release.await(5, TimeUnit.SECONDS)
            }
            assertTrue("Index worker barrier 1 entered", blocker1Started.await(3, TimeUnit.SECONDS))

            val hookRanCount = AtomicInteger(0)
            activity.duringIndexBatchHookForTest = { hookRanCount.incrementAndGet() }

            // Tap Check for new files (Resume path) while worker is busy, then immediately tap Pause indexing while waiting.
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Check for new files" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Pause indexing") }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Pause indexing" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()

            assertTrue("Pause must lock automaticIndexPaused immediately", activity.isAutomaticIndexPausedForTest())
            assertFalse("Waiting Resume must clear active indexing immediately on Pause", activity.isIndexingActiveForTest())

            // Release the blocker and drain indexWorker completely.
            blocker1Release.countDown()
            activity.submitIndexWorkerBarrierForTest {}.get(5, TimeUnit.SECONDS)
            Shadows.shadowOf(activity.mainLooper).idle()

            assertEquals("Queued Resume task must NEVER execute after Pause", 0, hookRanCount.get())
            assertTrue(
                "Unindexed file must stay unindexed after Pause-while-waiting",
                reader.sharedSearch(tempStorageRoot, "must_not_index_after_pause_token", 10).first.isEmpty()
            )
            assertTrue("Indexing must remain paused after queue drains", activity.isAutomaticIndexPausedForTest())
            assertFalse("Indexing must not start after queue drains", activity.isIndexingActiveForTest())

            // 2. Repeat from explicit "Resume indexing" button -> top-bar "Stop" while waiting.
            waitForText(activity, decor, 720, 1600) { it.contains("Resume indexing") }
            val blocker2Started = CountDownLatch(1)
            val blocker2Release = CountDownLatch(1)
            activity.submitIndexWorkerBarrierForTest {
                blocker2Started.countDown()
                blocker2Release.await(5, TimeUnit.SECONDS)
            }
            assertTrue("Index worker barrier 2 entered", blocker2Started.await(3, TimeUnit.SECONDS))

            activity.duringIndexBatchHookForTest = { hookRanCount.incrementAndGet() }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Resume indexing" }.performClick()
            // The Search inside files page shows progress in its own header; the top-bar strip (with Stop)
            // shows it on every other page.
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)
            assertFalse("Index page must not repeat indexing in the top-bar strip", visibleTexts(decor).contains("Stop"))
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Storage" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Stop") }
            collectViews(decor).filterIsInstance<Button>().first { it.visibility == View.VISIBLE && it.text == "Stop" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            clickRow(decor, "Search inside files")
            Shadows.shadowOf(activity.mainLooper).idle()

            blocker2Release.countDown()
            activity.submitIndexWorkerBarrierForTest {}.get(5, TimeUnit.SECONDS)
            Shadows.shadowOf(activity.mainLooper).idle()

            assertEquals("Queued Resume task must NEVER execute after top-bar Stop", 0, hookRanCount.get())
            assertTrue(
                "Unindexed file must still stay unindexed after Stop-while-waiting",
                reader.sharedSearch(tempStorageRoot, "must_not_index_after_pause_token", 10).first.isEmpty()
            )
            assertTrue("Indexing must remain paused after Stop-while-waiting", activity.isAutomaticIndexPausedForTest())

            // 3. Explicit Resume WITHOUT pausing afterward indexes the file cleanly.
            activity.duringIndexBatchHookForTest = null
            waitForText(activity, decor, 720, 1600) { it.contains("Resume indexing") }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Resume indexing" }.performClick()
            val deadline = System.currentTimeMillis() + 8_000L
            var indexedLater = false
            while (System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(activity.mainLooper).idle()
                if (reader.sharedSearch(tempStorageRoot, "must_not_index_after_pause_token", 10).first
                        .any { it.path == "Documents/queued_after_pause.txt" }
                ) {
                    indexedLater = true
                    break
                }
                Thread.sleep(25)
            }
            assertTrue("Subsequent unpaused Resume must still index normally", indexedLater)
            assertFalse("Unpaused Resume must clear paused flag", activity.isAutomaticIndexPausedForTest())
        } finally {
            reader.dispose()
            controller.get().duringIndexBatchHookForTest = null
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun externalFolderSearchWorksWhileDeviceIndexingIsPaused() {
        File(tempStorageRoot, "Documents/device_note.txt").apply {
            parentFile?.mkdirs()
            writeText("Device storage note 2026")
        }
        val externalFile = Files.createTempFile("ext-paused-", ".txt").toFile().apply {
            writeText("External PausedDeviceSearchToken quarterly ledger 9876")
        }
        val authority = "com.issisx.filemanager.testdocs.paused"
        val treeUri = Uri.parse("content://$authority/tree/paused-root")
        val docName = "paused_ledger.txt"
        InMemoryDocsProvider.file = externalFile
        InMemoryDocsProvider.docId = "doc-paused-1"
        InMemoryDocsProvider.docName = docName

        val providerController = Robolectric.buildContentProvider(InMemoryDocsProvider::class.java).create(authority)
        val controller = Robolectric.buildActivity(RecoveryActivity::class.java)
            .create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { texts ->
                texts.any { it.startsWith(WorkStatus.FINISHED) }
            }

            fun awaitEnabledButton(label: String, timeoutMillis: Long = 10_000L): Button {
                val deadline = System.currentTimeMillis() + timeoutMillis
                while (System.currentTimeMillis() < deadline) {
                    Shadows.shadowOf(activity.mainLooper).idle()
                    measureAndLayout(decor, 720, 1600)
                    val btn = collectViews(decor).filterIsInstance<Button>().firstOrNull {
                        it.visibility == View.VISIBLE && it.text == label && it.isEnabled
                    }
                    if (btn != null) return btn
                    Thread.sleep(25)
                }
                val snap = collectViews(decor).filterIsInstance<Button>()
                    .filter { it.visibility == View.VISIBLE }
                    .map { "${it.text}(enabled=${it.isEnabled})" }
                throw AssertionError("Timed out waiting for enabled button '$label'; visible=$snap; indexBusy=${activity.isLaneBusyForTest("INDEX")}")
            }

            // Open Search inside files via Settings -> Open search index.
            collectViews(decor).filterIsInstance<Button>().first { it.contentDescription == "Settings" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val settingsRoot = ShadowAlertDialog.getLatestAlertDialog()!!.window!!.decorView
            collectViews(settingsRoot).filterIsInstance<Button>().first { it.text == "Open search index" }.performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Check for new files") && it.contains("Choose folder…") }

            // Attach external folder via Choose folder…
            awaitEnabledButton("Choose folder…").performClick()
            val pickerLaunch = Shadows.shadowOf(activity).nextStartedActivityForResult
            assertNotNull("Expected ACTION_OPEN_DOCUMENT_TREE launch", pickerLaunch)
            Shadows.shadowOf(activity).receiveResult(
                pickerLaunch!!.intent,
                Activity.RESULT_OK,
                Intent().setData(treeUri)
            )
            waitForText(activity, decor, 720, 1600) { it.contains("Index folder") && it.contains("Search attached folder…") }

            // Pause device indexing (hold barrier, start device indexing, tap Pause indexing, drain barrier).
            val barrierStarted = CountDownLatch(1)
            val barrierRelease = CountDownLatch(1)
            activity.submitIndexWorkerBarrierForTest {
                barrierStarted.countDown()
                barrierRelease.await(5, TimeUnit.SECONDS)
            }
            assertTrue("Index worker barrier entered", barrierStarted.await(3, TimeUnit.SECONDS))
            awaitEnabledButton("Check for new files").performClick()
            waitForText(activity, decor, 720, 1600) { it.contains("Pause indexing") }
            collectViews(decor).filterIsInstance<Button>().first { it.text == "Pause indexing" }.performClick()
            barrierRelease.countDown()
            activity.submitIndexWorkerBarrierForTest {}.get(5, TimeUnit.SECONDS)
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)

            assertTrue("Device indexing must be paused", activity.isAutomaticIndexPausedForTest())
            assertFalse("INDEX lane must not stay busy after pause", activity.isLaneBusyForTest("INDEX"))

            // 1. Index the attached external folder while device indexing is paused -> must complete cleanly and stay paused.
            awaitEnabledButton("Index folder").performClick()
            val externalTexts = waitForText(activity, decor, 720, 1600) { texts ->
                texts.any { it.contains("External folder · 1 file read") }
            }
            assertTrue("Attached folder results must be identified separately: $externalTexts",
                externalTexts.any { it.contains("External folder · 1 file read") })
            assertFalse("INDEX lane must finish external folder indexing", activity.isLaneBusyForTest("INDEX"))
            assertTrue("Device indexing must remain paused after external folder index", activity.isAutomaticIndexPausedForTest())
            val searchBtn = awaitEnabledButton("Search attached folder…")
            assertTrue("Search attached folder… must be enabled while device indexing is paused", searchBtn.isEnabled)

            // 2. Search the attached external folder while device indexing is paused -> must NOT freeze!
            searchBtn.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            val searchDlg = ShadowAlertDialog.getLatestAlertDialog()!!
            val dlgRoot = searchDlg.window!!.decorView
            collectViews(dlgRoot).filterIsInstance<EditText>().first().setText("PausedDeviceSearchToken")
            collectViews(dlgRoot).filterIsInstance<CheckBox>().first().isChecked = false
            searchDlg.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

            waitForText(activity, decor, 720, 1600) { texts ->
                texts.contains(docName) && texts.any { it.contains("1 match") }
            }
            assertFalse("INDEX lane must not freeze after external search while paused", activity.isLaneBusyForTest("INDEX"))
            assertTrue("Search attached folder… must re-enable after external search while paused", awaitEnabledButton("Search attached folder…").isEnabled)
            assertTrue("Index folder must re-enable after external search while paused", awaitEnabledButton("Index folder").isEnabled)
            assertTrue("Device indexing must remain paused after external search", activity.isAutomaticIndexPausedForTest())
        } finally {
            externalFile.delete()
            providerController.shutdown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun stoppingQueuedCopiesAndCleanupScansReenablesControls() {
        val payload = "duplicate payload for queued cancellation check".repeat(8)
        File(tempStorageRoot, "Download/queued_dup_a.txt").apply {
            parentFile?.mkdirs()
            writeText(payload)
        }
        File(tempStorageRoot, "Download/queued_dup_b.txt").apply {
            parentFile?.mkdirs()
            writeText(payload)
        }

        val controller = Robolectric.buildActivity(RecoveryActivity::class.java)
            .create().also { it.get().automaticIndexDownloadModelForTest = false }.start().resume()
        try {
            val activity = controller.get()
            val decor = activity.window.decorView
            waitForText(activity, decor, 720, 1600) { it.contains("Exact duplicates") && it.contains("Cleanup suggestions") }

            fun tapRow(label: String) {
                val tv = collectViews(decor).filterIsInstance<TextView>().first { it.text == label }
                var v: View? = tv
                while (v != null && !v.isClickable) v = v.parent as? View
                assertNotNull("Row '$label' must be clickable", v)
                v!!.performClick()
            }

            fun awaitEnabledButton(label: String, timeoutMillis: Long = 10_000L): Button {
                val deadline = System.currentTimeMillis() + timeoutMillis
                while (System.currentTimeMillis() < deadline) {
                    Shadows.shadowOf(activity.mainLooper).idle()
                    measureAndLayout(decor, 720, 1600)
                    val btn = collectViews(decor).filterIsInstance<Button>().firstOrNull {
                        it.visibility == View.VISIBLE && it.text == label && it.isEnabled
                    }
                    if (btn != null) return btn
                    Thread.sleep(25)
                }
                val snap = collectViews(decor).filterIsInstance<Button>()
                    .filter { it.visibility == View.VISIBLE }
                    .map { "${it.text}(enabled=${it.isEnabled})" }
                throw AssertionError("Timed out waiting for enabled button '$label'; visible=$snap; analysisBusy=${activity.isLaneBusyForTest("ANALYSIS")}")
            }

            // 1. Hold analysisWorker busy so opening Exact duplicates queues scanCopies().
            val blocker1Started = CountDownLatch(1)
            val blocker1Release = CountDownLatch(1)
            activity.submitAnalysisWorkerBarrierForTest {
                blocker1Started.countDown()
                blocker1Release.await(5, TimeUnit.SECONDS)
            }
            assertTrue("Analysis worker barrier 1 entered", blocker1Started.await(3, TimeUnit.SECONDS))

            tapRow("Exact duplicates")
            waitForText(activity, decor, 720, 1600) { texts ->
                texts.contains("Scanning duplicates…") && texts.contains("Stop")
            }

            // Tap Stop while the Copies scan is still queued.
            collectViews(decor).filterIsInstance<Button>().first { it.visibility == View.VISIBLE && it.text == "Stop" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)

            assertFalse("ANALYSIS lane must clear immediately when stopping queued Copies scan", activity.isLaneBusyForTest("ANALYSIS"))
            val scanBtnAfterStop = awaitEnabledButton("Scan for duplicates")
            assertTrue("Scan for duplicates must re-enable immediately after stopping queued scan", scanBtnAfterStop.isEnabled)
            assertFalse("Must not stay stuck on Scanning duplicates…", visibleTexts(decor).contains("Scanning duplicates…"))

            // Release barrier, drain queue, and prove Scan for duplicates runs cleanly without leaving Copies.
            blocker1Release.countDown()
            activity.submitAnalysisWorkerBarrierForTest {}.get(5, TimeUnit.SECONDS)
            Shadows.shadowOf(activity.mainLooper).idle()

            awaitEnabledButton("Scan for duplicates").performClick()
            waitForText(activity, decor, 720, 1600) { texts ->
                texts.contains("Scan for duplicates") && texts.any { it.contains("duplicate copies") }
            }
            assertTrue("Scan for duplicates must complete cleanly after prior queued Stop", awaitEnabledButton("Scan for duplicates").isEnabled)

            // 2. Navigate back to Storage and hold analysisWorker busy so opening Cleanup suggestions queues analyzeCleanup().
            activity.onBackPressed()
            waitForText(activity, decor, 720, 1600) { it.contains("Cleanup suggestions") }

            val blocker2Started = CountDownLatch(1)
            val blocker2Release = CountDownLatch(1)
            activity.submitAnalysisWorkerBarrierForTest {
                blocker2Started.countDown()
                blocker2Release.await(5, TimeUnit.SECONDS)
            }
            assertTrue("Analysis worker barrier 2 entered", blocker2Started.await(3, TimeUnit.SECONDS))

            tapRow("Cleanup suggestions")
            waitForText(activity, decor, 720, 1600) { texts ->
                texts.contains("Reviewing…") && texts.contains("Stop")
            }

            // Tap Stop while the Cleanup analysis is still queued.
            collectViews(decor).filterIsInstance<Button>().first { it.visibility == View.VISIBLE && it.text == "Stop" }.performClick()
            Shadows.shadowOf(activity.mainLooper).idle()
            measureAndLayout(decor, 720, 1600)

            assertFalse("ANALYSIS lane must clear immediately when stopping queued Cleanup scan", activity.isLaneBusyForTest("ANALYSIS"))
            assertTrue("Cleanup Refresh must re-enable immediately after stopping queued scan", awaitEnabledButton("Refresh").isEnabled)
            assertTrue("Cleanup Find duplicates must re-enable immediately after stopping queued scan", awaitEnabledButton("Find duplicates").isEnabled)
            assertFalse("Must not stay stuck on Reviewing…", visibleTexts(decor).contains("Reviewing…"))

            // Release barrier, drain queue, and prove Refresh runs cleanly without leaving Cleanup.
            blocker2Release.countDown()
            activity.submitAnalysisWorkerBarrierForTest {}.get(5, TimeUnit.SECONDS)
            Shadows.shadowOf(activity.mainLooper).idle()

            awaitEnabledButton("Refresh").performClick()
            waitForText(activity, decor, 720, 1600) { texts ->
                texts.contains("Refresh") && texts.contains("Find duplicates") && texts.any { it.contains("files checked") }
            }
            assertTrue("Cleanup Refresh must complete cleanly after prior queued Stop", awaitEnabledButton("Refresh").isEnabled)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    class InMemoryDocsProvider : ContentProvider() {
        companion object {
            var file: File? = null
            var docId: String = "doc-1"
            var docName: String = "doc.txt"
        }

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            val f = file ?: error("InMemoryDocsProvider.file not set")
            val cols = projection ?: arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )
            val cursor = MatrixCursor(cols)
            if (uri.toString().endsWith("/children")) {
                cursor.addRow(
                    arrayOf<Any>(
                        docId,
                        docName,
                        "text/plain",
                        f.length(),
                        f.lastModified()
                    )
                )
            }
            return cursor
        }

        override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor {
            val f = file ?: error("InMemoryDocsProvider.file not set")
            val pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
            return AssetFileDescriptor(pfd, 0L, AssetFileDescriptor.UNKNOWN_LENGTH)
        }

        override fun getType(uri: Uri): String = "text/plain"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }
}
