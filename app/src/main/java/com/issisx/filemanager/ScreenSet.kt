package com.issisx.filemanager

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * "Every screen": with screen pictures switched on, the app draws each of its screens by itself, top to
 * bottom, at both the cover and inner screen sizes, with the user's real files, and saves the set to the
 * private Drive status folder. The user doesn't visit anything; nothing on the real screen changes (each
 * screen is drawn off-screen in one main-thread step while the user is idle, then the real one is put back).
 *
 * This object holds the plain parts: which screens, file names, how a tall screen is cut into
 * screen-sized pictures, when a new set is due, and what Settings and the status file say.
 */
object ScreenSet {
    /** One screen of the set. [page] is the app's page name, or null for a dialog drawn on its own. */
    data class Step(val index: Int, val word: String, val page: String?)

    val STEPS = listOf(
        Step(1, "Storage", "Home"),
        Step(2, "Files", "Files"),
        Step(3, "Search", "Search"),
        Step(4, "Largest files", "Largest"),
        Step(5, "Duplicates", "Copies"),
        Step(6, "Cleanup", "Cleanup"),
        Step(7, "Goal planner", "Goals"),
        Step(8, "Claude groups", "Groups"),
        Step(9, "Search inside files", "Index"),
        Step(10, "Transfers", "Drive"),
        Step(11, "Activity", null),
        Step(12, "Settings", null),
        Step(13, ClaudeUi.SHEET_WORD, null)
    )

    /** A screen size to draw at: the app window in pixels and dp. */
    data class Size(val word: String, val widthPx: Int, val heightPx: Int, val widthDp: Int, val heightDp: Int)

    /** A list screen is drawn this many screens long (the first rows; a list of thousands has no "bottom"). */
    const val LIST_SCREENS = 3
    /** No screen is cut into more pictures than this. */
    const val MAX_PARTS = 6
    /** A new set at most this often while the app is open, and on every new build. */
    const val INTERVAL_MS = 15 * 60_000L
    /** Wait this long after the app opens before starting, so the first screen settles first. */
    const val START_DELAY_MS = 5_000L
    /** After asking each screen's data to load, wait this long before drawing. */
    const val PRIME_MS = 4_000L
    /** Pause between screens, so drawing never adds up to a visible stall. */
    const val STEP_GAP_MS = 350L
    /** Only draw when nobody has touched the screen for this long. */
    const val IDLE_MS = 3_000L
    /** Give up on a run the user keeps interrupting; the next open starts again. */
    const val RUN_TIMEOUT_MS = 10 * 60_000L
    /** A set left halfway carries on at the next open within this time; after that a new one starts. */
    const val RESUME_WITHIN_MS = 30 * 60_000L

    private const val PREFS = "screen_set"
    private const val PREFIX = "Every screen"
    private val NAME = Regex("^Every screen (cover|inner) [0-9]{2} [A-Za-z]+( [A-Za-z]+)*( [1-9] of [1-9])?\\.jpg$")

    // Galaxy Z Fold6 app windows measured from the owner's screenshots (Dec 17): used for a size not seen yet.
    private const val COVER_W_DP = 310
    private const val COVER_H_DP = 683
    private const val INNER_W_DP = 594
    private const val INNER_H_DP = 614

    fun sizeWord(widthDp: Int): String = if (widthDp < 500) "cover" else "inner"

    fun fileName(size: String, step: Step, part: Int, parts: Int): String {
        val base = "$PREFIX $size ${"%02d".format(Locale.US, step.index)} ${step.word}"
        return if (parts > 1) "$base $part of $parts.jpg" else "$base.jpg"
    }

    fun isSafeName(name: String): Boolean = NAME.matches(name)

    /** The size word a set file name belongs to, or null. */
    fun sizeOf(name: String): String? = NAME.find(name)?.groupValues?.get(1)

    /** One screen at one size, e.g. "cover 02" for "Every screen cover 02 Files 2 of 3.jpg", or null. */
    fun screenKey(name: String): String? = if (NAME.matches(name)) name.removePrefix("Every screen ").take(8) else null

    /**
     * Cuts a screen [total] pixels tall into pictures one screen ([partHeight]) tall, top to bottom.
     * A last sliver shorter than a sixth of a screen joins the picture before it. At most [MAX_PARTS].
     */
    fun parts(total: Int, partHeight: Int): List<Pair<Int, Int>> {
        if (total <= 0 || partHeight <= 0) return emptyList()
        val capped = minOf(total, partHeight * MAX_PARTS)
        val out = ArrayList<Pair<Int, Int>>()
        var top = 0
        while (top < capped) {
            val left = capped - top
            val h = if (left <= partHeight + partHeight / 6) left else partHeight
            out += top to h
            top += h
        }
        return out
    }

    /** Scale so a picture is at most [ScreenPictures.MAX_WIDTH_PX] wide. */
    fun scaleFor(widthPx: Int): Float = ScreenPictures.scaleFor(widthPx)

    /**
     * Both sizes, the current one first. The current size is measured from the real window; the other is
     * the size last seen for it, or the Fold6 default, in this phone's density.
     */
    fun sizes(context: Context, currentWidthPx: Int, currentHeightPx: Int): List<Size> {
        val res = context.resources
        val density = res.displayMetrics.density
        val cfg = res.configuration
        val nowWord = sizeWord(cfg.screenWidthDp)
        val current = Size(nowWord, currentWidthPx, currentHeightPx, cfg.screenWidthDp, cfg.screenHeightDp)
        rememberSize(context, current)
        val otherWord = if (nowWord == "cover") "inner" else "cover"
        val p = prefs(context)
        val wDp = p.getInt("${otherWord}_wdp", if (otherWord == "cover") COVER_W_DP else INNER_W_DP)
        val hDp = p.getInt("${otherWord}_hdp", if (otherWord == "cover") COVER_H_DP else INNER_H_DP)
        val other = Size(
            otherWord,
            p.getInt("${otherWord}_wpx", (wDp * density + 0.5f).toInt()),
            p.getInt("${otherWord}_hpx", (hDp * density + 0.5f).toInt()),
            wDp,
            hDp
        )
        return listOf(current, other)
    }

    private fun rememberSize(context: Context, s: Size) {
        if (s.widthPx <= 0 || s.heightPx <= 0 || s.widthDp <= 0 || s.heightDp <= 0) return
        prefs(context).edit()
            .putInt("${s.word}_wpx", s.widthPx).putInt("${s.word}_hpx", s.heightPx)
            .putInt("${s.word}_wdp", s.widthDp).putInt("${s.word}_hdp", s.heightDp)
            .apply()
    }

    /**
     * Runs [block] with the activity's layout configuration set to [widthDp] x [heightDp], then puts the
     * real one back. Every layout choice in this app reads the configuration, so this draws the other
     * screen size without folding the phone. Only call on the main thread, inside one message.
     */
    fun <T> withScreenSize(res: Resources, widthDp: Int, heightDp: Int, block: () -> T): T {
        val real = Configuration(res.configuration)
        if (real.screenWidthDp == widthDp && real.screenHeightDp == heightDp) return block()
        val metrics = android.util.DisplayMetrics().apply { setTo(res.displayMetrics) }
        val fake = Configuration(real).apply {
            screenWidthDp = widthDp
            screenHeightDp = heightDp
            smallestScreenWidthDp = minOf(widthDp, heightDp)
            orientation = if (widthDp > heightDp) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        }
        @Suppress("DEPRECATION")
        res.updateConfiguration(fake, metrics)
        try {
            return block()
        } finally {
            @Suppress("DEPRECATION")
            res.updateConfiguration(real, metrics)
        }
    }

    /** Lays [view] out at exactly [width] x [height] pixels, now. */
    fun layoutExactly(view: View, width: Int, height: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    /**
     * Draws [view] (already laid out [total] pixels tall) into screen-sized pictures, scaled by [scale].
     * [background] fills each picture first; [offsetX]/[offsetY] place the view inside the picture area.
     */
    fun drawParts(
        view: View,
        widthPx: Int,
        total: Int,
        partHeight: Int,
        scale: Float,
        background: Int? = null,
        offsetX: Int = 0,
        offsetY: Int = 0
    ): List<Bitmap> {
        val out = ArrayList<Bitmap>()
        try {
            for ((top, h) in parts(total, partHeight)) {
                val bmp = Bitmap.createBitmap(
                    maxOf(1, (widthPx * scale + 0.5f).toInt()), maxOf(1, (h * scale + 0.5f).toInt()), Bitmap.Config.ARGB_8888
                )
                out += bmp
                val c = Canvas(bmp)
                if (background != null) c.drawColor(background)
                c.scale(scale, scale)
                c.translate(offsetX.toFloat(), (offsetY - top).toFloat())
                view.draw(c)
            }
        } catch (t: Throwable) {
            out.forEach { it.recycle() }
            throw t
        }
        return out
    }

    // --- When a set is due, and what happened last time. ---

    fun due(context: Context, build: Long, nowMillis: Long, force: Boolean): Boolean {
        if (!ScreenPictures.enabled(context)) return false
        if (force) return true
        val p = prefs(context)
        val last = p.getLong("lastRunAt", 0L)
        return last == 0L || p.getLong("lastBuild", -1L) != build || nowMillis - last >= INTERVAL_MS || nowMillis < last
    }

    /** Marks a run as tried (so a failing one waits for the next interval), before its result is known. */
    fun recordStart(context: Context, build: Long, atMillis: Long) {
        prefs(context).edit().putLong("lastRunAt", atMillis).putLong("lastBuild", build).apply()
    }

    /** [saved] > 0 with a [problem] is a partly saved set: it counts as saved and the problem is shown too. */
    fun recordResult(context: Context, atMillis: Long, saved: Int, sizes: List<String>, problem: String?, longestStepMs: Long) {
        val edit = prefs(context).edit()
            .putString("lastProblem", problem)
            .putLong("lastResultAt", atMillis)
            .putLong("longestStepMs", longestStepMs)
        if (saved > 0) {
            edit.putLong("lastSavedAt", atMillis).putInt("lastCount", saved).putString("lastSizes", sizes.joinToString(" and "))
        }
        edit.apply()
    }

    /** SHA-256 of each picture last saved, by file name, to skip sending a picture that hasn't changed. */
    fun savedHashes(context: Context): Map<String, String> {
        val raw = prefs(context).getString("hashes", null) ?: return emptyMap()
        return try {
            val o = JSONObject(raw)
            o.keys().asSequence().associateWith { o.getString(it) }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    fun saveHashes(context: Context, hashes: Map<String, String>) {
        val o = JSONObject()
        hashes.forEach { (k, v) -> o.put(k, v) }
        prefs(context).edit().putString("hashes", o.toString()).apply()
    }

    fun hash(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** One Settings line, e.g. "Every screen saved Dec 19, 9:12 AM · 24 pictures, cover and inner". */
    fun settingsLine(context: Context): String {
        val p = prefs(context)
        val saved = p.getLong("lastSavedAt", 0L)
        val problem = p.getString("lastProblem", null)
        val time = SimpleDateFormat("MMM d, h:mm a", Locale.US)
        val what = if (saved > 0) {
            "Every screen saved ${time.format(Date(saved))} · ${p.getInt("lastCount", 0)} pictures, ${p.getString("lastSizes", "")}"
        } else "Every screen: not saved yet · drawn once the phone is left alone for a moment"
        return if (problem != null) "$what · latest try: $problem" else what
    }

    /** Words for the status file (fixed words, digits and times only). */
    fun statusWords(context: Context, zone: TimeZone = TimeZone.getDefault()): String {
        if (!ScreenPictures.enabled(context)) return "off"
        val p = prefs(context)
        val saved = p.getLong("lastSavedAt", 0L)
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = zone }
        val parts = ArrayList<String>()
        parts += "on"
        parts += if (saved > 0) {
            "every screen saved ${stamp.format(Date(saved))}, ${p.getInt("lastCount", 0)} pictures, " +
                p.getString("lastSizes", "").orEmpty().replace(Regex("[^a-z ]"), "")
        } else "every screen not saved yet"
        val longest = p.getLong("longestStepMs", 0L)
        if (longest > 0) parts += "longest drawing step $longest ms"
        val problem = p.getString("lastProblem", null)
        if (problem != null) parts += if (saved > 0 && saved == p.getLong("lastResultAt", 0L)) "latest try only partly saved" else "latest try failed"
        return parts.joinToString(", ")
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
