package ru.quiztv.core

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameEngineTest {
    private fun newEngine(
        config: GameConfig = gameConfig(),
        maxPlayers: Int = 12,
        hostGraceMs: Long = GameEngine.DEFAULT_GRACE_MS,
        lobbyGraceMs: Long = GameEngine.DEFAULT_GRACE_MS,
        planProvider: (GameMode) -> GamePlan = { fixedPlan(config.rounds, config.questionsPerRound) }
    ): GameEngine {
        var idCounter = 0
        var tokenCounter = 0
        return GameEngine(
            config = config,
            maxPlayers = maxPlayers,
            planProvider = planProvider,
            idGenerator = { "p${++idCounter}" },
            tokenGenerator = { "t${++tokenCounter}" },
            hostGraceMs = hostGraceMs,
            lobbyGraceMs = lobbyGraceMs
        )
    }

    private fun GameEngine.joinOk(name: String): JoinResult {
        val result = join(name, null, 0L)
        assertTrue("join should succeed for $name", result.ok)
        return result
    }

    @Test
    fun `lobby enforces names, capacity and removes disconnected players`() {
        val engine = newEngine(maxPlayers = 2)

        val empty = engine.join("   ", null, 0)
        assertFalse(empty.ok)
        assertEquals("INVALID_NAME", empty.errorCode)

        val longName = engine.join("а".repeat(GameEngine.MAX_NAME_LENGTH + 1), null, 0)
        assertFalse(longName.ok)
        assertEquals("INVALID_NAME", longName.errorCode)

        val first = engine.joinOk("Аня")
        val second = engine.join("  аня  ", null, 0)
        assertTrue(second.ok)
        assertEquals("аня (2)", engine.snapshot(0).players.first { it.id == second.playerId }.name)

        val third = engine.join("Третий", null, 0)
        assertFalse(third.ok)
        assertEquals("LOBBY_FULL", third.errorCode)

        assertTrue(engine.disconnect(first.playerId!!, 0))
        assertFalse("Second disconnect must be ignored", engine.disconnect(first.playerId!!, 0))
        // The player stays in the lobby during the grace period so a short
        // connection drop does not lose their slot or the host role.
        val afterLeave = engine.snapshot(0)
        assertEquals(2, afterLeave.players.size)
        assertFalse(afterLeave.players.first { it.id == first.playerId }.connected)
        assertEquals(first.playerId, afterLeave.hostPlayerId)
        assertFalse(engine.onTick(7_999))
        assertEquals(2, engine.snapshot(7_999).players.size)

        // After the grace period the player is removed and the host moves to the next one.
        assertTrue(engine.onTick(8_000))
        val cleaned = engine.snapshot(8_000)
        assertEquals(1, cleaned.players.size)
        assertEquals(second.playerId, cleaned.players[0].id)
        assertEquals(second.playerId, cleaned.hostPlayerId)
        assertTrue(engine.youFor(second.playerId!!)!!.isHost)

        // A freed slot can be reused, and the existing host keeps the role.
        val thirdTry = engine.join("Новый", null, 8_000)
        assertTrue(thirdTry.ok)
        assertEquals(second.playerId, engine.snapshot(8_000).hostPlayerId)
    }

    @Test
    fun `cannot start without players and reports plan errors`() {
        val emptyEngine = newEngine()
        val noPlayers = emptyEngine.startGame(0)
        assertFalse(noPlayers.ok)
        assertEquals(Phase.LOBBY, emptyEngine.snapshot(0).phase)

        // Disconnected slots (kept for the grace period) do not count as players.
        val ghostEngine = newEngine()
        ghostEngine.joinOk("Аня")
        assertTrue(ghostEngine.disconnect(ghostEngine.snapshot(0).players[0].id, 0))
        val ghostStart = ghostEngine.startGame(1_000)
        assertFalse("A lobby with only disconnected players must not start", ghostStart.ok)
        assertEquals("В лобби пока нет игроков.", ghostStart.message)
        assertEquals(Phase.LOBBY, ghostEngine.snapshot(1_000).phase)

        val failingEngine = newEngine(planProvider = { _: GameMode -> throw IllegalStateException("Нет подходящих тем") })
        failingEngine.joinOk("Аня")
        val failed = failingEngine.startGame(0)
        assertFalse(failed.ok)
        assertEquals("Нет подходящих тем", failed.message)
        assertEquals(Phase.LOBBY, failingEngine.snapshot(0).phase)
    }

    @Test
    fun `full two-round game scores points, shows results and returns to lobby`() {
        val engine = newEngine()
        val join1 = engine.joinOk("Аня")
        val join2 = engine.joinOk("Боря")
        val p1 = join1.playerId!!
        val p2 = join2.playerId!!
        val token1 = join1.token!!
        val config = engine.config

        // Intro of round 1: 3000 ms.
        assertTrue(engine.startGame(0).ok)
        var s = engine.snapshot(0)
        assertEquals(Phase.ROUND_INTRO, s.phase)
        assertEquals(0, s.roundIndex)
        assertEquals(config.roundIntroDurationMs, s.remainingMs)
        assertFalse("Answers are ignored during the intro", engine.answer(p1, 0, 0, 0, 100))

        assertFalse(engine.onTick(2999))
        assertTrue(engine.onTick(3000))

        // Round 1, question 1 starts at 3000; correct option is 0.
        s = engine.snapshot(3000)
        assertEquals(Phase.QUESTION, s.phase)
        assertEquals("Вопрос 0-0", s.question!!.text)
        assertEquals(4, s.question!!.options.size)
        assertEquals(config.questionDurationMs, s.remainingMs)
        assertNull(s.reveal)
        assertNull("Active question must not expose answer details", s.answerDetails)
        assertTrue(s.roundResults == null)
        assertEquals(2, s.rounds.size)

        // p1 answers wrong at 5000; duplicate and stale-index answers are ignored.
        assertTrue(engine.answer(p1, 0, 0, 3, 5000))
        assertFalse(engine.answer(p1, 0, 0, 3, 5100))
        assertFalse(engine.answer(p2, 1, 0, 0, 5100))
        assertFalse(engine.answer("unknown", 0, 0, 0, 5100))
        s = engine.snapshot(5100)
        assertEquals(Phase.QUESTION, s.phase)
        assertEquals(1, s.answeredCount)
        assertEquals(2, s.connectedCount)

        // p2 answers correctly at 8000. Everyone connected has answered -> early reveal.
        assertTrue(engine.answer(p2, 0, 0, 0, 8000))
        s = engine.snapshot(8000)
        assertEquals(Phase.REVEAL, s.phase)
        val reveal1 = s.reveal!!
        assertEquals(0, reveal1.correctIndex)
        assertEquals(listOf(1, 0, 0, 1), reveal1.distribution)
        val r1p1 = reveal1.results.first { it.playerId == p1 }
        val r1p2 = reveal1.results.first { it.playerId == p2 }
        assertFalse(r1p1.correct)
        assertEquals(3, r1p1.chosenIndex)
        assertEquals(0, r1p1.points)
        assertTrue(r1p2.correct)
        // 15000 ms left of 20000 -> 1000 + 400
        assertEquals(1400, r1p2.points)
        assertEquals(1400, r1p2.score)

        // Reveal lasts 5000 ms; next question starts automatically at 13000.
        assertFalse(engine.onTick(12999))
        assertTrue(engine.onTick(13000))
        s = engine.snapshot(13000)
        assertEquals(Phase.QUESTION, s.phase)
        assertEquals(1, s.questionIndex)
        assertEquals(0, s.answeredCount)
        assertEquals("Вопрос 0-1", s.question!!.text)

        // p2 answers correctly immediately (+1500); p1 times out at 33000.
        assertTrue(engine.answer(p2, 0, 1, 1, 13000))
        s = engine.snapshot(13000)
        assertEquals(Phase.QUESTION, s.phase)
        assertEquals(1, s.answeredCount)
        assertFalse(engine.onTick(32999))
        assertTrue(engine.onTick(33000))
        s = engine.snapshot(33000)
        assertEquals(Phase.REVEAL, s.phase)
        val reveal2 = s.reveal!!
        assertEquals(1, reveal2.correctIndex)
        assertEquals(listOf(0, 1, 0, 0), reveal2.distribution)
        assertEquals(1500, reveal2.results.first { it.playerId == p2 }.points)
        val timeoutResult = reveal2.results.first { it.playerId == p1 }
        assertEquals(-1, timeoutResult.chosenIndex)
        assertFalse(timeoutResult.correct)
        assertEquals(0, timeoutResult.points)
        assertEquals(config.questionDurationMs, timeoutResult.elapsedMs)

        // Round 1 results at 38000.
        assertTrue(engine.onTick(38000))
        s = engine.snapshot(38000)
        assertEquals(Phase.ROUND_RESULT, s.phase)
        val round1 = s.roundResults!!
        assertEquals(2, round1.size)
        assertEquals(p2, round1[0].playerId)
        assertEquals(1, round1[0].place)
        assertEquals(2900, round1[0].score)
        assertEquals(2900, round1[0].roundScore)
        assertEquals(2, round1[0].correctCount)
        assertEquals(p1, round1[1].playerId)
        assertEquals(0, round1[1].score)
        assertEquals("Раунд 0", s.roundTheme)
        assertNull(s.reveal)
        // Per-question marks for this round: p2 answered both correctly,
        // p1 answered the first one wrong and missed the second one.
        assertEquals(listOf(true, true), round1[0].answers!!.map { it.correct })
        assertEquals(listOf(true, true), round1[0].answers!!.map { it.answered })
        assertEquals(listOf(false, false), round1[1].answers!!.map { it.correct })
        assertEquals(listOf(true, false), round1[1].answers!!.map { it.answered })
        assertEquals(listOf(3, -1), round1[1].answers!!.map { it.chosenIndex })
        // Answer details carry the question and the correct option for the breakdown.
        val roundDetails = s.answerDetails!!
        assertEquals(2, roundDetails.size)
        assertEquals("Вопрос 0-0", roundDetails[0].text)
        assertEquals(0, roundDetails[0].correctIndex)
        assertEquals("Вопрос 0-1", roundDetails[1].text)
        assertEquals(1, roundDetails[1].correctIndex)
        assertEquals(listOf(0, 1), roundDetails.map { it.questionIndex })

        // TV presses OK: round 2 intro starts, round scores reset, total scores stay.
        assertTrue(engine.hostContinue(39000))
        s = engine.snapshot(39000)
        assertEquals(Phase.ROUND_INTRO, s.phase)
        assertEquals(1, s.roundIndex)
        assertTrue(s.players.all { it.roundScore == 0 })
        assertEquals(2900, s.players.first { it.id == p2 }.score)
        assertFalse("OK is ignored during the intro", engine.hostContinue(39500))

        assertTrue(engine.onTick(42000))
        s = engine.snapshot(42000)
        assertEquals(Phase.QUESTION, s.phase)
        assertEquals(1, s.roundIndex)
        assertEquals(0, s.questionIndex)

        // Q1 of round 2: p1 correct at 43000 (+1500), p2 correct at 45000 (+1500).
        assertTrue(engine.answer(p1, 1, 0, 0, 43000))
        assertTrue(engine.answer(p2, 1, 0, 0, 45000))
        s = engine.snapshot(45000)
        assertEquals(Phase.REVEAL, s.phase)
        val round2q1 = s.reveal!!
        assertEquals(1500, round2q1.results.first { it.playerId == p1 }.points)
        assertEquals(1500, round2q1.results.first { it.playerId == p2 }.points)
        assertEquals(3000, round2q1.results.first { it.playerId == p2 }.elapsedMs)

        // Q2 of round 2 starts at 50000: p1 correct (+1500), p2 wrong (+0).
        assertTrue(engine.onTick(50000))
        s = engine.snapshot(50000)
        assertEquals(Phase.QUESTION, s.phase)
        assertEquals(1, s.questionIndex)
        assertTrue(engine.answer(p1, 1, 1, 1, 50000))
        assertTrue(engine.answer(p2, 1, 1, 0, 50000))
        s = engine.snapshot(50000)
        assertEquals(Phase.REVEAL, s.phase)

        assertTrue(engine.onTick(55000))
        s = engine.snapshot(55000)
        assertEquals(Phase.ROUND_RESULT, s.phase)
        val round2 = s.roundResults!!
        assertEquals(p2, round2[0].playerId)
        assertEquals(4400, round2[0].score)
        assertEquals(1500, round2[0].roundScore)
        assertEquals(3, round2[0].correctCount)
        assertEquals(p1, round2[1].playerId)
        assertEquals(3000, round2[1].score)
        assertEquals(3000, round2[1].roundScore)
        assertEquals(2, round2[1].correctCount)

        // Final standings.
        assertTrue(engine.hostContinue(55001))
        s = engine.snapshot(55001)
        assertEquals(Phase.FINAL, s.phase)
        val final = s.finalResults!!
        assertEquals(listOf(p2, p1), final.map { it.playerId })
        assertEquals(listOf(4400, 3000), final.map { it.score })
        assertEquals(listOf(1, 2), final.map { it.place })
        assertNull(s.roundResults)
        // Final marks cover the whole game: 3 questions per player + chosen options.
        assertEquals(listOf(true, true, true, false), final[0].answers!!.map { it.correct })
        assertEquals(listOf(0, 1, 0, 0), final[0].answers!!.map { it.chosenIndex })
        assertEquals(listOf(1400, 1500, 1500, 0), final[0].answers!!.map { it.points })
        assertEquals(listOf(false, false, true, true), final[1].answers!!.map { it.correct })
        assertEquals(listOf(true, false, true, true), final[1].answers!!.map { it.answered })
        assertEquals(listOf(3, -1, 0, 1), final[1].answers!!.map { it.chosenIndex })
        assertEquals(listOf(0, 0, 1500, 1500), final[1].answers!!.map { it.points })
        val finalDetails = s.answerDetails!!
        assertEquals(4, finalDetails.size)
        assertEquals(listOf(0, 0, 1, 1), finalDetails.map { it.roundIndex })
        assertEquals(listOf("Вопрос 0-0", "Вопрос 0-1", "Вопрос 1-0", "Вопрос 1-1"), finalDetails.map { it.text })
        assertEquals(listOf(0, 1, 0, 1), finalDetails.map { it.correctIndex })

        // "Play again" returns to the lobby, keeps connected players and resets scores.
        assertTrue(engine.hostContinue(56000))
        s = engine.snapshot(56000)
        assertEquals(Phase.LOBBY, s.phase)
        assertEquals(2, s.players.size)
        assertTrue(s.players.all { it.score == 0 && it.roundScore == 0 && it.correctCount == 0 && it.connected })
        assertTrue(s.rounds.isEmpty())
        assertNull(s.finalResults)
        assertNull(s.answerDetails)

        // Existing players keep their tokens; a new player may join the reopened lobby.
        val rejoin = engine.join("Новое имя", token1, 56000)
        assertTrue(rejoin.ok)
        assertEquals(p1, rejoin.playerId)
        assertEquals("Аня", engine.youFor(p1)!!.name)
        assertTrue(engine.join("Вова", null, 56000).ok)
    }

    @Test
    fun `disconnect during a question does not block reveal and token reconnect restores the player`() {
        val config = gameConfig(
            rounds = 1,
            questionsPerRound = 1,
            roundIntroDurationMs = 1_000,
            revealDurationMs = 5_000
        )
        val engine = newEngine(config = config)
        val p1 = engine.joinOk("Аня")
        val p2 = engine.joinOk("Боря")

        assertTrue(engine.startGame(0).ok)
        assertTrue(engine.onTick(1000))
        assertEquals(Phase.QUESTION, engine.snapshot(1000).phase)

        // New players cannot enter an active game, even with a valid-looking name.
        val late = engine.join("Гость", null, 1500)
        assertFalse(late.ok)
        assertEquals("GAME_IN_PROGRESS", late.errorCode)

        // p1 drops without answering.
        assertTrue(engine.disconnect(p1.playerId!!, 2000))
        var s = engine.snapshot(2500)
        assertEquals(Phase.QUESTION, s.phase)
        assertEquals(1, s.connectedCount)
        assertEquals(0, s.answeredCount)

        // p2 is now the only connected player, so their answer reveals immediately.
        assertTrue(engine.answer(p2.playerId!!, 0, 0, 0, 3000))
        s = engine.snapshot(3000)
        assertEquals(Phase.REVEAL, s.phase)
        val p1Result = s.reveal!!.results.first { it.playerId == p1.playerId }
        assertEquals(-1, p1Result.chosenIndex)
        assertEquals(0, p1Result.points)
        val p2Result = s.reveal!!.results.first { it.playerId == p2.playerId }
        assertEquals(1500, p2Result.points)

        // p1 reconnects with the original token even while the game is in progress.
        val reconnected = engine.join("Другое имя", p1.token, 4000)
        assertTrue(reconnected.ok)
        assertEquals(p1.playerId, reconnected.playerId)
        assertEquals(p1.token, reconnected.token)
        assertEquals("Аня", engine.youFor(p1.playerId!!)!!.name)
        s = engine.snapshot(4000)
        assertEquals(2, s.connectedCount)
        assertEquals(2, s.players.size)
        assertTrue(s.players.first { it.id == p1.playerId }.connected)

        // Round results keep the disconnected player's place and points.
        assertTrue(engine.onTick(8000))
        s = engine.snapshot(8000)
        assertEquals(Phase.ROUND_RESULT, s.phase)
        assertEquals(p2.playerId, s.roundResults!![0].playerId)
        assertEquals(p1.playerId, s.roundResults!![1].playerId)
    }

    @Test
    fun `abort from a question returns everyone to the lobby and allows a new game`() {
        val engine = newEngine()
        val p1 = engine.joinOk("Аня").playerId!!
        assertTrue(engine.startGame(0).ok)
        assertTrue(engine.onTick(3000))
        assertEquals(Phase.QUESTION, engine.snapshot(3000).phase)

        assertTrue(engine.answer(p1, 0, 0, 0, 4000))
        assertTrue(engine.abortToLobby(4500))
        var s = engine.snapshot(4500)
        assertEquals(Phase.LOBBY, s.phase)
        assertEquals(1, s.players.size)
        assertEquals(0, s.players[0].score)
        assertFalse("Abort is a no-op in the lobby", engine.abortToLobby(4600))

        assertTrue(engine.startGame(5000).ok)
        assertEquals(Phase.ROUND_INTRO, engine.snapshot(5000).phase)
    }

    @Test
    fun `snapshot never leaks the correct answer during an active question`() {
        val gson = Gson()
        val engine = newEngine()
        val p1 = engine.joinOk("Аня").playerId!!
        assertTrue(engine.startGame(0).ok)
        assertTrue(engine.onTick(3000))

        val questionJson = gson.toJson(engine.snapshot(4000))
        val questionNode = com.google.gson.JsonParser.parseString(questionJson).asJsonObject
        assertFalse("Active question must not expose correctIndex", questionJson.contains("correctIndex"))
        assertTrue(
            "Active question must not expose a reveal payload",
            !questionNode.has("reveal") || questionNode.get("reveal").isJsonNull
        )
        assertTrue(
            "Active question must not expose a distribution",
            !questionNode.has("distribution") || questionNode.get("distribution").isJsonNull
        )
        assertTrue(questionJson.contains("Вопрос 0-0"))

        assertTrue(engine.answer(p1, 0, 0, 0, 5000))
        val revealNode = com.google.gson.JsonParser.parseString(gson.toJson(engine.snapshot(5000))).asJsonObject
        assertTrue(revealNode.has("reveal") && revealNode.get("reveal").isJsonObject)
        val reveal = revealNode.getAsJsonObject("reveal")
        assertTrue(reveal.has("correctIndex"))
        assertTrue(reveal.has("distribution"))
        // 18000 ms left of 20000 -> 1000 + 500
        assertEquals(1500, engine.snapshot(5000).reveal!!.results.first().points)
        assertNotNull(engine.youFor(p1))
    }

    @Test
    fun `default config uses 30 seconds and selected mode is passed to the plan provider`() {
        assertEquals(30_000L, GameConfig().questionDurationMs)

        var requestedMode: GameMode? = null
        val engine = GameEngine(
            config = GameConfig(rounds = 1, questionsPerRound = 2),
            maxPlayers = 12,
            planProvider = { mode ->
                requestedMode = mode
                GamePlan(
                    listOf(
                        RoundPlan(
                            themeId = "cinema",
                            themeTitle = "Кино",
                            questions = listOf(
                                PlannedQuestion("q1", "Q1", listOf("A", "B", "C", "D"), 0),
                                PlannedQuestion("q2", "Q2", listOf("A", "B", "C", "D"), 1)
                            )
                        )
                    )
                )
            }
        )
        engine.join("Аня", null, 0)
        val result = engine.startGame(0, GameMode.SingleTheme("cinema"))
        assertTrue(result.ok)
        assertEquals(GameMode.SingleTheme("cinema"), requestedMode)
        var snap = engine.snapshot(0)
        assertEquals(Phase.ROUND_INTRO, snap.phase)
        assertEquals("Кино", snap.roundTheme)
        assertEquals(30_000L, snap.config.questionDurationMs)
        assertEquals(3_000L, snap.durationMs)
        assertTrue(engine.onTick(3_000))
        snap = engine.snapshot(3_000)
        assertEquals(Phase.QUESTION, snap.phase)
        assertEquals(30_000L, snap.durationMs)
        assertEquals(30_000L, snap.remainingMs)
        assertEquals(27_000L, engine.snapshot(6_000).remainingMs)

        // In the lobby and in non-timed phases pause is not available.
        val lobbyEngine = newEngine()
        assertFalse(lobbyEngine.togglePause(0))
    }

    @Test
    fun `pause freezes timers and answer input and keeps bonuses unchanged`() {
        val engine = newEngine(config = gameConfig(rounds = 1, questionsPerRound = 1))
        val p1 = engine.joinOk("Аня").playerId!!
        val p2 = engine.joinOk("Боря").playerId!!
        assertTrue(engine.startGame(0).ok)
        assertTrue(engine.onTick(3000))

        // p1 answers correctly before the pause: 19000 ms left -> 1000 + 500.
        assertTrue(engine.answer(p1, 0, 0, 0, 4000))

        // Pause at 5000: deadline (23000) and phase start (3000) must stay frozen.
        assertTrue(engine.togglePause(5000))
        var s = engine.snapshot(15000)
        assertEquals(Phase.QUESTION, s.phase)
        assertTrue(s.paused)
        assertEquals(18000L, s.remainingMs)
        assertEquals(1, s.answeredCount)
        assertFalse("No ticking while paused", engine.onTick(100000))
        assertFalse("Answers are rejected while paused", engine.answer(p2, 0, 0, 0, 100000))
        s = engine.snapshot(100000)
        assertTrue(s.paused)
        assertEquals(18000L, s.remainingMs)

        // Resume at 15000 after 10 seconds of pause: remaining time is still 18000 ms.
        assertTrue(engine.togglePause(15000))
        s = engine.snapshot(15000)
        assertFalse(s.paused)
        assertEquals(Phase.QUESTION, s.phase)
        assertEquals(18000L, s.remainingMs)

        // p2 answers at 17000: elapsed excludes the pause (4000 ms); 16000 ms left -> 1000 + 400.
        assertTrue(engine.answer(p2, 0, 0, 0, 17000))
        s = engine.snapshot(17000)
        assertEquals(Phase.REVEAL, s.phase)
        val reveal = s.reveal!!
        val r1 = reveal.results.first { it.playerId == p1 }
        val r2 = reveal.results.first { it.playerId == p2 }
        assertEquals(1500, r1.points)
        assertEquals(1000L, r1.elapsedMs)
        assertEquals(1400, r2.points)
        assertEquals(4000L, r2.elapsedMs)

        // Pause during the reveal: 4000 ms remain, frozen until resume at 50000.
        assertTrue(engine.togglePause(18000))
        s = engine.snapshot(40000)
        assertTrue(s.paused)
        assertEquals(Phase.REVEAL, s.phase)
        assertEquals(4000L, s.remainingMs)
        assertFalse(engine.onTick(50000))
        assertTrue(engine.togglePause(50000))
        s = engine.snapshot(50000)
        assertFalse(s.paused)
        assertEquals(4000L, s.remainingMs)
        assertFalse(engine.onTick(53999))
        assertTrue(engine.onTick(54000))
        s = engine.snapshot(54000)
        assertEquals(Phase.ROUND_RESULT, s.phase)
        assertEquals(1500, s.roundResults!![0].score)
        assertEquals(1400, s.roundResults!![1].score)
    }

    @Test
    fun `resume finishes a question when only already-answered players remain connected`() {
        val config = gameConfig(
            rounds = 1,
            questionsPerRound = 1,
            roundIntroDurationMs = 1_000,
            questionDurationMs = 20_000,
            revealDurationMs = 5_000
        )
        val engine = newEngine(config = config)
        val p1 = engine.joinOk("Аня").playerId!!
        val p2 = engine.joinOk("Боря").playerId!!
        assertTrue(engine.startGame(0).ok)
        assertTrue(engine.onTick(1000))
        assertTrue(engine.answer(p1, 0, 0, 0, 2000))

        assertTrue(engine.togglePause(3000))
        // p2 disconnects while paused; the question must stay paused and open.
        assertTrue(engine.disconnect(p2, 4000))
        var s = engine.snapshot(5000)
        assertTrue(s.paused)
        assertEquals(Phase.QUESTION, s.phase)
        assertEquals(1, s.connectedCount)
        assertFalse(engine.onTick(100000))
        assertTrue(engine.togglePause(100000))
        s = engine.snapshot(100000)
        assertEquals(Phase.REVEAL, s.phase)
        assertFalse(s.paused)
        assertEquals(2, s.reveal!!.results.size)
        assertEquals(1500, s.reveal!!.results.first { it.playerId == p1 }.points)
        assertEquals(0, s.reveal!!.results.first { it.playerId == p2 }.points)
    }

    @Test
    fun `pause can freeze the round intro and abort works while paused`() {
        val engine = newEngine()
        engine.joinOk("Аня")
        assertTrue(engine.startGame(0).ok)
        assertTrue(engine.togglePause(1000))
        var s = engine.snapshot(5000)
        assertTrue(s.paused)
        assertEquals(Phase.ROUND_INTRO, s.phase)
        assertEquals(2000L, s.remainingMs)
        assertFalse(engine.onTick(10000))
        assertTrue(engine.togglePause(10000))
        s = engine.snapshot(10000)
        assertFalse(s.paused)
        assertEquals(2000L, s.remainingMs)
        assertFalse(engine.onTick(11999))
        assertTrue(engine.onTick(12000))
        assertEquals(Phase.QUESTION, engine.snapshot(12000).phase)
        assertTrue(engine.togglePause(13000))
        assertTrue(engine.abortToLobby(14000))
        s = engine.snapshot(14000)
        assertEquals(Phase.LOBBY, s.phase)
        assertFalse(s.paused)
    }

    @Test
    fun `first joined player is host and short lobby disconnect keeps the role`() {
        val engine = newEngine(hostGraceMs = 5_000, lobbyGraceMs = 5_000)
        val j1 = engine.joinOk("Аня")
        val j2 = engine.joinOk("Боря")
        val j3 = engine.joinOk("Вова")

        var s = engine.snapshot(0)
        assertEquals(j1.playerId, s.hostPlayerId)
        assertTrue(engine.youFor(j1.playerId!!)!!.isHost)
        assertFalse(engine.youFor(j2.playerId!!)!!.isHost)
        assertTrue(engine.isHost(j1.playerId!!))
        assertFalse(engine.isHost(j2.playerId!!))

        // Host drops at 1000; during the 5 s grace they keep both the slot and the role.
        assertTrue(engine.disconnect(j1.playerId!!, 1000))
        assertFalse(engine.onTick(5999))
        s = engine.snapshot(5999)
        assertEquals(3, s.players.size)
        assertEquals(j1.playerId, s.hostPlayerId)
        assertFalse(engine.isHost(j1.playerId!!))

        // Reconnecting with the token before the grace expires restores the same host.
        val back = engine.join("Аня", j1.token, 5999)
        assertTrue(back.ok)
        assertEquals(j1.playerId, back.playerId)
        s = engine.snapshot(5999)
        assertTrue(s.players.first { it.id == j1.playerId }.connected)
        assertEquals(j1.playerId, s.hostPlayerId)
        assertTrue(engine.isHost(j1.playerId!!))

        // A longer disconnect removes the host and promotes the next connected player (Borya).
        assertTrue(engine.disconnect(j1.playerId!!, 7000))
        assertFalse(engine.onTick(11999))
        assertTrue(engine.onTick(12000))
        s = engine.snapshot(12000)
        assertEquals(2, s.players.size)
        assertEquals(j2.playerId, s.hostPlayerId)
        assertTrue(engine.youFor(j2.playerId!!)!!.isHost)
        assertFalse(engine.youFor(j3.playerId!!)!!.isHost)
    }

    @Test
    fun `host role survives a short game disconnect and moves after grace`() {
        val engine = newEngine(hostGraceMs = 5_000, lobbyGraceMs = 5_000)
        val j1 = engine.joinOk("Аня")
        val j2 = engine.joinOk("Боря")
        val j3 = engine.joinOk("Вова")
        assertTrue(engine.startGame(0).ok)
        assertTrue(engine.onTick(3000))

        // Host drops at 4000, before the grace expires the role is still theirs.
        assertTrue(engine.disconnect(j1.playerId!!, 4000))
        assertFalse(engine.onTick(8999))
        var s = engine.snapshot(8999)
        assertEquals(j1.playerId, s.hostPlayerId)
        assertFalse(engine.isHost(j1.playerId!!))
        assertTrue(engine.isHost(j2.playerId!!).not())

        // At 9000 (5 s offline) the host role moves to the next joined connected player.
        assertTrue(engine.onTick(9000))
        s = engine.snapshot(9000)
        assertEquals(j2.playerId, s.hostPlayerId)
        assertTrue(engine.youFor(j2.playerId!!)!!.isHost)
        assertTrue(engine.isHost(j2.playerId!!))
        assertFalse(engine.youFor(j3.playerId!!)!!.isHost)

        // The old host reconnects but remains a regular player.
        val back = engine.join("Аня", j1.token, 9500)
        assertTrue(back.ok)
        assertEquals(j1.playerId, back.playerId)
        s = engine.snapshot(9500)
        assertTrue(s.players.first { it.id == j1.playerId }.connected)
        assertEquals(j2.playerId, s.hostPlayerId)
        assertFalse(engine.isHost(j1.playerId!!))

        // The new host drops briefly and reconnects within grace: keeps the role.
        assertTrue(engine.disconnect(j2.playerId!!, 10000))
        assertFalse(engine.isHost(j2.playerId!!))
        assertEquals(j2.playerId, engine.snapshot(14999).hostPlayerId)
        val j2Back = engine.join("Боря", j2.token, 14999)
        assertTrue(j2Back.ok)
        assertTrue(engine.isHost(j2.playerId!!))
    }

    @Test
    fun `any player can pause but only host or pauser can resume`() {
        val engine = newEngine()
        val j1 = engine.joinOk("Аня") // host
        val j2 = engine.joinOk("Боря")
        val j3 = engine.joinOk("Вова")
        assertTrue(engine.startGame(0).ok)
        assertTrue(engine.onTick(3000))

        // Non-host p2 pauses.
        assertTrue(engine.pauseByPlayer(j2.playerId!!, 4000))
        var s = engine.snapshot(4000)
        assertTrue(s.paused)
        assertEquals(j2.playerId, s.pausedByPlayerId)
        assertFalse(engine.pauseByPlayer(j3.playerId!!, 4500))
        assertFalse("Regular player must not resume", engine.resumeByPlayer(j3.playerId!!, 5000))
        assertTrue("The pauser may resume", engine.resumeByPlayer(j2.playerId!!, 6000))

        // Host may resume even when someone else paused.
        assertTrue(engine.pauseByPlayer(j3.playerId!!, 7000))
        assertEquals(j3.playerId, engine.snapshot(7000).pausedByPlayerId)
        assertFalse(engine.resumeByPlayer(j2.playerId!!, 7500))
        assertTrue(engine.resumeByPlayer(j1.playerId!!, 8000))
        s = engine.snapshot(8000)
        assertFalse(s.paused)
        assertNull(s.pausedByPlayerId)

        // TV pause (no pausedByPlayerId): only the host phone may resume.
        assertTrue(engine.togglePause(9000))
        s = engine.snapshot(9000)
        assertTrue(s.paused)
        assertNull(s.pausedByPlayerId)
        assertFalse(engine.resumeByPlayer(j2.playerId!!, 9500))
        assertTrue(engine.resumeByPlayer(j1.playerId!!, 10000))
        assertFalse(engine.snapshot(10000).paused)

        // Unknown/disconnected players cannot pause.
        assertFalse(engine.pauseByPlayer("nobody", 10000))
        assertTrue(engine.disconnect(j3.playerId!!, 10500))
        assertFalse(engine.pauseByPlayer(j3.playerId!!, 11000))
        assertTrue(engine.pauseByPlayer(j1.playerId!!, 11000))
        // TV remote can always resume.
        assertTrue(engine.togglePause(12000))
        assertFalse(engine.snapshot(12000).paused)
    }

    @Test
    fun `briefly disconnected lobby player stays in the game when the host starts it`() {
        val engine = newEngine()
        val p1 = engine.joinOk("Аня")
        val p2 = engine.joinOk("Боря")
        // Боря drops right before the host starts the game (within lobby grace).
        assertTrue(engine.disconnect(p2.playerId!!, 1_000))
        assertTrue(engine.startGame(2_000).ok)

        var s = engine.snapshot(2_000)
        assertEquals(Phase.ROUND_INTRO, s.phase)
        assertEquals(2, s.players.size)
        assertFalse("Disconnected player must still be part of the game", s.players.first { it.id == p2.playerId }.connected)

        // The token brings Боря back into the same game instead of being rejected.
        val back = engine.join("Боря", p2.token, 2_500)
        assertTrue(back.ok)
        assertEquals(p2.playerId, back.playerId)
        s = engine.snapshot(2_500)
        assertEquals(Phase.ROUND_INTRO, s.phase)
        assertTrue(s.players.first { it.id == p2.playerId }.connected)
        assertEquals(2, s.players.size)
        assertEquals(p1.playerId, s.hostPlayerId)

        // A disconnected player's slot is removed only once the grace period expires in the lobby.
        val engine2 = newEngine()
        val a = engine2.joinOk("Аня")
        val b = engine2.joinOk("Боря")
        assertTrue(engine2.disconnect(b.playerId!!, 0))
        assertTrue(engine2.onTick(8_000))
        assertEquals(1, engine2.snapshot(8_000).players.size)
        assertEquals(a.playerId, engine2.snapshot(8_000).hostPlayerId)
    }
}
