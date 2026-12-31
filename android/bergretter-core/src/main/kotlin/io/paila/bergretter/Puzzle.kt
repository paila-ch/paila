package io.paila.bergretter

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random

/** Four different letters each, so that neither length nor double letters give a coded word away. */
enum class Terrain { WALD, BACH, FELS, HAUS, GRAS }

/**
 * @property size fields along each side of the map
 * @property maxStorm the wrong dig that ends the game
 * @property openWithoutOne fields that any two clues leave open at least, so that nobody can be skipped
 */
enum class Level(val label: String, val size: Int, val maxStorm: Int, val openWithoutOne: Int) {
    EASY("Leicht", 5, 4, 2),
    MEDIUM("Mittel", 6, 3, 3),
    HARD("Schwer", 7, 2, 4)
}

enum class Cipher { REVERSED, SHIFT_1, SHIFT_2, SHIFT_3, MORSE }

/**
 * One lost hiker on a square map. Three clues point at the hiker's field, and only all three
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
    val size: Int = sqrt(fields.size.toDouble()).roundToInt()
    val camp: Int = fields.indexOf(null)
    val ground: Terrain = requireNotNull(fields[target])
    val steps: Int = distance(camp, target)

    fun matchesDog(field: Int): Boolean = fields[field] == ground
    fun matchesGuide(field: Int): Boolean = field != camp && distance(camp, field) == steps
    fun matchesRadio(field: Int): Boolean = field != camp && neighbours(field).any { fields[it] == beside }

    private fun distance(a: Int, b: Int): Int = abs(a / size - b / size) + abs(a % size - b % size)

    fun neighbours(field: Int): List<Int> = listOfNotNull(
        (field - size).takeIf { it >= 0 },
        (field - 1).takeIf { field % size > 0 },
        (field + 1).takeIf { it % size > 0 },
        (field + size).takeIf { it < fields.size }
    )

    /** All three clues leave one field, any two at least [openWithoutOne]. */
    fun isFair(openWithoutOne: Int): Boolean {
        var all = 0
        var noRadio = 0
        var noGuide = 0
        var noDog = 0
        for (field in fields.indices) {
            val dog = matchesDog(field)
            val guide = matchesGuide(field)
            if (!dog && !guide) continue
            val radio = matchesRadio(field)
            if (dog && guide && radio) all++
            if (dog && guide) noRadio++
            if (dog && radio) noGuide++
            if (guide && radio) noDog++
        }
        return all == 1 && minOf(noRadio, noGuide, noDog) >= openWithoutOne
    }

    companion object {
        /** The last puzzle: every state of a game asks for it again, and the Tolino is slow. */
        @Volatile
        private var latest: Pair<Triple<Int, Level, Int>, Puzzle>? = null

        /** Solved step by step on the help pages: forest, two steps from the camp, beside a stream. */
        val EXAMPLE: Puzzle = Puzzle(
            fields = "WFHBG HWGWB GF.HF BHGFW FGWHB".filter { it != ' ' }.map { letter ->
                when (letter) {
                    'W' -> Terrain.WALD
                    'B' -> Terrain.BACH
                    'F' -> Terrain.FELS
                    'H' -> Terrain.HAUS
                    'G' -> Terrain.GRAS
                    else -> null
                }
            },
            target = 8,
            beside = Terrain.BACH,
            calculation = "5 − 3",
            cipher = Cipher.REVERSED
        )

        /** The same arguments always give the same puzzle, so a saved game needs only the seed. */
        fun create(seed: Int, level: Level, round: Int): Puzzle {
            val key = Triple(seed, level, round)
            latest?.let { (known, puzzle) -> if (known == key) return puzzle }
            return generate(seed, level, round).also { latest = key to it }
        }

        private fun generate(seed: Int, level: Level, round: Int): Puzzle {
            val random = Random(seed * 31 + round)
            val count = level.size * level.size
            while (true) {
                val fields = List(count - 1) { Terrain.values()[it % Terrain.values().size] }
                    .shuffled(random)
                    .toMutableList<Terrain?>()
                    .apply { add(random.nextInt(count), null) }
                val (target, beside) = findClues(fields, level, random) ?: continue
                val steps = Puzzle(fields, target, beside, "", cipher(level, round)).steps
                return Puzzle(fields, target, beside, calculation(steps, level, random), cipher(level, round))
            }
        }

        /** Same rule as [isFair], but on bit sets: a big map needs thousands of tries. */
        private fun findClues(fields: List<Terrain?>, level: Level, random: Random): Pair<Int, Terrain>? {
            val size = level.size
            val camp = fields.indexOf(null)
            val ground = LongArray(Terrain.values().size)
            val ring = LongArray(2 * size)
            var leftColumn = 0L
            for (field in fields.indices) {
                val bit = 1L shl field
                if (field % size == 0) leftColumn = leftColumn or bit
                val terrain = fields[field] ?: continue
                ground[terrain.ordinal] = ground[terrain.ordinal] or bit
                val steps = abs(field / size - camp / size) + abs(field % size - camp % size)
                ring[steps] = ring[steps] or bit
            }
            val land = ground.fold(0L) { all, some -> all or some }
            val besides = Terrain.values().toList().shuffled(random)
            for (target in fields.indices.shuffled(random)) {
                val dog = ground[(fields[target] ?: continue).ordinal]
                val guide = ring.first { it shr target and 1L == 1L }
                for (beside in besides) {
                    val g = ground[beside.ordinal]
                    val radio = land and
                        (g shl size or (g shr size) or (g shr 1 and (leftColumn shr 1).inv()) or (g shl 1 and leftColumn.inv()))
                    if (dog and guide and radio == 1L shl target &&
                        java.lang.Long.bitCount(dog and guide) >= level.openWithoutOne &&
                        java.lang.Long.bitCount(dog and radio) >= level.openWithoutOne &&
                        java.lang.Long.bitCount(guide and radio) >= level.openWithoutOne
                    ) return target to beside
                }
            }
            return null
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
        'A' to ".-", 'B' to "-...", 'C' to "-.-.", 'D' to "-..", 'E' to ".", 'F' to "..-.", 'G' to "--.",
        'H' to "....", 'L' to ".-..", 'R' to ".-.", 'S' to "...", 'U' to "..-", 'W' to ".--"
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
