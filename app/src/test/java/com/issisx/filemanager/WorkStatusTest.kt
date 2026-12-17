package com.issisx.filemanager

import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class WorkStatusTest {
    private lateinit var saved: Locale

    @Before fun pinLocale() { saved = Locale.getDefault(); Locale.setDefault(Locale.US) }
    @After fun restoreLocale() { Locale.setDefault(saved) }

    @Test fun indexingProgressBecomesPlainCountWithPercent() {
        val line = WorkStatus.searchable("Indexing file 1203 of 24000 · report.pdf")
        assertEquals("Making files searchable · 1,203 of 24,000", line.headline)
        assertEquals(WorkStatus.ON_DEVICE, line.detail)
        assertEquals(5, line.percent)
    }

    @Test fun reusedFilesCountTowardProgress() {
        val line = WorkStatus.searchable("Checking file 12000 of 24000 · already indexed")
        assertEquals("Making files searchable · 12,000 of 24,000", line.headline)
        assertEquals(50, line.percent)
    }

    @Test fun modelPreparationHasNoFakePercent() {
        assertEquals("Making files searchable…", WorkStatus.searchable("").headline)
        for (raw in listOf("Getting smart search ready", "Downloading optional search model (up to 45 seconds)…", "Getting ready · 12,000 files checked")) {
            val line = WorkStatus.searchable(raw)
            assertEquals("Making files searchable · getting ready", line.headline)
            assertNull(line.percent)
            // The Activity sheet names the step instead of a bare "Starting…".
            assertEquals(raw, WorkStatus.activityDetail(raw))
        }
    }

    @Test fun progressNeverExceedsTotal() {
        assertEquals(100, WorkStatus.searchable("Indexing file 30 of 20 · x").percent)
    }

    @Test fun otherLaneMessagesPassThrough() {
        val line = WorkStatus.searchableOr("Indexing external folder…")
        assertEquals("Indexing external folder…", line.text)
        assertNull(line.percent)
    }

    @Test fun findingFilesShowsCountOnceKnown() {
        assertEquals("Finding your files…\n${WorkStatus.ON_DEVICE}", WorkStatus.finding(null).text)
        assertEquals("Finding your files · 3,400 found", WorkStatus.finding(3400).headline)
    }

    @Test fun compactProgressDistinguishesChecksFromSearchResults() {
        val line = WorkStatus.localProgress("Indexing file 1203 of 24000 · private.pdf")
        assertEquals("Text search · On device · 5%", line.headline)
        assertEquals("1,203 of 24,000 checked", line.detail)
        assertEquals("1,203 of 24,000 files checked · 5%", WorkStatus.activityDetail("Checking file 1203 of 24000"))
        val preparing = WorkStatus.localProgress("Getting ready · 3,000 files checked")
        assertNull(preparing.percent)
        assertEquals("3,000 files checked", preparing.detail)
    }

    @Test fun limitOnlyRepeatedFileUpdates() {
        val gate = WorkStatus.ProgressGate()
        assertEquals(true, gate.accept("Getting smart search ready", 0L))
        assertEquals(true, gate.accept("Downloading optional search model", 1L))
        assertEquals(true, gate.accept("Checking file 0 of 10", 2L))
        assertEquals(true, gate.accept("Indexing file 1 of 10", 3L))
        assertEquals(false, gate.accept("Indexing file 2 of 10", 4L))
        assertEquals(true, gate.accept("Indexing file 3 of 10", 300_000_003L))
    }

    @Test fun finishedWording() {
        assertEquals(WorkStatus.FINISHED, WorkStatus.finished(false))
        assertEquals("Making files searchable · continuing shortly", WorkStatus.finished(true))
        assertEquals("Search pass finished · 1,234 files searchable", WorkStatus.finished(false, 1234))
        assertEquals("Search pass finished · 1 file searchable", WorkStatus.finished(false, 1))
        assertEquals("Search pass finished · no readable files found", WorkStatus.finished(false, 0))
    }
}
