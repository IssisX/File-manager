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
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Dark night + amber design system.
 * Space sits on an 8dp grid. Type is 12 meta, 14 body, 16 title, 20 screen.
 * Color roles: background, surface, raised, line, ink, muted, accent, danger.
 * Dense like a desktop file manager: controls are 40dp tall (32dp visible), rows sit tight,
 * so a phone at a large text size still shows a real screenful. The accent stays amber.
 */
object UiKit {
    /** Height of every button, chip and toolbar control. */
    const val CONTROL = 40
    const val TEXT_META = 12f
    const val TEXT_BODY = 14f
    const val TEXT_TITLE = 16f
    const val TEXT_SCREEN = 20f

    val BG = Color.rgb(11, 12, 15)
    val SURFACE = Color.rgb(22, 24, 29)
    val RAISED = Color.rgb(34, 37, 44)
    val LINE = Color.rgb(58, 63, 72)
    val INK = Color.rgb(244, 241, 232)
    val MUTED = Color.rgb(156, 163, 173)
    val ACCENT = Color.rgb(240, 168, 60)
    val DARK_INK = Color.rgb(26, 18, 6)
    val DANGER = Color.rgb(246, 151, 145)
    val DANGER_BG = Color.rgb(54, 30, 32)
    val SUCCESS = Color.rgb(134, 212, 165)
    val SUCCESS_BG = Color.rgb(25, 48, 37)
    val ACCENT_BG = Color.rgb(58, 42, 16)
    val FOLDER_TINT = Color.rgb(225, 178, 106)
    val FOLDER_BG = Color.rgb(52, 41, 24)
    val FILE_TINT = Color.rgb(160, 188, 215)
    val VIDEO_TINT = Color.rgb(122, 196, 255)
    val VIDEO_BG = Color.rgb(24, 42, 58)
    val IMAGE_TINT = Color.rgb(154, 224, 173)
    val IMAGE_BG = Color.rgb(25, 48, 36)
    val AUDIO_TINT = Color.rgb(218, 168, 255)
    val AUDIO_BG = Color.rgb(44, 30, 58)
    val ARCHIVE_TINT = Color.rgb(242, 186, 118)
    val ARCHIVE_BG = Color.rgb(54, 40, 24)
    val APK_TINT = Color.rgb(138, 226, 196)
    val APK_BG = Color.rgb(22, 49, 44)
    val DOC_TINT = Color.rgb(168, 198, 248)
    val DOC_BG = Color.rgb(28, 38, 56)

    data class FileVisual(
        val iconRes: Int,
        val tint: Int,
        val badgeBg: Int,
        val tag: String
    )

    private val VIDEO_EXTS = setOf("mp4", "mkv", "mov", "webm", "avi", "m4v", "3gp", "ts")
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "svg", "dng", "raw")
    private val AUDIO_EXTS = setOf("mp3", "m4a", "wav", "flac", "ogg", "opus", "aac")
    private val ARCHIVE_EXTS = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "iso")
    private val APK_EXTS = setOf("apk", "apks", "xapk", "aab")
    private val DOC_EXTS = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "json", "xml", "rtf", "epub")

    fun fileVisual(nameOrPath: String): FileVisual {
        val slash = nameOrPath.lastIndexOf('/')
        val dot = nameOrPath.lastIndexOf('.')
        val ext = if (dot > slash + 1 && dot < nameOrPath.length - 1) {
            nameOrPath.substring(dot + 1).lowercase(java.util.Locale.ROOT)
        } else ""
        val upperTag = ext.uppercase(java.util.Locale.ROOT).take(7).ifEmpty { "FILE" }
        return when (ext) {
            in VIDEO_EXTS -> FileVisual(R.drawable.ic_video_outline, VIDEO_TINT, VIDEO_BG, upperTag)
            in IMAGE_EXTS -> FileVisual(R.drawable.ic_image_outline, IMAGE_TINT, IMAGE_BG, upperTag)
            in AUDIO_EXTS -> FileVisual(R.drawable.ic_audio_outline, AUDIO_TINT, AUDIO_BG, upperTag)
            in ARCHIVE_EXTS -> FileVisual(R.drawable.ic_archive_outline, ARCHIVE_TINT, ARCHIVE_BG, upperTag)
            in APK_EXTS -> FileVisual(R.drawable.ic_apk_outline, APK_TINT, APK_BG, upperTag)
            in DOC_EXTS -> FileVisual(R.drawable.ic_file_outline, DOC_TINT, DOC_BG, upperTag)
            else -> FileVisual(R.drawable.ic_file_outline, FILE_TINT, RAISED, upperTag)
        }
    }

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun isWideScreen(context: Context): Boolean =
        context.resources.configuration.screenWidthDp >= 600

    /** Room for the search field beside the title, and for one-line table rows. */
    fun headerFitsSearch(context: Context): Boolean =
        context.resources.configuration.screenWidthDp >= 520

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

    fun plural(count: Int, singular: String, plural: String = "${singular}s"): String =
        "${WorkStatus.count(count.toLong())} ${if (count == 1) singular else plural}"

    fun plural(count: Long, singular: String, plural: String = "${singular}s"): String =
        "${WorkStatus.count(count)} ${if (count == 1L) singular else plural}"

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

    fun rippleRound(
        context: Context,
        color: Int,
        radiusDp: Int = 10,
        stroke: Int? = null,
        lightSurface: Boolean = false
    ): RippleDrawable {
        val rippleColor = if (lightSurface) 0x24000000 else 0x24ffffff
        return if (color == Color.TRANSPARENT) {
            RippleDrawable(
                ColorStateList.valueOf(rippleColor),
                if (stroke != null) round(context, Color.TRANSPARENT, radiusDp, stroke) else null,
                round(context, Color.WHITE, radiusDp)
            )
        } else {
            RippleDrawable(
                ColorStateList.valueOf(rippleColor),
                round(context, color, radiusDp, stroke),
                null
            )
        }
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
        setLineSpacing(0f, 1.05f)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    fun badge(
        context: Context,
        text: String,
        textColor: Int = ACCENT,
        bgColor: Int = ACCENT_BG
    ): TextView = label(context, text, 11f, textColor, bold = true).apply {
        setLineSpacing(0f, 1f)
        background = round(context, bgColor, 4)
        setPadding(dp(context, 9), dp(context, 3), dp(context, 9), dp(context, 3))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    fun button(
        context: Context,
        text: String,
        primary: Boolean = false,
        enabled: Boolean = true,
        dangerText: Boolean = false,
        raised: Boolean = false,
        action: () -> Unit
    ): Button = Button(context).apply {
        this.text = text
        isAllCaps = false
        textSize = 13f
        val h = dp(context, CONTROL)
        minHeight = h
        minimumHeight = h
        minWidth = dp(context, CONTROL)
        minimumWidth = dp(context, CONTROL)
        setPadding(dp(context, 12), 0, dp(context, 12), 0)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        val fill = when {
            primary -> ACCENT
            raised -> RAISED
            else -> Color.TRANSPARENT
        }
        val inset = dp(context, 4)
        val surface = if (fill == Color.TRANSPARENT) null else
            android.graphics.drawable.InsetDrawable(round(context, fill, 5), 0, inset, 0, inset)
        // setBackground() adopts the InsetDrawable's padding (0 left/right), which silently
        // erased the 12dp side padding above and left labels touching the button edges.
        val l = paddingLeft; val t = paddingTop; val r = paddingRight; val b = paddingBottom
        background = RippleDrawable(
            ColorStateList.valueOf(if (primary) 0x24000000 else 0x24ffffff),
            surface,
            round(context, Color.WHITE, 8)
        )
        setPadding(l, t, r, b)
        backgroundTintList = null
        setTextColor(
            when {
                primary -> DARK_INK
                dangerText -> DANGER
                else -> INK
            }
        )
        setTypeface(typeface, if (primary) Typeface.BOLD else Typeface.NORMAL)
        applyEnabledState(this, enabled)
        setOnClickListener { if (isEnabled) action() }
    }

    /**
     * Lets a long file name wrap after "_" or "-" and before its extension, instead of breaking
     * mid-word ("Whiteboar|d_Scan.jpg"). Adds zero-width spaces only; nothing visible changes.
     */
    fun wrappableName(name: String): String {
        val ext = name.lastIndexOf('.')
        return buildString(name.length + 8) {
            name.forEachIndexed { i, c ->
                if (i == ext && i > 0) append('\u200B')
                append(c)
                if ((c == '_' || c == '-') && i < name.length - 1) append('\u200B')
            }
        }
    }

    fun applyEnabledState(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        view.alpha = if (enabled) 1f else 0.42f
    }

    fun applyChipStyle(context: Context, button: Button, selected: Boolean) {
        val insetV = dp(context, 5)
        val fill = if (selected) ACCENT_BG else SURFACE
        val stroke = if (selected) null else LINE
        val shape = android.graphics.drawable.InsetDrawable(
            round(context, fill, 5, stroke), 0, insetV, 0, insetV
        )
        val mask = android.graphics.drawable.InsetDrawable(
            round(context, Color.WHITE, 5), 0, insetV, 0, insetV
        )
        // Keep the chip's own padding: the inset background would otherwise replace it with
        // 0dp sides and the inset's top/bottom, cramping and clipping the label.
        val l = button.paddingLeft; val t = button.paddingTop; val r = button.paddingRight; val b = button.paddingBottom
        button.background = RippleDrawable(
            ColorStateList.valueOf(if (selected) 0x33000000 else 0x24ffffff),
            shape,
            mask
        )
        button.setPadding(l, t, r, b)
        button.backgroundTintList = null
        button.setTextColor(if (selected) ACCENT else INK)
        button.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        button.isSelected = selected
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
        val h = dp(context, CONTROL)
        minHeight = h
        minimumHeight = h
        minWidth = dp(context, CONTROL)
        minimumWidth = dp(context, CONTROL)
        setPadding(dp(context, 9), 0, dp(context, 9), 0)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        applyChipStyle(context, this, selected)
        setOnClickListener { if (isEnabled) action() }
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
            background = round(context, fillColor, 6, strokeColor)
            setPadding(dp(context, 12), dp(context, 7), dp(context, 12), dp(context, 7))
        }

    fun clickableCard(context: Context, strokeColor: Int = LINE, fillColor: Int = SURFACE): LinearLayout =
        vertical(context).apply {
            background = rippleRound(context, fillColor, 6, strokeColor)
            setPadding(dp(context, 12), dp(context, 7), dp(context, 12), dp(context, 7))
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
        minHeight = dp(context, CONTROL)
        setSingleLine(true)
        if (password) {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
        }
        background = round(context, RAISED, 6, LINE)
        setPadding(dp(context, 12), dp(context, 6), dp(context, 12), dp(context, 6))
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
            c.addView(button(context, ctaLabel, primary = true, action = onCta), LinearLayout.LayoutParams(-1, dp(context, CONTROL)))
        }
        return c
    }

    fun loadingRow(context: Context, message: String): LinearLayout =
        horizontal(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 4), dp(context, 8), dp(context, 4), dp(context, 8))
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

    /** Wrapping horizontal row so badges and chips never clip or collide on 360dp folded screens. */
    class FlowRow(
        context: Context,
        horizontalGapDp: Int = 6,
        verticalGapDp: Int = 6
    ) : ViewGroup(context) {
        private val hGap = dp(context, horizontalGapDp)
        private val vGap = dp(context, verticalGapDp)

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val widthMode = MeasureSpec.getMode(widthMeasureSpec)
            val maxWidth = if (widthMode == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE else MeasureSpec.getSize(widthMeasureSpec)
            val available = (maxWidth - paddingLeft - paddingRight).coerceAtLeast(0)

            var lineW = 0
            var lineH = 0
            var totalW = 0
            var totalH = paddingTop + paddingBottom

            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == GONE) continue
                val childWidthSpec = if (widthMode == MeasureSpec.UNSPECIFIED) {
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                } else {
                    MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST)
                }
                child.measure(childWidthSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                val cw = child.measuredWidth
                val ch = child.measuredHeight

                if (lineW > 0 && lineW + hGap + cw > available) {
                    totalW = maxOf(totalW, lineW)
                    totalH += lineH + vGap
                    lineW = cw
                    lineH = ch
                } else {
                    lineW = if (lineW == 0) cw else lineW + hGap + cw
                    lineH = maxOf(lineH, ch)
                }
            }
            totalW = maxOf(totalW, lineW) + paddingLeft + paddingRight
            totalH += lineH

            val finalW = if (widthMode == MeasureSpec.EXACTLY) maxWidth else minOf(totalW, maxWidth)
            val finalH = resolveSize(totalH, heightMeasureSpec)
            setMeasuredDimension(finalW, finalH)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val available = (r - l - paddingLeft - paddingRight).coerceAtLeast(0)
            var x = paddingLeft
            var y = paddingTop
            var lineH = 0

            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == GONE) continue
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                if (x > paddingLeft && (x - paddingLeft) + cw > available) {
                    x = paddingLeft
                    y += lineH + vGap
                    lineH = 0
                }
                child.layout(x, y, x + cw, y + ch)
                x += cw + hGap
                lineH = maxOf(lineH, ch)
            }
        }
    }

    // App dialogs, newest last, so screen pictures can include the one on top. Weak: a closed dialog is dropped.
    private val dialogs = ArrayList<java.lang.ref.WeakReference<android.app.Dialog>>()
    /** Called on the main thread when a dialog is styled (usually just shown); screen pictures listen. */
    @Volatile var onDialogStyled: (() -> Unit)? = null

    fun trackDialog(dialog: android.app.Dialog) {
        synchronized(dialogs) {
            dialogs.removeAll { it.get() == null || it.get() === dialog }
            dialogs += java.lang.ref.WeakReference(dialog)
        }
        onDialogStyled?.invoke()
    }

    /** The newest dialog still showing, if any. */
    fun topDialog(): android.app.Dialog? = synchronized(dialogs) {
        dialogs.removeAll { it.get() == null }
        dialogs.lastOrNull { it.get()?.isShowing == true }?.get()
    }

    /** Cohesive dark Material AlertDialog builder matching the app's dark + warm-amber surface system. */
    fun dialogBuilder(context: Context): AlertDialog.Builder =
        AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)

    /** Applies consistent dark surface, high-contrast button typography, 48dp touch height, and wide-screen width cap. */
    fun styleDialog(context: Context, dialog: AlertDialog, dangerPositive: Boolean = false, track: Boolean = true): AlertDialog {
        if (track) trackDialog(dialog)
        dialog.window?.let { win ->
            win.setBackgroundDrawable(round(context, SURFACE, 8, LINE))
            if (isWideScreen(context)) {
                val targetPx = dp(context, minOf(560, context.resources.configuration.screenWidthDp - 48))
                win.setLayout(targetPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
        val minBtnH = dp(context, CONTROL)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            isAllCaps = false
            setTextColor(if (dangerPositive) DANGER else ACCENT)
            setTypeface(typeface, Typeface.BOLD)
            minHeight = minBtnH
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
            isAllCaps = false
            setTextColor(MUTED)
            minHeight = minBtnH
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.apply {
            isAllCaps = false
            setTextColor(INK)
            minHeight = minBtnH
        }
        return dialog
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
                LinearLayout.LayoutParams(-1, dp(context, CONTROL)).apply { topMargin = dp(context, 8) }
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
        wrapper.addView(toggle, LinearLayout.LayoutParams(-2, dp(context, CONTROL)))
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
        onNeutral: (() -> Unit)? = null,
        dangerPositive: Boolean = false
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
        val builder = dialogBuilder(context)
            .setTitle(title)
            .setView(ScrollView(context).apply { addView(body) })
            .setPositiveButton(positiveLabel) { _, _ -> onPositive?.invoke() }
        if (negativeLabel != null) {
            builder.setNegativeButton(negativeLabel) { _, _ -> onNegative?.invoke() }
        }
        if (neutralLabel != null) {
            builder.setNeutralButton(neutralLabel) { _, _ -> onNeutral?.invoke() }
        }
        return builder.create().also {
            it.show()
            styleDialog(context, it, dangerPositive = dangerPositive)
        }
    }
}
