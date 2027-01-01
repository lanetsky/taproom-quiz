package ru.quiztv.app

import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.quiztv.core.GameConfig
import ru.quiztv.core.GameStateSnapshot
import ru.quiztv.core.Phase
import ru.quiztv.core.PlayerDto
import ru.quiztv.core.PublicQuestion
import ru.quiztv.core.RevealDto
import ru.quiztv.core.RevealResultDto
import ru.quiztv.core.RoundInfoDto
import ru.quiztv.core.StandingDto

/**
 * Smoke-renders every TV screen with Robolectric: builds the view tree, runs a
 * real measure/layout pass at 1080p (960x540 dp, xhdpi) and checks key content.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class TvRendererTest {
    private val config = GameConfig()
    private val rounds = listOf(
        RoundInfoDto("cinema", "Кино"),
        RoundInfoDto("music", "Музыка"),
        RoundInfoDto("general", "Общие знания")
    )
    private val question = PublicQuestion(
        text = "Кто снял фильм «Титаник» (1997)?",
        options = listOf("Стивен Спилберг", "Джеймс Кэмерон", "Ридли Скотт", "Роберт Земекис")
    )
    private val callbacks = object : TvRenderer.Callbacks {
        override fun onStartGame() = Unit
        override fun onSelectMode(mode: ru.quiztv.core.GameMode) = Unit
        override fun onContinue() = Unit
        override fun onRetry() = Unit
        override fun onTogglePause() = Unit
        override fun onCheckUpdates() = Unit
    }

    private val themes = listOf(
        ThemeOption("general", "Общие знания", 60),
        ThemeOption("music", "Музыка", 100),
        ThemeOption("cinema", "Кино", 100),
        ThemeOption("history", "История", 60),
        ThemeOption("science", "Наука и техника", 60),
        ThemeOption("geography", "География", 60)
    )

    private fun players(count: Int): List<PlayerDto> = (1..count).map { i ->
        PlayerDto(
            id = "p$i",
            name = "Игрок $i",
            connected = true,
            score = (count - i + 1) * 1000,
            roundScore = 0,
            correctCount = 2
        )
    }

    private fun standings(count: Int, roundColumn: Boolean = false): List<StandingDto> =
        (1..count).map { place ->
            StandingDto(
                place = place,
                playerId = "p$place",
                name = "Игрок $place",
                roundScore = if (roundColumn) place * 100 else (count - place + 1) * 1000,
                score = (count - place + 1) * 1000,
                correctCount = 2,
                connected = true
            )
        }

    private fun snapshot(
        phase: Phase,
        players: List<PlayerDto> = players(2),
        roundIndex: Int = 0,
        questionIndex: Int = 0,
        question: PublicQuestion? = null,
        durationMs: Long? = null,
        remainingMs: Long? = null,
        paused: Boolean = false,
        answeredCount: Int = 0,
        reveal: RevealDto? = null,
        roundResults: List<StandingDto>? = null,
        finalResults: List<StandingDto>? = null,
        hostPlayerId: String? = players.firstOrNull()?.id
    ): GameStateSnapshot = GameStateSnapshot(
        phase = phase,
        version = 7L,
        paused = paused,
        hostPlayerId = hostPlayerId,
        config = config,
        players = players,
        rounds = if (phase == Phase.LOBBY) emptyList() else rounds,
        roundIndex = roundIndex,
        questionIndex = questionIndex,
        roundTheme = if (phase == Phase.LOBBY) null else rounds[roundIndex].themeTitle,
        question = question,
        durationMs = durationMs,
        remainingMs = remainingMs,
        answeredCount = answeredCount,
        connectedCount = players.count { it.connected },
        reveal = reveal,
        roundResults = roundResults,
        finalResults = finalResults
    )

    private fun collectTexts(view: View): List<String> {
        val result = ArrayList<String>()
        fun walk(v: View) {
            if (v is TextView) result += v.text.toString()
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(view)
        return result
    }

    private fun collectButtons(view: View): List<Button> {
        val result = ArrayList<Button>()
        fun walk(v: View) {
            if (v is Button) result += v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(view)
        return result
    }

    private fun rendererWithTheme(): TvRenderer {
        val context = RuntimeEnvironment.getApplication()
        context.setTheme(R.style.AppTheme)
        return TvRenderer(context, callbacks).apply { setThemes(themes) }
    }

    private fun button(renderer: TvRenderer, text: String): Button =
        collectButtons(renderer.rootView).firstOrNull { it.text.toString() == text }
            ?: throw AssertionError("Button '$text' not found; buttons=" + collectButtons(renderer.rootView).map { it.text })

    private fun collectFocusable(view: View): List<View> {
        val result = ArrayList<View>()
        fun walk(v: View) {
            if (v.isFocusable && v.isClickable) result += v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(view)
        return result
    }

    private fun boundsIn(root: View, target: View): RectF? {
        fun walk(v: View, ox: Float, oy: Float): RectF? {
            val x = ox + v.left
            val y = oy + v.top
            if (v === target) return RectF(x, y, x + v.width, y + v.height)
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val found = walk(v.getChildAt(i), x, y)
                    if (found != null) return found
                }
            }
            return null
        }
        return walk(root, 0f, 0f)
    }

    private fun layout(renderer: TvRenderer) {
        val root = renderer.rootView
        val metrics = RuntimeEnvironment.getApplication().resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        root.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, width, height)
        val group = root as ViewGroup
        assertTrue("screen should have content", group.childCount >= 1)
        assertTrue("root should have a measured size", root.width == width && root.height == height)
    }

    @Test
    fun `lobby renders players, QR placeholder, enabled start button and 12-player list`() {
        val renderer = rendererWithTheme()

        val emptyLobby = snapshot(Phase.LOBBY, players = emptyList())
        renderer.render(emptyLobby, null)
        layout(renderer)
        var texts = collectTexts(renderer.rootView)
        assertTrue(texts.any { it == "Taproom Quiz" })
        assertTrue(texts.any { it == "Начать игру" })
        assertTrue(texts.any { it.contains("Нет сети") })
        assertFalse("Start must be disabled with no players", button(renderer, "Начать игру").isEnabled)
        assertTrue("Updates button must stay available", button(renderer, "Обновления").isEnabled)

        val lobby = snapshot(Phase.LOBBY, players = players(12))
        renderer.render(lobby, "http://192.168.1.50:8787/")
        layout(renderer)
        texts = collectTexts(renderer.rootView)
        assertTrue(texts.any { it == "12 / 12" })
        assertTrue(texts.any { it.contains("Игрок 1") })
        assertTrue(texts.any { it.contains("Игрок 1") && it.contains("ведущий") })
        assertTrue(texts.any { it.contains("Игрок 12") })
        assertTrue(texts.any { it.contains("192.168.1.50:8787") })
        assertTrue(button(renderer, "Начать игру").isEnabled)

        // An available update changes the secondary button label without removing the start button.
        renderer.render(lobby, "http://192.168.1.50:8787/", updateLabel = "Обновить до 1.2.0")
        layout(renderer)
        assertTrue(button(renderer, "Обновить до 1.2.0").isEnabled)
        assertTrue(button(renderer, "Начать игру").isEnabled)
    }

    @Test
    fun `all game phases render and contain expected content`() {
        val renderer = rendererWithTheme()

        renderer.render(
            snapshot(
                Phase.ROUND_INTRO,
                durationMs = config.roundIntroDurationMs,
                remainingMs = 2000L
            ),
            null
        )
        renderer.updateCountdown()
        layout(renderer)
        var texts = collectTexts(renderer.rootView)
        assertTrue(texts.any { it == "РАУНД 1 ИЗ 3" })
        assertTrue(texts.any { it == "Кино" })
        assertTrue(texts.any { it.startsWith("Начинаем через") })

        renderer.render(
            snapshot(
                Phase.QUESTION,
                roundIndex = 1,
                questionIndex = 2,
                question = question,
                durationMs = config.questionDurationMs,
                remainingMs = 15_000L,
                answeredCount = 1
            ),
            null
        )
        renderer.updateCountdown()
        layout(renderer)
        texts = collectTexts(renderer.rootView)
        assertTrue(texts.any { it == "РАУНД 2/3 · МУЗЫКА" })
        assertTrue(texts.any { it == "Вопрос 3 из 5" })
        assertTrue(texts.any { it == "Ответили: 1 из 2" })
        assertTrue(texts.any { it == question.text })
        question.options.forEach { option -> assertTrue(texts.any { it == option }) }

        // Dynamic update within the same question must not require a rebuild.
        renderer.render(
            snapshot(
                Phase.QUESTION,
                roundIndex = 1,
                questionIndex = 2,
                question = question,
                durationMs = config.questionDurationMs,
                remainingMs = 13_000L,
                answeredCount = 2
            ),
            null
        )
        layout(renderer)
        assertTrue(collectTexts(renderer.rootView).any { it == "Ответили: 2 из 2" })

        val reveal = RevealDto(
            correctIndex = 1,
            distribution = listOf(1, 1, 0, 0),
            results = listOf(
                RevealResultDto("p1", "Игрок 1", 1, true, 1400, 2400, 3, 5000),
                RevealResultDto("p2", "Игрок 2", 0, false, 0, 1000, 2, 3000)
            )
        )
        renderer.render(
            snapshot(
                Phase.REVEAL,
                roundIndex = 1,
                questionIndex = 2,
                question = question,
                durationMs = config.revealDurationMs,
                remainingMs = 3000L,
                answeredCount = 2,
                reveal = reveal
            ),
            null
        )
        renderer.updateCountdown()
        layout(renderer)
        texts = collectTexts(renderer.rootView)
        assertTrue(texts.any { it == "Выбрали: 1" })
        assertTrue(texts.any { it == "Следующий вопрос начнётся автоматически" })

        renderer.render(
            snapshot(
                Phase.ROUND_RESULT,
                players = players(12),
                roundResults = standings(12, roundColumn = true)
            ),
            null
        )
        layout(renderer)
        texts = collectTexts(renderer.rootView)
        assertTrue(texts.any { it == "ИТОГИ РАУНДА 1 ИЗ 3" })
        assertTrue(texts.any { it == "Тема: Кино" })
        assertTrue(texts.any { it.contains("Игрок 12") })
        assertTrue(button(renderer, "Следующий раунд").isEnabled)

        val finalStandings = standings(12)
        renderer.render(
            snapshot(
                Phase.FINAL,
                players = players(12),
                roundIndex = 2,
                roundResults = null,
                finalResults = finalStandings
            ),
            null
        )
        layout(renderer)
        texts = collectTexts(renderer.rootView)
        assertTrue(texts.any { it == "ИТОГИ ИГРЫ" })
        assertTrue(texts.any { it == "ПОБЕДИТЕЛЬ" })
        assertTrue(texts.any { it == "Игрок 1" })
        assertTrue(texts.any { it.contains("12") && it.contains("очк") })
        assertTrue(texts.any { it == "2 место — Игрок 2 · 11\u00A0000" })
        assertTrue(texts.any { it == "ОБЩИЙ СЧЁТ" })
        assertTrue(texts.any { it.contains("Игрок 12") })
        assertTrue(button(renderer, "Сыграть ещё").isEnabled)

        // Last round uses the "show final results" label.
        renderer.render(
            snapshot(
                Phase.ROUND_RESULT,
                roundIndex = 2,
                roundResults = standings(3, roundColumn = true)
            ),
            null
        )
        layout(renderer)
        assertTrue(button(renderer, "Показать итоги").isEnabled)
    }

    @Test
    fun `status and error screens render with a retry button`() {
        val renderer = rendererWithTheme()
        renderer.showStatus("Не удалось запустить игру", "Порт занят", "Повторить") {}
        layout(renderer)
        val texts = collectTexts(renderer.rootView)
        assertTrue(texts.any { it == "Не удалось запустить игру" })
        assertTrue(texts.any { it == "Порт занят" })
        assertTrue(button(renderer, "Повторить").isEnabled)
    }

    @Test
    fun `mode select shows mix and every theme`() {
        val renderer = rendererWithTheme()
        renderer.showModeSelect()
        layout(renderer)
        val texts = collectTexts(renderer.rootView)
        assertTrue(texts.any { it == "Выберите режим" })
        assertTrue(texts.any { it == "Микс" })
        assertTrue(texts.any { it.contains("3 разные случайные темы") })
        themes.forEach { theme ->
            assertTrue("Theme tile missing: ${theme.title}", texts.any { it == theme.title })
            assertTrue(
                "Theme subtitle missing for ${theme.title}",
                texts.any { it.contains(theme.questionCount.toString()) && it.contains("3 раунда") }
            )
        }
        assertTrue(texts.any { it.contains("«Назад» — вернуться в лобби") })
    }

    @Test
    fun `timed screens show pause control and paused state shows resume`() {
        val renderer = rendererWithTheme()
        renderer.render(
            snapshot(
                Phase.QUESTION,
                roundIndex = 0,
                questionIndex = 1,
                question = question,
                durationMs = config.questionDurationMs,
                remainingMs = 25_000L,
                answeredCount = 1
            ),
            null
        )
        layout(renderer)
        assertTrue(button(renderer, "Пауза").isEnabled)
        assertTrue(collectTexts(renderer.rootView).any { it == "25 с" })

        // Pause: dedicated frozen screen with a focused resume button.
        renderer.render(
            snapshot(
                Phase.QUESTION,
                roundIndex = 0,
                questionIndex = 1,
                question = question,
                durationMs = config.questionDurationMs,
                remainingMs = 25_000L,
                paused = true,
                answeredCount = 1
            ),
            null
        )
        layout(renderer)
        var texts = collectTexts(renderer.rootView)
        assertTrue(texts.any { it == "ПАУЗА" })
        assertTrue(texts.any { it == "Игра приостановлена" })
        assertTrue(texts.any { it.contains("Раунд 1 из 3") && it.contains("вопрос 2 из 5") })
        assertTrue(texts.any { it.contains("Таймер остановлен") })
        assertTrue(button(renderer, "Продолжить").isEnabled)

        // Resume: the question screen with its pause control comes back.
        renderer.render(
            snapshot(
                Phase.QUESTION,
                roundIndex = 0,
                questionIndex = 1,
                question = question,
                durationMs = config.questionDurationMs,
                remainingMs = 25_000L,
                answeredCount = 1
            ),
            null
        )
        layout(renderer)
        assertTrue(button(renderer, "Пауза").isEnabled)
        assertTrue(collectTexts(renderer.rootView).any { it == "Ответили: 1 из 2" })

        // Paused intro also renders safely.
        renderer.render(
            snapshot(
                Phase.ROUND_INTRO,
                durationMs = config.roundIntroDurationMs,
                remainingMs = 1_500L,
                paused = true
            ),
            null
        )
        layout(renderer)
        texts = collectTexts(renderer.rootView)
        assertTrue(texts.any { it == "Игра приостановлена" })
        assertTrue(texts.any { it.contains("Раунд 1 из 3") && it.contains("Кино") })
        assertTrue(button(renderer, "Продолжить").isEnabled)
    }

    @Test
    @Config(qualifiers = "w853dp-h480dp-land-xhdpi")
    fun `narrow TV keeps lobby and mode selection controls inside the screen`() {
        val renderer = rendererWithTheme()
        val lobby = snapshot(Phase.LOBBY, players = players(12))
        renderer.render(lobby, "http://192.168.1.50:8787/", updateLabel = "Обновить до 1.12.34")
        layout(renderer)
        val root = renderer.rootView

        val start = button(renderer, "Начать игру")
        val updates = button(renderer, "Обновить до 1.12.34")
        val startBounds = boundsIn(root, start) ?: throw AssertionError("Start button has no bounds")
        val updatesBounds = boundsIn(root, updates) ?: throw AssertionError("Updates button has no bounds")
        assertTrue("Start is outside the screen: $startBounds (width=${root.width})", startBounds.left >= -0.5f && startBounds.right <= root.width + 0.5f)
        assertTrue("Updates is outside the screen: $updatesBounds (width=${root.width})", updatesBounds.left >= -0.5f && updatesBounds.right <= root.width + 0.5f)
        assertTrue("Buttons overlap: $startBounds / $updatesBounds", startBounds.right <= updatesBounds.left + 0.5f)
        assertTrue("Buttons have zero width", startBounds.width() > 1f && updatesBounds.width() > 1f)

        renderer.showModeSelect()
        layout(renderer)
        val cards = collectFocusable(renderer.rootView)
        assertTrue("Expected mix + 6 theme cards, got ${cards.size}", cards.size >= 7)
        cards.forEach { card ->
            val bounds = boundsIn(renderer.rootView, card) ?: throw AssertionError("Card has no bounds")
            assertTrue(
                "Mode card is horizontally outside the screen: $bounds (width=${renderer.rootView.width})",
                bounds.left >= -0.5f && bounds.right <= renderer.rootView.width + 0.5f
            )
        }
    }
}
