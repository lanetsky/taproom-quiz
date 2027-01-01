package ru.quiztv.core

import com.google.gson.Gson

/**
 * Parses and validates the question bank files that ship in the APK assets.
 */
object QuestionBankCodec {
    private val gson = Gson()

    private const val OPTIONS_PER_QUESTION = 4

    private data class RawManifest(val files: List<String>? = null)

    private data class RawTheme(
        val id: String? = null,
        val title: String? = null,
        val questions: List<RawQuestion>? = null
    )

    private data class RawQuestion(
        val id: String? = null,
        val text: String? = null,
        val options: List<String>? = null,
        val correct: Int? = null
    )

    fun parseManifest(json: String): List<String> {
        val manifest = try {
            gson.fromJson(json, RawManifest::class.java)
        } catch (e: Exception) {
            throw IllegalArgumentException("Некорректный manifest.json: ${e.message}", e)
        }
        val files = manifest?.files
        if (files.isNullOrEmpty()) {
            throw IllegalArgumentException("manifest.json не содержит списка файлов тем")
        }
        if (files.any { it.isBlank() || it.contains('/') || it.contains('\\') || it.contains("..") }) {
            throw IllegalArgumentException("manifest.json содержит недопустимое имя файла темы")
        }
        if (files.distinct().size != files.size) {
            throw IllegalArgumentException("manifest.json содержит повторяющиеся файлы тем")
        }
        return files
    }

    fun parseTheme(json: String, sourceName: String = "theme"): Theme {
        val raw = try {
            gson.fromJson(json, RawTheme::class.java)
        } catch (e: Exception) {
            throw IllegalArgumentException("Некорректный JSON темы $sourceName: ${e.message}", e)
        } ?: throw IllegalArgumentException("Пустой JSON темы $sourceName")

        val id = raw.id?.trim().orEmpty()
        val title = raw.title?.trim().orEmpty()
        if (id.isEmpty()) throw IllegalArgumentException("Тема $sourceName: не указан id")
        if (title.isEmpty()) throw IllegalArgumentException("Тема $sourceName: не указано название")

        val rawQuestions = raw.questions
            ?: throw IllegalArgumentException("Тема $sourceName: нет списка вопросов")
        if (rawQuestions.isEmpty()) throw IllegalArgumentException("Тема $sourceName: список вопросов пуст")

        val questions = rawQuestions.mapIndexed { index, rq ->
            val where = "Тема $sourceName, вопрос #${index + 1}"
            val qid = rq.id?.trim().orEmpty()
            val text = rq.text?.trim().orEmpty()
            if (qid.isEmpty()) throw IllegalArgumentException("$where: не указан id")
            if (text.isEmpty()) throw IllegalArgumentException("$where: пустой текст вопроса")
            val options = rq.options
                ?: throw IllegalArgumentException("$where: нет вариантов ответа")
            if (options.size != OPTIONS_PER_QUESTION) {
                throw IllegalArgumentException("$where: должно быть ровно $OPTIONS_PER_QUESTION варианта ответа")
            }
            val cleanOptions = options.map { it.trim() }
            if (cleanOptions.any { it.isEmpty() }) {
                throw IllegalArgumentException("$where: пустой вариант ответа")
            }
            if (cleanOptions.map { it.lowercase() }.distinct().size != cleanOptions.size) {
                throw IllegalArgumentException("$where: варианты ответа повторяются")
            }
            val correct = rq.correct
                ?: throw IllegalArgumentException("$where: не указан правильный ответ")
            if (correct !in cleanOptions.indices) {
                throw IllegalArgumentException("$where: correct должен быть от 0 до ${cleanOptions.lastIndex}")
            }
            Question(id = qid, text = text, options = cleanOptions, correctIndex = correct)
        }

        return Theme(id = id, title = title, questions = questions)
    }

    fun validateBank(bank: QuestionBank, config: GameConfig = GameConfig()) {
        config.validate()
        if (bank.themes.isEmpty()) throw IllegalArgumentException("Банк вопросов пуст")
        val themeIds = HashSet<String>()
        val questionIds = HashSet<String>()

        for (theme in bank.themes) {
            if (!themeIds.add(theme.id)) {
                throw IllegalArgumentException("Повторяющийся id темы: ${theme.id}")
            }
            if (theme.title.isBlank()) throw IllegalArgumentException("Тема ${theme.id}: пустое название")
            if (theme.questions.isEmpty()) throw IllegalArgumentException("Тема ${theme.id}: нет вопросов")
            for (question in theme.questions) {
                if (!questionIds.add(question.id)) {
                    throw IllegalArgumentException("Повторяющийся id вопроса: ${question.id}")
                }
                if (question.text.isBlank()) throw IllegalArgumentException("Вопрос ${question.id}: пустой текст")
                if (question.options.size != OPTIONS_PER_QUESTION) {
                    throw IllegalArgumentException("Вопрос ${question.id}: нужно ровно $OPTIONS_PER_QUESTION варианта")
                }
                if (question.options.any { it.isBlank() }) {
                    throw IllegalArgumentException("Вопрос ${question.id}: пустой вариант ответа")
                }
                if (question.options.map { it.lowercase() }.distinct().size != question.options.size) {
                    throw IllegalArgumentException("Вопрос ${question.id}: варианты ответа повторяются")
                }
                if (question.correctIndex !in question.options.indices) {
                    throw IllegalArgumentException("Вопрос ${question.id}: некорректный correct")
                }
            }
        }

        val eligibleThemes = bank.themes.count { it.questions.size >= config.questionsPerRound }
        if (eligibleThemes < config.rounds) {
            throw IllegalArgumentException(
                "Для игры нужно минимум ${config.rounds} тем с ${config.questionsPerRound} вопросами, " +
                    "а подходящих тем только $eligibleThemes"
            )
        }
    }

    fun loadBank(manifestJson: String, readTheme: (String) -> String): QuestionBank {
        val files = parseManifest(manifestJson)
        val themes = files.map { file -> parseTheme(readTheme(file), file) }
        return QuestionBank(version = 1, themes = themes)
    }
}
