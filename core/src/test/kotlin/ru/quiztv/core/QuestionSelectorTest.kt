package ru.quiztv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

class QuestionSelectorTest {
    private val config = GameConfig(rounds = 5, questionsPerRound = 5)

    @Test
    fun `plan picks unseen questions and rotates five distinct themes across games`() {
        val bank = testBank(themes = 7, perTheme = 10)
        val store = MemoryProgressStore()
        val seen = HashMap<String, MutableList<String>>()
        val gameThemes = mutableListOf<Set<String>>()
        val originalById = bank.themes.flatMap { it.questions }.associateBy { it.id }

        repeat(2) { gameIndex ->
            // A new selector instance every game proves that history persists via the store.
            val selector = QuestionSelector(bank, store, Random(100 + gameIndex))
            val plan = selector.createGamePlan(config)

            assertEquals(5, plan.rounds.size)
            assertEquals(5, plan.rounds.map { it.themeId }.toSet().size)
            val gameIds = plan.rounds.flatMap { round -> round.questions.map { it.id } }
            assertEquals(25, gameIds.size)
            assertEquals(25, gameIds.toSet().size)
            gameThemes += plan.rounds.map { it.themeId }.toSet()

            plan.rounds.forEach { round ->
                assertEquals(5, round.questions.size)
                val alreadySeen = seen.getOrPut(round.themeId) { mutableListOf() }
                round.questions.forEach { planned ->
                    assertFalse("Question ${planned.id} repeated before the pool was exhausted", planned.id in alreadySeen)
                    val original = originalById.getValue(planned.id)
                    assertEquals(original.text, planned.text)
                    assertEquals(original.options.toSet(), planned.options.toSet())
                    assertEquals(original.options[original.correctIndex], planned.options[planned.correctIndex])
                    assertEquals(original.correctIndex, original.options.indexOf(planned.options[planned.correctIndex]))
                }
                alreadySeen += round.questions.map { it.id }
            }
        }

        // Seven themes and five rounds per game: two games cover all themes.
        // Game 2 keeps three themes from game 1 and adds the two it skipped.
        assertEquals(7, gameThemes[0].union(gameThemes[1]).size)
        assertEquals(3, gameThemes[0].intersect(gameThemes[1]).size)
        bank.themes.forEach { theme ->
            val expected = if (theme.id in gameThemes[0].intersect(gameThemes[1])) 10 else 5
            assertEquals("Theme ${theme.id} question usage", expected, seen.getValue(theme.id).size)
        }
        assertNotNull(store.data)
        assertTrue(store.saves >= 2)
    }

    @Test
    fun `exhausted pool first uses leftover questions then fills from a new cycle`() {
        val theme = Theme(
            id = "only",
            title = "Единственная",
            questions = (1..7).map { i ->
                Question("q$i", "Вопрос $i", listOf("A$i", "B$i", "C$i", "D$i"), i % 4)
            }
        )
        val bank = QuestionBank(1, listOf(theme))
        val store = MemoryProgressStore()
        val cfg = GameConfig(rounds = 1, questionsPerRound = 3)
        var seed = 10

        fun nextIds(): Set<String> {
            val plan = QuestionSelector(bank, store, Random(seed++)).createGamePlan(cfg)
            assertEquals(1, plan.rounds.size)
            return plan.rounds[0].questions.map { it.id }.toSet()
        }

        val first = nextIds()
        val second = nextIds()
        assertEquals(3, first.size)
        assertEquals(3, second.size)
        assertTrue("Second round should draw only unseen questions", first.intersect(second).isEmpty())

        val leftover = (1..7).map { "q$it" }.toSet() - first - second
        assertEquals(1, leftover.size)

        val third = nextIds()
        assertTrue("Leftover question must be used before starting a new cycle", third.containsAll(leftover))
        assertEquals(3, third.size)
        assertTrue("New cycle should avoid the immediately preceding round", third.intersect(second).isEmpty())
        assertTrue("The two filler questions should come from the oldest cycle", third.minus(leftover).all { it in first })

        val fourth = nextIds()
        assertEquals(3, fourth.size)
        assertTrue("After a cycle reset, unseen questions are used again", fourth.intersect(third).isEmpty())
    }

    @Test
    fun `corrupted progress is ignored and overwritten`() {
        val bank = testBank()
        val store = MemoryProgressStore("this is not json")
        val selector = QuestionSelector(bank, store, Random(1))
        val plan = selector.createGamePlan(config)
        assertEquals(5, plan.rounds.size)
        assertEquals(25, plan.rounds.sumOf { it.questions.size })
        assertTrue(store.data!!.trimStart().startsWith("{"))
    }

    @Test
    fun `not enough eligible themes is reported clearly`() {
        // Four themes can only fill four rounds; the format needs five.
        val bank = testBank(themes = 4, perTheme = 10)
        val selector = QuestionSelector(bank, MemoryProgressStore(), Random(1))
        try {
            selector.createGamePlan(config)
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Недостаточно тем"))
        }
    }

    @Test
    fun `single theme mode plays five rounds on the chosen theme without repeats`() {
        val bank = testBank(themes = 7, perTheme = 30)
        val store = MemoryProgressStore()
        val selector = QuestionSelector(bank, store, Random(9))

        val plan1 = selector.createGamePlan(config, GameMode.SingleTheme("theme2"))
        assertEquals(5, plan1.rounds.size)
        assertTrue(plan1.rounds.all { it.themeId == "theme2" && it.themeTitle == "Тема 2" })
        val ids1 = plan1.rounds.flatMap { round -> round.questions.map { it.id } }
        assertEquals(25, ids1.size)
        assertEquals(25, ids1.toSet().size)
        assertTrue(ids1.all { it.startsWith("t2q") })
        val originalById = bank.themes.first { it.id == "theme2" }.questions.associateBy { it.id }
        plan1.rounds.flatMap { it.questions }.forEach { planned ->
            val original = originalById.getValue(planned.id)
            assertEquals(original.options.toSet(), planned.options.toSet())
            assertEquals(original.options[original.correctIndex], planned.options[planned.correctIndex])
        }

        // A fresh selector (simulating an app restart) continues the same theme history.
        val plan2 = QuestionSelector(bank, store, Random(10))
            .createGamePlan(config, GameMode.SingleTheme("theme2"))
        val ids2 = plan2.rounds.flatMap { round -> round.questions.map { it.id } }
        assertEquals(25, ids2.size)
        assertEquals(25, ids2.toSet().size)
        assertTrue(plan2.rounds.all { it.themeId == "theme2" })
        assertEquals("Both games together should cover the whole 30-question pool", 30, (ids1 + ids2).toSet().size)
        assertEquals("Only the leftover 5 unseen questions are shared between the games", 20, ids1.intersect(ids2.toSet()).size)

        // Mix after a single-theme game prefers the other themes first.
        val mix = QuestionSelector(bank, store, Random(11)).createGamePlan(config, GameMode.Mix)
        assertEquals(5, mix.rounds.size)
        assertEquals(5, mix.rounds.map { it.themeId }.toSet().size)
        assertTrue(mix.rounds.none { it.themeId == "theme2" })
    }

    @Test
    fun `mix draws five different themes and over time covers all seven including games`() {
        val ids = listOf("general", "music", "cinema", "games", "history", "science", "geography")
        val bank = QuestionBank(
            version = 1,
            themes = ids.map { id ->
                Theme(
                    id = id,
                    title = id,
                    questions = (1..80).map { i ->
                        Question("$id-q$i", "Вопрос $id $i", listOf("A$i", "B$i", "C$i", "D$i"), i % 4)
                    }
                )
            }
        )
        val store = MemoryProgressStore()
        val seenThemes = HashSet<String>()
        val seenQuestions = HashMap<String, MutableSet<String>>()
        repeat(12) { gameIndex ->
            val selector = QuestionSelector(bank, store, Random(700 + gameIndex))
            val plan = selector.createGamePlan(config, GameMode.Mix)
            assertEquals(5, plan.rounds.size)
            val themes = plan.rounds.map { it.themeId }
            assertEquals("Mix must use five different themes", 5, themes.toSet().size)
            val gameIds = plan.rounds.flatMap { round -> round.questions.map { it.id } }
            assertEquals("All 25 questions of a game must be different", 25, gameIds.toSet().size)
            plan.rounds.forEach { round ->
                assertTrue("Unknown theme ${round.themeId}", round.themeId in ids)
                assertEquals(5, round.questions.size)
                val used = seenQuestions.getOrPut(round.themeId) { HashSet() }
                round.questions.forEach { q ->
                    assertFalse("Mix repeated ${q.id} before the pool was exhausted", q.id in used)
                    used += q.id
                }
            }
            seenThemes += themes
        }
        assertEquals("Over 12 games Mix must be able to pick every theme", ids.toSet(), seenThemes)
        assertTrue("Video games must be selectable in Mix", "games" in seenThemes)
    }

    @Test
    fun `single theme mode rejects unknown themes`() {
        val selector = QuestionSelector(testBank(), MemoryProgressStore(), Random(1))
        try {
            selector.createGamePlan(config, GameMode.SingleTheme("missing"))
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("не найдена"))
        }
    }
}
