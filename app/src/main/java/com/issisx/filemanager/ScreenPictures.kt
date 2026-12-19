package com.issisx.filemanager

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pictures of this app's own screens, saved to the user's own Google Drive (the same private folder as the
 * phone status file) so a remote helper can see the real app on the real phone without asking for screenshots.
 *
 * Off by default: unlike the status file, a picture shows whatever is on screen, file and folder names
 * included. Only the newest [MAX_PICTURES] are kept: each save replaces the oldest slot in place, so the
 * folder never grows. Drive file names hold only a time, a fixed screen word and cover/inner.
 */
object ScreenPictures {
    const val MAX_PICTURES = 12
    /** Long side is scaled down to this; enough to read text, small enough to upload quickly (~100 KB). */
    const val MAX_WIDTH_PX = 720
    const val JPEG_QUALITY = 72
    /** Wait for a screen to settle after it changes before taking its picture. */
    const val SETTLE_MS = 2_000L
    /** At most one picture this often, even when the user moves between screens quickly. */
    const val NEW_SCREEN_GAP_MS = 20_000L
    /** A screen that stays open gets a fresh picture this often (progress, counts). */
    const val SAME_SCREEN_GAP_MS = 3 * 60_000L
    private const val PREFS = "screen_pictures"

    /** The app's own page names, mapped to fixed words. Anything else (a group, a folder) becomes "Other". */
    private val SCREEN_WORDS = mapOf(
        "Home" to "Storage", "Files" to "Files", "Search" to "Search", "Groups" to "Groups", "Largest" to "Largest",
        "Copies" to "Copies", "Cleanup" to "Cleanup", "Drive" to "Transfers", "Index" to "Index", "Goals" to "Goals"
    )
    private val NAME = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}\\.[0-9]{2}\\.[0-9]{2} [A-Za-z]+( [A-Za-z]+)* (cover|inner)\\.jpg$")

    fun screenWord(page: String, inGroup: Boolean, dialog: Boolean): String {
        val base = if (inGroup) "Group" else SCREEN_WORDS[page] ?: "Other"
        return if (dialog) "$base dialog" else base
    }

    /** e.g. "2026-12-19 14.32.05 Files dialog inner.jpg". Sorts by time; never holds user text. */
    fun fileName(atMillis: Long, screen: String, cover: Boolean, zone: TimeZone = TimeZone.getDefault()): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).apply { timeZone = zone }
        val word = screen.replace(Regex("[^A-Za-z ]"), "").trim().ifBlank { "Other" }
        return "${stamp.format(Date(atMillis))} $word ${if (cover) "cover" else "inner"}.jpg"
    }

    fun isSafeName(name: String): Boolean = NAME.matches(name)

    /** True when a picture is due: a new screen after [NEW_SCREEN_GAP_MS], or the same one after [SAME_SCREEN_GAP_MS]. */
    fun due(lastKey: String?, lastAtMillis: Long, key: String, nowMillis: Long): Boolean {
        if (lastKey == null || lastAtMillis == 0L) return true
        val gap = nowMillis - lastAtMillis
        return if (key != lastKey) gap >= NEW_SCREEN_GAP_MS else gap >= SAME_SCREEN_GAP_MS
    }

    /** Scale for a window [widthPx] wide so the picture is at most [MAX_WIDTH_PX] wide. */
    fun scaleFor(widthPx: Int): Float = if (widthPx <= MAX_WIDTH_PX) 1f else MAX_WIDTH_PX.toFloat() / widthPx

    // --- Settings: off by default; which slot is next; the result of the last attempt. ---

    // "enabled" was the 0.2.44 tick, given for the screen in use only. The app now also draws every screen
    // by itself, which shares more, so that old tick is never read: the box shows unticked until ticked again
    // next to the note that describes every screen.
    private const val CONSENT_KEY = "enabled_every_screen"
    private const val OLD_CONSENT_KEY = "enabled"

    fun enabled(context: Context): Boolean = prefs(context).getBoolean(CONSENT_KEY, false)

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(CONSENT_KEY, on).remove(OLD_CONSENT_KEY).apply()
    }

    /** The slot (1..[MAX_PICTURES]) the next picture replaces, moving on each call. */
    fun takeSlot(context: Context): Int {
        val p = prefs(context)
        val next = (p.getInt("lastSlot", 0) % MAX_PICTURES) + 1
        p.edit().putInt("lastSlot", next).apply()
        return next
    }

    fun recordResult(context: Context, atMillis: Long, saved: Boolean, problem: String?) {
        val edit = prefs(context).edit()
            .putLong("lastAttemptAt", atMillis)
            .putString("lastProblem", if (saved) null else problem ?: "Not saved")
        if (saved) edit.putLong("lastSavedAt", atMillis)
        edit.apply()
    }

    fun settingsLine(context: Context): String {
        if (!enabled(context)) return "Off"
        val p = prefs(context)
        val saved = p.getLong("lastSavedAt", 0L)
        val problem = p.getString("lastProblem", null)
        val time = SimpleDateFormat("MMM d, h:mm a", Locale.US)
        return when {
            problem != null && saved > 0 -> "Last saved ${time.format(Date(saved))} · latest try: $problem"
            problem != null -> "Not saved yet · $problem"
            saved > 0 -> "Last saved ${time.format(Date(saved))}"
            else -> "saved as you use the app"
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
