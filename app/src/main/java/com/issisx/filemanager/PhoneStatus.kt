package com.issisx.filemanager

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * A short plain-text status of what the app is doing, saved as one file in the user's own Google Drive
 * (folder [FOLDER_NAME], file [FILE_NAME], updated in place) so a remote helper can see the phone's state
 * without screenshots.
 *
 * Privacy: only numbers, yes/no and fixed words go in. Never file or folder names, paths, search text,
 * goal text, keys or account details. [Facts] has no free-text fields except the app version, device model
 * and crash exception class names, which are reduced to safe characters, and [isSafe] rejects any output
 * that could hold a path before it is uploaded.
 */
object PhoneStatus {
    const val FOLDER_NAME = "File Manager status"
    const val FILE_NAME = "phone-status.txt"
    const val INTERVAL_MS = 5 * 60_000L
    const val HEADER = "File Manager phone status"
    private const val PREFS = "phone_status"

    enum class Work(val words: String) {
        FINDING_FILES("finding files"),
        MAKING_SEARCHABLE("making files searchable"),
        CLAUDE("Claude (paid)"),
        CHANGING_FILES("changing files"),
        OTHER_TASK("another task on this phone"),
        DRIVE_TRANSFER("Drive transfer"),
        SEARCH("search")
    }

    data class Facts(
        val writtenAtMillis: Long,
        val appVersion: String,
        val appBuild: Long,
        val androidSdk: Int,
        val deviceModel: String,
        val foreground: Boolean,
        val appOpenMinutes: Long,
        val work: List<Work>,
        val filesFound: Long?,
        val foldersLeft: Long?,
        val filesSkipped: Long?,
        val filesUnconfirmed: Long?,
        val scanFinishedAtMillis: Long?,
        val scanRunning: Boolean,
        val scanPaused: Boolean,
        val searchableFiles: Int?,
        val indexEntries: Int?,
        val textParts: Int?,
        val smartParts: Int?,
        val smartSearchReady: Boolean?,
        val indexProblems: Int?,
        val indexRunning: Boolean,
        val indexPaused: Boolean,
        val indexQueued: Boolean,
        val searchableGained: Int?,
        val minutesSinceLastSample: Double?,
        val driveTransferRunning: Boolean,
        val goalPlans: Int,
        val claudeBatchesDone: Int,
        val claudeKeySaved: Boolean,
        val lastCrashTypes: List<String>,
        val lastCrashAtMillis: Long?,
        val lastCrashFrames: List<String> = emptyList(),
        val lastCrashBuild: Long? = null,
        val lastCrashDuring: String? = null,
        val screenPicturesOn: Boolean = false,
        val screenPicturesWords: String? = null,
        val scanChecking: Boolean = false,
        /** The launch check in this run of the app: time taken, folders looked at, changed, files edited in place. */
        val checkMs: Long? = null,
        val checkFolders: Int? = null,
        val checkChanged: Int? = null,
        val checkEdited: Int? = null,
        val checkRelisted: Int? = null,
        /** The last folder listing in this run of the app: folders listed and time taken. */
        val listedFolders: Long? = null,
        val listedMs: Long? = null,
        /** [ClaudeMeter.statusLine]: on/off and dollar totals, numbers and fixed words only. */
        val claudeSpend: String? = null
    )

    private val SAFE_WORD = Regex("[^A-Za-z0-9 ._-]")
    private val CLASS_NAME = Regex("^[A-Za-z_][A-Za-z0-9_$]*(\\.[A-Za-z_][A-Za-z0-9_$]*)+$")
    private val LINE = Regex("^[A-Z][A-Za-z ]*: [A-Za-z0-9 ,.:%+()_$-]*$")

    /** Version names and device models can hold anything a build sets; keep plain letters, digits and dots. */
    fun safeWord(value: String?, max: Int = 40): String =
        value.orEmpty().replace(SAFE_WORD, "").trim().take(max).ifBlank { "unknown" }

    /** Exception class names from a saved crash report. Paths, messages, operations and stack lines are dropped. */
    fun crashTypes(report: String?): List<String> {
        if (report.isNullOrBlank()) return emptyList()
        // CrashReport keeps the first 12,000 characters; a cut-off last stack line could look like a class name.
        val lines = reportLines(report)
        val first = lines.firstOrNull { it.startsWith("Exception: ") }?.removePrefix("Exception: ")?.trim()
        // The report lists each cause's class name on its own line; stack lines carry ".method:line".
        val causes = lines.filter { !it.contains(':') && CLASS_NAME.matches(it) }
        return (listOfNotNull(first) + causes).filter { CLASS_NAME.matches(it) && it.length <= 120 }.distinct().take(4)
    }

    private val FRAME = Regex("^[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*\\.[A-Za-z0-9_$<>-]+:-?[0-9]+$")
    private const val APP_PACKAGE = "com.issisx.filemanager."
    /** Screens the crash report's "Operation" can start with. Anything else (a folder, a search) is never kept. */
    private val SCREENS = setOf(
        "Startup", "Home", "Files", "Search", "Goals", "Groups", "Cleanup", "Copies", "Drive", "Index",
        "Settings", "Largest", "Storage", "Transfers"
    )

    private fun reportLines(report: String): List<String> =
        // CrashReport keeps the first 12,000 characters; a cut-off last stack line could look like a frame.
        (if (report.length >= 12_000) report.lines().dropLast(1) else report.lines()).map { it.trim() }

    /**
     * Where a saved crash happened, as code locations only ("Class.method:line"): the very top frame, then the
     * first frames inside this app. App classes lose their package prefix. Messages and operations are dropped.
     */
    fun crashFrames(report: String?): List<String> {
        if (report.isNullOrBlank()) return emptyList()
        val frames = reportLines(report).filter { FRAME.matches(it) && it.length <= 160 }
        val top = frames.firstOrNull()
        val app = frames.filter { it.startsWith(APP_PACKAGE) }.take(3)
        return (listOfNotNull(top) + app).distinct()
            .map { it.removePrefix(APP_PACKAGE).replace("<", "").replace(">", "") }
            .take(4)
    }

    /** The app build that saved the crash, if the report has one (reports from older apps don't). */
    fun crashBuild(report: String?): Long? =
        report?.let { reportLines(it).firstOrNull { line -> line.startsWith("Build: ") } }
            ?.removePrefix("Build: ")?.trim()?.toLongOrNull()

    /** The screen the app was on when it crashed, only if it is one of the app's own screen names. */
    fun crashScreen(report: String?): String? =
        report?.let { reportLines(it).firstOrNull { line -> line.startsWith("Operation: ") } }
            ?.removePrefix("Operation: ")?.substringBefore(" / ")?.trim()?.takeIf { it in SCREENS }

    private fun count(v: Long) = String.format(Locale.US, "%,d", v)
    private fun yesNo(v: Boolean) = if (v) "yes" else "no"

    fun render(f: Facts, zone: TimeZone = TimeZone.getDefault()): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = zone }
        val clock = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = zone }
        fun day(ms: Long): String {
            val minutes = zone.getOffset(ms) / 60_000
            val sign = if (minutes < 0) "-" else "+"
            return stamp.format(Date(ms)) + String.format(Locale.US, " UTC%s%02d:%02d", sign, kotlin.math.abs(minutes) / 60, kotlin.math.abs(minutes) % 60)
        }
        val lines = ArrayList<String>()
        lines += HEADER
        lines += "Written: ${day(f.writtenAtMillis)}"
        lines += "App: ${safeWord(f.appVersion)} build ${f.appBuild}"
        lines += "Phone: Android SDK ${f.androidSdk}, ${safeWord(f.deviceModel)}"
        lines += "App open: ${yesNo(f.foreground)}, running for ${f.appOpenMinutes} min"
        lines += "Working on: " + (f.work.distinct().joinToString(", ") { it.words }.ifBlank { "nothing" })
        lines += "Files found: " + (f.filesFound?.let { found ->
            "${count(found)} (folders left ${count(f.foldersLeft ?: 0)}, skipped ${count(f.filesSkipped ?: 0)}, not yet confirmed ${count(f.filesUnconfirmed ?: 0)})"
        } ?: "not counted yet")
        lines += "File scan: " + when {
            f.scanRunning && f.scanChecking -> "checking for changes"
            f.scanRunning -> "running"
            f.scanPaused -> "paused"
            f.scanFinishedAtMillis != null && f.scanFinishedAtMillis > 0 -> "finished at ${clock.format(Date(f.scanFinishedAtMillis))}"
            else -> "not run yet"
        }
        if (f.checkMs != null) {
            lines += String.format(Locale.US, "Last check: %.1f s, %s folders, %s changed, %s files edited, %s listed by turn", f.checkMs / 1000.0,
                count((f.checkFolders ?: 0).toLong()), count((f.checkChanged ?: 0).toLong()), count((f.checkEdited ?: 0).toLong()),
                count((f.checkRelisted ?: 0).toLong()))
        }
        if (f.listedFolders != null && f.listedMs != null) {
            lines += String.format(Locale.US, "Last listing: %s folders in %.1f s", count(f.listedFolders), f.listedMs / 1000.0)
        }
        lines += "Text search: " + when {
            f.indexRunning -> "running"
            f.indexPaused -> "paused"
            f.indexQueued -> "queued"
            else -> "idle"
        }
        lines += "Searchable files: " + (f.searchableFiles?.let { n ->
            val gained = f.searchableGained
            val minutes = f.minutesSinceLastSample
            if (gained != null && minutes != null && minutes > 0.05) {
                val sign = if (gained >= 0) "+" else ""
                String.format(Locale.US, "%s (%s%s in last %.1f min, %.0f per min)", count(n.toLong()), sign, count(gained.toLong()), minutes, gained / minutes)
            } else count(n.toLong())
        } ?: "not loaded yet")
        if (f.indexEntries != null) {
            lines += "Search index: ${count(f.indexEntries.toLong())} entries, ${count((f.textParts ?: 0).toLong())} text parts, " +
                "${count((f.smartParts ?: 0).toLong())} smart search parts, smart search ready ${yesNo(f.smartSearchReady == true)}"
        }
        lines += "Index problems: ${f.indexProblems ?: 0}"
        lines += "Drive transfer running: ${yesNo(f.driveTransferRunning)}"
        lines += "Screen pictures: " + (f.screenPicturesWords ?: if (f.screenPicturesOn) "on" else "off")
        lines += "Goal plans: ${f.goalPlans}, Claude batches done ${f.claudeBatchesDone}, Claude key saved ${yesNo(f.claudeKeySaved)}"
        f.claudeSpend?.let { lines += it }
        lines += "Last crash: " + if (f.lastCrashTypes.isEmpty()) "none saved" else {
            f.lastCrashTypes.joinToString(" caused by ") + (f.lastCrashAtMillis?.let { " at ${day(it)}" } ?: "")
        }
        if (f.lastCrashTypes.isNotEmpty()) {
            lines += "Crash where: " + f.lastCrashFrames.joinToString(", ").ifBlank { "not saved" }
            lines += "Crash build: " + (f.lastCrashBuild?.toString() ?: "not saved (older app)") +
                ", screen " + (f.lastCrashDuring ?: "unknown")
        }
        return lines.joinToString("\n") + "\n"
    }

    /** True only for text shaped like [render]'s output: fixed labels, no slashes or other path characters. */
    fun isSafe(text: String): Boolean {
        if (text.contains('/') || text.contains('\\') || text.contains('@')) return false
        val lines = text.trimEnd('\n').lines()
        if (lines.firstOrNull() != HEADER) return false
        return lines.drop(1).all { LINE.matches(it) }
    }

    // --- Settings: on by default, plus the result of the last attempt. ---

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", true)

    fun setEnabled(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("enabled", on).apply()
    }

    /** [account] is the Google account the file went to; kept on this phone only, to show in Settings. */
    fun recordResult(context: Context, atMillis: Long, saved: Boolean, problem: String?, account: String? = null) {
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("lastAttemptAt", atMillis)
            .putString("lastProblem", if (saved) null else problem ?: "Not saved")
        if (saved) edit.putLong("lastSavedAt", atMillis)
        if (saved && !account.isNullOrBlank()) edit.putString("account", account)
        edit.apply()
    }

    /** One plain line for Settings, e.g. "Last saved 14:42" or "Not saved yet · Connect Google Drive first". */
    fun settingsLine(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!enabled(context)) return "Off"
        val saved = prefs.getLong("lastSavedAt", 0L)
        val problem = prefs.getString("lastProblem", null)
        val account = prefs.getString("account", null)
        val time = SimpleDateFormat("MMM d, h:mm a", Locale.US)
        val where = account?.let { " to $it" } ?: ""
        return when {
            problem != null && saved > 0 -> "Last saved ${time.format(Date(saved))}$where · latest try: $problem"
            problem != null -> "Not saved yet · $problem"
            saved > 0 -> "Last saved ${time.format(Date(saved))}$where"
            else -> "Saves every 5 minutes while the app is open, to the Google account you use for Drive uploads"
        }
    }
}
