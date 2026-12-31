package io.paila.bergretter

import kotlin.math.abs
import kotlin.random.Random

/** Short words without umlauts, because the radio operator deciphers them letter by letter. */
enum class Terrain { WALD, SEE, FELS, ALP, EIS }

enum class Level(val label: String) { EASY("Leicht"), MEDIUM("Mittel"), HARD("Schwer") }

enum class Cipher { REVERSED, SHIFT_1, SHIFT_2, SHIFT_3, MORSE }

/**
 * One lost hiker on a 5×5 map. Three clues point at the hiker's field, and only all three
 * together leave a single field, so nobody can solve it alone or for the others.
 */
class Puzzle(
    /** Row by row; `null` is the camp. */
    val fields: List<Terrain?>,
    val target: Int,
    /** Radio clue: this terrain lies directly beside the hiker. */
    val beside: Terrain,
    /** Guide clue: a calculation whose result is the number of steps from the camp. */
    val calculation: String,
    val cipher: Cipher
) {
    val camp: Int = fields.indexOf(null)
    val ground: Terrain = requireNotNull(fields[target])
    val steps: Int = distance(camp, target)

    fun matchesDog(field: Int): Boolean = fields[field] == ground
    fun matchesGuide(field: Int): Boolean = field != camp && distance(camp, field) == steps
    fun matchesRadio(field: Int): Boolean = field != camp && neighbours(field).any { fields[it] == beside }

    fun isFair(): Boolean {
        val all = fields.indices
        return all.count { matchesDog(it) && matchesGuide(it) && matchesRadio(it) } == 1 &&
            all.count { matchesDog(it) && matchesGuide(it) } > 1 &&
            all.count { matchesDog(it) && matchesRadio(it) } > 1 &&
            all.count { matchesGuide(it) && matchesRadio(it) } > 1
    }

    companion object {
        const val SIZE = 5
        const val FIELDS = SIZE * SIZE

        /** Solved step by step on the help pages: forest, two steps from the camp, beside a lake. */
        val EXAMPLE: Puzzle = Puzzle(
            fields = "WFASE AWEWS EF.AF SAEFW FEWAS".filter { it != ' ' }.map { letter ->
                when (letter) {
                    'W' -> Terrain.WALD
                    'S' -> Terrain.SEE
                    'F' -> Terrain.FELS
                    'A' -> Terrain.ALP
                    'E' -> Terrain.EIS
                    else -> null
                }
            },
            target = 8,
            beside = Terrain.SEE,
            calculation = "5 − 3",
            cipher = Cipher.REVERSED
        )

        fun distance(a: Int, b: Int): Int = abs(a / SIZE - b / SIZE) + abs(a % SIZE - b % SIZE)

        fun neighbours(field: Int): List<Int> = (0 until FIELDS).filter { distance(field, it) == 1 }

        /** The same arguments always give the same puzzle, so a saved game needs only the seed. */
        fun create(seed: Int, level: Level, round: Int): Puzzle {
            val random = Random(seed * 31 + round)
            while (true) {
                val fields = List(FIELDS - 1) { Terrain.values()[it % Terrain.values().size] }
                    .shuffled(random)
                    .toMutableList<Terrain?>()
                    .apply { add(random.nextInt(FIELDS), null) }
                val camp = fields.indexOf(null)
                val candidates = (0 until FIELDS).filter { it != camp }.shuffled(random).flatMap { target ->
                    neighbours(target).mapNotNull { fields[it] }.distinct().map { target to it }
                }
                for ((target, beside) in candidates) {
                    val calculation = calculation(distance(camp, target), level, random)
                    val puzzle = Puzzle(fields, target, beside, calculation, cipher(level, round))
                    if (puzzle.isFair()) return puzzle
                }
            }
        }

        private fun calculation(result: Int, level: Level, random: Random): String = when (level) {
            Level.EASY -> random.nextInt(3, 12).let { "${result + it} − $it" }
            Level.MEDIUM -> random.nextInt(3, 10).let { "${result * it} : $it" }
            Level.HARD -> {
                val a = random.nextInt(4, 10)
                val b = random.nextInt(6, 10)
                "$a × $b − ${a * b - result}"
            }
        }

        private fun cipher(level: Level, round: Int): Cipher = when (level) {
            Level.EASY -> listOf(Cipher.REVERSED, Cipher.REVERSED, Cipher.SHIFT_1)
            Level.MEDIUM -> listOf(Cipher.SHIFT_1, Cipher.MORSE, Cipher.SHIFT_2)
            Level.HARD -> listOf(Cipher.MORSE, Cipher.SHIFT_2, Cipher.SHIFT_3)
        }[round]
    }
}

object Codes {
    val MORSE: Map<Char, String> = linkedMapOf(
        'A' to ".-", 'D' to "-..", 'E' to ".", 'F' to "..-.", 'I' to "..",
        'L' to ".-..", 'P' to ".--.", 'S' to "...", 'W' to ".--"
    )

    fun shiftOf(cipher: Cipher): Int = when (cipher) {
        Cipher.SHIFT_1 -> 1
        Cipher.SHIFT_2 -> 2
        Cipher.SHIFT_3 -> 3
        else -> 0
    }

    /** One entry per letter. */
    fun encode(word: String, cipher: Cipher): List<String> = when (cipher) {
        Cipher.REVERSED -> word.reversed().map { it.toString() }
        Cipher.MORSE -> word.map { MORSE.getValue(it) }
        else -> word.map { ('A' + (it - 'A' + shiftOf(cipher)) % 26).toString() }
    }
}
