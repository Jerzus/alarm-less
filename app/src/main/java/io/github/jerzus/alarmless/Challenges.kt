package io.github.jerzus.alarmless

import kotlin.random.Random

// The typed Dismiss Challenges (Type, Math) as pure logic: no Android here, so
// the plain JVM tests can drive it with a seeded Random.
// Adding a typed kind: one ChallengeKind entry and one generator returning a Prompt.

/** App-wide; sets how long a Type text is and how hard a Math problem is. */
enum class ChallengeDifficulty { EASY, MEDIUM, HARD }

/** "Easy", "Hold": an enum's UI name is its own name, capitalised. */
val Enum<*>.title: String get() = name.lowercase().replaceFirstChar { it.uppercase() }

/** What the alarm screen shows, and whether an answer to it is right. */
class Prompt(val text: String, val accepts: (String) -> Boolean)

/** The first 3, 6 or 10 words of a random built-in sentence. */
fun typePrompt(difficulty: ChallengeDifficulty, random: Random): Prompt {
    val words = when (difficulty) {
        ChallengeDifficulty.EASY -> 3
        ChallengeDifficulty.MEDIUM -> 6
        ChallengeDifficulty.HARD -> 10
    }
    return textPrompt(SENTENCES.random(random).split(" ").take(words).joinToString(" "))
}

/** Accepts [text] retyped, ignoring case and extra spaces. */
internal fun textPrompt(text: String) =
    Prompt(text) { it.trim().lowercase().split(Regex("\\s+")).joinToString(" ") == text }

/** One arithmetic problem; the answer is its integer result. */
fun mathPrompt(difficulty: ChallengeDifficulty, random: Random): Prompt {
    fun n(range: IntRange) = range.random(random)
    return when (difficulty) {
        ChallengeDifficulty.EASY -> {
            val a = n(2..9); val b = n(2..9)
            numberPrompt("$a + $b", a + b)
        }
        ChallengeDifficulty.MEDIUM -> if (random.nextBoolean()) {
            val a = n(10..99); val b = n(10..99)
            numberPrompt("$a + $b", a + b)
        } else {
            val a = n(2..9); val b = n(2..9)
            numberPrompt("$a × $b", a * b)
        }
        ChallengeDifficulty.HARD -> {
            val a = n(11..19); val b = n(3..9); val c = n(10..99)
            numberPrompt("$a × $b + $c", a * b + c)
        }
    }
}

private fun numberPrompt(text: String, answer: Int) = Prompt(text) { it.trim().toIntOrNull() == answer }

/** Lowercase letters and spaces only, at least 10 words each. */
internal val SENTENCES = listOf(
    "the morning sun climbs slowly over the quiet hills and warms the valley",
    "a cup of hot coffee on the table smells better than any dream",
    "the old dog stretches by the door and waits for his long walk",
    "every small step you take today brings the weekend a little bit closer",
    "fresh bread from the corner bakery tastes best when it is still warm",
    "the train leaves the station at seven so there is no time to waste",
    "birds sing in the garden while the city slowly wakes up around them",
    "open the window and let the cool air fill the room with new energy",
    "the river runs past the mill and carries leaves down to the sea",
    "a good breakfast gives you the strength to face whatever the day brings",
    "she packed her bag the night before so the morning would be easy",
    "the mountains look closer when the air is clear after a night of rain",
    "turn on the light stand up straight and take a deep slow breath",
    "the library opens early and the reading room is empty and very calm",
    "children run to the bus stop with their bright backpacks bouncing behind them",
    "the baker wakes up before dawn to fill the shelves with warm rolls",
    "a gentle wind moves the curtains and the whole house smells of spring",
    "the clock on the wall keeps ticking whether you are ready or not",
    "remember to drink a glass of water before you check your phone today",
    "the fisherman pushes his boat into the lake while the mist still hangs low",
    "yesterday is gone and today is a clean page waiting for your story",
    "the cat sleeps on the warm windowsill and ignores the busy street below",
    "walking to work along the park is the best part of the whole day",
    "the stars fade one by one as the sky turns pale blue and gold",
)
