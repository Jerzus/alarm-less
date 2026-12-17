package io.github.jerzus.alarmless

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Solves a Math prompt's text ("a + b", "a × b", "a × b + c"). */
internal fun solve(text: String): Int {
    val t = text.split(" ")
    return when (t.size) {
        3 -> if (t[1] == "+") t[0].toInt() + t[2].toInt() else t[0].toInt() * t[2].toInt()
        else -> t[0].toInt() * t[2].toInt() + t[4].toInt()
    }
}

/** Type and Math prompts on the plain JVM, 1000 seeds per difficulty. */
class ChallengesTest {

    private val seeds = 0 until 1000

    @Test
    fun sentencesAreLowercaseWordsAndLongEnough() {
        assertTrue(SENTENCES.size >= 20)
        for (s in SENTENCES) {
            assertTrue(s, s.matches(Regex("[a-z]+( [a-z]+)*")))
            assertTrue(s, s.split(" ").size >= 10)
        }
    }

    @Test
    fun typePromptIsTheStartOfASentenceAndAcceptsItself() {
        val words = mapOf(ChallengeDifficulty.EASY to 3, ChallengeDifficulty.MEDIUM to 6, ChallengeDifficulty.HARD to 10)
        for ((difficulty, count) in words) for (seed in seeds) {
            val prompt = typePrompt(difficulty, Random(seed))
            assertEquals(prompt.text, count, prompt.text.split(" ").size)
            assertTrue(prompt.text, SENTENCES.any { it.startsWith(prompt.text + " ") || it == prompt.text })
            assertTrue(prompt.text, prompt.accepts(prompt.text))
            assertFalse(prompt.text, prompt.accepts(prompt.text + "x"))
            assertFalse(prompt.text, prompt.accepts(""))
        }
    }

    @Test
    fun typeIgnoresCaseAndExtraSpaces() {
        assertTrue(textPrompt("the quick brown").accepts("  The Quick  brown "))
        assertFalse(textPrompt("the quick brown").accepts("the quickbrown"))
    }

    @Test
    fun mathPromptsStayInTheirRangesAndAcceptOnlyTheResult() {
        val forms = mutableSetOf<String>()
        for (difficulty in ChallengeDifficulty.entries) for (seed in seeds) {
            val prompt = mathPrompt(difficulty, Random(seed))
            val n = prompt.text.split(" ").filterIndexed { i, _ -> i % 2 == 0 }.map { it.toInt() }
            val ops = prompt.text.split(" ").filterIndexed { i, _ -> i % 2 == 1 }
            when (difficulty) {
                ChallengeDifficulty.EASY -> {
                    assertEquals(listOf("+"), ops)
                    assertTrue(prompt.text, n.all { it in 2..9 })
                }
                ChallengeDifficulty.MEDIUM -> {
                    forms += ops.single()
                    val range = if (ops.single() == "+") 10..99 else 2..9
                    assertTrue(prompt.text, n.all { it in range })
                }
                ChallengeDifficulty.HARD -> {
                    assertEquals(listOf("×", "+"), ops)
                    assertTrue(prompt.text, n[0] in 11..19 && n[1] in 3..9 && n[2] in 10..99)
                }
            }
            val answer = solve(prompt.text)
            assertTrue(prompt.text, prompt.accepts("$answer"))
            assertTrue(prompt.text, prompt.accepts(" $answer "))
            assertFalse(prompt.text, prompt.accepts("${answer + 1}"))
            assertFalse(prompt.text, prompt.accepts(""))
        }
        assertEquals("MEDIUM gives both forms", setOf("+", "×"), forms)
    }
}
