package io.paila.bergretter

import java.io.File
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BergretterTest {
    private fun start(level: Level = Level.EASY, seed: Int = 7) = Game().reduce(Action.Start(level)) { seed }
    private fun Game.then(vararg actions: Action) = actions.fold(this) { g, a -> g.reduce(a) { error("no new seed") } }
    private fun Game.toMap(): Game { var g = this; while (g.phase != Phase.MAP) g = g.then(Action.Next); return g }
    private fun Game.wrongField() = puzzle.fields.indices.first { isOpen(it) && it != puzzle.target }
    private fun Game.digWrong() = then(Action.Select(wrongField()), Action.Dig)
    private fun Game.digRight() = then(Action.Select(puzzle.target), Action.Dig)

    @Test
    fun `every puzzle needs all three clues and calculates to the right distance`() {
        for (level in Level.values()) for (seed in 0 until 300) for (round in 0 until Game.ROUNDS) {
            val puzzle = Puzzle.create(seed, level, round)
            assertTrue("$level $seed $round", puzzle.isFair(level.openWithoutOne))
            assertEquals(level.size * level.size, puzzle.fields.size)
            assertEquals(1, puzzle.fields.count { it == null })
            val n = Regex("\\d+").findAll(puzzle.calculation).map { it.value.toInt() }.toList()
            val result = when (level) {
                Level.EASY -> n[0] - n[1]
                Level.MEDIUM -> { assertEquals(0, n[0] % n[1]); n[0] / n[1] }
                Level.HARD -> n[0] * n[1] - n[2]
            }
            assertEquals(puzzle.steps, result)
        }
    }

    @Test
    fun `codes can be read back`() {
        assertEquals(listOf("H", "C", "A", "B"), Codes.encode("BACH", Cipher.REVERSED))
        assertEquals(listOf("X", "B", "M", "E"), Codes.encode("WALD", Cipher.SHIFT_1))
        assertEquals(listOf("Z", "D", "O", "G"), Codes.encode("WALD", Cipher.SHIFT_3))
        for (terrain in Terrain.values()) {
            val back = Codes.encode(terrain.name, Cipher.MORSE).map { sign -> Codes.MORSE.entries.single { it.value == sign }.key }
            assertEquals(terrain.name, back.joinToString(""))
        }
    }

    @Test
    fun `the example narrows down as the help pages say`() {
        val puzzle = Puzzle.EXAMPLE
        val fields = puzzle.fields.indices
        assertTrue(puzzle.isFair(2))
        assertEquals(12, puzzle.camp)
        assertEquals("5 − 3" to 2, puzzle.calculation to puzzle.steps)
        assertEquals(Terrain.WALD, puzzle.ground)
        assertEquals(5, fields.count { puzzle.matchesDog(it) })
        assertEquals(3, fields.count { puzzle.matchesDog(it) && puzzle.matchesGuide(it) })
        assertEquals(
            listOf(puzzle.target),
            fields.filter { puzzle.matchesDog(it) && puzzle.matchesGuide(it) && puzzle.matchesRadio(it) }
        )
    }

    @Test
    fun `help leads through its pages and back to the title`() {
        val help = Phase.values().filter { it.isHelp }
        var game = Game().then(Action.Help)
        for (phase in help) {
            assertEquals(phase, game.phase)
            assertEquals(game, Game.load(game.save()))
            assertEquals(emptyMap<String, Int>(), GameStats.changes(game, game.then(Action.Next)))
            game = game.then(Action.Next)
        }
        assertEquals(Game(), game)
        game = Game(phase = help.last())
        repeat(help.size) { game = game.then(Action.Back) }
        assertEquals(Game(), game)
        val map = start().toMap()
        assertEquals(map, map.then(Action.Help, Action.Back))
    }

    @Test
    fun `the menu keeps the game, resumes it and restarts it`() {
        val map = start(Level.HARD).toMap().digWrong()
        for (game in listOf(start(), map, map.then(Action.Select(map.wrongField())), map.digRight())) {
            val menu = game.then(Action.Menu)
            assertEquals(Phase.TITLE, menu.phase)
            assertEquals(menu, Game.load(menu.save()))
            assertEquals(game, menu.then(Action.Resume))
            assertEquals(menu, menu.then(Action.Help, Action.Back))
            assertEquals(emptyMap<String, Int>(), GameStats.changes(menu, menu.then(Action.Resume)))
            val again = menu.reduce(Action.Restart) { 99 }
            assertEquals(start(game.level, 99), again)
            assertEquals(mapOf("game." + game.level.name.lowercase() to 1), GameStats.changes(menu, again))
            assertEquals(start(Level.MEDIUM, 5), menu.reduce(Action.Start(Level.MEDIUM)) { 5 })
        }
        // A clue is never shown to whoever resumes the game.
        val pass = start()
        assertEquals(pass, pass.then(Action.Next, Action.Menu, Action.Resume))
        for (game in listOf(Game(), start().copy(phase = Phase.WON))) {
            assertEquals(game, game.then(Action.Menu, Action.Resume, Action.Restart))
        }
    }

    @Test
    fun `the storm comes sooner on harder levels`() {
        for (level in Level.values()) {
            var game = start(level).toMap()
            repeat(level.maxStorm - 1) { game = game.digWrong() }
            assertEquals(Phase.MAP, game.phase)
            assertEquals(Phase.LOST, game.digWrong().phase)
            assertEquals(game.digWrong(), Game.load(game.digWrong().save()))
        }
    }

    @Test
    fun `coded words give nothing away by their looks`() {
        assertEquals(setOf(4), Terrain.values().map { it.name.length }.toSet())
        for (terrain in Terrain.values()) assertEquals(4, terrain.name.toSet().size)
    }

    @Test
    fun `the last field of the big map can be dug and saved`() {
        val map = start(Level.HARD).toMap()
        val last = map.puzzle.fields.lastIndex
        val game = map.copy(dug = 1L shl last, ruledOut = 1L shl last - 1)
        assertFalse(game.isOpen(last))
        assertEquals(game, Game.load(game.save()))
    }

    @Test
    fun `everyone looks once, then three finds win`() {
        var game = start()
        for (role in Role.values()) {
            assertEquals(Phase.PASS to role, game.phase to game.role)
            game = game.then(Action.Next)
            assertEquals(Phase.CLUE to role, game.phase to game.role)
            game = game.then(Action.Next)
        }
        assertEquals(Phase.MAP, game.phase)
        repeat(Game.ROUNDS) { round ->
            game = game.toMap()
            assertEquals(round, game.round)
            game = game.digRight()
            assertEquals(Phase.FOUND, game.phase)
            game = game.then(Action.Next)
        }
        assertEquals(Phase.WON, game.phase)
    }

    @Test
    fun `the last wrong dig loses and the storm stays between hikers`() {
        var game = start().toMap().digWrong().digWrong()
        assertEquals(2, game.storm)
        game = game.digRight().then(Action.Next).toMap()
        assertEquals(2, game.storm)
        assertEquals(0, game.dug)
        game = game.digWrong()
        assertEquals(Phase.MAP, game.phase)
        assertEquals(Phase.LOST, game.digWrong().phase)
    }

    @Test
    fun `jokers work once each`() {
        val fresh = start().toMap()
        assertFalse(fresh.canUse(Role.DOG))
        val calm = fresh.digWrong().then(Action.Joker(Role.DOG))
        assertEquals(0, calm.storm)
        assertFalse(calm.digWrong().canUse(Role.DOG))

        val seen = fresh.then(Action.Select(fresh.wrongField()), Action.Joker(Role.GUIDE))
        assertEquals(Game.BINOCULAR_FIELDS, java.lang.Long.bitCount(seen.ruledOut))
        assertTrue(seen.isOpen(seen.puzzle.target))
        assertTrue(seen.selected < 0 || seen.isOpen(seen.selected))
        assertEquals(seen, seen.then(Action.Joker(Role.GUIDE)))

        val again = fresh.then(Action.Joker(Role.RADIO))
        assertEquals(Phase.PASS to Role.DOG, again.phase to again.role)
        assertFalse(again.toMap().canUse(Role.RADIO))
    }

    @Test
    fun `a game is counted without a trace of who played`() {
        val total = mutableMapOf<String, Int>()
        var game = Game()
        fun play(action: Action) {
            val next = game.reduce(action) { 7 }
            GameStats.changes(game, next).forEach { (name, n) -> total[name] = (total[name] ?: 0) + n }
            game = next
        }
        play(Action.Start(Level.MEDIUM))
        while (game.phase != Phase.WON) {
            if (game.phase != Phase.MAP) { play(Action.Next); continue }
            if (game.round == 0) {
                play(Action.Select(game.wrongField())); play(Action.Dig); play(Action.Joker(Role.DOG))
            }
            play(Action.Select(game.puzzle.target)); play(Action.Dig)
        }
        play(Action.ToTitle)
        assertEquals(mapOf("game.medium" to 1, "game.wrong" to 1, "game.joker" to 1, "game.won" to 1), total)
    }

    @Test
    fun `taps that do not fit change nothing`() {
        val map = start().toMap()
        assertEquals(map, map.then(Action.Dig))
        assertEquals(map, map.then(Action.Next))
        assertEquals(map, map.then(Action.Select(map.puzzle.camp)))
        val dug = map.digWrong()
        val field = java.lang.Long.numberOfTrailingZeros(dug.dug)
        assertEquals(dug, dug.then(Action.Select(field), Action.Dig))
    }

    @Test
    fun `saved games come back and damaged ones start over`() {
        val game = start(Level.HARD, -123456).toMap().digWrong().then(Action.Joker(Role.GUIDE))
        assertEquals(game, Game.load(game.save()))
        assertEquals(game.puzzle.target, Game.load(game.save()).puzzle.target)
        for (bad in listOf(null, "", "x", "1,2", "1,3,0,7,0,0,0,0,0,0,-1", "1,3,0,7,0,0,0,0,0,0,-1,-1", "2,99,0,0,0,0,0,0,0,0,-1,-1", "2,3,0,0,9,0,0,0,0,0,-1,-1", "2,3,0,0,0,0,0,0,0,0,25,-1", "2,3,2,0,0,0,3,0,0,0,-1,-1")) {
            assertEquals(bad, Game(), Game.load(bad))
        }
    }

    @Test
    fun `screens fit the page, keep the return button free and cover no other button`() {
        val preview = System.getenv("BERGRETTER_PREVIEW")?.takeIf { it.isNotBlank() }?.let(::File)
        fun check(name: String, game: Game) {
            val pen = AwtPen()
            val hits = Screens(pen).draw(game)
            assertEquals(name, emptyList<String>(), pen.clipped)
            assertTrue(name, hits.isNotEmpty())
            for ((i, a) in hits.withIndex()) {
                for ((left, right, y) in pen.texts) {
                    val inside = y > a.y && y < a.y + a.h && left < a.x + a.w && right > a.x
                    if (inside) assertTrue("$name: label leaves $a", left >= a.x + 4 && right <= a.x + a.w - 4)
                }
                assertTrue("$name $a", a.x >= 0 && (a.y >= 100 || a.action == Action.Menu && a.y >= 0 && a.x + a.w <= 170) && a.x + a.w <= Screens.WIDTH && a.y + a.h <= Screens.HEIGHT)
                assertTrue("$name $a", a.w >= 64 && a.h >= 64)
                for (b in hits.drop(i + 1)) {
                    assertFalse("$name $a $b", a.x < b.x + b.w && b.x < a.x + a.w && a.y < b.y + b.h && b.y < a.y + a.h)
                }
            }
            preview?.let { ImageIO.write(pen.image, "png", File(it, "$name.png")) }
        }
        check("01-title", Game())
        for (level in Level.values()) check("01-paused-$level", start(level).then(Action.Menu))
        for (phase in Phase.values().filter { it.isHelp }) check("02-$phase", Game(phase = phase))
        for (level in Level.values()) for (round in 0 until Game.ROUNDS) {
            val game = start(level).copy(round = round)
            for (role in Role.values()) {
                check("pass-$level-$round-$role", game.copy(role = role))
                check("clue-$level-$round-$role", game.copy(role = role, phase = Phase.CLUE))
            }
            val map = game.toMap()
            check("map-$level-$round", map)
            val used = map.digWrong().then(Action.Joker(Role.GUIDE))
            check("used-$level-$round", used.then(Action.Select(used.puzzle.target)))
            check("found-$level-$round", map.digRight())
            check("lost-$level-$round", game.copy(phase = Phase.LOST))
        }
        check("won", start().copy(phase = Phase.WON))
    }
}
