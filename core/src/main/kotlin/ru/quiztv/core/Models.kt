package ru.quiztv.core

const val MAX_PLAYERS = 12

data class GameConfig(
    val rounds: Int = 5,
    val questionsPerRound: Int = 5,
    val questionDurationMs: Long = 30_000L,
    val revealDurationMs: Long = 5_000L,
    val roundIntroDurationMs: Long = 3_000L
) {
    fun validate() {
        require(rounds > 0) { "rounds must be positive" }
        require(questionsPerRound > 0) { "questionsPerRound must be positive" }
        require(questionDurationMs > 0) { "questionDurationMs must be positive" }
        require(revealDurationMs > 0) { "revealDurationMs must be positive" }
        require(roundIntroDurationMs > 0) { "roundIntroDurationMs must be positive" }
    }
}

data class Question(
    val id: String,
    val text: String,
    val options: List<String>,
    val correctIndex: Int
)

data class Theme(
    val id: String,
    val title: String,
    val questions: List<Question>
)

data class QuestionBank(
    val version: Int,
    val themes: List<Theme>
)

data class PlannedQuestion(
    val id: String,
    val text: String,
    val options: List<String>,
    val correctIndex: Int
)

data class RoundPlan(
    val themeId: String,
    val themeTitle: String,
    val questions: List<PlannedQuestion>
)

/**
 * Host-selected game mode: a random mix of themes or one theme for all rounds.
 */
sealed interface GameMode {
    data object Mix : GameMode
    data class SingleTheme(val themeId: String) : GameMode
}

data class GamePlan(
    val rounds: List<RoundPlan>
)

enum class Phase {
    LOBBY,
    ROUND_INTRO,
    QUESTION,
    REVEAL,
    ROUND_RESULT,
    FINAL
}

data class PlayerDto(
    val id: String,
    val name: String,
    val connected: Boolean,
    val score: Int,
    val roundScore: Int,
    val correctCount: Int
)

data class RoundInfoDto(
    val themeId: String,
    val themeTitle: String
)

data class PublicQuestion(
    val text: String,
    val options: List<String>
)

data class RevealResultDto(
    val playerId: String,
    val name: String,
    val chosenIndex: Int,
    val correct: Boolean,
    val points: Int,
    val score: Int,
    val correctCount: Int,
    val elapsedMs: Long
)

data class RevealDto(
    val correctIndex: Int,
    val distribution: List<Int>,
    val results: List<RevealResultDto>
)

/**
 * One answer of a player in the question-by-question history shown on the
 * results screens: correct, wrong or missed (no answer before the timeout).
 */
data class AnswerMarkDto(
    val correct: Boolean,
    val answered: Boolean,
    val points: Int = 0,
    val chosenIndex: Int = -1
)

/**
 * A question with its correct option, exposed only on result screens
 * (ROUND_RESULT / FINAL) so the TV and phones can show a detailed breakdown.
 */
data class AnsweredQuestionDto(
    val roundIndex: Int,
    val questionIndex: Int,
    val text: String,
    val options: List<String>,
    val correctIndex: Int
)

data class StandingDto(
    val place: Int,
    val playerId: String,
    val name: String,
    val roundScore: Int,
    val score: Int,
    val correctCount: Int,
    val connected: Boolean,
    // Per-question marks: only for the current round in roundResults and for
    // the whole game in finalResults. Null in other snapshots.
    val answers: List<AnswerMarkDto>? = null
)

/**
 * Full public state of the game. It never contains the correct answer while
 * a question is active: [reveal] is non-null only during [Phase.REVEAL].
 */
data class GameStateSnapshot(
    val phase: Phase,
    val version: Long,
    val paused: Boolean = false,
    val pausedByPlayerId: String? = null,
    val hostPlayerId: String? = null,
    val config: GameConfig,
    val players: List<PlayerDto>,
    val rounds: List<RoundInfoDto>,
    val roundIndex: Int,
    val questionIndex: Int,
    val roundTheme: String? = null,
    val question: PublicQuestion? = null,
    val durationMs: Long? = null,
    val remainingMs: Long? = null,
    val answeredCount: Int = 0,
    val connectedCount: Int = 0,
    val reveal: RevealDto? = null,
    val roundResults: List<StandingDto>? = null,
    val finalResults: List<StandingDto>? = null,
    // Questions of the current round (ROUND_RESULT) or of the whole game
    // (FINAL) with the correct options, for the "player answers" breakdown.
    // Null in every other phase, so active questions never leak answers.
    val answerDetails: List<AnsweredQuestionDto>? = null
)

data class YouDto(
    val playerId: String,
    val name: String,
    val answered: Boolean,
    val chosenIndex: Int? = null,
    val isHost: Boolean = false
)

data class ThemeDto(
    val id: String,
    val title: String,
    val questionCount: Int
)

data class JoinResult(
    val ok: Boolean,
    val playerId: String? = null,
    val token: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null
)

data class StartGameResult(
    val ok: Boolean,
    val message: String? = null
)
