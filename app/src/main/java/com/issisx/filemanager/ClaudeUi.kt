package com.issisx.filemanager

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/**
 * The Claude light in the header (on every screen) and the "Claude costs" sheet it opens.
 * Off: grey outline, "Claude off". On: amber pill with a pulsing Claude mark, "Claude on". Nothing in between,
 * so a glance answers "is Claude working (and costing money) right now?". The mark is the same one the app
 * puts on every Claude feature; the cover screen shows the mark with just "off"/"on" so page titles still fit.
 */
object ClaudeUi {
    const val COST_PAGE = "https://platform.claude.com/cost"
    /** The sheet's name in the "every screen" set. */
    const val SHEET_WORD = "Claude costs"
    const val ON_DESCRIPTION = "Claude is on and working now. Tap for Claude costs."
    const val OFF_DESCRIPTION = "Claude is off. Nothing is being charged. Tap for Claude costs."
    const val FREE_WORDS = "Finding files, every search, Storage, Files, cleanup, the free Goal plan and Drive uploads."
    const val PAID_WORDS = "Only \"Refine with Claude\" in the Goal planner and Claude groups, after you approve the cost."

    /** What the light shows. */
    data class State(
        val working: Boolean,
        /** What is running, in plain words, when [working]. */
        val what: String = "",
        /** Its current step; the sheet adds the elapsed time. */
        val step: String = "",
        val keySaved: Boolean = false,
        /** A request still finishing after the task was stopped. */
        val finishingStopped: Boolean = false,
        val startedAtMillis: Long? = null
    )

    class Pill(private val activity: Activity, onTap: () -> Unit) {
        // The cover screen is ~310dp: keep the pill small there so page titles still fit.
        private val narrow = activity.resources.configuration.screenWidthDp < 400
        val view: LinearLayout = UiKit.horizontal(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            minimumHeight = UiKit.dp(activity, if (narrow) 26 else 28)
            if (narrow) setPadding(UiKit.dp(activity, 7), 0, UiKit.dp(activity, 8), 0)
            else setPadding(UiKit.dp(activity, 9), 0, UiKit.dp(activity, 10), 0)
            setOnClickListener { onTap() }
        }
        private val mark = UiKit.icon(activity, R.drawable.ic_ai_outline, UiKit.MUTED).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val text: TextView = UiKit.label(activity, "Claude off", if (narrow) 11.5f else 12f, UiKit.MUTED, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        private var pulse: ObjectAnimator? = null
        private var shown: Boolean? = null

        init {
            val d = UiKit.dp(activity, 14)
            view.addView(mark, LinearLayout.LayoutParams(d, d).apply { marginEnd = UiKit.dp(activity, 4) })
            view.addView(text)
            bind(false)
        }

        fun bind(working: Boolean) {
            if (shown == working) return
            shown = working
            text.text = when {
                narrow -> if (working) "on" else "off"
                else -> if (working) "Claude on" else "Claude off"
            }
            text.setTextColor(if (working) UiKit.DARK_INK else UiKit.MUTED)
            mark.setColorFilter(if (working) UiKit.DARK_INK else UiKit.MUTED)
            view.background = if (working) UiKit.rippleRound(activity, UiKit.ACCENT, 14)
            else UiKit.rippleRound(activity, android.graphics.Color.TRANSPARENT, 14, UiKit.LINE)
            view.contentDescription = if (working) ON_DESCRIPTION else OFF_DESCRIPTION
            pulse?.cancel()
            mark.alpha = 1f
            pulse = if (working) ObjectAnimator.ofFloat(mark, View.ALPHA, 1f, 0.3f).apply {
                duration = 700
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                start()
            } else null
        }

        fun stop() {
            pulse?.cancel()
            pulse = null
        }
    }

    private fun elapsed(startedAt: Long?, now: Long): String {
        if (startedAt == null) return ""
        val s = ((now - startedAt) / 1000L).coerceAtLeast(0L)
        return if (s < 60) " · ${s}s" else " · ${s / 60}m ${s % 60}s"
    }

    fun runWhen(r: ClaudeMeter.Run, now: Long, activity: Activity): String {
        val time = android.text.format.DateFormat.getTimeFormat(activity).format(java.util.Date(r.startedAtMillis))
        val day = android.text.format.DateUtils.isToday(r.startedAtMillis)
        return if (day) "Today $time"
        else java.text.SimpleDateFormat("MMM d", Locale.getDefault()).format(java.util.Date(r.startedAtMillis)) + " $time"
    }

    fun runCost(r: ClaudeMeter.Run): String = when (r.outcome) {
        ClaudeMeter.Outcome.CHARGED -> ClaudeMeter.money(r.usd ?: 0.0)
        ClaudeMeter.Outcome.NOT_CHARGED -> "$0"
        ClaudeMeter.Outcome.UNKNOWN -> "?"
        ClaudeMeter.Outcome.PENDING -> "…"
    }

    fun runDetail(r: ClaudeMeter.Run, now: Long, activity: Activity): String = buildString {
        if (r.label.isNotBlank()) append(r.label).append("\n")
        append(runWhen(r, now, activity))
        if (r.outcome == ClaudeMeter.Outcome.CHARGED) {
            append(" · ").append(WorkStatus.count(r.inputTokens.toLong())).append(" in / ")
                .append(WorkStatus.count(r.outputTokens.toLong())).append(" out tokens")
        }
        append(" · ").append(r.seconds).append("s")
        if (r.note.isNotBlank()) append("\n").append(r.note)
    }

    /**
     * The sheet's content, and a function that updates it in place from [state] (for a
     * live sheet) — the caller ticks it every second while Claude is on.
     */
    fun content(
        activity: Activity,
        state: () -> State,
        onStop: (() -> Unit)?,
        onOpenSettings: () -> Unit,
        now: () -> Long = System::currentTimeMillis
    ): Pair<View, () -> Unit> {
        fun dp(v: Int) = UiKit.dp(activity, v)
        val sheet = UiKit.vertical(activity).apply { setPadding(dp(16), dp(4), dp(16), dp(8)) }

        // 1. Right now
        val nowCard = UiKit.card(activity)
        val nowHead = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        val nowDot = View(activity)
        nowHead.addView(nowDot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(8) })
        val nowTitle = UiKit.label(activity, "", UiKit.TEXT_TITLE, UiKit.INK, bold = true)
        nowHead.addView(nowTitle, LinearLayout.LayoutParams(0, -2, 1f))
        val stopButton = UiKit.button(activity, "Stop", primary = false, raised = true) { onStop?.invoke() }
        nowHead.addView(stopButton, LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { marginStart = dp(8) })
        nowCard.addView(nowHead)
        val nowDetail = UiKit.label(activity, "", UiKit.TEXT_META, UiKit.MUTED).apply { setPadding(0, dp(4), 0, 0) }
        nowCard.addView(nowDetail)
        val setUp = UiKit.button(activity, "Add a Claude key in Settings", primary = false, raised = true) { onOpenSettings() }
        nowCard.addView(setUp, LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { topMargin = dp(8) })
        sheet.addView(nowCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        // 2. Totals
        sheet.addView(UiKit.label(activity, "Spent on Claude", UiKit.TEXT_BODY, UiKit.INK, bold = true))
        val tiles = UiKit.horizontal(activity).apply { setPadding(0, dp(6), 0, 0) }
        fun tile(label: String, first: Boolean): TextView {
            val box = UiKit.vertical(activity).apply {
                background = UiKit.round(activity, UiKit.RAISED, 8)
                setPadding(dp(10), dp(8), dp(10), dp(8))
            }
            val value = UiKit.label(activity, "$0.00", 17f, UiKit.INK, bold = true).apply {
                maxLines = 1
                // "$0.0042" must fit a third of the cover screen without being cut.
                setAutoSizeTextTypeUniformWithConfiguration(11, 17, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            }
            box.addView(value)
            box.addView(UiKit.label(activity, label, UiKit.TEXT_META, UiKit.MUTED).apply { maxLines = 1 })
            value.layoutParams = LinearLayout.LayoutParams(-1, dp(24))
            tiles.addView(box, LinearLayout.LayoutParams(0, -2, 1f).apply { if (!first) marginStart = dp(6) })
            return value
        }
        val today = tile("Today", true)
        val month = tile("Month", false)
        val all = tile("All time", false)
        sheet.addView(tiles)
        val since = UiKit.label(activity, "", UiKit.TEXT_META, UiKit.MUTED).apply { setPadding(0, dp(6), 0, 0) }
        sheet.addView(since)

        // 4. What costs money (after the list)
        val rule = UiKit.vertical(activity).apply { setPadding(0, dp(12), 0, 0) }
        rule.addView(UiKit.label(activity, "Free · on this phone", UiKit.TEXT_META, UiKit.SUCCESS, bold = true))
        rule.addView(UiKit.label(activity, FREE_WORDS, UiKit.TEXT_META, UiKit.INK).apply { setPadding(0, dp(2), 0, dp(8)) })
        val paidHead = UiKit.horizontal(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        paidHead.addView(UiKit.icon(activity, R.drawable.ic_ai_outline, UiKit.ACCENT), LinearLayout.LayoutParams(dp(14), dp(14)).apply {
            marginEnd = dp(4)
        })
        paidHead.addView(UiKit.label(activity, "Paid · Claude · this mark is on everything that uses it", UiKit.TEXT_META, UiKit.ACCENT, bold = true))
        rule.addView(paidHead)
        rule.addView(UiKit.label(activity, PAID_WORDS, UiKit.TEXT_META, UiKit.INK).apply { setPadding(0, dp(2), 0, 0) })

        // 3. Each request
        val listHead = UiKit.label(activity, "Each Claude request", UiKit.TEXT_BODY, UiKit.INK, bold = true).apply {
            setPadding(0, dp(12), 0, dp(2))
        }
        sheet.addView(listHead)
        val list = UiKit.vertical(activity)
        sheet.addView(list)
        sheet.addView(rule)

        sheet.addView(
            UiKit.label(
                activity,
                "Costs are Anthropic's list prices times the tokens Anthropic reported for each request. " +
                    "Your Anthropic bill is the final word.",
                UiKit.TEXT_META, UiKit.MUTED
            ).apply { setPadding(0, dp(10), 0, dp(4)) }
        )
        sheet.addView(
            UiKit.button(activity, "Open my Anthropic bill", primary = false) {
                runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(COST_PAGE))) }
            },
            LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL))
        )

        var listKey: List<Pair<Long, String>>? = null
        val update: () -> Unit = {
            val s = state()
            val t = now()
            nowDot.background = UiKit.round(activity, if (s.working) UiKit.ACCENT else UiKit.MUTED, 5)
            nowTitle.text = if (s.working) "Claude is on" else "Claude is off"
            nowTitle.setTextColor(if (s.working) UiKit.ACCENT else UiKit.INK)
            nowDetail.text = when {
                s.finishingStopped -> "Finishing a request you stopped${elapsed(s.startedAtMillis, t)}. " +
                    "Anthropic charges for it if it completes; it will show below."
                s.working -> s.what.ifBlank { "Working" } + "\n" + s.step.ifBlank { "Working" } + elapsed(s.startedAtMillis, t) +
                    "\nThis costs money. Stop ends it."
                !s.keySaved -> "Not set up: no Claude key is saved, so Claude can't run or charge anything."
                else -> "Nothing is being sent or charged. Claude runs only when you approve a cost."
            }
            stopButton.visibility = if (s.working && onStop != null && !s.finishingStopped) View.VISIBLE else View.GONE
            setUp.visibility = if (!s.working && !s.keySaved) View.VISIBLE else View.GONE

            val totals = ClaudeMeter.totals(t)
            today.text = ClaudeMeter.money(totals.todayUsd)
            month.text = ClaudeMeter.money(totals.monthUsd)
            all.text = ClaudeMeter.money(totals.allUsd)
            since.text = buildString {
                val start = totals.sinceMillis
                if (start != null) append("Counted since ")
                    .append(java.text.SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(java.util.Date(start)))
                    .append(". Earlier use isn't included.")
                if (totals.unknownRuns > 0) {
                    if (isNotEmpty()) append(" ")
                    append(UiKit.plural(totals.unknownRuns, "request")).append(" got no reply; ")
                        .append(if (totals.unknownRuns == 1) "its" else "their").append(" cost is unknown and not counted.")
                }
            }
            since.visibility = if (since.text.isBlank()) View.GONE else View.VISIBLE

            val runs = ClaudeMeter.recent(30)
            val out = ClaudeMeter.liveNow()
            val key = out.map { -it.id to "" } + runs.map { it.id to it.note }
            if (key != listKey) {
                listKey = key
                list.removeAllViews()
                // A request still out is listed first; its cost is known once Claude answers.
                out.forEach { c ->
                    val row = UiKit.horizontal(activity).apply { setPadding(0, dp(8), 0, dp(8)) }
                    val text = UiKit.vertical(activity)
                    text.addView(UiKit.label(activity, "${c.feature.label} · ${c.model.shortName}", 13f, UiKit.ACCENT, bold = true).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    text.addView(UiKit.label(activity, (if (c.label.isNotBlank()) c.label + "\n" else "") +
                        "Now · waiting for the answer · cost shows when it's back", UiKit.TEXT_META, UiKit.MUTED))
                    row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
                    row.addView(UiKit.label(activity, "…", 13f, UiKit.ACCENT, bold = true).apply { setPadding(dp(8), 0, 0, 0) })
                    list.addView(row)
                }
                if (runs.isEmpty() && out.isEmpty()) {
                    list.addView(UiKit.label(activity, "None yet. Claude hasn't been used since counting started.", UiKit.TEXT_META, UiKit.MUTED).apply {
                        setPadding(0, dp(4), 0, 0)
                    })
                }
                runs.forEachIndexed { i, r ->
                    if (i > 0 || out.isNotEmpty()) list.addView(UiKit.divider(activity), LinearLayout.LayoutParams(-1, dp(1)))
                    val row = UiKit.horizontal(activity).apply { setPadding(0, dp(8), 0, dp(8)) }
                    val text = UiKit.vertical(activity)
                    val title = "${r.feature.label} · ${r.model.shortName}"
                    text.addView(UiKit.label(activity, title, 13f, UiKit.INK, bold = true).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    text.addView(UiKit.label(activity, runDetail(r, t, activity), UiKit.TEXT_META,
                        if (r.outcome == ClaudeMeter.Outcome.CHARGED) UiKit.MUTED else UiKit.DANGER).apply { maxLines = 4 })
                    row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
                    row.addView(UiKit.label(activity, runCost(r), 13f,
                        if (r.outcome == ClaudeMeter.Outcome.CHARGED) UiKit.INK else UiKit.MUTED, bold = true).apply {
                        setPadding(dp(8), 0, 0, 0)
                    })
                    list.addView(row)
                }
                val total = ClaudeMeter.totals(t).runs
                if (total > runs.size) list.addView(UiKit.label(activity, "Newest ${runs.size} of $total shown.", UiKit.TEXT_META, UiKit.MUTED))
            }
        }
        update()
        return sheet to update
    }

    fun dialog(activity: Activity, content: View, snapshot: Boolean): AlertDialog {
        val built = UiKit.dialogBuilder(activity)
            .setTitle("Claude costs")
            .setView(ScrollView(activity).apply { addView(content) })
            .setPositiveButton("Close", null)
            .create()
        if (snapshot) {
            built.create()
            return UiKit.styleDialog(activity, built, track = false)
        }
        built.show()
        return UiKit.styleDialog(activity, built)
    }
}
