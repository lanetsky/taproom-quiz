package ru.quiztv.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.ConcurrentHashMap

/**
 * Taproom Quiz palette, based on the Taproom VPN design tokens:
 * deep navy surfaces, amber accent, soft blue text and restrained status colours.
 */
object Palette {
    val BG: Int = Color.parseColor("#0B1830")
    val BG_TOP: Int = Color.parseColor("#0D1D3A")
    val BG_BOTTOM: Int = Color.parseColor("#0A1730")
    val CARD: Int = Color.parseColor("#12233F")
    val CARD_2: Int = Color.parseColor("#192D4E")
    val CARD_3: Int = Color.parseColor("#0F1E38")
    val HERO_START: Int = Color.parseColor("#162C52")
    val HERO_END: Int = Color.parseColor("#0F1F3B")
    val BORDER: Int = Color.parseColor("#243756")
    val BORDER_LIGHT: Int = Color.parseColor("#304465")
    val TRACK: Int = Color.parseColor("#1D3153")
    val TEXT: Int = Color.parseColor("#F2F5FB")
    val SECONDARY: Int = Color.parseColor("#B4C3DC")
    val MUTED: Int = Color.parseColor("#8296B8")
    val ACCENT: Int = Color.parseColor("#EBA83C")
    val ACCENT_STRONG: Int = Color.parseColor("#D9972F")
    val ACCENT_LIGHT: Int = Color.parseColor("#F2B75B")
    val ACCENT_SOFT: Int = Color.argb(33, 235, 168, 60)
    val ACCENT_LINE: Int = Color.argb(122, 235, 168, 60)
    // Pure white fill of a focused TV button: brighter than any unfocused
    // button (amber primary included), so focus is always the brightest spot.
    val FOCUS_BG: Int = Color.parseColor("#FFFFFF")
    val FOCUS_CARD_BG: Int = Color.parseColor("#3566A8")
    // Unfocused primary buttons use a slightly muted amber so they never
    // outshine the focused button on TV panels.
    val PRIMARY_IDLE: Int = Color.parseColor("#C98A2E")
    val ACCENT_2: Int = Color.parseColor("#63B3E8")
    val BLUE_SOFT: Int = Color.argb(36, 99, 179, 232)
    val DARK_TEXT: Int = Color.parseColor("#1B1206")
    val GREEN: Int = Color.parseColor("#2F8F62")
    val GREEN_TEXT: Int = Color.parseColor("#5FCB8B")
    val GREEN_BG: Int = Color.parseColor("#143A34")
    val GREEN_BORDER: Int = Color.parseColor("#5FCB8B")
    val DISABLED: Int = Color.parseColor("#3A4A66")
    val PINK: Int = Color.parseColor("#E8669A")
    val RED: Int = Color.parseColor("#F0737A")
    val RED_BG: Int = Color.parseColor("#3A1E2A")

    // Four clearly distinct hues (amber / indigo-blue / pink / emerald):
    // the previous pastel blue and mint green looked almost the same on TV
    // panels. The same values are used by the phone web app.
    val OPTION_COLORS: IntArray = intArrayOf(
        Color.parseColor("#EBA83C"),
        Color.parseColor("#5C8DFF"),
        Color.parseColor("#E8669A"),
        Color.parseColor("#3FCB7A")
    )

    val OPTION_LETTERS: Array<String> = arrayOf("А", "Б", "В", "Г")
}

private val typefaceCache = ConcurrentHashMap<Int, Typeface>()

fun Context.interTypeface(weight: Int): Typeface {
    return typefaceCache.getOrPut(weight) {
        try {
            val base = resources.getFont(R.font.inter)
            Typeface.create(base, weight, false)
        } catch (_: Throwable) {
            Typeface.create("sans-serif", if (weight >= 600) Typeface.BOLD else Typeface.NORMAL)
        }
    }
}

fun Context.dp(value: Int): Int =
    (value * resources.displayMetrics.density + 0.5f).toInt()

fun Context.dpF(value: Float): Float = value * resources.displayMetrics.density

fun Context.roundedBackground(
    color: Int,
    radiusDp: Float,
    strokeColor: Int? = null,
    strokeDp: Float = 1f
): GradientDrawable {
    return GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = radiusDp * resources.displayMetrics.density
        if (strokeColor != null) {
            setStroke((strokeDp * resources.displayMetrics.density + 0.5f).toInt(), strokeColor)
        }
    }
}

fun Context.gradientBackground(
    colors: IntArray,
    radiusDp: Float,
    strokeColor: Int? = null,
    strokeDp: Float = 1f,
    orientation: GradientDrawable.Orientation = GradientDrawable.Orientation.TL_BR
): GradientDrawable {
    return GradientDrawable(orientation, colors).apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusDp * resources.displayMetrics.density
        if (strokeColor != null) {
            setStroke((strokeDp * resources.displayMetrics.density + 0.5f).toInt(), strokeColor)
        }
    }
}

fun Context.makeText(
    text: CharSequence,
    sizeSp: Float,
    color: Int = Palette.TEXT,
    bold: Boolean = false,
    gravity: Int = Gravity.START,
    letterSpacing: Float = 0f,
    weight: Int? = null
): TextView {
    return TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        typeface = interTypeface(weight ?: if (bold) 700 else 450)
        this.gravity = gravity
        includeFontPadding = false
        if (letterSpacing != 0f) {
            this.letterSpacing = letterSpacing
        }
        setLineSpacing(0f, 1.1f)
    }
}

fun Context.makeSpacer(heightDp: Int): View {
    return View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(heightDp))
    }
}

enum class TvButtonStyle { PRIMARY, SECONDARY }

/**
 * D-pad friendly button with a bright focus ring. PRIMARY is the amber main
 * action; SECONDARY is a dark outlined button for pause/update/mode controls.
 */
class TvButton(
    context: Context,
    text: String,
    style: TvButtonStyle = TvButtonStyle.PRIMARY,
    compact: Boolean = false,
    onClick: () -> Unit
) : Button(context) {
    private val enabledBackground: StateListDrawable
    private val disabledBackground: GradientDrawable
    private var enabledState: Boolean = true

    init {
        this.text = text
        isAllCaps = false
        val baseTextSize = if (compact) 16 else if (style == TvButtonStyle.PRIMARY) 21 else 19
        setTextSize(TypedValue.COMPLEX_UNIT_SP, baseTextSize.toFloat())
        // Shrink the label instead of clipping it on narrow TV layouts.
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setAutoSizeTextTypeUniformWithConfiguration(11, baseTextSize, 1, TypedValue.COMPLEX_UNIT_SP)
        typeface = context.interTypeface(700)
        gravity = Gravity.CENTER
        includeFontPadding = false
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        stateListAnimator = null
        isFocusable = true
        isFocusableInTouchMode = true
        setPadding(
            context.dp(if (compact) 14 else 18),
            0,
            context.dp(if (compact) 14 else 18),
            0
        )

        // Service buttons look exactly like on the phone: primary buttons are
        // amber with dark text, secondary buttons are the dark card with a
        // light border and light text. Focus is still unmistakable: the
        // focused button becomes a pure-white plate with a thick amber border
        // and dark text. No scaling is used, so a button near the screen edge
        // never grows outside the TV safe area.
        // Focus is an outline, not a repaint: the button keeps its colour and
        // gets a crisp white 3 dp border (primary also brightens a little).
        val idleTextColor = if (style == TvButtonStyle.PRIMARY) Palette.DARK_TEXT else Palette.TEXT
        val focusBackground = if (style == TvButtonStyle.PRIMARY) {
            context.roundedBackground(Palette.ACCENT_LIGHT, 12f, Color.WHITE, 3f)
        } else {
            context.roundedBackground(Palette.CARD_2, 12f, Color.WHITE, 3f)
        }
        val idleBackground = if (style == TvButtonStyle.PRIMARY) {
            context.roundedBackground(Palette.ACCENT, 12f)
        } else {
            context.roundedBackground(Color.TRANSPARENT, 12f, Palette.BORDER_LIGHT, 1.5f)
        }
        setTextColor(
            ColorStateList(
                arrayOf(
                    intArrayOf(-android.R.attr.state_enabled),
                    intArrayOf(android.R.attr.state_focused),
                    intArrayOf(android.R.attr.state_pressed),
                    intArrayOf()
                ),
                intArrayOf(Palette.MUTED, idleTextColor, idleTextColor, idleTextColor)
            )
        )
        enabledBackground = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), focusBackground)
            addState(intArrayOf(android.R.attr.state_focused), focusBackground)
            addState(intArrayOf(), idleBackground)
        }
        // Disabled buttons are transparent with a thin outline (no filled colour).
        disabledBackground = context.roundedBackground(Color.TRANSPARENT, 12f, Palette.BORDER, 1.5f)

        background = enabledBackground
        setOnClickListener { if (enabledState) onClick() }
    }

    fun setEnabledState(enabled: Boolean) {
        enabledState = enabled
        isEnabled = enabled
        isFocusable = enabled
        alpha = if (enabled) 1f else 0.6f
        background = if (enabled) enabledBackground else disabledBackground
        if (!enabled) {
            scaleX = 1f
            scaleY = 1f
        }
    }
}

/**
 * Focusable tile used on the TV mode-selection screen.
 */
class TvSelectableCard(
    context: Context,
    title: String,
    subtitle: String?,
    onClick: () -> Unit
) : LinearLayout(context) {
    private val titleView: TextView

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        setPadding(context.dp(18), context.dp(12), context.dp(18), context.dp(12))
        background = StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                context.roundedBackground(Palette.CARD_2, 12f, Palette.ACCENT_LIGHT, 3f)
            )
            addState(
                intArrayOf(android.R.attr.state_focused),
                context.roundedBackground(Palette.CARD_2, 12f, Palette.ACCENT_LIGHT, 3f)
            )
            addState(
                intArrayOf(),
                context.roundedBackground(Palette.CARD, 12f, Palette.BORDER, 1f)
            )
        }
        val subtitleText = subtitle?.trim().orEmpty()
        minimumHeight = context.dp(if (subtitleText.isEmpty()) 54 else 72)
        titleView = context.makeText(
            title,
            if (subtitleText.isEmpty()) 23f else 22f,
            Palette.TEXT,
            bold = true,
            weight = 720
        )
        titleView.maxLines = 2
        titleView.ellipsize = TextUtils.TruncateAt.END
        titleView.setAutoSizeTextTypeUniformWithConfiguration(15, 26, 1, TypedValue.COMPLEX_UNIT_SP)
        addView(titleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        if (subtitleText.isNotEmpty()) {
            val subtitleView = context.makeText(subtitleText, 14f, Palette.SECONDARY, weight = 450)
            subtitleView.maxLines = 2
            subtitleView.ellipsize = TextUtils.TruncateAt.END
            subtitleView.setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, TypedValue.COMPLEX_UNIT_SP)
            addView(
                subtitleView,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(4)
                }
            )
        }
        setOnClickListener { onClick() }
        // Focus is shown by the amber border without scaling, so tiles never
        // grow outside the TV safe area.
    }
}

/**
 * One answer tile on the TV: coloured letter badge, option text and (during
 * the reveal) the number of players who picked it.
 */
class OptionCard(context: Context) : LinearLayout(context) {
    private val badge: TextView
    private val optionText: TextView
    private val countText: TextView

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))

        badge = context.makeText("А", 17f, Palette.BG, bold = true, gravity = Gravity.CENTER)
        badge.gravity = Gravity.CENTER
        addView(badge, LayoutParams(context.dp(30), context.dp(30)))

        optionText = context.makeText("", 20f, Palette.TEXT, weight = 500)
        optionText.maxLines = 3
        optionText.ellipsize = android.text.TextUtils.TruncateAt.END
        optionText.setAutoSizeTextTypeUniformWithConfiguration(
            15, 22, 1, TypedValue.COMPLEX_UNIT_SP
        )
        val textParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        textParams.marginStart = context.dp(14)
        addView(optionText, textParams)

        countText = context.makeText("", 15f, Palette.MUTED, bold = true, gravity = Gravity.END)
        countText.maxLines = 2
        countText.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        val countParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        countParams.marginStart = context.dp(10)
        addView(countText, countParams)
        countText.visibility = GONE
    }

    fun bindNeutral(index: Int, text: String) {
        alpha = 1f
        badge.text = Palette.OPTION_LETTERS.getOrElse(index) { "?" }
        badge.background = context.roundedBackground(
            Palette.OPTION_COLORS.getOrElse(index) { Palette.BORDER },
            6f
        )
        badge.setTextColor(Palette.BG)
        optionText.text = text
        optionText.setTextColor(Palette.TEXT)
        countText.visibility = GONE
        background = context.roundedBackground(Palette.CARD, 10f, Palette.BORDER, 1f)
    }

    fun bindReveal(index: Int, text: String, isCorrect: Boolean, chosenCount: Int) {
        badge.text = Palette.OPTION_LETTERS.getOrElse(index) { "?" }
        // Letter badges keep their per-option colours in every phase, exactly
        // like on the phone; the card tint/marker shows right or wrong.
        badge.background = context.roundedBackground(
            Palette.OPTION_COLORS.getOrElse(index) { Palette.BORDER },
            6f
        )
        badge.setTextColor(Palette.BG)
        optionText.text = text
        countText.text = "Выбрали: $chosenCount"
        countText.visibility = VISIBLE
        if (isCorrect) {
            alpha = 1f
            optionText.setTextColor(Palette.TEXT)
            countText.setTextColor(Palette.GREEN_TEXT)
            background = context.roundedBackground(Palette.GREEN_BG, 10f, Palette.GREEN_BORDER, 2f)
        } else {
            alpha = 0.45f
            optionText.setTextColor(Palette.SECONDARY)
            countText.setTextColor(Palette.MUTED)
            background = context.roundedBackground(Palette.CARD, 10f, Palette.BORDER, 1f)
        }
    }
}
