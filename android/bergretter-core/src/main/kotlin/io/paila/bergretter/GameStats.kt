package io.paila.bergretter

/** What an action adds to the counters of the day; names as in `brain/src/tolino-usage.mjs`. */
object GameStats {
    fun changes(before: Game, after: Game): Map<String, Int> = buildMap {
        // Going on with a waiting game is not a new one.
        if (before.phase == Phase.TITLE && after.phase == Phase.PASS && after != before.resumed()) put("game." + after.level.name.lowercase(), 1)
        if (before.phase != after.phase) {
            if (after.phase == Phase.WON) put("game.won", 1)
            if (after.phase == Phase.LOST) put("game.lost", 1)
        }
        if (after.storm > before.storm) put("game.wrong", 1)
        if (Integer.bitCount(after.jokersUsed) > Integer.bitCount(before.jokersUsed)) put("game.joker", 1)
    }
}
