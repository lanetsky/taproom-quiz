package ru.quiztv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.quiztv.core.GameConfig
import ru.quiztv.core.GameStateSnapshot
import ru.quiztv.core.Phase
import ru.quiztv.core.PlayerDto
import ru.quiztv.core.PublicQuestion
import ru.quiztv.core.RoundInfoDto
import ru.quiztv.core.StandingDto

class SoundPolicyTest {
    private val config = GameConfig()
    private val rounds = listOf(
        RoundInfoDto("cinema", "Кино"),
        RoundInfoDto("music", "Музыка"),
        RoundInfoDto("general", "Общие знания")
    )
    private val players = listOf(
        PlayerDto(id = "p1", name = "Игрок 1", connected = true, score = 0, roundScore = 0, correctCount = 0)
    )
    private val question = PublicQuestion(
        text = "Кто снял фильм «Титаник» (1997)?",
        options = listOf("Стивен Спилберг", "Джеймс Кэмерон", "Ридли Скотт", "Роберт Земекис")
    )

    private fun snapshot(
        phase: Phase,
        roundIndex: Int = 0,
        questionIndex: Int = 0,
        paused: Boolean = false,
        version: Long = 1L,
        durationMs: Long? = if (phase == Phase.QUESTION) 30_000L else null,
        remainingMs: Long? = if (phase == Phase.QUESTION) 30_000L else null
    ): GameStateSnapshot = GameStateSnapshot(
        phase = phase,
        version = version,
        paused = paused,
        hostPlayerId = "p1",
        config = config,
        players = players,
        rounds = if (phase == Phase.LOBBY) emptyList() else rounds,
        roundIndex = roundIndex,
        questionIndex = questionIndex,
        roundTheme = if (phase == Phase.LOBBY) null else rounds[roundIndex].themeTitle,
        question = if (phase == Phase.QUESTION) question else null,
        durationMs = durationMs,
        remainingMs = remainingMs,
        answeredCount = 0,
        connectedCount = 1,
        reveal = null,
        roundResults = if (phase == Phase.ROUND_RESULT) {
            listOf(StandingDto(1, "p1", "Игрок 1", 1000, 1000, 1, true))
        } else null,
        finalResults = if (phase == Phase.FINAL) {
            listOf(StandingDto(1, "p1", "Игрок 1", 3000, 3000, 3, true))
        } else null,
        answerDetails = null
    )

    private fun feed(policy: SoundPolicy, fromMs: Long, toMs: Long, step: Long = 100L) {
        var remaining = fromMs
        while (remaining >= toMs) {
            policy.onCountdown(remaining)
            remaining -= step
        }
    }

    @Test
    fun `question start plays once per question and never on repeated snapshots or resume`() {
        val policy = SoundPolicy()

        assertTrue(policy.onState(snapshot(Phase.LOBBY)).isEmpty())
        assertEquals(
            listOf(QuizSound.QUESTION_START),
            policy.onState(snapshot(Phase.QUESTION, version = 1)).map { it.sound }
        )
        // Answer updates bump the version but are the same question.
        assertTrue(policy.onState(snapshot(Phase.QUESTION, version = 2)).isEmpty())
        // Pause and resume of the same question must not replay the chime.
        assertTrue(policy.onState(snapshot(Phase.QUESTION, version = 3, paused = true)).isEmpty())
        assertTrue(policy.onState(snapshot(Phase.QUESTION, version = 4)).isEmpty())

        assertEquals(
            listOf(QuizSound.QUESTION_START),
            policy.onState(snapshot(Phase.QUESTION, questionIndex = 1, version = 5)).map { it.sound }
        )
        assertTrue(policy.onState(snapshot(Phase.REVEAL, questionIndex = 1, version = 6)).isEmpty())

        // A new game after returning to the lobby plays the chime again.
        assertTrue(policy.onState(snapshot(Phase.LOBBY, version = 7)).isEmpty())
        assertEquals(
            listOf(QuizSound.QUESTION_START),
            policy.onState(snapshot(Phase.QUESTION, version = 8)).map { it.sound }
        )
    }

    @Test
    fun `round and final results play their fanfares once per screen`() {
        val policy = SoundPolicy()
        policy.onState(snapshot(Phase.QUESTION))
        policy.onState(snapshot(Phase.REVEAL))

        assertEquals(
            listOf(QuizSound.ROUND_RESULT),
            policy.onState(snapshot(Phase.ROUND_RESULT, version = 1)).map { it.sound }
        )
        assertTrue(policy.onState(snapshot(Phase.ROUND_RESULT, version = 2)).isEmpty())
        assertTrue(policy.onState(snapshot(Phase.ROUND_RESULT, version = 3, paused = true)).isEmpty())

        assertEquals(
            listOf(QuizSound.FINAL),
            policy.onState(snapshot(Phase.FINAL, version = 4)).map { it.sound }
        )
        assertTrue(policy.onState(snapshot(Phase.FINAL, version = 5)).isEmpty())

        assertTrue(policy.onState(snapshot(Phase.LOBBY, version = 6)).isEmpty())
        assertEquals(
            listOf(QuizSound.QUESTION_START),
            policy.onState(snapshot(Phase.QUESTION, version = 7)).map { it.sound }
        )
    }

    @Test
    fun `countdown ticks start at ten seconds accelerate and rise in pitch`() {
        val policy = SoundPolicy()
        policy.onState(snapshot(Phase.QUESTION))

        // Nothing before the last ten seconds.
        val early = ArrayList<SoundCue>()
        var remaining = 30_000L
        while (remaining > 10_000L) {
            early += policy.onCountdown(remaining)
            remaining -= 100L
        }
        assertTrue("No ticks before 10 s, got $early", early.isEmpty())

        val cues = ArrayList<SoundCue>()
        while (remaining >= 0L) {
            cues += policy.onCountdown(remaining)
            remaining -= 100L
        }

        val ticks = cues.filter { it.sound == QuizSound.TICK }
        assertEquals(SoundPolicy.TICK_THRESHOLDS_MS.size, ticks.size)
        // 10..6 s — one per second; 5..0.5 s — two per second.
        val tickTimes = cues.filter { it.sound == QuizSound.TICK }
        assertEquals(15, tickTimes.size)
        assertEquals(1.0f, ticks.first().rate, 0.0001f)
        assertEquals(1.98f, ticks.last().rate, 0.0001f)
        for (i in 1 until ticks.size) {
            assertTrue(
                "Tick rate must rise: ${ticks[i - 1].rate} -> ${ticks[i].rate}",
                ticks[i].rate > ticks[i - 1].rate
            )
        }
        assertEquals(
            listOf(QuizSound.TIME_UP),
            cues.filter { it.sound == QuizSound.TIME_UP }.map { it.sound }
        )
        // The final signal comes after the last tick and only once.
        assertEquals(QuizSound.TIME_UP, cues.last().sound)
        assertTrue(policy.onCountdown(0L).isEmpty())
        assertTrue(policy.onCountdown(-100L).isEmpty())
    }

    @Test
    fun `paused question produces no ticks and resuming does not burst missed ones`() {
        val policy = SoundPolicy()
        policy.onState(snapshot(Phase.QUESTION))
        feed(policy, 30_000L, 7_300L)
        val whilePaused = policy.onState(snapshot(Phase.QUESTION, paused = true))
        assertTrue(whilePaused.isEmpty())
        val resumed = policy.onState(snapshot(Phase.QUESTION))
        assertTrue(resumed.isEmpty())

        // On resume at 7.3 s only the 7 s tick fires, not the missed 8 s one.
        val cues = ArrayList<SoundCue>()
        var remaining = 7_300L
        while (remaining >= 6_900L) {
            cues += policy.onCountdown(remaining)
            remaining -= 100L
        }
        assertEquals(1, cues.size)
        assertEquals(QuizSound.TICK, cues[0].sound)
    }

    @Test
    fun `time up plays when the timer runs out but not when everyone answers early`() {
        // Early reveal: 12 seconds left, no time-up signal.
        val early = SoundPolicy()
        early.onState(snapshot(Phase.QUESTION))
        feed(early, 30_000L, 12_000L)
        assertTrue(early.onState(snapshot(Phase.REVEAL)).isEmpty())

        // Reveal arrives right at zero before the ticker samples remaining <= 0.
        val almost = SoundPolicy()
        almost.onState(snapshot(Phase.QUESTION))
        feed(almost, 30_000L, 300L)
        val cues = almost.onState(snapshot(Phase.REVEAL, version = 2))
        assertEquals(listOf(QuizSound.TIME_UP), cues.map { it.sound })
        assertTrue(almost.onState(snapshot(Phase.REVEAL, version = 3)).isEmpty())
        // Reveal stops ticking even if the timer keeps reporting zero.
        assertTrue(almost.onCountdown(0L).isEmpty())
    }

    @Test
    fun `background music plays only during an active question`() {
        val policy = SoundPolicy()
        assertEquals(BackgroundMusicAction.STOP, policy.backgroundAction(null))
        assertEquals(BackgroundMusicAction.STOP, policy.backgroundAction(snapshot(Phase.LOBBY)))
        assertEquals(BackgroundMusicAction.STOP, policy.backgroundAction(snapshot(Phase.ROUND_INTRO)))
        assertEquals(BackgroundMusicAction.START, policy.backgroundAction(snapshot(Phase.QUESTION)))
        assertEquals(
            BackgroundMusicAction.PAUSE,
            policy.backgroundAction(snapshot(Phase.QUESTION, paused = true))
        )
        assertEquals(BackgroundMusicAction.START, policy.backgroundAction(snapshot(Phase.QUESTION, version = 2)))
        assertEquals(BackgroundMusicAction.STOP, policy.backgroundAction(snapshot(Phase.REVEAL)))
        assertEquals(BackgroundMusicAction.STOP, policy.backgroundAction(snapshot(Phase.ROUND_RESULT)))
        assertEquals(BackgroundMusicAction.STOP, policy.backgroundAction(snapshot(Phase.FINAL)))
    }

    @Test
    fun `new question resets tick cursor rate and time up state`() {
        val policy = SoundPolicy()
        policy.onState(snapshot(Phase.QUESTION, questionIndex = 0))
        feed(policy, 30_000L, 0L)
        assertTrue(policy.onState(snapshot(Phase.REVEAL, questionIndex = 0)).isEmpty())

        val start = policy.onState(snapshot(Phase.QUESTION, questionIndex = 1, version = 2))
        assertEquals(listOf(QuizSound.QUESTION_START), start.map { it.sound })
        val firstTick = policy.onCountdown(10_000L)
        assertEquals(1, firstTick.size)
        assertEquals(QuizSound.TICK, firstTick[0].sound)
        assertEquals(1.0f, firstTick[0].rate, 0.0001f)
        assertFalse(policy.onCountdown(9_999L).any { it.sound == QuizSound.TICK })
    }
}
