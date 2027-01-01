package ru.quiztv.core

import com.google.gson.Gson
import kotlin.random.Random

/**
 * Persistence boundary for the "already asked" history. On Android this is
 * backed by SharedPreferences, in tests by memory or a file.
 */
interface ProgressStore {
    fun load(): String?
    fun save(data: String)
}

class QuestionSelector(
    private val bank: QuestionBank,
    private val store: ProgressStore,
    private val random: Random = Random.Default
) {
    private val gson = Gson()

    fun createGamePlan(config: GameConfig, mode: GameMode = GameMode.Mix): GamePlan {
        config.validate()
        val saved = loadProgress()
        val validThemeIds = bank.themes.map { it.id }.toSet()
        val validQuestionIds = bank.themes.flatMap { theme -> theme.questions.map { it.id } }.toSet()

        val used = HashMap<String, MutableSet<String>>()
        saved.used.orEmpty().forEach { (themeId, ids) ->
            if (themeId in validThemeIds) {
                used[themeId] = ids.filterTo(HashSet()) { it in validQuestionIds }
            }
        }
        val lastRound = HashMap<String, Set<String>>()
        saved.lastRound.orEmpty().forEach { (themeId, ids) ->
            if (themeId in validThemeIds) {
                lastRound[themeId] = ids.filterTo(HashSet()) { it in validQuestionIds }
            }
        }
        val lastThemes = saved.lastThemes.orEmpty().filter { it in validThemeIds }.toSet()

        val eligible = bank.themes.filter { it.questions.size >= config.questionsPerRound }
        val workingLastRound = HashMap(lastRound)
        val rounds: List<RoundPlan>
        val themesForHistory: List<String>

        when (mode) {
            GameMode.Mix -> {
                if (eligible.size < config.rounds) {
                    throw IllegalStateException(
                        "Недостаточно тем для игры: нужно ${config.rounds}, доступно ${eligible.size}"
                    )
                }
                val freshThemes = eligible.filter { it.id !in lastThemes }.shuffled(random)
                val oldThemes = eligible.filter { it.id in lastThemes }.shuffled(random)
                val chosenThemes = (freshThemes + oldThemes).take(config.rounds)

                rounds = chosenThemes.map { theme ->
                    val picked = pickQuestions(theme, config.questionsPerRound, used, workingLastRound)
                    workingLastRound[theme.id] = picked.mapTo(HashSet()) { it.id }
                    RoundPlan(
                        themeId = theme.id,
                        themeTitle = theme.title,
                        questions = picked.map { prepareQuestion(it) }
                    )
                }
                themesForHistory = chosenThemes.map { it.id }
            }

            is GameMode.SingleTheme -> {
                val theme = eligible.firstOrNull { it.id == mode.themeId }
                    ?: throw IllegalStateException(
                        if (bank.themes.any { it.id == mode.themeId }) {
                            "В выбранной теме недостаточно вопросов для игры."
                        } else {
                            "Выбранная тема не найдена."
                        }
                    )
                val roundPlans = ArrayList<RoundPlan>(config.rounds)
                val pickedInGame = HashSet<String>()
                repeat(config.rounds) {
                    val picked = pickQuestions(
                        theme = theme,
                        count = config.questionsPerRound,
                        used = used,
                        lastRound = workingLastRound,
                        excludeIds = pickedInGame
                    )
                    pickedInGame.addAll(picked.map { it.id })
                    workingLastRound[theme.id] = picked.mapTo(HashSet()) { it.id }
                    roundPlans += RoundPlan(
                        themeId = theme.id,
                        themeTitle = theme.title,
                        questions = picked.map { prepareQuestion(it) }
                    )
                }
                rounds = roundPlans
                themesForHistory = listOf(theme.id)
            }
        }

        val toSave = SavedProgress(
            used = used.mapValues { (_, ids) -> ids.toList() },
            lastRound = workingLastRound.mapValues { (_, ids) -> ids.toList() },
            lastThemes = themesForHistory
        )
        store.save(gson.toJson(toSave))

        return GamePlan(rounds)
    }

    private fun pickQuestions(
        theme: Theme,
        count: Int,
        used: MutableMap<String, MutableSet<String>>,
        lastRound: Map<String, Set<String>>,
        excludeIds: Set<String> = emptySet()
    ): List<Question> {
        require(theme.questions.size >= count) { "В теме ${theme.id} недостаточно вопросов" }
        val themeUsed = used.getOrPut(theme.id) { HashSet() }
        val previousRoundIds = lastRound[theme.id].orEmpty()

        val unseen = theme.questions.filter { it.id !in themeUsed && it.id !in excludeIds }
        val chosen = ArrayList<Question>(count)
        var cycleReset = false

        if (unseen.size >= count) {
            chosen.addAll(unseen.shuffled(random).take(count))
        } else {
            // Finish the current cycle with the remaining unseen questions...
            chosen.addAll(unseen.shuffled(random))
            cycleReset = true
            // ...then start a new cycle, preferring questions that were neither in the
            // immediately preceding round nor already played earlier in this game.
            val chosenIds = chosen.mapTo(HashSet()) { it.id }
            val notChosen = theme.questions.filter { it.id !in chosenIds && it.id !in excludeIds }
            val preferred = notChosen.filter { it.id !in previousRoundIds }.shuffled(random)
            val fallback = notChosen.filter { it.id in previousRoundIds }.shuffled(random)
            val need = count - chosen.size
            chosen.addAll((preferred + fallback).take(need))

            // Last resort for unusually small pools: allow a repeat rather than fail.
            if (chosen.size < count) {
                val already = chosen.mapTo(HashSet()) { it.id }
                val extra = theme.questions.filter { it.id !in already }.shuffled(random)
                chosen.addAll(extra.take(count - chosen.size))
            }
        }

        if (cycleReset) {
            themeUsed.clear()
        }
        themeUsed.addAll(chosen.map { it.id })
        return chosen
    }

    private fun prepareQuestion(question: Question): PlannedQuestion {
        val permutation = question.options.indices.shuffled(random)
        return PlannedQuestion(
            id = question.id,
            text = question.text,
            options = permutation.map { question.options[it] },
            correctIndex = permutation.indexOf(question.correctIndex)
        )
    }

    private fun loadProgress(): SavedProgress {
        val raw = store.load() ?: return SavedProgress()
        return try {
            gson.fromJson(raw, SavedProgress::class.java) ?: SavedProgress()
        } catch (_: Exception) {
            SavedProgress()
        }
    }

    private data class SavedProgress(
        val used: Map<String, List<String>>? = null,
        val lastRound: Map<String, List<String>>? = null,
        val lastThemes: List<String>? = null
    )
}
