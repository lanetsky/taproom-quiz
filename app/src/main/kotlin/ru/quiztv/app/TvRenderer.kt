package ru.quiztv.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.Typeface
import android.graphics.drawable.StateListDrawable
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import ru.quiztv.core.AnswerMarkDto
import ru.quiztv.core.AnsweredQuestionDto
import ru.quiztv.core.GameMode
import ru.quiztv.core.GameStateSnapshot
import ru.quiztv.core.Phase
import ru.quiztv.core.PlayerDto
import ru.quiztv.core.RevealDto
import ru.quiztv.core.StandingDto
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.min

data class ThemeOption(val id: String, val title: String, val questionCount: Int)

/**
 * Builds and updates all TV screens with plain Android views. No touch input is
 * required: every interactive element is a focusable button reachable with the
 * remote's D-pad and OK key.
 */
class TvRenderer(
    private val context: Context,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onStartGame()
        fun onSelectMode(mode: GameMode)
        fun onContinue()
        fun onRetry()
        fun onTogglePause()
        fun onCheckUpdates()
        fun onToggleSound()
    }

    private class BuiltScreen(val view: View, val focus: View? = null)

    private data class TableColumn(
        val weight: Float,
        val gravity: Int = Gravity.START,
        val ellipsize: Boolean = false,
        val bold: Boolean = false,
        val isName: Boolean = false
    )

    private val root = FrameLayout(context).apply {
        background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Palette.BG_TOP, Palette.BG_BOTTOM)
        )
    }

    private var lastKey: String? = null

    private var timerView: TextView? = null
    private var progressView: ProgressBar? = null
    private var timerFormatter: ((Long) -> String)? = null
    private var timedDuration: Long = 0L
    private var timedDeadline: Long = 0L
    private var answeredView: TextView? = null

    private var qrCacheUrl: String? = null
    private var qrCacheSize: Int = 0
    private var qrCacheBitmap: Bitmap? = null
    private var themes: List<ThemeOption> = emptyList()
    private var lastFocusedTag: String? = null
    private var lobbyHadPlayers: Boolean = false
    private var lobbyFocusOnUpdates: Boolean = false
    private var lobbyFocusOnSound: Boolean = false

    // "Player answers" screen opened by pressing OK on a name in the results.
    private var detailsOpen: Boolean = false
    private var detailsBaseKey: String? = null
    private var lastState: GameStateSnapshot? = null
    private var lastJoinUrl: String? = null
    private var lastUpdateLabel: String? = null
    private var lastSoundEnabled: Boolean = true

    val rootView: View get() = root

    // Android TV overscan: keep all content inside ~93.5% of the screen width
    // and ~95% of the height, independent of display density. This protects
    // buttons and labels from being cropped on TVs with hidden screen edges.
    private fun safeSide(): Int {
        val width = context.resources.displayMetrics.widthPixels
        return maxOf(context.dp(36), (width * 0.065f).toInt())
    }

    private fun safeTop(): Int {
        val height = context.resources.displayMetrics.heightPixels
        return maxOf(context.dp(18), (height * 0.05f).toInt())
    }

    private fun safeBottom(): Int {
        val height = context.resources.displayMetrics.heightPixels
        return maxOf(context.dp(14), (height * 0.045f).toInt())
    }

    fun setThemes(options: List<ThemeOption>) {
        themes = options
    }

    fun render(
        state: GameStateSnapshot,
        joinUrl: String?,
        updateLabel: String? = null,
        soundEnabled: Boolean = true
    ) {
        lastState = state
        lastJoinUrl = joinUrl
        lastUpdateLabel = updateLabel
        lastSoundEnabled = soundEnabled
        val key = keyFor(state, joinUrl, updateLabel, soundEnabled)
        if (detailsOpen) {
            // The breakdown sheet is static; close it when the game moves on.
            if (key != detailsBaseKey) {
                detailsOpen = false
                detailsBaseKey = null
                lastKey = null
            } else {
                return
            }
        }
        if (key != lastKey) {
            lastKey = key
            clearDynamicRefs()
            try {
                val built = buildScreen(state, joinUrl, updateLabel, soundEnabled)
                replaceScreen(built, key)
            } catch (t: Throwable) {
                // A rendering problem must never crash the TV app and drop
                // the whole game: show a safe fallback screen instead.
                Log.e(TAG, "Failed to render TV screen $key", t)
                try {
                    replaceScreen(
                        buildInfoScreen(
                            "Taproom Quiz",
                            "Не удалось отобразить экран. Нажмите OK, чтобы продолжить.",
                            "Продолжить"
                        ) { callbacks.onContinue() },
                        "FALLBACK:$key"
                    )
                } catch (_: Throwable) {
                }
            }
        }
        if (state.phase == Phase.QUESTION && !state.paused) {
            updateAnswered(state)
        }
        val duration = state.durationMs
        if (!state.paused && duration != null && timerView != null) {
            timedDuration = duration
            timedDeadline = SystemClock.uptimeMillis() + (state.remainingMs ?: 0L)
            updateCountdown()
        }
    }

    /** Local TV-only screen: choose "Mix" or one theme for the whole game. */
    fun showModeSelect() {
        detailsOpen = false
        detailsBaseKey = null
        val key = "MODE_SELECT:${themes.joinToString(",") { it.id }}"
        if (key == lastKey) return
        lastKey = key
        clearDynamicRefs()
        try {
            replaceScreen(buildModeSelect(), key)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to build mode select", t)
            lastKey = null
            try {
                replaceScreen(
                    buildInfoScreen(
                        "Taproom Quiz",
                        "Не удалось открыть выбор режима. Нажмите OK, чтобы продолжить.",
                        "Продолжить"
                    ) { callbacks.onContinue() },
                    "FALLBACK:$key"
                )
            } catch (_: Throwable) {
            }
        }
    }

    /** Opens the per-question answer breakdown for one player (TV results). */
    fun showPlayerDetails(state: GameStateSnapshot, playerId: String) {
        val standings = (state.finalResults ?: state.roundResults).orEmpty()
        val index = standings.indexOfFirst { it.playerId == playerId }
        if (index >= 0) showPlayerDetailsAt(state, standings, index)
    }

    private fun showPlayerDetailsAt(state: GameStateSnapshot, standings: List<StandingDto>, index: Int) {
        val details = state.answerDetails ?: return
        val standing = standings.getOrNull(index) ?: return
        val key = "DETAILS:${state.version}:${standing.playerId}:$index"
        if (detailsOpen && lastKey == key) return
        try {
            val screen = buildPlayerDetails(
                state = state,
                standing = standing,
                details = details,
                position = index,
                total = standings.size,
                onPrev = if (standings.size > 1) {
                    { showPlayerDetailsAt(state, standings, (index - 1 + standings.size) % standings.size) }
                } else null,
                onNext = if (standings.size > 1) {
                    { showPlayerDetailsAt(state, standings, (index + 1) % standings.size) }
                } else null
            )
            detailsOpen = true
            detailsBaseKey = keyFor(state, lastJoinUrl, lastUpdateLabel, lastSoundEnabled)
            lastKey = key
            clearDynamicRefs()
            replaceScreen(screen, key)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to render player details", t)
            detailsOpen = false
            detailsBaseKey = null
        }
    }

    /** Closes the breakdown sheet, if open; returns true when it was handled. */
    fun closePlayerDetails(): Boolean {
        if (!detailsOpen) return false
        detailsOpen = false
        detailsBaseKey = null
        lastKey = null
        val state = lastState
        if (state != null) render(state, lastJoinUrl, lastUpdateLabel, lastSoundEnabled)
        return true
    }

    /**
     * Called by the activity roughly every 100 ms. Returns the remaining
     * question time in ms, or -1 when no countdown is active on screen.
     */
    fun updateCountdown(): Long {
        val view = timerView ?: return -1L
        val duration = timedDuration.coerceAtLeast(1L)
        val remaining = (timedDeadline - SystemClock.uptimeMillis()).coerceIn(0L, duration)
        view.text = timerFormatter?.invoke(remaining).orEmpty()
        // The last 10 seconds turn red — the only colour accent on the screen.
        view.setTextColor(if (remaining <= 10_000L) Palette.RED else Palette.TEXT)
        progressView?.progress = ((remaining * 1000L) / duration).toInt()
        return remaining
    }

    fun showStatus(
        title: String,
        message: String,
        buttonText: String? = null,
        onButton: (() -> Unit)? = null
    ) {
        val key = "STATUS:$title|$message|$buttonText"
        if (key == lastKey) return
        lastKey = key
        clearDynamicRefs()
        replaceScreen(buildInfoScreen(title, message, buttonText, onButton), key)
    }

    // ---------------------------------------------------------------- plumbing

    private fun clearDynamicRefs() {
        timerView = null
        progressView = null
        timerFormatter = null
        timedDuration = 0L
        timedDeadline = 0L
        answeredView = null
    }

    private fun replaceScreen(built: BuiltScreen, key: String) {
        // Remember which control had focus so a state refresh does not move
        // the focus ring to another button on its own.
        val focusedTag = root.findFocus()?.tag as? String
        if (focusedTag != null) lastFocusedTag = focusedTag
        root.removeAllViews()
        root.addView(built.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val focus = built.focus
        if (focus != null) {
            root.post {
                if (lastKey == key && focus.isAttachedToWindow) {
                    focus.requestFocus()
                }
            }
        }
    }

    private fun keyFor(
        state: GameStateSnapshot,
        joinUrl: String?,
        updateLabel: String?,
        soundEnabled: Boolean
    ): String {
        if (state.paused) return "PAUSED:${state.version}"
        return when (state.phase) {
            Phase.LOBBY ->
                "LOBBY:${state.version}:${joinUrl.orEmpty()}:${updateLabel.orEmpty()}:$soundEnabled"
            Phase.ROUND_INTRO -> "INTRO:${state.roundIndex}:${state.rounds.getOrNull(state.roundIndex)?.themeId.orEmpty()}"
            Phase.QUESTION -> "QUESTION:${state.roundIndex}:${state.questionIndex}"
            Phase.REVEAL -> "REVEAL:${state.roundIndex}:${state.questionIndex}:${state.version}"
            Phase.ROUND_RESULT -> "ROUND_RESULT:${state.roundIndex}:${state.version}"
            Phase.FINAL -> "FINAL:${state.version}"
        }
    }

    private fun buildScreen(
        state: GameStateSnapshot,
        joinUrl: String?,
        updateLabel: String?,
        soundEnabled: Boolean
    ): BuiltScreen {
        if (state.phase != Phase.LOBBY) {
            // Next time the lobby opens, focus starts on "Начать игру".
            lobbyFocusOnUpdates = false
            lobbyFocusOnSound = false
        }
        if (state.paused) return buildPaused(state)
        return when (state.phase) {
            Phase.LOBBY -> buildLobby(state, joinUrl, updateLabel, soundEnabled)
            Phase.ROUND_INTRO -> buildIntro(state)
            Phase.QUESTION -> buildQuestion(state, reveal = false)
            Phase.REVEAL -> buildQuestion(state, reveal = true)
            Phase.ROUND_RESULT -> buildRoundResult(state)
            Phase.FINAL -> buildFinal(state)
        }
    }

    private fun buildInfoScreen(
        title: String,
        message: String,
        buttonText: String?,
        onButton: (() -> Unit)?
    ): BuiltScreen {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(maxOf(safeSide(), context.dp(36)), safeTop(), maxOf(safeSide(), context.dp(36)), safeBottom())
        }
        column.addView(
            context.makeText(title, 38f, Palette.TEXT, bold = true, gravity = Gravity.CENTER)
        )
        val messageView = context.makeText(message, 22f, Palette.MUTED, gravity = Gravity.CENTER)
        messageView.setLineSpacing(0f, 1.2f)
        column.addView(
            messageView,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) }
        )
        var focus: View? = null
        if (buttonText != null && onButton != null) {
            val button = TvButton(context, buttonText, onClick = onButton)
            val lp = LinearLayout.LayoutParams(WRAP_CONTENT, context.dp(52)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = context.dp(26)
            }
            column.addView(button, lp)
            focus = button
        }
        return BuiltScreen(column, focus)
    }

    // ----------------------------------------------------------------- modes

    private fun buildModeSelect(): BuiltScreen {
        val metrics = context.resources.displayMetrics
        val side = safeSide()
        val contentWidthDp = (metrics.widthPixels - side * 2) / metrics.density
        val compact = contentWidthDp < 760f
        val columns = if (compact) 2 else 3
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(side, maxOf(safeTop(), context.dp(if (compact) 10 else 14)), side, safeBottom())
        }

        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = context.makeText(
            "Выберите режим",
            if (compact) 26f else 30f,
            Palette.TEXT,
            bold = true,
            letterSpacing = -0.02f,
            weight = 760
        )
        title.maxLines = 1
        title.ellipsize = TextUtils.TruncateAt.END
        title.setAutoSizeTextTypeUniformWithConfiguration(20, if (compact) 26 else 30, 1, TypedValue.COMPLEX_UNIT_SP)
        titleRow.addView(
            title,
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        titleRow.addView(
            context.makeText(
                "Taproom Quiz",
                if (compact) 15f else 18f,
                Palette.ACCENT_LIGHT,
                bold = true,
                letterSpacing = 0.02f
            ),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginStart = context.dp(10)
            }
        )
        column.addView(titleRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val modeHint = context.makeText(
            "«Микс» — 5 разных случайных тем. Или выберите тему — все 5 раундов по ней.\n" +
                "Каждая игра: 5 раундов × 5 вопросов · 25 вопросов · 30 секунд на вопрос.",
            if (compact) 14f else 16f,
            Palette.SECONDARY
        )
        modeHint.setLineSpacing(0f, 1.12f)
        column.addView(
            modeHint,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) }
        )

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, context.dp(6))
            clipToPadding = false
        }

        val mixCard = TvSelectableCard(
            context,
            "Микс",
            "5 разных случайных тем · 25 вопросов"
        ) { callbacks.onSelectMode(GameMode.Mix) }
        content.addView(
            mixCard,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) }
        )

        if (themes.isEmpty()) {
            content.addView(
                context.makeText("Темы загружаются…", 19f, Palette.MUTED, gravity = Gravity.CENTER),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(20) }
            )
        } else {
            val grid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            var index = 0
            while (index < themes.size) {
                val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                for (col in 0 until columns) {
                    val theme = themes.getOrNull(index + col)
                    val lp = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                    val horizontal = context.dp(5)
                    val vertical = context.dp(4)
                    lp.setMargins(horizontal, vertical, horizontal, vertical)
                    if (theme != null) {
                        // Just the theme name: the game format is explained
                        // once above, not repeated on every card.
                        val card = TvSelectableCard(
                            context,
                            theme.title,
                            null
                        ) { callbacks.onSelectMode(GameMode.SingleTheme(theme.id)) }
                        row.addView(card, lp)
                    } else {
                        row.addView(View(context), lp)
                    }
                }
                grid.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                index += columns
            }
            content.addView(
                grid,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
            )
        }
        scroll.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        column.addView(
            scroll,
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = context.dp(4) }
        )

        column.addView(
            context.makeText(
                "Пульт: выберите режим и нажмите OK · «Назад» — вернуться в лобби",
                if (compact) 13f else 15f,
                Palette.MUTED,
                gravity = Gravity.CENTER
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) }
        )
        return BuiltScreen(column, mixCard)
    }

    private fun buildPaused(state: GameStateSnapshot): BuiltScreen {
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(maxOf(safeSide(), context.dp(32)), safeTop(), maxOf(safeSide(), context.dp(32)), safeBottom())
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = context.roundedBackground(Palette.CARD, 12f, Palette.BORDER, 1f)
            setPadding(context.dp(36), context.dp(26), context.dp(36), context.dp(24))
        }
        card.addView(
            context.makeText(
                "ПАУЗА",
                20f,
                Palette.ACCENT_LIGHT,
                bold = true,
                gravity = Gravity.CENTER,
                letterSpacing = 0.16f,
                weight = 750
            )
        )
        card.addView(
            context.makeText(
                "Игра приостановлена",
                42f,
                Palette.TEXT,
                bold = true,
                gravity = Gravity.CENTER,
                letterSpacing = -0.02f,
                weight = 780
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
        )

        val theme = state.roundTheme ?: state.rounds.getOrNull(state.roundIndex)?.themeTitle.orEmpty()
        val contextLine = when (state.phase) {
            Phase.ROUND_INTRO ->
                "Раунд ${state.roundIndex + 1} из ${state.config.rounds} · тема «$theme»"
            Phase.QUESTION, Phase.REVEAL ->
                "Раунд ${state.roundIndex + 1} из ${state.config.rounds} · вопрос ${state.questionIndex + 1} из ${state.config.questionsPerRound}"
            else -> ""
        }
        if (contextLine.isNotEmpty()) {
            card.addView(
                context.makeText(
                    contextLine,
                    19f,
                    Palette.ACCENT_2,
                    bold = true,
                    gravity = Gravity.CENTER
                ),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) }
            )
        }
        card.addView(
            context.makeText(
                "Таймер остановлен. Все игроки видят экран паузы, ответы сейчас не принимаются.",
                18f,
                Palette.SECONDARY,
                gravity = Gravity.CENTER
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
        )

        val resumeButton = TvButton(context, "Продолжить") { callbacks.onTogglePause() }
        card.addView(
            resumeButton,
            LinearLayout.LayoutParams(WRAP_CONTENT, context.dp(56)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = context.dp(22)
            }
        )
        card.addView(
            context.makeText(
                "OK — продолжить игру · «Назад» — прервать",
                15f,
                Palette.MUTED,
                gravity = Gravity.CENTER
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
        )

        outer.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return BuiltScreen(outer, resumeButton)
    }

    // ------------------------------------------------------------------ lobby

    private fun buildLobby(
        state: GameStateSnapshot,
        joinUrl: String?,
        updateLabel: String?,
        soundEnabled: Boolean
    ): BuiltScreen {
        val screenHeightPx = context.resources.displayMetrics.heightPixels
        val qrSizePx = min(context.dp(232), (screenHeightPx * 0.43f).toInt())
        val qrPaddingPx = context.dp(12)

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(maxOf(safeSide(), context.dp(36)), safeTop(), maxOf(safeSide(), context.dp(36)), safeBottom())
        }

        val brandText = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        brandText.addView(
            context.makeText(
                "Taproom Quiz",
                42f,
                Palette.TEXT,
                bold = true,
                letterSpacing = -0.02f,
                weight = 760
            )
        )
        brandText.addView(
            context.makeText(
                "5 раундов × 5 вопросов · 30 секунд · 7 тем",
                16f,
                Palette.ACCENT_LIGHT,
                bold = true
            ),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = context.dp(3) }
        )
        // Scoring rules are shown right on the main lobby screen.
        val scoringNote = context.makeText(
            "Очки: 1000 за верный ответ + 100–500 за скорость (чем быстрее ответ, тем больше бонус)",
            15f,
            Palette.SECONDARY
        )
        scoringNote.maxLines = 2
        scoringNote.ellipsize = TextUtils.TruncateAt.END
        brandText.addView(
            scoringNote,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = context.dp(3) }
        )
        column.addView(brandText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val contentRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        column.addView(
            contentRow,
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = context.dp(12) }
        )

        // ---- left: QR code and URL
        val leftCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = context.roundedBackground(Palette.CARD, 12f, Palette.BORDER, 1f)
            setPadding(context.dp(14), context.dp(14), context.dp(14), context.dp(12))
        }
        contentRow.addView(
            leftCard,
            LinearLayout.LayoutParams(0, MATCH_PARENT, 0.42f)
        )

        val qrFrame = FrameLayout(context).apply {
            background = context.roundedBackground(Color.WHITE, 10f)
            setPadding(qrPaddingPx, qrPaddingPx, qrPaddingPx, qrPaddingPx)
        }
        val qrInnerPx = (qrSizePx - qrPaddingPx * 2).coerceAtLeast(64)
        val qrBitmap = if (joinUrl != null) qrBitmapFor(joinUrl, qrInnerPx) else null
        if (qrBitmap != null) {
            val image = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER
                setImageBitmap(qrBitmap)
                contentDescription = "QR-код для подключения"
            }
            qrFrame.addView(image, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        } else {
            val placeholderText = if (joinUrl == null) {
                "Нет сети\nПодключите ТВ к Wi-Fi или Ethernet"
            } else {
                "QR-код\nнедоступен"
            }
            val placeholder = context.makeText(
                placeholderText,
                20f,
                Palette.BG,
                bold = true,
                gravity = Gravity.CENTER
            )
            placeholder.setLineSpacing(context.dpF(4f), 1.1f)
            qrFrame.addView(
                placeholder,
                FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER)
            )
        }
        leftCard.addView(qrFrame, LinearLayout.LayoutParams(qrSizePx, qrSizePx))

        val urlView = context.makeText(
            joinUrl?.removeSuffix("/") ?: "Адрес появится после подключения к сети",
            19f,
            if (joinUrl != null) Palette.TEXT else Palette.MUTED,
            bold = joinUrl != null,
            gravity = Gravity.CENTER
        )
        urlView.maxLines = 2
        urlView.ellipsize = TextUtils.TruncateAt.MIDDLE
        leftCard.addView(
            urlView,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) }
        )
        leftCard.addView(
            context.makeText(
                if (joinUrl != null) "Наведите камеру телефона на QR-код" else "QR-код обновится автоматически",
                15f,
                Palette.MUTED,
                gravity = Gravity.CENTER
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) }
        )

        // ---- right: joined players
        val rightCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.roundedBackground(Palette.CARD, 12f, Palette.BORDER, 1f)
            setPadding(context.dp(18), context.dp(14), context.dp(18), context.dp(12))
        }
        contentRow.addView(
            rightCard,
            LinearLayout.LayoutParams(0, MATCH_PARENT, 0.58f).apply { marginStart = context.dp(16) }
        )

        val playersHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        playersHeader.addView(
            context.makeText("Игроки", 18f, Palette.ACCENT, bold = true),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        playersHeader.addView(
            context.makeText(
                "${state.players.count { it.connected }} / 12",
                18f,
                Palette.MUTED,
                bold = true
            )
        )
        rightCard.addView(playersHeader)
        rightCard.addView(
            context.makeText("Сканируйте QR-код, вводите имя и ждите начала", 15f, Palette.MUTED),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(2) }
        )

        val listContainer = FrameLayout(context)
        rightCard.addView(
            listContainer,
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = context.dp(6) }
        )
        if (state.players.isEmpty()) {
            val empty = context.makeText(
                "Пока никого.\nКак только кто-то отсканирует QR-код, имя появится здесь.",
                19f,
                Palette.MUTED,
                gravity = Gravity.CENTER
            )
            empty.setLineSpacing(context.dpF(4f), 1.15f)
            listContainer.addView(
                empty,
                FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER)
            )
        } else {
            listContainer.addView(
                buildPlayerList(state.players, state.hostPlayerId),
                FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
            )
        }

        // ---- footer: start + update buttons
        val buttonsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val startButton = TvButton(context, "Начать игру") { callbacks.onStartGame() }
        // "Начать игру" is enabled only when at least one player is actually
        // connected. Disconnected slots kept for the grace period do not count.
        // (Since the socket read-timeout bug is fixed, connected status no
        // longer flickers while the phone just sits in the lobby.)
        val hasConnectedPlayers = state.players.any { it.connected }
        startButton.setEnabledState(hasConnectedPlayers)
        buttonsRow.addView(
            startButton,
            LinearLayout.LayoutParams(0, context.dp(52), 1.25f).apply {
                marginEnd = context.dp(12)
            }
        )
        val soundButton = TvButton(
            context,
            if (soundEnabled) "Звук: вкл" else "Звук: выкл",
            style = TvButtonStyle.SECONDARY
        ) { callbacks.onToggleSound() }
        buttonsRow.addView(
            soundButton,
            LinearLayout.LayoutParams(0, context.dp(52), 0.85f).apply {
                marginEnd = context.dp(12)
            }
        )
        val updatesButton = TvButton(
            context,
            updateLabel ?: "Обновления",
            style = TvButtonStyle.SECONDARY
        ) { callbacks.onCheckUpdates() }
        buttonsRow.addView(
            updatesButton,
            LinearLayout.LayoutParams(0, context.dp(52), 1f)
        )
        column.addView(
            buttonsRow,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = context.dp(10)
            }
        )
        val footerHint = context.makeText(
            if (!hasConnectedPlayers) "Ожидаем первого игрока… · «Звук» и «Обновления» доступны с пульта"
            else "Пульт: OK — выбрать режим · вправо — звук и обновления",
            16f,
            Palette.MUTED,
            gravity = Gravity.CENTER
        )
        column.addView(
            footerHint,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
        )

        // Focus policy: focus never moves by itself. It starts on "Начать
        // игру" and stays wherever the user moved it (left/right), even when
        // the lobby state refreshes because players join, leave or reconnect.
        startButton.tag = TAG_START
        soundButton.tag = TAG_SOUND
        updatesButton.tag = TAG_UPDATES
        startButton.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                lobbyFocusOnUpdates = false
                lobbyFocusOnSound = false
            }
        }
        soundButton.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                lobbyFocusOnUpdates = false
                lobbyFocusOnSound = true
            }
        }
        updatesButton.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                lobbyFocusOnUpdates = true
                lobbyFocusOnSound = false
            }
        }
        val focusView = when {
            !hasConnectedPlayers -> if (lobbyFocusOnSound) soundButton else updatesButton
            !lobbyHadPlayers && hasConnectedPlayers -> startButton
            lobbyFocusOnSound -> soundButton
            lobbyFocusOnUpdates -> updatesButton
            else -> startButton
        }
        lobbyHadPlayers = hasConnectedPlayers
        return BuiltScreen(column, focusView)
    }

    private fun buildPlayerList(players: List<PlayerDto>, hostPlayerId: String?): View {
        val grid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        var index = 0
        while (index < players.size) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (col in 0..1) {
                val player = players.getOrNull(index + col)
                if (player != null) {
                    val suffix = buildString {
                        if (player.id == hostPlayerId) append(" · ведущий")
                        if (!player.connected) append(" · нет связи")
                    }
                    val chip = context.makeText(
                        "${index + col + 1}. ${player.name}$suffix",
                        18f,
                        when {
                            !player.connected -> Palette.MUTED
                            player.id == hostPlayerId -> Palette.ACCENT_LIGHT
                            else -> Palette.TEXT
                        },
                        bold = player.id == hostPlayerId && player.connected
                    )
                    chip.maxLines = 1
                    chip.ellipsize = TextUtils.TruncateAt.END
                    chip.setPadding(context.dp(10), context.dp(5), context.dp(10), context.dp(5))
                    chip.background = context.roundedBackground(
                        Palette.CARD, 8f, Palette.BORDER, 1f
                    )
                    val lp = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                    val m = context.dp(3)
                    lp.setMargins(m, m, m, m)
                    row.addView(chip, lp)
                } else {
                    val spacer = View(context)
                    val lp = LinearLayout.LayoutParams(0, 1, 1f)
                    val m = context.dp(3)
                    lp.setMargins(m, m, m, m)
                    row.addView(spacer, lp)
                }
            }
            grid.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            index += 2
        }
        return grid
    }

    private fun qrBitmapFor(url: String, sizePx: Int): Bitmap? {
        if (qrCacheUrl == url && qrCacheSize == sizePx) return qrCacheBitmap
        val bitmap = QrGenerator.generate(url, sizePx)
        qrCacheUrl = url
        qrCacheSize = sizePx
        qrCacheBitmap = bitmap
        return bitmap
    }

    // ------------------------------------------------------------ round intro

    private fun buildIntro(state: GameStateSnapshot): BuiltScreen {
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(maxOf(safeSide(), context.dp(32)), safeTop(), maxOf(safeSide(), context.dp(32)), safeBottom())
        }
        outer.addView(View(context), LinearLayout.LayoutParams(1, 0, 0.7f))

        val hero = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = context.roundedBackground(Palette.CARD, 12f, Palette.BORDER, 1f)
            setPadding(context.dp(32), context.dp(26), context.dp(32), context.dp(24))
        }
        hero.addView(
            context.makeText(
                "РАУНД ${state.roundIndex + 1} ИЗ ${state.config.rounds}",
                22f,
                Palette.ACCENT_LIGHT,
                bold = true,
                gravity = Gravity.CENTER,
                letterSpacing = 0.08f,
                weight = 750
            )
        )
        hero.addView(
            context.makeText(
                "ТЕМА РАУНДА",
                16f,
                Palette.MUTED,
                bold = true,
                gravity = Gravity.CENTER,
                letterSpacing = 0.12f
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(18) }
        )
        val themeView = context.makeText(
            state.roundTheme ?: state.rounds.getOrNull(state.roundIndex)?.themeTitle ?: "—",
            54f,
            Palette.TEXT,
            bold = true,
            gravity = Gravity.CENTER,
            letterSpacing = -0.02f,
            weight = 780
        )
        themeView.maxLines = 2
        themeView.ellipsize = TextUtils.TruncateAt.END
        themeView.setAutoSizeTextTypeUniformWithConfiguration(32, 54, 1, TypedValue.COMPLEX_UNIT_SP)
        hero.addView(
            themeView,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
        )
        hero.addView(
            context.makeText(
                "${state.config.questionsPerRound} вопросов · ${state.config.questionDurationMs / 1000} секунд на ответ",
                20f,
                Palette.SECONDARY,
                gravity = Gravity.CENTER
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) }
        )

        val countdown = context.makeText(
            "",
            21f,
            Palette.TEXT,
            bold = true,
            gravity = Gravity.CENTER,
            weight = 700
        )
        hero.addView(
            countdown,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(24) }
        )
        val progress = makeProgressBar()
        val widthPx = min(context.dp(420), context.resources.displayMetrics.widthPixels - context.dp(180))
        hero.addView(
            progress,
            LinearLayout.LayoutParams(widthPx, context.dp(8)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = context.dp(10)
            }
        )
        val pauseButton = TvButton(
            context,
            "Пауза",
            style = TvButtonStyle.SECONDARY,
            compact = true
        ) { callbacks.onTogglePause() }
        hero.addView(
            pauseButton,
            LinearLayout.LayoutParams(WRAP_CONTENT, context.dp(40)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = context.dp(14)
            }
        )
        outer.addView(hero, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        outer.addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))

        timerView = countdown
        progressView = progress
        timerFormatter = { ms -> "Начинаем через ${secondsCeil(ms)} с" }
        return BuiltScreen(outer, pauseButton)
    }

    // ------------------------------------------------------------- question/reveal

    private fun buildQuestion(state: GameStateSnapshot, reveal: Boolean): BuiltScreen {
        val question = state.question
            ?: return buildInfoScreen(
                "Не удалось показать вопрос",
                "Вернитесь в лобби с помощью кнопки «Назад» на пульте.",
                null,
                null
            )
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(maxOf(safeSide(), context.dp(32)), maxOf(safeTop(), context.dp(16)), maxOf(safeSide(), context.dp(32)), safeBottom())
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val theme = state.roundTheme ?: state.rounds.getOrNull(state.roundIndex)?.themeTitle.orEmpty()
        val roundLabel = context.makeText(
            "РАУНД ${state.roundIndex + 1}/${state.rounds.size} · ${theme.uppercase(Locale.ROOT)}",
            18f,
            Palette.ACCENT,
            bold = true,
            letterSpacing = 0.06f
        )
        roundLabel.maxLines = 1
        roundLabel.ellipsize = TextUtils.TruncateAt.END
        header.addView(roundLabel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(
            context.makeText(
                "Вопрос ${state.questionIndex + 1} из ${state.config.questionsPerRound}",
                18f,
                Palette.MUTED
            ),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = context.dp(18) }
        )
        val timerText = context.makeText("", 32f, Palette.TEXT, bold = true, gravity = Gravity.END)
        timerText.minWidth = context.dp(72)
        header.addView(timerText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        val pauseButton = TvButton(
            context,
            "Пауза",
            style = TvButtonStyle.SECONDARY,
            compact = true
        ) { callbacks.onTogglePause() }
        header.addView(
            pauseButton,
            LinearLayout.LayoutParams(WRAP_CONTENT, context.dp(40)).apply {
                marginStart = context.dp(12)
            }
        )
        column.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val progress = makeProgressBar()
        column.addView(
            progress,
            LinearLayout.LayoutParams(MATCH_PARENT, context.dp(3)).apply { topMargin = context.dp(8) }
        )

        val questionView = context.makeText(
            question.text,
            31f,
            Palette.TEXT,
            bold = true,
            gravity = Gravity.CENTER
        )
        questionView.maxLines = 5
        questionView.ellipsize = TextUtils.TruncateAt.END
        questionView.setLineSpacing(0f, 1.12f)
        questionView.setAutoSizeTextTypeUniformWithConfiguration(20, 31, 1, TypedValue.COMPLEX_UNIT_SP)
        column.addView(
            questionView,
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply {
                topMargin = context.dp(8)
                bottomMargin = context.dp(8)
            }
        )

        column.addView(
            buildOptions(question.options, if (reveal) state.reveal else null),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )

        if (reveal) {
            val lastQuestion = state.questionIndex + 1 >= state.config.questionsPerRound
            val footer = context.makeText(
                if (lastQuestion) "Раунд завершён — сейчас будут итоги"
                else "Следующий вопрос начнётся автоматически",
                17f,
                Palette.ACCENT_2,
                bold = true,
                gravity = Gravity.CENTER
            )
            column.addView(
                footer,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
            )
        } else {
            val footer = context.makeText(
                "",
                16f,
                Palette.MUTED,
                bold = true,
                gravity = Gravity.CENTER
            )
            column.addView(
                footer,
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = context.dp(8)
                }
            )
            answeredView = footer
        }

        timerView = timerText
        progressView = progress
        timerFormatter = { ms -> "${secondsCeil(ms)} с" }
        return BuiltScreen(column, pauseButton)
    }

    private fun buildOptions(options: List<String>, reveal: RevealDto?): View {
        val grid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val cardHeight = context.dp(if (reveal != null) 78 else 72)
        for (rowIndex in 0..1) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (colIndex in 0..1) {
                val index = rowIndex * 2 + colIndex
                if (index < options.size) {
                    val card = OptionCard(context)
                    if (reveal != null) {
                        card.bindReveal(
                            index = index,
                            text = options[index],
                            isCorrect = index == reveal.correctIndex,
                            chosenCount = reveal.distribution.getOrElse(index) { 0 }
                        )
                    } else {
                        card.bindNeutral(index, options[index])
                    }
                    val lp = LinearLayout.LayoutParams(0, cardHeight, 1f)
                    val horizontal = context.dp(5)
                    lp.setMargins(horizontal, 0, horizontal, 0)
                    row.addView(card, lp)
                } else {
                    row.addView(View(context), LinearLayout.LayoutParams(0, cardHeight, 1f))
                }
            }
            val rowLp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            if (rowIndex == 0) rowLp.bottomMargin = context.dp(10)
            grid.addView(row, rowLp)
        }
        return grid
    }

    private fun updateAnswered(state: GameStateSnapshot) {
        val view = answeredView ?: return
        view.text = "Ответили: ${state.answeredCount} из ${state.connectedCount}"
    }

    // ----------------------------------------------------------- round results

    private fun buildRoundResult(state: GameStateSnapshot): BuiltScreen {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(maxOf(safeSide(), context.dp(32)), maxOf(safeTop(), context.dp(14)), maxOf(safeSide(), context.dp(32)), safeBottom())
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            context.makeText(
                "Итоги раунда ${state.roundIndex + 1} из ${state.config.rounds}",
                30f,
                Palette.TEXT,
                bold = true
            ),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        val themeName = state.roundTheme ?: state.rounds.getOrNull(state.roundIndex)?.themeTitle ?: "—"
        header.addView(
            context.makeText("Тема: $themeName", 20f, Palette.ACCENT, bold = true),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        )
        column.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val rows = state.roundResults.orEmpty()
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
        }
        scroll.addView(
            buildStandingsBlock(
                rows = rows,
                showRoundColumn = true,
                questionsPerRound = state.config.questionsPerRound,
                onPlayerClick = { standing -> showPlayerDetails(state, standing.playerId) }
            ),
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        column.addView(
            scroll,
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = context.dp(10) }
        )
        val isLastRound = state.roundIndex + 1 >= state.config.rounds
        val buttonsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val breakdownButton = TvButton(
            context,
            "Разбор ответов",
            style = TvButtonStyle.SECONDARY
        ) {
            rows.firstOrNull()?.let { showPlayerDetails(state, it.playerId) }
        }
        breakdownButton.setEnabledState(rows.isNotEmpty())
        buttonsRow.addView(
            breakdownButton,
            LinearLayout.LayoutParams(0, context.dp(52), 1f).apply { marginEnd = context.dp(12) }
        )
        val continueButton = TvButton(
            context,
            if (isLastRound) "Показать итоги" else "Следующий раунд"
        ) { callbacks.onContinue() }
        buttonsRow.addView(
            continueButton,
            LinearLayout.LayoutParams(0, context.dp(52), 1.2f)
        )
        column.addView(
            buttonsRow,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) }
        )
        column.addView(
            context.makeText(
                "OK — продолжить · «Разбор ответов» — по каждому игроку (или OK на имени в таблице)",
                14f,
                Palette.MUTED,
                gravity = Gravity.CENTER
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
        )
        return BuiltScreen(column, continueButton)
    }

    // ------------------------------------------------------------------ final

    private fun buildFinal(state: GameStateSnapshot): BuiltScreen {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(maxOf(safeSide(), context.dp(32)), maxOf(safeTop(), context.dp(14)), maxOf(safeSide(), context.dp(32)), safeBottom())
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            context.makeText("Итоги игры", 30f, Palette.TEXT, bold = true),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        header.addView(
            context.makeText(
                "${state.config.rounds} ${plural(state.config.rounds, "раунд", "раунда", "раундов")} · " +
                    "${state.config.rounds * state.config.questionsPerRound} вопросов",
                18f,
                Palette.SECONDARY
            )
        )
        column.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val contentRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        column.addView(
            contentRow,
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = context.dp(10) }
        )

        val results = state.finalResults.orEmpty()
        val winner = results.firstOrNull()

        // ---- left: winner
        val leftCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.roundedBackground(Palette.CARD, 12f, Palette.BORDER, 1f)
            setPadding(context.dp(20), context.dp(18), context.dp(20), context.dp(14))
        }
        contentRow.addView(leftCard, LinearLayout.LayoutParams(0, MATCH_PARENT, 0.38f))

        leftCard.addView(
            context.makeText("Победитель", 18f, Palette.ACCENT, bold = true)
        )
        val winnerName = context.makeText(
            winner?.name ?: "—",
            42f,
            Palette.TEXT,
            bold = true
        )
        winnerName.maxLines = 2
        winnerName.ellipsize = TextUtils.TruncateAt.END
        winnerName.setAutoSizeTextTypeUniformWithConfiguration(24, 42, 1, TypedValue.COMPLEX_UNIT_SP)
        leftCard.addView(
            winnerName,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
        )
        if (winner != null) {
            leftCard.addView(
                context.makeText(
                    "${formatScore(winner.score)} ${plural(winner.score, "очко", "очка", "очков")}",
                    26f,
                    Palette.ACCENT,
                    bold = true
                ),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
            )
            val totalQuestions = state.config.rounds * state.config.questionsPerRound
            leftCard.addView(
                context.makeText(
                    "Верных ответов: ${winner.correctCount} из $totalQuestions",
                    18f,
                    Palette.MUTED
                ),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) }
            )
            for (runnerUp in results.drop(1).take(2)) {
                val line = context.makeText(
                    "${runnerUp.place} место — ${runnerUp.name} · ${formatScore(runnerUp.score)}",
                    17f,
                    Palette.MUTED
                )
                line.maxLines = 1
                line.ellipsize = TextUtils.TruncateAt.END
                leftCard.addView(
                    line,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) }
                )
            }
        }
        leftCard.addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))

        val breakdownButton = TvButton(
            context,
            "Разбор ответов",
            style = TvButtonStyle.SECONDARY,
            compact = true
        ) {
            results.firstOrNull()?.let { showPlayerDetails(state, it.playerId) }
        }
        breakdownButton.setEnabledState(results.isNotEmpty())
        leftCard.addView(
            breakdownButton,
            LinearLayout.LayoutParams(MATCH_PARENT, context.dp(46)).apply { bottomMargin = context.dp(8) }
        )

        val againButton = TvButton(context, "Сыграть ещё") { callbacks.onContinue() }
        leftCard.addView(
            againButton,
            LinearLayout.LayoutParams(MATCH_PARENT, context.dp(52))
        )
        leftCard.addView(
            context.makeText("OK — вернуться в лобби", 15f, Palette.MUTED, gravity = Gravity.CENTER),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
        )

        // ---- right: full standings
        val rightCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.roundedBackground(Palette.CARD, 12f, Palette.BORDER, 1f)
            setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(12))
        }
        contentRow.addView(
            rightCard,
            LinearLayout.LayoutParams(0, MATCH_PARENT, 0.62f).apply { marginStart = context.dp(16) }
        )
        rightCard.addView(
            context.makeText("Общий счёт", 18f, Palette.ACCENT, bold = true)
        )
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
        }
        scroll.addView(
            buildStandingsBlock(
                rows = results,
                showRoundColumn = false,
                questionsPerRound = state.config.questionsPerRound,
                onPlayerClick = { standing -> showPlayerDetails(state, standing.playerId) }
            ),
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        rightCard.addView(
            scroll,
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = context.dp(6) }
        )
        rightCard.addView(
            context.makeText(
                "OK на имени игрока или «Разбор ответов» слева",
                13f,
                Palette.MUTED,
                gravity = Gravity.CENTER
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) }
        )

        return BuiltScreen(column, againButton)
    }

    // ------------------------------------------------------- player breakdown

    /**
     * Full-screen breakdown for one player: every question of the round (or
     * of the whole game on the final screen) with all answer options, marking
     * the player's choice and the correct option. Shown when OK is pressed on
     * a player's name in the results table; D-pad Up/Down scrolls the cards.
     */
    private fun buildPlayerDetails(
        state: GameStateSnapshot,
        standing: StandingDto,
        details: List<AnsweredQuestionDto>,
        position: Int,
        total: Int,
        onPrev: (() -> Unit)?,
        onNext: (() -> Unit)?
    ): BuiltScreen {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                maxOf(safeSide(), context.dp(32)),
                maxOf(safeTop(), context.dp(12)),
                maxOf(safeSide(), context.dp(32)),
                safeBottom()
            )
        }
        val marks = standing.answers.orEmpty()
        val correctCount = marks.count { it.correct }
        val answeredWrong = marks.count { it.answered && !it.correct }
        val missedCount = marks.count { !it.answered }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(
            context.makeText(
                (if (state.phase == Phase.FINAL) "Разбор ответов" else "Разбор ответов · раунд ${state.roundIndex + 1}") +
                    if (total > 1) " · игрок ${position + 1} из $total" else "",
                17f,
                Palette.ACCENT,
                bold = true
            )
        )
        val nameView = context.makeText(standing.name, 28f, Palette.TEXT, bold = true)
        nameView.maxLines = 1
        nameView.ellipsize = TextUtils.TruncateAt.END
        nameView.setAutoSizeTextTypeUniformWithConfiguration(16, 28, 1, TypedValue.COMPLEX_UNIT_SP)
        titleCol.addView(nameView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        header.addView(titleCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        val summary = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        summary.addView(
            context.makeText(
                "${standing.place} место · ${formatScore(standing.score)} ${plural(standing.score, "очко", "очка", "очков")}",
                17f,
                Palette.ACCENT,
                bold = true,
                gravity = Gravity.END
            )
        )
        summary.addView(
            context.makeText(
                "Верно: $correctCount · Ошибок: $answeredWrong · Без ответа: $missedCount",
                14f,
                Palette.MUTED,
                gravity = Gravity.END
            ),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = context.dp(2) }
        )
        header.addView(summary, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = context.dp(12) })
        column.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val legend = SpannableStringBuilder()
        legend.appendColored("✓ верно", Palette.GREEN_TEXT, bold = true)
        legend.append("   ")
        legend.appendColored("✗ ошибка", Palette.RED, bold = true)
        legend.append("   ")
        legend.appendColored("– нет ответа", Palette.MUTED, bold = true)
        legend.append("   ·   правильный ответ подсвечен зелёным")
        val legendView = context.makeText(legend, 13f, Palette.MUTED)
        column.addView(
            legendView,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
        )

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
        }
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        var firstCard: View? = null
        details.forEachIndexed { index, question ->
            val card = buildAnswerDetailCard(state, index, question, marks.getOrNull(index))
            if (firstCard == null) firstCard = card
            list.addView(
                card,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = context.dp(if (index == 0) 0 else 8)
                }
            )
        }
        scroll.addView(list, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        column.addView(
            scroll,
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = context.dp(8) }
        )

        // Bottom controls: switch between players without leaving the breakdown,
        // and return to the results. All three are plain D-pad buttons, so the
        // breakdown is reachable from the remote even without touching table rows.
        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (onPrev != null) {
            val prevButton = TvButton(context, "‹ Пред.", style = TvButtonStyle.SECONDARY, compact = true) {
                onPrev.invoke()
            }
            controls.addView(
                prevButton,
                LinearLayout.LayoutParams(0, context.dp(44), 0.8f).apply { marginEnd = context.dp(8) }
            )
        }
        val backButton = TvButton(context, "Назад к итогам", style = TvButtonStyle.SECONDARY, compact = true) {
            closePlayerDetails()
        }
        controls.addView(
            backButton,
            LinearLayout.LayoutParams(0, context.dp(44), 1.4f)
        )
        if (onNext != null) {
            val nextButton = TvButton(context, "След. ›", style = TvButtonStyle.SECONDARY, compact = true) {
                onNext.invoke()
            }
            controls.addView(
                nextButton,
                LinearLayout.LayoutParams(0, context.dp(44), 0.8f).apply { marginStart = context.dp(8) }
            )
        }
        column.addView(
            controls,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
        )
        return BuiltScreen(column, firstCard ?: backButton)
    }

    private fun buildAnswerDetailCard(
        state: GameStateSnapshot,
        index: Int,
        question: AnsweredQuestionDto,
        mark: AnswerMarkDto?
    ): View {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
            background = StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_focused),
                    context.roundedBackground(Palette.CARD_2, 12f, Palette.ACCENT_LIGHT, 3f)
                )
                addState(
                    intArrayOf(),
                    context.roundedBackground(Palette.CARD, 12f, Palette.BORDER, 1f)
                )
            }
        }
        val theme = state.rounds.getOrNull(question.roundIndex)?.themeTitle
        val top = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val label = buildString {
            append("Вопрос ${index + 1}")
            append(" · Раунд ${question.roundIndex + 1}")
            if (!theme.isNullOrBlank()) append(" · $theme")
        }
        top.addView(
            context.makeText(label, 13f, Palette.MUTED, bold = true, letterSpacing = 0.04f),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        val statusText: String
        val statusColor: Int
        when {
            mark == null -> { statusText = ""; statusColor = Palette.MUTED }
            mark.correct -> { statusText = "✓ Верно · +${formatScore(mark.points)}"; statusColor = Palette.GREEN_TEXT }
            mark.answered -> { statusText = "✗ Ошибка · +0"; statusColor = Palette.RED }
            else -> { statusText = "– Нет ответа"; statusColor = Palette.MUTED }
        }
        top.addView(
            context.makeText(statusText, 15f, statusColor, bold = true, gravity = Gravity.END),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = context.dp(8) }
        )
        card.addView(top, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val questionView = context.makeText(question.text, 17f, Palette.TEXT, bold = true)
        questionView.setLineSpacing(0f, 1.1f)
        card.addView(
            questionView,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) }
        )

        val chosen = if (mark?.answered == true) mark.chosenIndex else -1
        question.options.forEachIndexed { optionIndex, optionText ->
            val isCorrect = optionIndex == question.correctIndex
            val isChosen = optionIndex == chosen
            val rowBg: Int
            val rowStroke: Int
            val textColor: Int
            val tag: String
            when {
                isCorrect && isChosen -> {
                    rowBg = Palette.GREEN_BG; rowStroke = Palette.GREEN_BORDER; textColor = Palette.GREEN_TEXT
                    tag = "ваш ответ · верно"
                }
                isCorrect -> {
                    rowBg = Palette.GREEN_BG; rowStroke = Palette.GREEN; textColor = Palette.GREEN_TEXT
                    tag = "правильный ответ"
                }
                isChosen -> {
                    rowBg = Palette.RED_BG; rowStroke = Palette.RED; textColor = Palette.RED
                    tag = "ваш ответ"
                }
                else -> {
                    rowBg = Palette.CARD_3; rowStroke = Palette.BORDER; textColor = Palette.SECONDARY
                    tag = ""
                }
            }
            val optionRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = context.roundedBackground(rowBg, 8f, rowStroke, 1f)
                setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
            }
            val letter = Palette.OPTION_LETTERS.getOrElse(optionIndex) { "?" }
            optionRow.addView(
                context.makeText(letter, 13f, textColor, bold = true, gravity = Gravity.CENTER),
                LinearLayout.LayoutParams(context.dp(18), WRAP_CONTENT)
            )
            val optionView = context.makeText(optionText, 15f, textColor, weight = if (isCorrect || isChosen) 650 else 450)
            optionView.maxLines = 2
            optionView.ellipsize = TextUtils.TruncateAt.END
            optionRow.addView(
                optionView,
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = context.dp(6) }
            )
            if (tag.isNotEmpty()) {
                optionRow.addView(
                    context.makeText(tag, 11f, textColor, bold = true, gravity = Gravity.END),
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = context.dp(8) }
                )
            }
            card.addView(
                optionRow,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(3) }
            )
        }
        return card
    }

    private fun SpannableStringBuilder.appendColored(
        text: String,
        color: Int,
        bold: Boolean = false
    ): SpannableStringBuilder {
        val start = length
        append(text)
        setSpan(ForegroundColorSpan(color), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (bold) setSpan(StyleSpan(Typeface.BOLD), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return this
    }

    // ----------------------------------------------------------------- tables

    private fun buildStandingsBlock(
        rows: List<StandingDto>,
        showRoundColumn: Boolean,
        questionsPerRound: Int,
        onPlayerClick: ((StandingDto) -> Unit)? = null
    ): View {
        val block = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val compact = rows.size >= 10
        val textSp = if (compact) 17f else 19f
        val marksSp = if (compact) 13f else 16f
        val vPad = context.dp(if (compact) 3 else 5)
        val totalQuestions = if (showRoundColumn) questionsPerRound else rows.firstOrNull()?.answers?.size ?: 0

        val columns: List<TableColumn>
        val headerValues: List<String>
        if (showRoundColumn) {
            columns = listOf(
                TableColumn(0.45f, Gravity.CENTER),
                TableColumn(2.55f, Gravity.START, ellipsize = true, bold = true, isName = true),
                TableColumn(1.55f, Gravity.START),
                TableColumn(1.05f, Gravity.END),
                TableColumn(1.2f, Gravity.END, bold = true),
                TableColumn(0.9f, Gravity.END)
            )
            headerValues = listOf("№", "Игрок", "Ответы", "Раунд", "Всего", "Верных")
        } else {
            columns = listOf(
                TableColumn(0.4f, Gravity.CENTER),
                TableColumn(2.15f, Gravity.START, ellipsize = true, bold = true, isName = true),
                TableColumn(1.1f, Gravity.END, bold = true),
                TableColumn(1.95f, Gravity.START)
            )
            headerValues = listOf("№", "Игрок", "Очки", "Ответы")
        }

        block.addView(
            buildTableRow(
                values = headerValues,
                columns = columns,
                fontSizeSp = 13f,
                verticalPaddingPx = context.dp(4),
                rowBackground = null,
                defaultColor = Palette.MUTED,
                overrideColors = null
            )
        )

        rows.forEachIndexed { index, standing ->
            val marks = formatAnswerMarks(
                marks = standing.answers,
                total = totalQuestions,
                perRound = if (showRoundColumn) questionsPerRound else 0
            )
            val values: List<CharSequence> = if (showRoundColumn) {
                listOf(
                    standing.place.toString(),
                    standing.name,
                    marks,
                    formatScore(standing.roundScore),
                    formatScore(standing.score),
                    standing.correctCount.toString()
                )
            } else {
                listOf(
                    standing.place.toString(),
                    standing.name,
                    formatScore(standing.score),
                    marks
                )
            }
            val colors = MutableList(values.size) { Palette.TEXT }
            colors[0] = if (standing.place == 1) Palette.ACCENT else Palette.MUTED
            if (showRoundColumn) {
                colors[4] = Palette.ACCENT
            } else {
                colors[2] = Palette.ACCENT
            }
            // No zebra fill: rows sit on hairline-free flat background, only
            // the focused row gets a highlight.
            val rowBackground = context.roundedBackground(Color.TRANSPARENT, 8f)
            val sizes = MutableList(values.size) { textSp }
            sizes[if (showRoundColumn) 2 else 3] = marksSp
            block.addView(
                buildTableRow(
                    values = values,
                    columns = columns,
                    fontSizeSp = textSp,
                    verticalPaddingPx = vPad,
                    rowBackground = rowBackground,
                    defaultColor = Palette.TEXT,
                    overrideColors = colors,
                    onClick = onPlayerClick?.let { click -> { click(standing) } },
                    cellFontSizes = sizes
                ),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = context.dp(2)
                }
            )
        }
        return block
    }

    /** Coloured ✓ / ✗ / – marks for every question of a player. */
    private fun formatAnswerMarks(
        marks: List<AnswerMarkDto>?,
        total: Int,
        perRound: Int
    ): CharSequence {
        val list = marks ?: List(total.coerceAtLeast(0)) {
            AnswerMarkDto(correct = false, answered = false)
        }
        if (list.isEmpty()) return ""
        val sb = SpannableStringBuilder()
        list.forEachIndexed { index, mark ->
            if (index > 0) {
                sb.append(if (perRound > 0 && index % perRound == 0) "  " else " ")
            }
            val glyph = when {
                mark.correct -> "✓"
                mark.answered -> "✗"
                else -> "–"
            }
            val start = sb.length
            sb.append(glyph)
            val color = when {
                mark.correct -> Palette.GREEN_TEXT
                mark.answered -> Palette.RED
                else -> Palette.MUTED
            }
            sb.setSpan(ForegroundColorSpan(color), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    private fun buildTableRow(
        values: List<CharSequence>,
        columns: List<TableColumn>,
        fontSizeSp: Float,
        verticalPaddingPx: Int,
        rowBackground: android.graphics.drawable.GradientDrawable?,
        defaultColor: Int,
        overrideColors: List<Int>?,
        onClick: (() -> Unit)? = null,
        cellFontSizes: List<Float>? = null
    ): LinearLayout {
        val defaultRowBackground: android.graphics.drawable.Drawable =
            rowBackground ?: context.roundedBackground(Color.TRANSPARENT, 8f)
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(10), verticalPaddingPx, context.dp(10), verticalPaddingPx)
            if (onClick != null) {
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                background = StateListDrawable().apply {
                    addState(
                        intArrayOf(android.R.attr.state_pressed),
                        context.roundedBackground(Palette.CARD_2, 8f, Palette.ACCENT_LIGHT, 3f)
                    )
                    addState(
                        intArrayOf(android.R.attr.state_focused),
                        context.roundedBackground(Palette.CARD_2, 8f, Palette.ACCENT_LIGHT, 3f)
                    )
                    addState(intArrayOf(), defaultRowBackground)
                }
                setOnClickListener { onClick() }
            } else if (background != null) {
                setBackground(background)
            }
        }
        for (i in columns.indices) {
            val column = columns[i]
            val cell = context.makeText(
                values.getOrElse(i) { "" },
                cellFontSizes?.getOrNull(i) ?: fontSizeSp,
                overrideColors?.getOrNull(i) ?: defaultColor,
                bold = column.bold,
                gravity = column.gravity
            )
            cell.maxLines = 1
            if (column.ellipsize) cell.ellipsize = TextUtils.TruncateAt.END
            row.addView(cell, LinearLayout.LayoutParams(0, WRAP_CONTENT, column.weight))
        }
        return row
    }

    // ---------------------------------------------------------------- helpers

    private fun makeProgressBar(): ProgressBar {
        return ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 1000
            progressTintList = ColorStateList.valueOf(Palette.ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(Palette.TRACK)
        }
    }

    private fun secondsCeil(ms: Long): Int = ceil(ms / 1000.0).toInt().coerceAtLeast(0)

    private fun formatScore(value: Int): String {
        val grouped = String.format(Locale.US, "%,d", value)
        return grouped.replace(',', '\u00A0')
    }

    private fun plural(number: Int, one: String, few: String, many: String): String {
        val mod10 = number % 10
        val mod100 = number % 100
        return when {
            mod10 == 1 && mod100 != 11 -> one
            mod10 in 2..4 && mod100 !in 12..14 -> few
            else -> many
        }
    }

    private companion object {
        const val TAG = "TaproomQuiz"
        const val TAG_START = "tv_lobby_start"
        const val TAG_SOUND = "tv_lobby_sound"
        const val TAG_UPDATES = "tv_lobby_updates"
        const val MATCH_PARENT = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP_CONTENT = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
