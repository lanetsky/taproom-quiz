package ru.quiztv.core

class MemoryProgressStore(var data: String? = null) : ProgressStore {
    var saves: Int = 0
        private set

    override fun load(): String? = data

    override fun save(data: String) {
        this.data = data
        saves++
    }
}

fun testBank(themes: Int = 6, perTheme: Int = 10): QuestionBank {
    return QuestionBank(
        version = 1,
        themes = (1..themes).map { themeIndex ->
            Theme(
                id = "theme$themeIndex",
                title = "Тема $themeIndex",
                questions = (1..perTheme).map { qIndex ->
                    val suffix = (themeIndex * 100 + qIndex) % 4
                    Question(
                        id = "t${themeIndex}q$qIndex",
                        text = "Вопрос $themeIndex-$qIndex",
                        options = listOf("Верно $themeIndex-$qIndex", "Неверно A $qIndex", "Неверно B $qIndex", "Неверно C $qIndex"),
                        correctIndex = suffix
                    )
                }
            )
        }
    )
}

fun fixedPlan(rounds: Int = 2, questionsPerRound: Int = 2): GamePlan {
    return GamePlan(
        rounds = (0 until rounds).map { r ->
            RoundPlan(
                themeId = "r$r",
                themeTitle = "Раунд $r",
                questions = (0 until questionsPerRound).map { q ->
                    PlannedQuestion(
                        id = "r${r}q$q",
                        text = "Вопрос $r-$q",
                        options = listOf("A$r$q", "B$r$q", "C$r$q", "D$r$q"),
                        correctIndex = q % 4
                    )
                }
            )
        }
    )
}

fun gameConfig(
    rounds: Int = 2,
    questionsPerRound: Int = 2,
    questionDurationMs: Long = 20_000L,
    revealDurationMs: Long = 5_000L,
    roundIntroDurationMs: Long = 3_000L
): GameConfig = GameConfig(
    rounds = rounds,
    questionsPerRound = questionsPerRound,
    questionDurationMs = questionDurationMs,
    revealDurationMs = revealDurationMs,
    roundIntroDurationMs = roundIntroDurationMs
)
