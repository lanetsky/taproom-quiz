package ru.quiztv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class QuestionBankTest {
    private fun questionsDir(): File {
        val path = System.getProperty("questions.dir")
        assertNotNull("questions.dir system property must be set by Gradle", path)
        val dir = File(path!!)
        assertTrue("Questions directory does not exist: $dir", dir.isDirectory)
        return dir
    }

    private fun loadActualBank(): QuestionBank {
        val dir = questionsDir()
        val manifest = File(dir, "manifest.json").readText(Charsets.UTF_8)
        return QuestionBankCodec.loadBank(manifest) { file ->
            File(dir, file).readText(Charsets.UTF_8)
        }
    }

    @Test
    fun `actual question bank is valid and complete`() {
        val bank = loadActualBank()
        QuestionBankCodec.validateBank(bank, GameConfig())

        assertEquals(7, bank.themes.size)
        assertEquals(
            setOf("general", "music", "cinema", "games", "history", "science", "geography"),
            bank.themes.map { it.id }.toSet()
        )
        assertEquals(
            listOf("Общие знания", "Музыка", "Кино", "Видеоигры", "История", "Наука и техника", "География"),
            bank.themes.map { it.title }
        )
        // At least 1000 questions in every theme: a single theme lasts 60+
        // games (15 questions per game) without repeating a question.
        val minCounts = mapOf(
            "general" to 1000,
            "music" to 1000,
            "cinema" to 1000,
            "games" to 1000,
            "history" to 1000,
            "science" to 1000,
            "geography" to 1000
        )
        bank.themes.forEach { theme ->
            assertTrue(
                "Theme ${theme.id} has only ${theme.questions.size} questions",
                theme.questions.size >= minCounts.getValue(theme.id)
            )
            theme.questions.forEach { q ->
                assertEquals(4, q.options.size)
                assertTrue(q.correctIndex in 0..3)
                assertTrue(q.text.isNotBlank())
                assertEquals("Duplicate options in ${q.id}", 4, q.options.map { it.lowercase() }.toSet().size)
            }
        }
        val total = bank.themes.sumOf { it.questions.size }
        assertTrue("Expected a bank of at least 7000 questions, got $total", total >= 7000)
        assertEquals(total, bank.themes.flatMap { it.questions }.map { it.id }.toSet().size)
        assertEquals(total, bank.themes.flatMap { it.questions }.map { it.text.lowercase() }.toSet().size)
    }

    @Test
    fun `codec rejects invalid theme data`() {
        val badOptionCount = """
            {"id":"x","title":"X","questions":[
              {"id":"x-1","text":"Q","options":["A","B","C"],"correct":0}
            ]}
        """.trimIndent()
        assertParseFails(badOptionCount)

        val duplicateOptions = """
            {"id":"x","title":"X","questions":[
              {"id":"x-1","text":"Q","options":["A","a","C","D"],"correct":0}
            ]}
        """.trimIndent()
        assertParseFails(duplicateOptions)

        val badCorrect = """
            {"id":"x","title":"X","questions":[
              {"id":"x-1","text":"Q","options":["A","B","C","D"],"correct":4}
            ]}
        """.trimIndent()
        assertParseFails(badCorrect)

        val emptyText = """
            {"id":"x","title":"X","questions":[
              {"id":"x-1","text":"  ","options":["A","B","C","D"],"correct":0}
            ]}
        """.trimIndent()
        assertParseFails(emptyText)
    }

    private fun assertParseFails(json: String) {
        try {
            QuestionBankCodec.parseTheme(json, "bad.json")
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun `bank validation catches duplicate ids and too few themes`() {
        val question = Question("dup", "Q", listOf("A", "B", "C", "D"), 0)
        val theme = Theme("t1", "T1", listOf(question, question.copy(text = "Другой вопрос")))
        val bank = QuestionBank(1, listOf(theme))

        try {
            QuestionBankCodec.validateBank(bank, GameConfig(rounds = 1, questionsPerRound = 2))
            fail("Duplicate question ids must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Повторяющийся id вопроса"))
        }

        val goodTheme = Theme("t1", "T1", (1..5).map { Question("q$it", "Q$it", listOf("A", "B", "C", "D"), 0) })
        try {
            QuestionBankCodec.validateBank(
                QuestionBank(1, listOf(goodTheme)),
                GameConfig(rounds = 3, questionsPerRound = 5)
            )
            fail("Not enough themes must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("минимум 3 тем"))
        }
    }
}
