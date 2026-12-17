package com.issisx.filemanager

import java.text.NumberFormat
import java.util.Locale

/**
 * Plain-language wording for background work shown in the status strip and on the
 * "Search inside files" page. Two steps run by themselves after launch:
 *  1. "Finding your files" builds the file list (names, sizes, dates).
 *  2. "Making files searchable" reads file contents on this phone so Search can look inside.
 * Neither step uses a paid AI service, so neither shows the AI badge.
 */
object WorkStatus {
    /** [percent] is 0..100 when progress is measurable, otherwise null (spinner only). */
    data class Line(val headline: String, val detail: String = "", val percent: Int? = null) {
        val text: String get() = if (detail.isBlank()) headline else "$headline\n$detail"
    }

    const val FINDING = "Finding your files"
    const val SEARCHABLE = "Making files searchable"
    /** Neutral: a finished pass can still leave unreadable or unsupported files without content. */
    const val FINISHED = "Search is up to date"
    const val PAUSED = "Paused making files searchable"
    const val ON_DEVICE = "On this phone, free. Keep using the app."
    const val RESUME = "Resume"

    private val progressPattern = Regex("""^(?:Indexing|Checking) file (\d+) of (\d+)""")

    fun count(n: Long): String = NumberFormat.getIntegerInstance(Locale.getDefault()).format(n)

    fun finding(found: Long?): Line =
        Line(if (found != null && found > 0) "$FINDING · ${count(found)} found" else "$FINDING…", ON_DEVICE)

    /** Translate raw progress from [Index] into a plain headline with a measurable percentage. */
    fun searchable(raw: String): Line {
        val match = progressPattern.find(raw.trim())
        if (match != null) {
            val done = match.groupValues[1].toIntOrNull() ?: 0
            val total = match.groupValues[2].toIntOrNull() ?: 0
            if (total > 0) {
                val clamped = done.coerceIn(0, total)
                val percent = ((clamped.toLong() * 100) / total).toInt()
                return Line("$SEARCHABLE · ${count(clamped.toLong())} of ${count(total.toLong())}", ON_DEVICE, percent)
            }
        }
        if (isSetupStep(raw)) return Line("$SEARCHABLE · getting ready", ON_DEVICE)
        return Line("$SEARCHABLE…", ON_DEVICE)
    }

    /** Steps before the first file is read, worth showing as they are instead of a bare "Starting…". */
    private fun isSetupStep(raw: String): Boolean {
        val t = raw.trim()
        return t.startsWith("Getting ready") || t.startsWith("Getting smart search ready") || t.startsWith("Downloading optional search model")
    }

    /** Like [searchable], but keeps messages that carry no file count (e.g. external folders) as they are. */
    fun searchableOr(raw: String): Line =
        if (progressPattern.containsMatchIn(raw.trim())) searchable(raw) else Line(raw)

    /** One plain line for the Activity sheet while files are being read. */
    fun activityDetail(raw: String): String {
        val line = searchable(raw)
        val match = progressPattern.find(raw.trim())
            ?: return if (isSetupStep(raw)) raw.trim() else "Starting…"
        val total = match.groupValues[2].toLongOrNull() ?: return "Starting…"
        val done = (match.groupValues[1].toLongOrNull() ?: 0L).coerceIn(0L, total)
        return "${count(done)} of ${count(total)} files with text" + (line.percent?.let { " · $it%" } ?: "")
    }

    const val ACTIVITY_FOOTNOTE = "Notes and documents are read first, then screenshots, then photos. " +
        "Videos, music and apps have no text to read, so they are skipped. Smart search, which finds " +
        "files by meaning, is part of this and also runs on this phone for free."

    /** Why reading stopped, in plain words. Never shows exception text. */
    fun pauseReason(error: Throwable): String {
        val message = error.message.orEmpty()
        return when {
            error is SecurityException || message.contains("permission", ignoreCase = true) ->
                "storage access is off"
            error is OutOfMemoryError -> "the phone ran low on memory"
            else -> "a file could not be read"
        }
    }

    /** Status-strip and index-page wording once a pass ends. */
    fun finished(moreToDo: Boolean, searchableFiles: Int? = null): String = when {
        moreToDo -> "$SEARCHABLE · continuing shortly"
        searchableFiles == null -> FINISHED
        searchableFiles == 0 -> "$FINISHED · no readable files found"
        else -> "$FINISHED · ${count(searchableFiles.toLong())} ${if (searchableFiles == 1) "file" else "files"} searchable"
    }
}
