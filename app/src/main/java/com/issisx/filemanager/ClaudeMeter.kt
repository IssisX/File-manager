package com.issisx.filemanager

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLHandshakeException

/**
 * Every request to Claude goes through [track]: it knows whether Claude is working right now, and it saves what
 * each request cost from the token counts Anthropic returns with the reply (times [Haiku.ClaudeModel] list
 * prices). Nothing else in the app talks to Claude, so the totals cover all paid use since the ledger started.
 *
 * A request that got an error back is not charged by Anthropic. A request that got no reply at all (timeout,
 * dropped connection after sending) may have been charged; it is kept as "unknown", never counted as $0.
 */
object ClaudeMeter {
    enum class Feature(val label: String) {
        GOAL_PLAN("Goal plan"),
        GROUPS("Claude groups");

        companion object {
            fun fromName(raw: String?): Feature = entries.firstOrNull { it.name == raw } ?: GOAL_PLAN
        }
    }

    /** PENDING: sent (or about to be), no answer yet. Saved before sending, so a killed app can't lose it. */
    enum class Outcome { CHARGED, NOT_CHARGED, UNKNOWN, PENDING }

    const val CLOSED_BEFORE_REPLY = "App closed before the reply · Anthropic may have charged it"
    const val NOT_SAVED = "Not saved on this phone (storage full?) · shown until the app closes"

    /** The cost record couldn't be saved before sending, so the request was not sent. */
    class NotSentException : IllegalStateException(
        "Couldn't save the cost record on this phone (storage may be full), so nothing was sent to Claude. Free some space and try again."
    )

    /** Test hook: writes named here ("pending", "finish") fail as a full disk would. */
    @Volatile internal var failWritesForTest: Set<String> = emptySet()
    /** Finished requests whose saved row couldn't be updated: shown from memory so a charge never goes missing. */
    private val unsaved = CopyOnWriteArrayList<Run>()

    data class Live(
        val id: Long,
        val feature: Feature,
        val model: Haiku.ClaudeModel,
        val label: String,
        val startedAtMillis: Long
    )

    data class Run(
        val id: Long,
        val startedAtMillis: Long,
        val endedAtMillis: Long,
        val feature: Feature,
        val model: Haiku.ClaudeModel,
        val label: String,
        val inputTokens: Int,
        val outputTokens: Int,
        /** Dollars from Anthropic's token counts; null when the cost is unknown. */
        val usd: Double?,
        val outcome: Outcome,
        val note: String
    ) {
        val seconds: Long get() = ((endedAtMillis - startedAtMillis) / 1000L).coerceAtLeast(0L)
    }

    data class Totals(
        val todayUsd: Double,
        val monthUsd: Double,
        val allUsd: Double,
        val runs: Int,
        val chargedRuns: Int,
        val unknownRuns: Int,
        /** When the ledger started counting (first open of the build that added it). */
        val sinceMillis: Long?
    )

    private val nextLiveId = AtomicLong(1)
    private val live = CopyOnWriteArrayList<Live>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    @Volatile private var store: Store? = null
    /** Runs kept in memory when no store is open (unit tests of the request code). */
    private val memoryRuns = CopyOnWriteArrayList<Run>()

    fun init(context: Context) {
        val app = context.applicationContext
        if (store?.app === app) return
        synchronized(this) {
            if (store?.app !== app) store = Store(app)
        }
    }

    /** Called on the thread that changed the state; listeners hop to the UI thread themselves. */
    fun addListener(listener: () -> Unit) { listeners.add(listener) }
    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }
    private fun changed() = listeners.forEach { runCatching { it() } }

    fun liveNow(): List<Live> = live.toList()
    fun working(): Boolean = live.isNotEmpty()

    /**
     * Sends one request through [send] (which returns HTTP status and body), marking Claude as working while it
     * runs and saving what it cost. Returns the response and the saved run's id (for [annotate]).
     */
    fun track(
        feature: Feature,
        model: Haiku.ClaudeModel,
        label: String,
        now: () -> Long = System::currentTimeMillis,
        send: () -> Pair<Int, String>
    ): Pair<Pair<Int, String>, Long> {
        // No durable record, no request: a charge must never happen without a trace.
        val (entry, id) = begin(feature, model, label, now())
        var result: Pair<Int, String>? = null
        var error: Throwable? = null
        try {
            result = send()
        } catch (e: Throwable) {
            error = e
        }
        val run = runFor(entry, now(), result, error)
        try {
            finish(id, run)
        } catch (_: Throwable) {
            // The pending row stays as it is (it becomes "unknown" on the next launch); until then the
            // real outcome is shown from memory.
            unsaved.add(run.copy(id = id, note = listOf(run.note, NOT_SAVED).filter { it.isNotBlank() }.joinToString(" · ")))
        }
        live.remove(entry)
        changed()
        if (error != null) throw error
        return result!! to id
    }

    /** Marks Claude as working and saves a pending row before anything is sent. */
    internal fun begin(feature: Feature, model: Haiku.ClaudeModel, label: String, startedAt: Long): Pair<Live, Long> {
        val entry = Live(nextLiveId.getAndIncrement(), feature, model, label.take(80), startedAt)
        val pending = Run(0L, startedAt, startedAt, feature, model, entry.label, 0, 0, null, Outcome.PENDING, "")
        val id = try {
            if ("pending" in failWritesForTest) throw android.database.sqlite.SQLiteFullException("test")
            save(pending)
        } catch (_: Throwable) { -1L }
        if (id <= 0) throw NotSentException()
        live.add(entry)
        changed()
        return entry to id
    }

    private fun finish(id: Long, run: Run) {
        if ("finish" in failWritesForTest) throw android.database.sqlite.SQLiteFullException("test")
        val s = store
        when {
            s != null -> check(s.replace(id, run) == 1) { "Cost record not updated" }
            else -> memoryRuns.replaceAll { if (it.id == id) run.copy(id = id) else it }
        }
    }

    internal fun runFor(entry: Live, endedAt: Long, result: Pair<Int, String>?, error: Throwable?): Run {
        fun run(inTok: Int, outTok: Int, usd: Double?, outcome: Outcome, note: String) = Run(
            id = 0L, startedAtMillis = entry.startedAtMillis, endedAtMillis = endedAt, feature = entry.feature,
            model = entry.model, label = entry.label, inputTokens = inTok, outputTokens = outTok, usd = usd,
            outcome = outcome, note = note
        )
        if (error != null) {
            // Never reached Anthropic: nothing was sent, so nothing can be charged.
            val unsent = error is UnknownHostException || error is ConnectException || error is SSLHandshakeException ||
                error is IllegalArgumentException
            if (error is InterruptedException || error is java.io.InterruptedIOException && error !is java.net.SocketTimeoutException)
                return run(0, 0, null, Outcome.UNKNOWN, "Stopped before the reply · Anthropic may have charged it")
            return if (unsent) run(0, 0, 0.0, Outcome.NOT_CHARGED, "No connection · not sent")
            else run(0, 0, null, Outcome.UNKNOWN, "No reply · Anthropic may have charged it")
        }
        val (status, body) = result ?: return run(0, 0, null, Outcome.UNKNOWN, "No reply · Anthropic may have charged it")
        if (status != 200) return run(0, 0, 0.0, Outcome.NOT_CHARGED, "Error ${status} · ${errorWords(status)} · not charged")
        val usage = runCatching { JSONObject(body).optJSONObject("usage") }.getOrNull()
        // Prompt caching isn't used, but a reply that reports cache tokens still had them read or written.
        val inTok = usage?.let {
            val base = it.optInt("input_tokens", -1)
            if (base < 0) -1 else base + it.optInt("cache_creation_input_tokens", 0) + it.optInt("cache_read_input_tokens", 0)
        } ?: -1
        val outTok = usage?.optInt("output_tokens", -1) ?: -1
        if (inTok < 0 || outTok < 0) return run(0, 0, null, Outcome.UNKNOWN, "Answered without a token count · cost unknown")
        return run(inTok, outTok, Haiku.actualUsd(entry.model, inTok, outTok), Outcome.CHARGED, "")
    }

    private fun errorWords(status: Int): String = when (status) {
        401 -> "key rejected"
        403 -> "no access"
        404 -> "model not found"
        429 -> "rate limit"
        in 500..599 -> "Anthropic busy"
        else -> "request refused"
    }

    /** Adds what happened after the reply (e.g. it couldn't be used), keeping the charge as it was. */
    fun annotate(id: Long, note: String) {
        if (id <= 0) return
        val s = store
        if (s != null) runCatching { s.annotate(id, note.take(120)) }
        else memoryRuns.replaceAll { if (it.id == id) it.copy(note = note.take(120)) else it }
        unsaved.replaceAll { if (it.id == id) it.copy(note = note.take(120) + " · " + NOT_SAVED) else it }
        changed()
    }

    private fun save(run: Run): Long {
        val s = store
        if (s != null) return s.insert(run)
        val id = memoryRuns.size + 1L
        memoryRuns.add(run.copy(id = id))
        return id
    }

    /** Finished requests, newest first. One still out is in [liveNow] instead. */
    fun recent(limit: Int = 50): List<Run> {
        val saved = store?.let { runCatching { it.recent(limit) }.getOrNull() }
            ?: memoryRuns.filter { it.outcome != Outcome.PENDING }
        return withUnsaved(saved).sortedWith(compareByDescending<Run> { it.startedAtMillis }.thenByDescending { it.id }).take(limit)
    }

    fun totals(now: Long = System.currentTimeMillis()): Totals {
        val s = store
        val runs = if (s != null) runCatching { s.all() }.getOrDefault(emptyList()) else memoryRuns.toList()
        return totalsOf(withUnsaved(runs.filter { it.outcome != Outcome.PENDING }), now, s?.sinceMillis())
    }

    /** Saved runs plus the ones only held in memory (their saved row is still the pending one, so no double count). */
    private fun withUnsaved(saved: List<Run>): List<Run> {
        if (unsaved.isEmpty()) return saved
        val ids = unsaved.map { it.id }.toSet()
        return saved.filter { it.id !in ids } + unsaved
    }

    internal fun totalsOf(runs: List<Run>, now: Long, since: Long?): Totals {
        val day = startOfDay(now)
        val month = startOfMonth(now)
        var today = 0.0
        var thisMonth = 0.0
        var all = 0.0
        runs.forEach { r ->
            val usd = r.usd ?: 0.0
            all += usd
            if (r.startedAtMillis >= month) thisMonth += usd
            if (r.startedAtMillis >= day) today += usd
        }
        return Totals(
            todayUsd = today, monthUsd = thisMonth, allUsd = all, runs = runs.size,
            chargedRuns = runs.count { it.outcome == Outcome.CHARGED },
            unknownRuns = runs.count { it.outcome == Outcome.UNKNOWN },
            sinceMillis = since
        )
    }

    private fun startOfDay(now: Long): Long = Calendar.getInstance().apply {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun startOfMonth(now: Long): Long = Calendar.getInstance().apply {
        timeInMillis = startOfDay(now)
        set(Calendar.DAY_OF_MONTH, 1)
    }.timeInMillis

    /** "$0.00" for nothing, "$0.0042" under a cent (so small runs don't read as free), "$1.23" otherwise. */
    fun money(usd: Double): String = when {
        usd <= 0.0 -> "$0.00"
        usd < 0.0001 -> "<$0.0001"
        usd < 0.01 -> String.format(Locale.US, "$%.4f", usd)
        else -> String.format(Locale.US, "$%.2f", usd)
    }

    /** For the phone status file: numbers and fixed words only. */
    fun statusLine(t: Totals, workingNow: Boolean): String {
        fun m(v: Double) = money(v).replace("<", "under ")
        return "Claude spend: ${if (workingNow) "working now" else "off"}, today ${m(t.todayUsd)}, month ${m(t.monthUsd)}, " +
            "all ${m(t.allUsd)}, requests ${t.runs}, unknown cost ${t.unknownRuns}"
    }

    /** Test hook: forget every saved run and live request. */
    internal fun resetForTest() {
        live.clear()
        memoryRuns.clear()
        unsaved.clear()
        failWritesForTest = emptySet()
        store?.clear()
        store = null
        listeners.clear()
    }

    private class Store(val app: Context) : SQLiteOpenHelper(app, "claude_meter.db", null, 1) {
        private val prefs = app.getSharedPreferences("claude_meter", Context.MODE_PRIVATE)

        init {
            if (!prefs.contains("since")) prefs.edit().putLong("since", System.currentTimeMillis()).apply()
            // A store opens once per process, so a row still pending is from an app that was closed or killed
            // after sending: the reply never came back here, and Anthropic may still have charged it.
            runCatching {
                writableDatabase.update("runs", ContentValues().apply {
                    put("outcome", Outcome.UNKNOWN.name)
                    put("note", CLOSED_BEFORE_REPLY)
                }, "outcome=?", arrayOf(Outcome.PENDING.name))
            }
        }

        fun sinceMillis(): Long? = prefs.getLong("since", 0L).takeIf { it > 0 }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE runs(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    started_at INTEGER NOT NULL,
                    ended_at INTEGER NOT NULL,
                    feature TEXT NOT NULL,
                    model TEXT NOT NULL,
                    label TEXT NOT NULL,
                    input_tokens INTEGER NOT NULL,
                    output_tokens INTEGER NOT NULL,
                    usd REAL,
                    outcome TEXT NOT NULL,
                    note TEXT NOT NULL
                )"""
            )
            db.execSQL("CREATE INDEX runs_started ON runs(started_at)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

        @Synchronized fun insert(r: Run): Long = writableDatabase.insert("runs", null, ContentValues().apply {
            put("started_at", r.startedAtMillis)
            put("ended_at", r.endedAtMillis)
            put("feature", r.feature.name)
            put("model", r.model.id)
            put("label", r.label)
            put("input_tokens", r.inputTokens)
            put("output_tokens", r.outputTokens)
            if (r.usd != null) put("usd", r.usd) else putNull("usd")
            put("outcome", r.outcome.name)
            put("note", r.note)
        })

        @Synchronized fun replace(id: Long, r: Run): Int =
            writableDatabase.update("runs", ContentValues().apply {
                put("ended_at", r.endedAtMillis)
                put("input_tokens", r.inputTokens)
                put("output_tokens", r.outputTokens)
                if (r.usd != null) put("usd", r.usd) else putNull("usd")
                put("outcome", r.outcome.name)
                put("note", r.note)
            }, "id=?", arrayOf(id.toString()))

        @Synchronized fun annotate(id: Long, note: String) {
            writableDatabase.update("runs", ContentValues().apply { put("note", note) }, "id=?", arrayOf(id.toString()))
        }

        @Synchronized fun clear() {
            writableDatabase.delete("runs", null, null)
            prefs.edit().clear().apply()
            close()
        }

        fun recent(limit: Int): List<Run> = query("WHERE outcome != '${Outcome.PENDING.name}' ORDER BY started_at DESC, id DESC LIMIT $limit")
        fun all(): List<Run> = query("")

        @Synchronized private fun query(tail: String): List<Run> =
            readableDatabase.rawQuery(
                "SELECT id,started_at,ended_at,feature,model,label,input_tokens,output_tokens,usd,outcome,note FROM runs $tail",
                null
            ).use { c ->
                buildList {
                    while (c.moveToNext()) add(
                        Run(
                            id = c.getLong(0), startedAtMillis = c.getLong(1), endedAtMillis = c.getLong(2),
                            feature = Feature.fromName(c.getString(3)), model = Haiku.ClaudeModel.fromId(c.getString(4)),
                            label = c.getString(5), inputTokens = c.getInt(6), outputTokens = c.getInt(7),
                            usd = if (c.isNull(8)) null else c.getDouble(8),
                            outcome = runCatching { Outcome.valueOf(c.getString(9)) }.getOrDefault(Outcome.UNKNOWN),
                            note = c.getString(10)
                        )
                    )
                }
            }
    }
}
