package com.issisx.filemanager

import android.widget.LinearLayout
import android.widget.TextView

internal fun RecoveryActivity.dp(value: Int) = UiKit.dp(this, value)

internal fun RecoveryActivity.bytes(n: Long) = UiKit.formatBytes(this, n)

internal fun RecoveryActivity.row(vararg actions: Pair<String, () -> Unit>, primary: Boolean = false) {
    val bar = UiKit.horizontal(this)
    actions.forEachIndexed { i, (name, action) ->
        val b = UiKit.button(this, name, primary = primary && i == 0, action = action)
        bar.addView(
            b,
            LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 1f).apply { if (i > 0) marginStart = dp(8) }
        )
    }
    content.addView(bar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
}

internal fun RecoveryActivity.card(): LinearLayout = UiKit.card(this).also {
    content.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
}

/** Returns the description line, if there is one, so a page can update it in place. */
internal fun RecoveryActivity.section(name: String, description: String? = null, target: LinearLayout = content): TextView? {
    target.addView(UiKit.label(this, name, 14.5f, UiKit.INK, bold = true).apply {
        setPadding(dp(2), dp(8), 0, dp(4))
    })
    if (description.isNullOrBlank()) return null
    val line = UiKit.label(this, description, 12f, UiKit.MUTED).apply {
        setPadding(dp(2), 0, 0, dp(8))
    }
    target.addView(line)
    return line
}

internal fun RecoveryActivity.counted(n: Long, singular: String): String {
    val word = if (n == 1L) singular else "${singular}s"
    return "${WorkStatus.count(n)} $word"
}

internal fun RecoveryActivity.counted(n: Int, singular: String): String = counted(n.toLong(), singular)
