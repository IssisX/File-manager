package com.issisx.filemanager

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.text.TextUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Shared dark + warm-amber design system, responsive sizing helpers,
 * accessible 48dp controls, and expandable diagnostic details blocks.
 */
object UiKit {
    val BG = Color.rgb(16, 18, 22)
    val SURFACE = Color.rgb(24, 27, 32)
    val RAISED = Color.rgb(33, 38, 45)
    val LINE = Color.rgb(48, 54, 62)
    val INK = Color.rgb(239, 241, 245)
    val MUTED = Color.rgb(163, 172, 185)
    val ACCENT = Color.rgb(237, 189, 112)
    val DARK_INK = Color.rgb(32, 24, 15)
    val DANGER = Color.rgb(246, 151, 145)
    val DANGER_BG = Color.rgb(54, 30, 32)
    val SUCCESS = Color.rgb(134, 212, 165)
    val SUCCESS_BG = Color.rgb(25, 48, 37)
    val ACCENT_BG = Color.rgb(54, 43, 25)
    val FOLDER_TINT = Color.rgb(225, 178, 106)
    val FILE_TINT = Color.rgb(160, 188, 215)

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun isWideScreen(context: Context): Boolean =
        context.resources.configuration.screenWidthDp >= 600

    /** Horizontal padding that keeps content cleanly centered and readable on unfolded/tablet widths. */
    fun horizontalContentPadding(context: Context, baseDp: Int = 12, maxContentWidthDp: Int = 740): Int {
        val screenDp = context.resources.configuration.screenWidthDp
        val extraDp = if (screenDp > maxContentWidthDp + baseDp * 2) {
            (screenDp - maxContentWidthDp) / 2
        } else {
            baseDp
        }
        return dp(context, extraDp.coerceAtLeast(baseDp))
    }

    fun formatBytes(context: Context, n: Long): String =
        Formatter.formatFileSize(context, n.coerceAtLeast(0L))

    fun vertical(context: Context): LinearLayout =
        LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    fun horizontal(context: Context): LinearLayout =
        LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

    fun round(context: Context, color: Int, radiusDp: Int = 10, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(context, radiusDp).toFloat()
            if (stroke != null) setStroke(dp(context, 1), stroke)
        }

    fun label(
        context: Context,
        text: String,
        sizeSp: Float,
        color: Int = INK,
        bold: Boolean = false
    ): TextView = TextView(context).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    fun badge(
        context: Context,
        text: String,
        textColor: Int = ACCENT,
        bgColor: Int = ACCENT_BG
    ): TextView = label(context, text, 11f, textColor, bold = true).apply {
        background = round(context, bgColor, 99)
        setPadding(dp(context, 8), dp(context, 3), dp(context, 8), dp(context, 3))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    fun button(
        context: Context,
        text: String,
        primary: Boolean = false,
        enabled: Boolean = true,
        dangerText: Boolean = false,
        action: () -> Unit
    ): Button = Button(context).apply {
        this.text = text
        isAllCaps = false
        textSize = 13f
        val h = dp(context, 48)
        minHeight = h
        minimumHeight = h
        minWidth = dp(context, 48)
        minimumWidth = dp(context, 48)
        setPadding(dp(context, 12), 0, dp(context, 12), 0)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        background = RippleDrawable(
            ColorStateList.valueOf(0x22ffffff),
            round(context, if (primary) ACCENT else SURFACE, 10, if (primary) null else LINE),
            null
        )
        backgroundTintList = null
        setTextColor(
            when {
                primary -> DARK_INK
                dangerText -> DANGER
                else -> INK
            }
        )
        if (primary) setTypeface(typeface, Typeface.BOLD)
        applyEnabledState(this, enabled)
        setOnClickListener { if (isEnabled) action() }
    }

    fun applyEnabledState(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        view.alpha = if (enabled) 1f else 0.42f
    }

    fun chip(
        context: Context,
        text: String,
        selected: Boolean,
        action: () -> Unit
    ): Button = Button(context).apply {
        this.text = text
        isAllCaps = false
        textSize = 12.5f
        val h = dp(context, 44)
        minHeight = h
        minimumHeight = h
        minWidth = dp(context, 48)
        minimumWidth = dp(context, 48)
        setPadding(dp(context, 14), 0, dp(context, 14), 0)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        background = RippleDrawable(
            ColorStateList.valueOf(0x22ffffff),
            round(context, if (selected) ACCENT else RAISED, 22, if (selected) null else LINE),
            null
        )
        backgroundTintList = null
        setTextColor(if (selected) DARK_INK else INK)
        setTypeface(typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
        setOnClickListener { action() }
    }

    fun icon(context: Context, res: Int, tint: Int? = null): ImageView =
        ImageView(context).apply {
            setImageResource(res)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            if (tint != null) setColorFilter(tint)
        }

    fun iconBadge(context: Context, res: Int, tint: Int, sizeDp: Int): ImageView =
        icon(context, res, tint).apply {
            background = round(context, RAISED, 10)
            val inset = dp(context, if (sizeDp >= 42) 10 else 7)
            setPadding(inset, inset, inset, inset)
        }

    fun card(context: Context, strokeColor: Int = LINE, fillColor: Int = SURFACE): LinearLayout =
        vertical(context).apply {
            background = round(context, fillColor, 14, strokeColor)
            setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14))
        }

    fun divider(context: Context): View =
        View(context).apply { setBackgroundColor(LINE) }

    fun styledInput(
        context: Context,
        hintText: String,
        initialText: String = "",
        password: Boolean = false
    ): EditText = EditText(context).apply {
        hint = hintText
        if (initialText.isNotEmpty()) setText(initialText)
        setHintTextColor(MUTED)
        setTextColor(INK)
        textSize = 14f
        minHeight = dp(context, 48)
        setSingleLine(true)
        if (password) {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
        }
        background = round(context, RAISED, 10, LINE)
        setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10))
    }

    fun progressBar(context: Context, indeterminate: Boolean = false): ProgressBar =
        ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = indeterminate
            progressTintList = ColorStateList.valueOf(ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(LINE)
        }

    fun emptyCard(
        context: Context,
        iconRes: Int,
        headline: String,
        body: String,
        ctaLabel: String? = null,
        onCta: (() -> Unit)? = null
    ): LinearLayout {
        val c = card(context)
        val top = horizontal(context).apply { gravity = Gravity.CENTER_VERTICAL }
        top.addView(
            iconBadge(context, iconRes, ACCENT, 36),
            LinearLayout.LayoutParams(dp(context, 36), dp(context, 36)).apply { marginEnd = dp(context, 12) }
        )
        top.addView(
            label(context, headline, 15.5f, INK, bold = true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        c.addView(top)
        c.addView(
            label(context, body, 13f, MUTED).apply {
                setPadding(0, dp(context, 8), 0, if (ctaLabel != null) dp(context, 12) else 0)
            }
        )
        if (ctaLabel != null && onCta != null) {
            c.addView(button(context, ctaLabel, primary = true, action = onCta), LinearLayout.LayoutParams(-1, dp(context, 48)))
        }
        return c
    }

    fun loadingRow(context: Context, message: String): LinearLayout =
        horizontal(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 4), dp(context, 12), dp(context, 4), dp(context, 12))
            addView(
                ProgressBar(context).apply {
                    indeterminateTintList = ColorStateList.valueOf(ACCENT)
                },
                LinearLayout.LayoutParams(dp(context, 22), dp(context, 22)).apply { marginEnd = dp(context, 10) }
            )
            addView(label(context, message, 13f, MUTED), LinearLayout.LayoutParams(0, -2, 1f))
        }

    fun copyToClipboard(context: Context, clipLabel: String, value: String, toastMsg: String) {
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText(clipLabel, value))
        Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
    }

    /** Collapsible technical diagnostics block keeping the surface clean and plain-language. */
    fun expandableDetails(
        context: Context,
        detailsText: String,
        labelClosed: String = "Details ▾",
        labelOpen: String = "Details ▴",
        copyLabel: String? = null
    ): LinearLayout {
        val wrapper = vertical(context)
        val detailsBox = vertical(context).apply {
            visibility = View.GONE
            background = round(context, BG, 10, LINE)
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        }
        detailsBox.addView(
            label(context, detailsText, 11.5f, MUTED).apply {
                setTextIsSelectable(true)
            }
        )
        if (copyLabel != null) {
            detailsBox.addView(
                button(context, "Copy details", primary = false) {
                    copyToClipboard(context, copyLabel, detailsText, "Details copied")
                },
                LinearLayout.LayoutParams(-1, dp(context, 44)).apply { topMargin = dp(context, 8) }
            )
        }
        val toggle = button(context, labelClosed, primary = false) {}
        toggle.textSize = 12f
        toggle.setTextColor(MUTED)
        toggle.setOnClickListener {
            val open = detailsBox.visibility != View.VISIBLE
            detailsBox.visibility = if (open) View.VISIBLE else View.GONE
            toggle.text = if (open) labelOpen else labelClosed
        }
        wrapper.addView(toggle, LinearLayout.LayoutParams(-2, dp(context, 44)))
        wrapper.addView(detailsBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 6) })
        return wrapper
    }

    /** Plain-language dialog with optional collapsible technical details. */
    fun showPlainDialog(
        context: Context,
        title: String,
        summary: String,
        details: String? = null,
        positiveLabel: String = "Done",
        onPositive: (() -> Unit)? = null,
        negativeLabel: String? = null,
        onNegative: (() -> Unit)? = null,
        neutralLabel: String? = null,
        onNeutral: (() -> Unit)? = null
    ): AlertDialog {
        val body = vertical(context).apply {
            setPadding(dp(context, 18), dp(context, 12), dp(context, 18), dp(context, 12))
            setBackgroundColor(SURFACE)
        }
        body.addView(label(context, summary, 13.5f, INK).apply { setTextIsSelectable(true) })
        if (!details.isNullOrBlank()) {
            body.addView(
                expandableDetails(context, details, copyLabel = title),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 12) }
            )
        }
        val builder = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(ScrollView(context).apply { addView(body) })
            .setPositiveButton(positiveLabel) { _, _ -> onPositive?.invoke() }
        if (negativeLabel != null) {
            builder.setNegativeButton(negativeLabel) { _, _ -> onNegative?.invoke() }
        }
        if (neutralLabel != null) {
            builder.setNeutralButton(neutralLabel) { _, _ -> onNeutral?.invoke() }
        }
        return builder.create().also { it.show() }
    }
}
