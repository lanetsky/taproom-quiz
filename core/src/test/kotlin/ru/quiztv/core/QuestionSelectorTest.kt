package ru.quiztv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

class QuestionSelectorTest {
    private val config = GameConfig(rounds = 3, questionsPerRound = 5)

    @Test
    fun `plan picks unseen questions and rotates themes across games`() {
        val bank = testBank(themes = 6, perTheme = 10)
        val store = MemoryProgressStore()
        val seen = HashMap<String, MutableList<String>>()
        val lastRound = HashMap<String, Set<String>>()
        val gameThemes = mutableListOf<Set<String>>()
        val originalById = bank.themes.flatMap { it.questions }.associateBy { it.id }

        repeat(4) { gameIndex ->
            // A new selector instance every game proves that history persists via the store.
            val selector = QuestionSelector(bank, store, Random(100 + gameIndex))
            val plan = selector.createGamePlan(config)

            assertEquals(3, plan.rounds.size)
            assertEquals(3, plan.rounds.map { it.themeId }.toSet().size)
            val gameIds = plan.rounds.flatMap { round -> round.questions.map { it.id } }
            assertEquals(15, gameIds.size)
            assertEquals(15, gameIds.toSet().size)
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
                lastRound[round.themeId] = round.questions.map { it.id }.toSet()
            }
        }

        // With six themes and three rounds, games 1-2 use all themes and game 3 starts a new cycle.
        assertTrue(gameThemes[0].intersect(gameThemes[1]).isEmpty())
        assertEquals(gameThemes[0], gameThemes[2])
        assertEquals(gameThemes[1], gameThemes[3])
        bank.themes.forEach { theme ->
            assertEquals("Theme ${theme.id} should use every question exactly once in two rounds", 10, seen.getValue(theme.id).size)
        }

        // Game 5: every theme's 10-question pool is exhausted. The selector starts a new cycle
        // and avoids repeating the immediately preceding round of that theme.
        val selector = QuestionSelector(bank, store, Random(555))
        val resetPlan = selector.createGamePlan(config)
        resetPlan.rounds.forEach { round ->
            val previous = lastRound.getValue(round.themeId)
            assertTrue(
                "Reset round for ${round.themeId} should not repeat its previous round",
                round.questions.none { it.id in previous }
            )
            assertEquals(5, round.questions.map { it.id }.toSet().size)
        }
        assertNotNull(store.data)
        assertTrue(store.saves >= 5)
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
        assertEquals(3, plan.rounds.size)
        assertEquals(15, plan.rounds.sumOf { it.questions.size })
        assertTrue(store.data!!.trimStart().startsWith("{"))
    }

    @Test
    fun `not enough eligible themes is reported clearly`() {
        val bank = testBank(themes = 6, perTheme = 4)
        val selector = QuestionSelector(bank, MemoryProgressStore(), Random(1))
        try {
            selector.createGamePlan(config)
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Недостаточно тем"))
        }
    }

    @Test
    fun `single theme mode plays all rounds on the chosen theme without repeats`() {
        val bank = testBank(themes = 6, perTheme = 20)
        val store = MemoryProgressStore()
        val selector = QuestionSelector(bank, store, Random(9))

        val plan1 = selector.createGamePlan(config, GameMode.SingleTheme("theme2"))
        assertEquals(3, plan1.rounds.size)
        assertTrue(plan1.rounds.all { it.themeId == "theme2" && it.themeTitle == "Тема 2" })
        val ids1 = plan1.rounds.flatMap { round -> round.questions.map { it.id } }
        assertEquals(15, ids1.size)
        assertEquals(15, ids1.toSet().size)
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
        assertEquals(15, ids2.size)
        assertEquals(15, ids2.toSet().size)
        assertTrue(plan2.rounds.all { it.themeId == "theme2" })
        assertEquals("Both games together should cover the whole 20-question pool", 20, (ids1 + ids2).toSet().size)
        assertEquals("Only the leftover 5 unseen questions should not repeat", 10, ids1.intersect(ids2.toSet()).size)

        // Mix after a single-theme game prefers the other themes first.
        val mix = QuestionSelector(bank, store, Random(11)).createGamePlan(config, GameMode.Mix)
        assertEquals(3, mix.rounds.map { it.themeId }.toSet().size)
        assertTrue(mix.rounds.none { it.themeId == "theme2" })
    }

    @Test
    fun `mix draws three different themes and over time covers all seven including games`() {
        val ids = listOf("general", "music", "cinema", "games", "history", "science", "geography")
        val bank = QuestionBank(
            version = 1,
            themes = ids.map { id ->
                Theme(
                    id = id,
                    title = id,
                    questions = (1..40).map { i ->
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
            assertEquals(3, plan.rounds.size)
            val themes = plan.rounds.map { it.themeId }
            assertEquals("Mix must use three different themes", 3, themes.toSet().size)
            val gameIds = plan.rounds.flatMap { round -> round.questions.map { it.id } }
            assertEquals("All 15 questions of a game must be different", 15, gameIds.toSet().size)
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
