package com.issisx.filemanager

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClaudeMeterTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before fun setUp() { ClaudeMeter.resetForTest(); ClaudeMeter.init(ctx) }
    @After fun tearDown() { ClaudeMeter.resetForTest() }

    private fun reply(inTok: Int, outTok: Int, extra: JSONObject.() -> Unit = {}) = 200 to JSONObject()
        .put("stop_reason", "end_turn")
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "{\"groups\":[]}")))
        .put("usage", JSONObject().put("input_tokens", inTok).put("output_tokens", outTok).apply(extra)).toString()

    @Test
    fun workingOnlyWhileTheRequestIsOutAndChargedFromAnthropicsTokenCounts() {
        assertFalse(ClaudeMeter.working())
        var seenWorking = false
        val (_, id) = ClaudeMeter.track(ClaudeMeter.Feature.GOAL_PLAN, Haiku.ClaudeModel.SONNET, "batch 1") {
            seenWorking = ClaudeMeter.working() && ClaudeMeter.liveNow().single().label == "batch 1"
            reply(10_000, 2_000)
        }
        assertTrue("Working while the request is out", seenWorking)
        assertFalse("Off once it returns", ClaudeMeter.working())
        val run = ClaudeMeter.recent().single()
        assertEquals(id, run.id)
        assertEquals(ClaudeMeter.Outcome.CHARGED, run.outcome)
        assertEquals(10_000, run.inputTokens)
        assertEquals(2_000, run.outputTokens)
        assertEquals(10_000 / 1e6 * 2.00 + 2_000 / 1e6 * 10.00, run.usd!!, 1e-12)
        assertEquals(Haiku.ClaudeModel.SONNET, run.model)
        assertEquals(ClaudeMeter.Feature.GOAL_PLAN, run.feature)
    }

    @Test
    fun errorsAreNotChargedAndNoReplyIsUnknownNeverFree() {
        ClaudeMeter.track(ClaudeMeter.Feature.GROUPS, Haiku.ClaudeModel.HAIKU, "") { 429 to "{}" }
        try {
            ClaudeMeter.track(ClaudeMeter.Feature.GROUPS, Haiku.ClaudeModel.HAIKU, "") { throw SocketTimeoutException("read") }
            fail("The error still reaches the caller")
        } catch (_: SocketTimeoutException) {}
        try {
            ClaudeMeter.track(ClaudeMeter.Feature.GROUPS, Haiku.ClaudeModel.HAIKU, "") { throw UnknownHostException("api.anthropic.com") }
            fail()
        } catch (_: UnknownHostException) {}
        ClaudeMeter.track(ClaudeMeter.Feature.GROUPS, Haiku.ClaudeModel.HAIKU, "") { 200 to "{\"content\":[]}" }
        assertFalse(ClaudeMeter.working())
        val runs = ClaudeMeter.recent().sortedBy { it.id }
        assertEquals(ClaudeMeter.Outcome.NOT_CHARGED, runs[0].outcome)
        assertEquals("Error 429 · rate limit · not charged", runs[0].note)
        assertEquals(ClaudeMeter.Outcome.UNKNOWN, runs[1].outcome)
        assertNull("No reply: cost unknown, not $0", runs[1].usd)
        assertEquals(ClaudeMeter.Outcome.NOT_CHARGED, runs[2].outcome)
        assertEquals("No connection · not sent", runs[2].note)
        assertEquals(ClaudeMeter.Outcome.UNKNOWN, runs[3].outcome)
        val t = ClaudeMeter.totals()
        assertEquals(0.0, t.allUsd, 0.0)
        assertEquals(4, t.runs)
        assertEquals(2, t.unknownRuns)
    }

    @Test
    fun cacheTokensCountAsInput() {
        ClaudeMeter.track(ClaudeMeter.Feature.GROUPS, Haiku.ClaudeModel.OPUS, "") {
            reply(1_000, 0) { put("cache_read_input_tokens", 500).put("cache_creation_input_tokens", 250) }
        }
        assertEquals(1_750, ClaudeMeter.recent().single().inputTokens)
    }

    @Test
    fun totalsSplitTodayThisMonthAndAllTime() {
        val now = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 19, 15, 0, 0) }.timeInMillis
        fun at(month: Int, day: Int, hour: Int) = Calendar.getInstance().apply { set(2026, month, day, hour, 0, 0) }.timeInMillis
        fun run(at: Long, usd: Double?, outcome: ClaudeMeter.Outcome = ClaudeMeter.Outcome.CHARGED) = ClaudeMeter.Run(
            0, at, at, ClaudeMeter.Feature.GOAL_PLAN, Haiku.ClaudeModel.HAIKU, "", 0, 0, usd, outcome, ""
        )
        val t = ClaudeMeter.totalsOf(
            listOf(
                run(at(Calendar.DECEMBER, 19, 0), 0.25),  // today, just after midnight
                run(at(Calendar.DECEMBER, 18, 23), 0.50), // yesterday
                run(at(Calendar.DECEMBER, 1, 0), 1.00),   // first of the month
                run(at(Calendar.NOVEMBER, 30, 23), 2.00), // last month
                run(at(Calendar.DECEMBER, 19, 10), null, ClaudeMeter.Outcome.UNKNOWN)
            ),
            now, since = 123L
        )
        assertEquals(0.25, t.todayUsd, 1e-12)
        assertEquals(1.75, t.monthUsd, 1e-12)
        assertEquals(3.75, t.allUsd, 1e-12)
        assertEquals(1, t.unknownRuns)
        assertEquals(4, t.chargedRuns)
        assertEquals(123L, t.sinceMillis)
    }

    @Test
    fun savedAcrossRestartsWithTheStartDate() {
        ClaudeMeter.track(ClaudeMeter.Feature.GROUPS, Haiku.ClaudeModel.HAIKU, "12 files") { reply(50_000, 4_000) }
        val since = ClaudeMeter.totals().sinceMillis
        assertTrue("Start date saved", since != null && since > 0)
        // A new store over the same file, as after the app restarts.
        val app = ctx
        ClaudeMeter.javaClass.getDeclaredField("store").apply { isAccessible = true }.set(ClaudeMeter, null)
        ClaudeMeter.init(app)
        val t = ClaudeMeter.totals()
        assertEquals(0.007, t.allUsd, 1e-12)
        assertEquals(since, t.sinceMillis)
        assertEquals("12 files", ClaudeMeter.recent().single().label)
    }

    @Test
    fun aRequestSentBeforeTheAppWasKilledShowsAsUnknownAfterRestart() {
        ClaudeMeter.begin(ClaudeMeter.Feature.GOAL_PLAN, Haiku.ClaudeModel.OPUS, "batch 2 · 40 files", System.currentTimeMillis())
        assertTrue(ClaudeMeter.working())
        assertTrue("A request still out isn't in the finished list", ClaudeMeter.recent().isEmpty())
        assertEquals(0, ClaudeMeter.totals().runs)
        // The process dies here; the next launch opens the store again.
        ClaudeMeter.javaClass.getDeclaredField("store").apply { isAccessible = true }.set(ClaudeMeter, null)
        ClaudeMeter.init(ctx)
        val run = ClaudeMeter.recent().single()
        assertEquals(ClaudeMeter.Outcome.UNKNOWN, run.outcome)
        assertEquals(ClaudeMeter.CLOSED_BEFORE_REPLY, run.note)
        assertNull(run.usd)
        assertEquals("batch 2 · 40 files", run.label)
        assertEquals(1, ClaudeMeter.totals().unknownRuns)
    }

    @Test
    fun nothingIsSentWhenTheCostRecordCantBeSaved() {
        ClaudeMeter.failWritesForTest = setOf("pending")
        var sent = false
        val plan = Haiku.prepare("taxes", listOf(Haiku.Candidate("Documents/a.pdf", "", 10L)), Haiku.ClaudeModel.HAIKU)
        try {
            Haiku.execute(plan, "sk-ant-test", object : Haiku.Transport {
                override fun post(url: String, apiKey: String, payload: String): Pair<Int, String> { sent = true; return reply(1, 1) }
            })
            fail("Refused before sending")
        } catch (e: ClaudeMeter.NotSentException) {
            assertTrue(e.message!!.contains("nothing was sent to Claude"))
        }
        assertFalse("Never sent", sent)
        assertFalse(ClaudeMeter.working())
        assertTrue(ClaudeMeter.recent().isEmpty())
        assertEquals(0, ClaudeMeter.totals().runs)
    }

    @Test
    fun aChargeWhoseRecordCantBeUpdatedStillShowsAtOnce() {
        ClaudeMeter.failWritesForTest = setOf("finish")
        ClaudeMeter.track(ClaudeMeter.Feature.GROUPS, Haiku.ClaudeModel.HAIKU, "12 files") { reply(50_000, 4_000) }
        assertFalse(ClaudeMeter.working())
        val run = ClaudeMeter.recent().single()
        assertEquals(ClaudeMeter.Outcome.CHARGED, run.outcome)
        assertEquals(0.007, run.usd!!, 1e-12)
        assertEquals(ClaudeMeter.NOT_SAVED, run.note)
        val t = ClaudeMeter.totals()
        assertEquals("Counted once", 1, t.runs)
        assertEquals(0.007, t.allUsd, 1e-12)
        assertEquals(0.007, t.todayUsd, 1e-12)
    }

    @Test
    fun aPaidReplyThatCantBeUsedStaysChargedWithANote() {
        val plan = Haiku.prepare("taxes", listOf(Haiku.Candidate("Documents/a.pdf", "", 10L)), Haiku.ClaudeModel.HAIKU)
        val incomplete = object : Haiku.Transport {
            override fun post(url: String, apiKey: String, payload: String) = 200 to JSONObject()
                .put("stop_reason", "max_tokens")
                .put("content", JSONArray())
                .put("usage", JSONObject().put("input_tokens", 900).put("output_tokens", 4500)).toString()
        }
        try {
            Haiku.execute(plan, "sk-ant-test", incomplete)
            fail("Incomplete reply is refused")
        } catch (_: IllegalArgumentException) {}
        val run = ClaudeMeter.recent().single()
        assertEquals(ClaudeMeter.Outcome.CHARGED, run.outcome)
        assertEquals(Haiku.actualUsd(Haiku.ClaudeModel.HAIKU, 900, 4500), run.usd!!, 1e-12)
        assertEquals("Charged, but the reply couldn't be used", run.note)
        assertEquals("1 file", run.label)
    }

    @Test
    fun moneyNeverShowsASmallChargeAsFree() {
        assertEquals("$0.00", ClaudeMeter.money(0.0))
        assertEquals("<$0.0001", ClaudeMeter.money(0.00004))
        assertEquals("$0.0070", ClaudeMeter.money(0.007))
        assertEquals("$1.23", ClaudeMeter.money(1.2345))
    }

    @Test
    fun statusFileLineIsSafe() {
        val line = ClaudeMeter.statusLine(ClaudeMeter.Totals(0.00004, 0.5, 1.25, 3, 2, 1, 1L), workingNow = true)
        assertEquals("Claude spend: working now, today under $0.0001, month $0.50, all $1.25, requests 3, unknown cost 1", line)
        assertTrue(PhoneStatus.isSafe(PhoneStatus.HEADER + "\n" + line + "\n"))
    }
}
