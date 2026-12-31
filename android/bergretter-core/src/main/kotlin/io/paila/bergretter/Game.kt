package io.paila.bergretter

import kotlin.random.Random

enum class Role(val label: String) { DOG("Barry"), GUIDE("Bergführer"), RADIO("Funker") }

/** Saved by position: add new ones at the end. The help pages follow each other in this order. */
enum class Phase {
    TITLE, PASS, CLUE, MAP, FOUND, WON, LOST,
    HELP_RULES, HELP_DOG, HELP_GUIDE, HELP_RADIO, HELP_STORM;

    val isHelp: Boolean get() = this >= HELP_RULES
    /** A running game, which the main menu can interrupt. */
    val isPlaying: Boolean get() = this in PASS..FOUND
}

sealed interface Action {
    data class Start(val level: Level) : Action
    data object Next : Action
    data class Select(val field: Int) : Action
    data object Dig : Action
    data class Joker(val role: Role) : Action
    data object ToTitle : Action
    /** To the title page; the running game waits there. */
    data object Menu : Action
    data object Resume : Action
    /** A new game at the level of the waiting one. */
    data object Restart : Action
    data object Help : Action
    /** One help page back. */
    data object Back : Action
    /** Handled by the app, not by the game. */
    data object Leave : Action
}

/** Whole state of a game. Fields and jokers are bit sets. */
data class Game(
    val phase: Phase = Phase.TITLE,
    val level: Level = Level.EASY,
    val seed: Int = 0,
    val round: Int = 0,
    val role: Role = Role.DOG,
    val storm: Int = 0,
    val jokersUsed: Int = 0,
    /** Fields dug without success. */
    val dug: Long = 0,
    /** Fields ruled out by the guide's binoculars. */
    val ruledOut: Long = 0,
    val selected: Int = -1,
    /** Where the game waiting behind the title page goes on. */
    val paused: Phase? = null
) {
    val puzzle: Puzzle get() = Puzzle.create(seed, level, round)

    fun isDug(field: Int): Boolean = dug shr field and 1L == 1L
    fun isRuledOut(field: Int): Boolean = ruledOut shr field and 1L == 1L
    fun isOpen(field: Int): Boolean = field != puzzle.camp && !isDug(field) && !isRuledOut(field)

    fun canUse(joker: Role): Boolean = phase == Phase.MAP && jokersUsed shr joker.ordinal and 1 == 0 &&
        // Barry can only drive a storm away once there is one.
        (joker != Role.DOG || storm > 0)

    /** Actions that do not fit the current phase change nothing, e.g. a second tap on slow E-Ink. */
    fun reduce(action: Action, newSeed: () -> Int): Game = when (action) {
        is Action.Start ->
            if (phase == Phase.TITLE) Game(Phase.PASS, action.level, newSeed()) else this
        Action.ToTitle -> Game()
        Action.Menu -> when {
            !phase.isPlaying -> this
            // Someone else may tap «Weiterspielen»: hand the Tolino over again before showing a clue.
            phase == Phase.CLUE -> copy(phase = Phase.TITLE, paused = Phase.PASS)
            else -> copy(phase = Phase.TITLE, paused = phase)
        }
        Action.Resume -> resumed() ?: this
        Action.Restart ->
            if (phase == Phase.TITLE && paused != null) Game(Phase.PASS, level, newSeed()) else this
        Action.Next -> next()
        Action.Help -> if (phase == Phase.TITLE) copy(phase = Phase.HELP_RULES) else this
        Action.Back -> when {
            phase == Phase.HELP_RULES -> copy(phase = Phase.TITLE)
            phase.isHelp -> copy(phase = Phase.values()[phase.ordinal - 1])
            else -> this
        }
        is Action.Select ->
            if (phase == Phase.MAP && action.field in puzzle.fields.indices && isOpen(action.field)) {
                copy(selected = action.field)
            } else {
                this
            }
        Action.Dig -> dig()
        is Action.Joker -> if (canUse(action.role)) useJoker(action.role) else this
        Action.Leave -> this
    }

    /** The waiting game, or null if there is none. */
    fun resumed(): Game? = if (phase == Phase.TITLE && paused != null) copy(phase = paused, paused = null) else null

    private fun next(): Game = when (phase) {
        Phase.PASS -> copy(phase = Phase.CLUE)
        Phase.CLUE ->
            if (role == Role.RADIO) copy(phase = Phase.MAP) else copy(phase = Phase.PASS, role = Role.values()[role.ordinal + 1])
        Phase.FOUND ->
            if (round == ROUNDS - 1) {
                copy(phase = Phase.WON)
            } else {
                copy(phase = Phase.PASS, round = round + 1, role = Role.DOG, dug = 0, ruledOut = 0, selected = -1)
            }
        Phase.WON, Phase.LOST -> Game()
        Phase.HELP_STORM -> copy(phase = Phase.TITLE)
        Phase.HELP_RULES, Phase.HELP_DOG, Phase.HELP_GUIDE, Phase.HELP_RADIO ->
            copy(phase = Phase.values()[phase.ordinal + 1])
        Phase.TITLE, Phase.MAP -> this
    }

    private fun dig(): Game = when {
        phase != Phase.MAP || selected < 0 -> this
        selected == puzzle.target -> copy(phase = Phase.FOUND)
        else -> copy(
            phase = if (storm + 1 >= level.maxStorm) Phase.LOST else Phase.MAP,
            storm = storm + 1,
            dug = dug or (1L shl selected),
            selected = -1
        )
    }

    private fun useJoker(joker: Role): Game {
        val used = copy(jokersUsed = jokersUsed or (1 shl joker.ordinal))
        return when (joker) {
            Role.DOG -> used.copy(storm = storm - 1)
            Role.GUIDE -> {
                val gone = puzzle.fields.indices
                    .filter { isOpen(it) && it != puzzle.target }
                    .shuffled(Random(seed + round))
                    .take(BINOCULAR_FIELDS)
                    .fold(0L) { set, field -> set or (1L shl field) }
                val keep = selected >= 0 && gone shr selected and 1L == 0L
                used.copy(ruledOut = ruledOut or gone, selected = if (keep) selected else -1)
            }
            Role.RADIO -> used.copy(phase = Phase.PASS, role = Role.DOG)
        }
    }

    fun save(): String =
        listOf<Any>(SAVE_VERSION, phase.ordinal, level.ordinal, seed, round, role.ordinal, storm, jokersUsed, dug, ruledOut, selected, paused?.ordinal ?: -1)
            .joinToString(",")

    companion object {
        const val ROUNDS = 3
        /** 2: maps by level; the same seed gave another map before, so older games start over. */
        private const val SAVE_VERSION = 2
        const val BINOCULAR_FIELDS = 8

        /** Anything unreadable starts at the title. */
        fun load(text: String?): Game {
            val v = text?.split(",")?.map { it.toLongOrNull() ?: return Game() } ?: return Game()
            if (v.size != 12 || v[0] != SAVE_VERSION.toLong()) return Game()
            fun int(index: Int) = v[index].toInt()
            val level = Level.values().getOrNull(int(2)) ?: return Game()
            val fields = level.size * level.size
            val allFields = (1L shl fields) - 1
            if (v[4] !in 0 until ROUNDS || v[6] !in 0..level.maxStorm || v[7] !in 0..7 ||
                v[8] !in 0..allFields || v[9] !in 0..allFields || v[10] !in -1 until fields
            ) return Game()
            return Game(
                phase = Phase.values().getOrNull(int(1)) ?: return Game(),
                level = level,
                seed = int(3),
                round = int(4),
                role = Role.values().getOrNull(int(5)) ?: return Game(),
                storm = int(6),
                jokersUsed = int(7),
                dug = v[8],
                ruledOut = v[9],
                selected = int(10),
                paused = Phase.values().getOrNull(int(11))?.takeIf { it.isPlaying }
            )
        }
    }
}
