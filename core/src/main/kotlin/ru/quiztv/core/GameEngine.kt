package ru.quiztv.core

import java.util.UUID

/**
 * Deterministic, thread-safe quiz state machine.
 *
 * Time is supplied by the caller as a monotonic millisecond value. All phase
 * transitions caused by timeouts happen in [onTick]; every public mutator also
 * advances expired phases first, so an old phase is never observed after its
 * deadline.
 */
class GameEngine(
    val config: GameConfig,
    private val maxPlayers: Int = MAX_PLAYERS,
    private val planProvider: (GameMode) -> GamePlan,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val tokenGenerator: () -> String = { UUID.randomUUID().toString() },
    /** How long a disconnected host keeps the role before it moves to the next player. */
    private val hostGraceMs: Long = DEFAULT_GRACE_MS,
    /** How long a disconnected player stays in the lobby before being removed. */
    private val lobbyGraceMs: Long = DEFAULT_LOBBY_GRACE_MS
) {
    init {
        config.validate()
        require(maxPlayers > 0) { "maxPlayers must be positive" }
        require(hostGraceMs >= 0L) { "hostGraceMs must not be negative" }
        require(lobbyGraceMs >= 0L) { "lobbyGraceMs must not be negative" }
    }

    private data class PlayerState(
        val id: String,
        val token: String,
        val name: String,
        var connected: Boolean = true,
        var disconnectedAt: Long? = null,
        var score: Int = 0,
        var roundScore: Int = 0,
        var correctCount: Int = 0,
        var totalCorrectMs: Long = 0L
    )

    private data class AnswerRecord(
        val optionIndex: Int,
        val answeredAtMs: Long,
        val elapsedMs: Long,
        /** Time left at the moment of answering; pauses never change this bonus. */
        val remainingMsAtAnswer: Long
    )

    private val players = LinkedHashMap<String, PlayerState>()

    private var phase: Phase = Phase.LOBBY
    private var version: Long = 0L
    private var paused: Boolean = false
    private var pauseStartedAt: Long = 0L
    private var pausedByPlayerId: String? = null
    private var hostPlayerId: String? = null
    private var plan: GamePlan? = null
    private var roundIndex: Int = 0
    private var questionIndex: Int = 0
    private var phaseStartedAt: Long = 0L
    private var phaseEndsAt: Long = 0L
    private val answers = LinkedHashMap<String, AnswerRecord>()
    private var reveal: RevealDto? = null
    private var roundResults: List<StandingDto>? = null
    private var finalResults: List<StandingDto>? = null
    // Per-player answer history in question order: correct, wrong or missed.
    private val answerHistory = LinkedHashMap<String, MutableList<AnswerMarkDto>>()
    // Questions already played with their correct option (for result screens).
    private val answeredQuestions = ArrayList<AnsweredQuestionDto>()

    @Synchronized
    fun currentVersion(): Long = version

    @Synchronized
    fun currentPhase(): Phase = phase

    // ---------------------------------------------------------------- joining

    @Synchronized
    fun join(rawName: String, token: String?, now: Long): JoinResult {
        advance(now)

        if (!token.isNullOrBlank()) {
            val existing = players.values.firstOrNull { it.token == token }
            if (existing != null) {
                var changed = false
                if (!existing.connected) {
                    existing.connected = true
                    existing.disconnectedAt = null
                    changed = true
                }
                if (hostPlayerId == null || players[hostPlayerId] == null) {
                    hostPlayerId = existing.id
                    changed = true
                }
                if (changed) bump()
                return JoinResult(ok = true, playerId = existing.id, token = existing.token)
            }
        }

        if (phase != Phase.LOBBY) {
            return JoinResult(
                ok = false,
                errorCode = "GAME_IN_PROGRESS",
                errorMessage = "Игра уже идёт. Дождитесь, пока на телевизоре снова появится лобби."
            )
        }

        val cleaned = normalizeName(rawName)
        if (cleaned.isEmpty()) {
            return JoinResult(ok = false, errorCode = "INVALID_NAME", errorMessage = "Введите имя.")
        }
        if (cleaned.length > MAX_NAME_LENGTH) {
            return JoinResult(
                ok = false,
                errorCode = "INVALID_NAME",
                errorMessage = "Имя слишком длинное (максимум $MAX_NAME_LENGTH символов)."
            )
        }
        if (players.size >= maxPlayers) {
            return JoinResult(
                ok = false,
                errorCode = "LOBBY_FULL",
                errorMessage = "В лобби уже максимум игроков ($maxPlayers)."
            )
        }

        val name = uniqueName(cleaned)
        val id = idGenerator()
        val newToken = tokenGenerator()
        players[id] = PlayerState(id = id, token = newToken, name = name)
        // The first player in the lobby becomes the host.
        if (hostPlayerId == null || players[hostPlayerId] == null) {
            hostPlayerId = id
        }
        bump()
        return JoinResult(ok = true, playerId = id, token = newToken)
    }

    /**
     * Handles a lost connection. The player is marked disconnected but kept for
     * a short grace period (lobby) or until the end of the game (so they can
     * reconnect with their token). A disconnected host keeps the role during
     * [hostGraceMs], then it moves to the next connected player.
     */
    @Synchronized
    fun disconnect(playerId: String, now: Long): Boolean {
        advance(now)
        val player = players[playerId] ?: return false
        if (!player.connected) return false
        player.connected = false
        player.disconnectedAt = now
        bump()
        if (phase == Phase.QUESTION) {
            maybeFinishQuestion(now)
        }
        return true
    }

    @Synchronized
    fun isHost(playerId: String): Boolean =
        hostPlayerId == playerId && players[playerId]?.connected == true

    @Synchronized
    fun hostPlayerId(): String? = hostPlayerId

    // ------------------------------------------------------------- host actions

    @Synchronized
    fun startGame(now: Long, mode: GameMode = GameMode.Mix): StartGameResult {
        advance(now)
        if (phase != Phase.LOBBY) {
            return StartGameResult(ok = false, message = "Игра уже идёт.")
        }

        // Advance first: this also removes players whose lobby grace period
        // has expired. Players who are only briefly offline keep their slot
        // and join the game as disconnected: if their connection comes back
        // during the game, the token restores them into the same game.
        ensureHost(now)
        // At least one player must actually be connected: leftover
        // disconnected slots (kept for the grace period) cannot start a game.
        if (players.isEmpty() || players.values.none { it.connected }) {
            return StartGameResult(ok = false, message = "В лобби пока нет игроков.")
        }

        val newPlan = try {
            planProvider(mode)
        } catch (e: Exception) {
            return StartGameResult(ok = false, message = e.message ?: "Не удалось подобрать вопросы.")
        }
        if (newPlan.rounds.size != config.rounds ||
            newPlan.rounds.any { it.questions.size != config.questionsPerRound }
        ) {
            return StartGameResult(ok = false, message = "Не удалось подобрать вопросы для игры.")
        }

        plan = newPlan
        roundIndex = 0
        questionIndex = 0
        paused = false
        pauseStartedAt = 0L
        pausedByPlayerId = null
        answers.clear()
        answerHistory.clear()
        answeredQuestions.clear()
        reveal = null
        roundResults = null
        finalResults = null
        for (p in players.values) {
            p.score = 0
            p.roundScore = 0
            p.correctCount = 0
            p.totalCorrectMs = 0L
        }

        phase = Phase.ROUND_INTRO
        phaseStartedAt = now
        phaseEndsAt = now + config.roundIntroDurationMs
        bump()
        return StartGameResult(ok = true)
    }

    /**
     * OK/Enter on the TV: advances from round results to the next round and from
     * the final screen back to the lobby. Ignored in other phases.
     */
    @Synchronized
    fun hostContinue(now: Long): Boolean {
        advance(now)
        return when (phase) {
            Phase.ROUND_RESULT -> {
                val currentPlan = plan ?: return false
                if (roundIndex + 1 < currentPlan.rounds.size) {
                    roundIndex++
                    questionIndex = 0
                    answers.clear()
                    reveal = null
                    roundResults = null
                    for (p in players.values) {
                        p.roundScore = 0
                    }
                    phase = Phase.ROUND_INTRO
                    phaseStartedAt = now
                    phaseEndsAt = now + config.roundIntroDurationMs
                } else {
                    finalResults = standings(allQuestions = true)
                    roundResults = null
                    reveal = null
                    phase = Phase.FINAL
                    phaseStartedAt = now
                    phaseEndsAt = 0L
                }
                bump()
                true
            }

            Phase.FINAL -> {
                returnToLobby()
                true
            }

            else -> false
        }
    }

    @Synchronized
    fun abortToLobby(now: Long): Boolean {
        if (phase == Phase.LOBBY) return false
        returnToLobby()
        return true
    }

    /**
     * TV "Pause / Resume". Only timed phases can be paused; while paused the
     * deadlines do not move and answers are rejected. Resuming shifts the phase
     * deadlines by the paused duration, so the remaining time, speed bonus and
     * response time continue exactly where they stopped.
     */
    @Synchronized
    fun togglePause(now: Long): Boolean {
        return if (!paused) pauseInternal(null, now) else resumeInternal(now)
    }

    /** Any connected player may pause the game from their phone. */
    @Synchronized
    fun pauseByPlayer(playerId: String, now: Long): Boolean {
        if (!paused) advance(now)
        ensureHost(now)
        val player = players[playerId] ?: return false
        if (!player.connected) return false
        return pauseInternal(playerId, now)
    }

    /**
     * Resume is allowed for the current host or for the player who paused.
     * The TV remote always resumes through [togglePause].
     */
    @Synchronized
    fun resumeByPlayer(playerId: String, now: Long): Boolean {
        if (!paused) return false
        ensureHost(now)
        val player = players[playerId] ?: return false
        if (!player.connected) return false
        if (playerId != hostPlayerId && playerId != pausedByPlayerId) return false
        return resumeInternal(now)
    }

    private fun pauseInternal(byPlayerId: String?, now: Long): Boolean {
        if (paused) return false
        advance(now)
        if (phase != Phase.ROUND_INTRO && phase != Phase.QUESTION && phase != Phase.REVEAL) {
            return false
        }
        paused = true
        pauseStartedAt = now
        pausedByPlayerId = byPlayerId
        bump()
        return true
    }

    private fun resumeInternal(now: Long): Boolean {
        if (!paused) return false
        val pausedFor = (now - pauseStartedAt).coerceAtLeast(0L)
        phaseEndsAt += pausedFor
        phaseStartedAt += pausedFor
        paused = false
        pauseStartedAt = 0L
        pausedByPlayerId = null
        bump()
        if (phase == Phase.QUESTION) {
            maybeFinishQuestion(now)
        }
        return true
    }

    // ---------------------------------------------------------------- gameplay

    @Synchronized
    fun answer(
        playerId: String,
        roundIndex: Int,
        questionIndex: Int,
        optionIndex: Int,
        now: Long
    ): Boolean {
        advance(now)
        if (paused) return false
        if (phase != Phase.QUESTION) return false
        if (roundIndex != this.roundIndex || questionIndex != this.questionIndex) return false

        val player = players[playerId] ?: return false
        if (!player.connected || answers.containsKey(playerId)) return false

        val question = currentQuestion() ?: return false
        if (optionIndex !in question.options.indices) return false

        answers[playerId] = AnswerRecord(
            optionIndex = optionIndex,
            answeredAtMs = now,
            elapsedMs = (now - phaseStartedAt).coerceAtLeast(0L),
            remainingMsAtAnswer = (phaseEndsAt - now).coerceIn(0L, config.questionDurationMs)
        )
        bump()
        maybeFinishQuestion(now)
        return true
    }

    /**
     * Drives deadline-based transitions. Returns true when the state changed.
     */
    @Synchronized
    fun onTick(now: Long): Boolean {
        val before = version
        advance(now)
        return version != before
    }

    private fun advance(now: Long) {
        if (paused) return
        if (phase == Phase.LOBBY) {
            cleanupLobbyDisconnected(now)
        }
        ensureHost(now)
        when (phase) {
            Phase.ROUND_INTRO -> if (now >= phaseEndsAt) startQuestion(now)
            Phase.QUESTION -> if (now >= phaseEndsAt) finishQuestion(now)
            Phase.REVEAL -> if (now >= phaseEndsAt) afterReveal(now)
            Phase.LOBBY, Phase.ROUND_RESULT, Phase.FINAL -> Unit
        }
    }

    private fun cleanupLobbyDisconnected(now: Long) {
        var removed = false
        val iterator = players.entries.iterator()
        while (iterator.hasNext()) {
            val player = iterator.next().value
            if (player.connected) continue
            val since = player.disconnectedAt ?: now
            if (now - since >= lobbyGraceMs) {
                iterator.remove()
                removed = true
            }
        }
        if (removed) bump()
    }

    /**
     * Keeps [hostPlayerId] valid: promotes the first connected player when there
     * is no host, or when the host has been offline for longer than [hostGraceMs].
     * A short disconnect therefore does not take the host role away.
     */
    private fun ensureHost(now: Long) {
        val current = hostPlayerId?.let { players[it] }
        if (current == null) {
            val candidate = firstConnectedPlayerId()
            if (hostPlayerId != candidate) {
                hostPlayerId = candidate
                bump()
            }
            return
        }
        if (current.connected) return
        val offlineSince = current.disconnectedAt ?: now
        if (now - offlineSince < hostGraceMs) return
        val candidate = firstConnectedPlayerId()
        if (hostPlayerId != candidate) {
            hostPlayerId = candidate
            bump()
        }
    }

    private fun firstConnectedPlayerId(): String? =
        players.values.firstOrNull { it.connected }?.id

    private fun startQuestion(now: Long) {
        val round = plan?.rounds?.getOrNull(roundIndex) ?: return
        if (questionIndex !in round.questions.indices) return
        answers.clear()
        reveal = null
        phase = Phase.QUESTION
        phaseStartedAt = now
        phaseEndsAt = now + config.questionDurationMs
        bump()
    }

    private fun maybeFinishQuestion(now: Long) {
        if (paused) return
        if (phase != Phase.QUESTION) return
        val connected = players.values.filter { it.connected }
        if (connected.isNotEmpty() && connected.all { answers.containsKey(it.id) }) {
            finishQuestion(now)
        }
    }

    private fun finishQuestion(now: Long) {
        if (phase != Phase.QUESTION) return
        val question = currentQuestion() ?: return

        val distribution = IntArray(question.options.size)
        val results = ArrayList<RevealResultDto>(players.size)

        for (p in players.values) {
            val answer = answers[p.id]
            val chosen = answer?.optionIndex ?: -1
            if (chosen in distribution.indices) distribution[chosen]++

            val isCorrect = answer != null && chosen == question.correctIndex
            var points = 0
            if (isCorrect && answer != null) {
                points = scoreForAnswer(answer.remainingMsAtAnswer, config.questionDurationMs)
                p.score += points
                p.roundScore += points
                p.correctCount += 1
                p.totalCorrectMs += answer.elapsedMs
            }

            results += RevealResultDto(
                playerId = p.id,
                name = p.name,
                chosenIndex = chosen,
                correct = isCorrect,
                points = points,
                score = p.score,
                correctCount = p.correctCount,
                elapsedMs = answer?.elapsedMs ?: config.questionDurationMs
            )
            answerHistory.getOrPut(p.id) { ArrayList() }
                .add(
                    AnswerMarkDto(
                        correct = isCorrect,
                        answered = answer != null,
                        points = points,
                        chosenIndex = chosen
                    )
                )
        }
        answeredQuestions.add(
            AnsweredQuestionDto(
                roundIndex = roundIndex,
                questionIndex = questionIndex,
                text = question.text,
                options = question.options,
                correctIndex = question.correctIndex
            )
        )

        reveal = RevealDto(
            correctIndex = question.correctIndex,
            distribution = distribution.toList(),
            results = results
        )
        phase = Phase.REVEAL
        phaseStartedAt = now
        phaseEndsAt = now + config.revealDurationMs
        bump()
    }

    private fun afterReveal(now: Long) {
        val round = plan?.rounds?.getOrNull(roundIndex) ?: return
        if (questionIndex + 1 < round.questions.size) {
            questionIndex++
            startQuestion(now)
        } else {
            roundResults = standings(round = roundIndex)
            reveal = null
            phase = Phase.ROUND_RESULT
            phaseStartedAt = now
            phaseEndsAt = 0L
            bump()
        }
    }

    private fun returnToLobby() {
        val iterator = players.entries.iterator()
        while (iterator.hasNext()) {
            if (!iterator.next().value.connected) iterator.remove()
        }
        for (p in players.values) {
            p.score = 0
            p.roundScore = 0
            p.correctCount = 0
            p.totalCorrectMs = 0L
        }
        plan = null
        roundIndex = 0
        questionIndex = 0
        paused = false
        pauseStartedAt = 0L
        pausedByPlayerId = null
        hostPlayerId = hostPlayerId?.takeIf { players[it]?.connected == true }
            ?: firstConnectedPlayerId()
        answers.clear()
        answerHistory.clear()
        answeredQuestions.clear()
        reveal = null
        roundResults = null
        finalResults = null
        phase = Phase.LOBBY
        phaseStartedAt = 0L
        phaseEndsAt = 0L
        bump()
    }

    // ---------------------------------------------------------------- snapshots

    @Synchronized
    fun snapshot(now: Long): GameStateSnapshot {
        val currentPlan = plan
        val currentRound = currentPlan?.rounds?.getOrNull(roundIndex)
        val question = currentQuestion()
        val isTimed = phase == Phase.ROUND_INTRO || phase == Phase.QUESTION || phase == Phase.REVEAL
        val duration = when (phase) {
            Phase.ROUND_INTRO -> config.roundIntroDurationMs
            Phase.QUESTION -> config.questionDurationMs
            Phase.REVEAL -> config.revealDurationMs
            else -> null
        }
        val effectiveNow = if (paused) pauseStartedAt else now
        val remaining = if (isTimed) (phaseEndsAt - effectiveNow).coerceAtLeast(0L) else null
        val publicQuestion = if ((phase == Phase.QUESTION || phase == Phase.REVEAL) && question != null) {
            PublicQuestion(text = question.text, options = question.options)
        } else {
            null
        }
        val answeredNow = if (phase == Phase.QUESTION) {
            answers.keys.count { players[it]?.connected == true }
        } else {
            0
        }

        val currentHostId = hostPlayerId?.takeIf { players.containsKey(it) }
        return GameStateSnapshot(
            phase = phase,
            version = version,
            paused = paused,
            pausedByPlayerId = if (paused) pausedByPlayerId else null,
            hostPlayerId = currentHostId,
            config = config,
            players = players.values.map {
                PlayerDto(
                    id = it.id,
                    name = it.name,
                    connected = it.connected,
                    score = it.score,
                    roundScore = it.roundScore,
                    correctCount = it.correctCount
                )
            },
            rounds = currentPlan?.rounds?.map { RoundInfoDto(themeId = it.themeId, themeTitle = it.themeTitle) }
                ?: emptyList(),
            roundIndex = roundIndex,
            questionIndex = questionIndex,
            roundTheme = currentRound?.themeTitle,
            question = publicQuestion,
            durationMs = duration,
            remainingMs = remaining,
            answeredCount = answeredNow,
            connectedCount = players.values.count { it.connected },
            reveal = if (phase == Phase.REVEAL) reveal else null,
            roundResults = if (phase == Phase.ROUND_RESULT) roundResults else null,
            finalResults = if (phase == Phase.FINAL) finalResults else null,
            answerDetails = when (phase) {
                Phase.ROUND_RESULT -> answeredQuestions.filter { it.roundIndex == roundIndex }
                Phase.FINAL -> answeredQuestions.toList()
                else -> null
            }
        )
    }

    @Synchronized
    fun youFor(playerId: String): YouDto? {
        val player = players[playerId] ?: return null
        val answered = phase == Phase.QUESTION && answers.containsKey(playerId)
        return YouDto(
            playerId = player.id,
            name = player.name,
            answered = answered,
            chosenIndex = if (answered) answers[playerId]?.optionIndex else null,
            isHost = hostPlayerId == player.id
        )
    }

    @Synchronized
    fun playerCount(): Int = players.size

    // ------------------------------------------------------------------ helpers

    private fun currentQuestion(): PlannedQuestion? {
        val round = plan?.rounds?.getOrNull(roundIndex) ?: return null
        return round.questions.getOrNull(questionIndex)
    }

    private fun standings(allQuestions: Boolean = false, round: Int? = null): List<StandingDto> {
        val ordered = players.values.sortedWith(
            compareByDescending<PlayerState> { it.score }
                .thenByDescending { it.correctCount }
                .thenBy { it.totalCorrectMs }
                .thenBy { it.name.lowercase() }
        )
        val perRound = config.questionsPerRound
        return ordered.mapIndexed { index, p ->
            val history = answerHistory[p.id].orEmpty()
            val marks = when {
                allQuestions -> history.toList()
                round != null -> history.drop(round * perRound).take(perRound)
                else -> null
            }
            StandingDto(
                place = index + 1,
                playerId = p.id,
                name = p.name,
                roundScore = p.roundScore,
                score = p.score,
                correctCount = p.correctCount,
                connected = p.connected,
                answers = marks
            )
        }
    }

    private fun normalizeName(raw: String): String {
        val withoutControls = raw.filter { !it.isISOControl() }
        return withoutControls.trim().replace(Regex("\\s+"), " ")
    }

    private fun uniqueName(base: String): String {
        if (players.values.none { it.name.equals(base, ignoreCase = true) }) return base
        var suffixNumber = 2
        while (true) {
            val suffix = " ($suffixNumber)"
            val candidate = base.take(MAX_NAME_LENGTH - suffix.length).trimEnd() + suffix
            if (players.values.none { it.name.equals(candidate, ignoreCase = true) }) {
                return candidate
            }
            suffixNumber++
        }
    }

    private fun bump() {
        version++
    }

    companion object {
        const val MAX_NAME_LENGTH = 24
        /** Host role is kept this long after the host's phone drops. */
        const val DEFAULT_GRACE_MS = 8_000L
        /** A disconnected lobby player keeps the slot much longer (a minute):
         * phone screens lock, browsers throttle tabs and Wi-Fi blinks should
         * not cost the player the game the host is about to start. */
        const val DEFAULT_LOBBY_GRACE_MS = 60_000L

        /** A correct answer always gives this many points. */
        const val BASE_POINTS = 1000

        /**
         * Speed bonus is paid in five round steps of 100 points: the faster
         * the answer, the bigger the bonus (500 for the fastest fifth of the
         * question time, then 400, 300, 200 and 100). Every score therefore
         * ends in "00", so totals are easy to read and add up in your head.
         */
        const val SPEED_BONUS_STEPS = 5
        const val SPEED_BONUS_STEP_POINTS = 100

        fun scoreForAnswer(remainingMs: Long, questionDurationMs: Long): Int {
            if (questionDurationMs <= 0L) return BASE_POINTS + SPEED_BONUS_STEPS * SPEED_BONUS_STEP_POINTS
            val remaining = remainingMs.coerceIn(0L, questionDurationMs)
            // Number of 1/5-th parts of the question time still left, rounded up.
            val steps = ((remaining * SPEED_BONUS_STEPS + questionDurationMs - 1) / questionDurationMs)
                .toInt()
                .coerceIn(1, SPEED_BONUS_STEPS)
            return BASE_POINTS + steps * SPEED_BONUS_STEP_POINTS
        }

        fun speedBonusForAnswer(remainingMs: Long, questionDurationMs: Long): Int =
            scoreForAnswer(remainingMs, questionDurationMs) - BASE_POINTS
    }
}
