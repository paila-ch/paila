package io.paila.bergretter

import io.paila.bergretter.Ink.BLACK
import io.paila.bergretter.Ink.GRAY
import io.paila.bergretter.Ink.WHITE

data class Hit(val x: Float, val y: Float, val w: Float, val h: Float, val action: Action) {
    fun contains(px: Float, py: Float): Boolean = px >= x && px < x + w && py >= y && py < y + h
}

/**
 * Draws a game on a [WIDTH] × [HEIGHT] page (the Tolino Vision 6 in dp) and returns its touch areas.
 * «Menü» is at the top left of a running game. The top right stays free: the newspaper app floats «Zurück zur Zeitung» there.
 */
class Screens(private val pen: Pen) {
    private val pictures = Pictures(pen)
    private val hits = mutableListOf<Hit>()

    fun draw(game: Game): List<Hit> {
        hits.clear()
        pen.rect(0f, 0f, WIDTH, HEIGHT, WHITE)
        when (game.phase) {
            Phase.TITLE -> if (game.paused == null) title() else pausedTitle(game)
            Phase.PASS -> pass(game)
            Phase.CLUE -> when (game.role) {
                Role.DOG -> dogClue(game.puzzle)
                Role.GUIDE -> guideClue(game.puzzle)
                Role.RADIO -> radioClue(game.puzzle)
            }
            Phase.MAP -> map(game)
            Phase.FOUND -> found(game)
            Phase.WON -> won()
            Phase.LOST -> lost(game)
            Phase.HELP_RULES -> helpRules()
            Phase.HELP_DOG -> helpDog()
            Phase.HELP_GUIDE -> helpGuide()
            Phase.HELP_RADIO -> helpRadio()
            Phase.HELP_STORM -> helpStorm()
        }
        if (game.phase.isPlaying) button("Menü", 20f, 18f, 150f, 72f, Action.Menu, size = 30f)
        return hits.toList()
    }

    private fun title() {
        pictures.mountain(MID, 205f, 520f)
        text("Bergretter", 385f, 66f, bold = true)
        text("Drei Wanderer sind verschollen.", 435f, 28f)
        text("Findet sie zusammen, bevor der Sturm kommt!", 472f, 28f)
        Level.values().forEachIndexed { index, level ->
            button(level.label, 137f, 510f + index * 94f, 400f, 80f, Action.Start(level), size = 36f)
        }
        titleButtons()
    }

    /** The main menu while a game waits. */
    private fun pausedTitle(game: Game) {
        pictures.mountain(MID, 180f, 400f)
        text("Bergretter", 325f, 60f, bold = true)
        text("Euer Spiel wartet: ${game.level.label}, Wanderer ${game.round + 1} von ${Game.ROUNDS}", 372f, 28f)
        button("Weiterspielen", 97f, 400f, 480f, 104f, Action.Resume, size = 42f)
        button("Neu starten", 97f, 522f, 480f, 80f, Action.Restart, size = 34f)
        text("Oder ein neues Spiel:", 668f, 28f)
        Level.values().forEachIndexed { index, level ->
            button(level.label, 57f + index * 190f, 690f, 180f, 80f, Action.Start(level), size = 32f)
        }
        titleButtons()
    }

    private fun titleButtons() {
        button("So geht’s", 57f, 812f, 270f, 64f, Action.Help, size = 30f)
        button("Zurück zur Zeitung", 347f, 812f, 270f, 64f, Action.Leave, size = 24f, bold = false)
    }

    private fun helpRules() {
        text("So geht’s", 165f, 54f, bold = true)
        text("Findet drei Wanderer. Das geht nur zusammen!", 215f, 28f)
        Role.values().forEachIndexed { index, role ->
            val x = MID + (index - 1) * 200f
            pictures.role(role, x, 315f, 130f)
            pen.text(role.label, x, 415f, 28f, BLACK, true)
        }
        listOf(
            "1." to listOf("Gebt den Tolino reihum."),
            "2." to listOf("Jeder schaut allein seinen Hinweis an", "und merkt ihn sich."),
            "3." to listOf("Redet miteinander: Welches Feld", "passt zu allen drei Hinweisen?"),
            "4." to listOf("Tippt auf das Feld und grabt.")
        ).fold(480f) { y, (number, lines) ->
            leftText(number, 57f, y, 30f, bold = true)
            lines.forEachIndexed { index, line -> leftText(line, 102f, y + index * 36f, 30f) }
            y + lines.size * 36f + 14f
        }
        helpButtons("Zum Beispiel")
    }

    private fun helpDog() {
        pictures.role(Role.DOG, 90f, 90f, 120f)
        pictures.terrain(Puzzle.EXAMPLE.ground, 230f, 90f, 100f)
        text("Beispiel: Barry riecht Wald.", 195f, 34f, bold = true)
        text("Der Wanderer steht also auf einem Waldfeld.", 235f, 28f)
        helpMap { Puzzle.EXAMPLE.matchesDog(it) }
        text("5 Felder passen. Das reicht noch nicht.", 710f, 30f)
        helpButtons("Weiter")
    }

    private fun helpGuide() {
        val puzzle = Puzzle.EXAMPLE
        pictures.role(Role.GUIDE, 90f, 90f, 120f)
        pen.text("${puzzle.calculation} = ${puzzle.steps}", 265f, 105f, 42f, BLACK, true)
        text("Der Bergführer rechnet: 2 Schritte vom Zelt.", 195f, 34f, bold = true)
        text("Nach oben, unten, links, rechts. Nie schräg!", 235f, 28f)
        helpMap { puzzle.matchesDog(it) && puzzle.matchesGuide(it) }
        text("Jetzt passen noch 3 Felder.", 710f, 30f)
        helpButtons("Weiter")
    }

    private fun helpRadio() {
        val puzzle = Puzzle.EXAMPLE
        val code = Codes.encode(puzzle.beside.name, puzzle.cipher).joinToString("")
        pictures.role(Role.RADIO, 90f, 90f, 120f)
        pen.text("$code = ${puzzle.beside.name}", 275f, 105f, 32f, BLACK, true)
        text("Der Funker liest rückwärts: BACH.", 195f, 34f, bold = true)
        text("Direkt neben dem Wanderer ist ein Bach.", 235f, 28f)
        helpMap(marked = puzzle.target) {
            puzzle.matchesDog(it) && puzzle.matchesGuide(it) && puzzle.matchesRadio(it)
        }
        text("Nur 1 Feld passt zu allen drei: Hier graben!", 710f, 30f, bold = true)
        helpButtons("Weiter")
    }

    private fun helpStorm() {
        text("Gut zu wissen", 165f, 50f, bold = true)
        pictures.storm(110f, 265f, 110f, BLACK)
        leftText("Falsch gegraben? Der Sturm kommt!", 190f, 225f, 28f, bold = true)
        Level.values().forEachIndexed { index, level ->
            leftText("${level.label}: Beim ${level.maxStorm}. Mal ist Schluss.", 190f, 262f + index * 34f, 27f)
        }
        text("Diese Hilfen gibt es je 1-mal pro Spiel:", 400f, 30f, bold = true)
        listOf(
            Triple(Role.DOG, "Sturm weg", "Barry vertreibt 1 Sturmwolke."),
            Triple(Role.GUIDE, "Fernglas", "${Game.BINOCULAR_FIELDS} falsche Felder fallen weg."),
            Triple(Role.RADIO, "Alles nochmal", "Ihr seht alle Hinweise nochmal.")
        ).forEachIndexed { index, (role, name, effect) ->
            val y = 480f + index * 108f
            pictures.role(role, 110f, y, 90f)
            leftText(name, 190f, y - 6f, 30f, bold = true)
            leftText(effect, 190f, y + 32f, 28f)
        }
        helpButtons("Los geht’s!")
    }

    /** The example map; fields that no longer fit are crossed out. */
    private fun helpMap(marked: Int = -1, fits: (Int) -> Boolean) {
        for (field in Puzzle.EXAMPLE.fields.indices) {
            val x = MID + (field % Puzzle.EXAMPLE.size - Puzzle.EXAMPLE.size / 2f) * HELP_CELL
            val y = 262f + field / Puzzle.EXAMPLE.size * HELP_CELL
            mapField(Puzzle.EXAMPLE.fields[field], x, y, HELP_CELL, fits(field), field == marked)
        }
    }

    private fun helpButtons(next: String) {
        button("Zurück", 57f, 765f, 190f, 90f, Action.Back, size = 30f, bold = false)
        button(next, 267f, 765f, 350f, 90f, Action.Next, size = 36f)
    }

    private fun pass(game: Game) {
        text("Wanderer ${game.round + 1} von ${Game.ROUNDS}", 150f, 28f)
        pictures.role(game.role, MID, 360f, 330f)
        text(game.role.label, 610f, 60f, bold = true)
        text("Nur du darfst jetzt schauen!", 660f, 30f)
        button("Ich bin bereit", 137f, 710f, 400f, 110f, Action.Next, size = 38f)
    }

    /** No text needed: the youngest looks for this picture on the map later. */
    private fun dogClue(puzzle: Puzzle) {
        pictures.role(Role.DOG, 250f, 90f, 120f)
        text("Barry riecht:", 195f, 34f, bold = true)
        frame(147f, 230f, 380f, 380f, 5f)
        pictures.terrain(puzzle.ground, MID, 420f, 320f)
        text("Merk dir das Bild!", 665f, 34f)
        button("Gemerkt", 137f, 710f, 400f, 110f, Action.Next, size = 38f)
    }

    private fun guideClue(puzzle: Puzzle) {
        pictures.role(Role.GUIDE, 250f, 90f, 120f)
        text("So viele Schritte vom Zelt entfernt:", 215f, 32f, bold = true)
        frame(97f, 250f, 480f, 150f, 5f)
        text("${puzzle.calculation} = ?", 348f, 62f, bold = true)
        text("Schritte gehen nach oben, unten,", 460f, 28f)
        text("links und rechts. Nie schräg!", 496f, 28f)
        // Example: three steps.
        val size = 58f
        val left = MID - 1.5f * size
        for (row in 0..1) for (column in 0..2) frame(left + column * size, 525f + row * size, size, size, 2f)
        pictures.camp(left + size / 2, 525f + size * 1.5f, size * 0.8f)
        for ((index, cell) in listOf(1 to 1, 2 to 1, 2 to 0).withIndex()) {
            pen.text("${index + 1}", left + (cell.first + 0.5f) * size, 525f + (cell.second + 0.5f) * size + 11f, 32f, BLACK, true)
        }
        text("Rechne und merk dir die Zahl!", 685f, 32f)
        button("Gemerkt", 137f, 710f, 400f, 110f, Action.Next, size = 38f)
    }

    private fun radioClue(puzzle: Puzzle) {
        pictures.role(Role.RADIO, 250f, 90f, 120f)
        text("Direkt neben dem Wanderer ist:", 200f, 32f, bold = true)
        frame(57f, 225f, 560f, 130f, 5f)
        val code = Codes.encode(puzzle.beside.name, puzzle.cipher)
        if (puzzle.cipher == Cipher.MORSE) morseWord(code, 290f) else text(code.joinToString(" "), 312f, 66f, bold = true)
        when (puzzle.cipher) {
            Cipher.REVERSED -> {
                text("Der Funkspruch kam verkehrt herum an.", 430f, 30f)
                text("Beispiel: G R E B heisst BERG.", 480f, 30f)
            }
            Cipher.MORSE -> {
                text("Morse: kurz und lang", 405f, 30f)
                Codes.MORSE.entries.forEachIndexed { index, (letter, signs) ->
                    val x = 37f + index % 4 * 156f
                    val y = 452f + index / 4 * 48f
                    pen.text("$letter", x + 15f, y + 12f, 36f, BLACK, true)
                    morse(signs, x + 42f, y, 8f)
                }
            }
            else -> {
                val shift = Codes.shiftOf(puzzle.cipher)
                val letters = if (shift == 1) "einen Buchstaben" else "$shift Buchstaben"
                text("Jeder Buchstabe ist $letters zu weit.", 410f, 30f)
                text("Geh im Alphabet $shift zurück:", 450f, 30f)
                text("A B C D E F G H I J K L M", 505f, 32f, bold = true)
                text("N O P Q R S T U V W X Y Z", 550f, 32f, bold = true)
                text("Beispiel: ${Codes.encode("BERG", puzzle.cipher).joinToString(" ")} heisst BERG.", 600f, 28f)
            }
        }
        text("Neben heisst: oben, unten, links oder rechts.", 650f, 26f)
        text("Merk dir das Wort!", 690f, 32f)
        button("Gemerkt", 137f, 710f, 400f, 110f, Action.Next, size = 38f)
    }

    private fun map(game: Game) {
        val puzzle = game.puzzle
        for (i in 0 until game.level.maxStorm) {
            pictures.storm(105f + i * 62f, 143f, 56f, if (i < game.storm) BLACK else GRAY)
        }
        for (i in 0 until Game.ROUNDS) {
            pictures.hiker(470f + i * 52f, 143f, 60f, if (i < game.round) BLACK else GRAY)
        }
        val cell = (MAP / puzzle.size).toInt().toFloat()
        val left = MID - cell * puzzle.size / 2
        for (field in puzzle.fields.indices) {
            val x = left + field % puzzle.size * cell
            val y = MAP_Y + field / puzzle.size * cell
            mapField(puzzle.fields[field], x, y, cell, game.isOpen(field), field == game.selected)
            if (game.isOpen(field)) hits += Hit(x, y, cell, cell, Action.Select(field))
        }
        val hint = when {
            game.selected >= 0 -> "Seid ihr euch alle einig?"
            game.dug != 0L -> "Hier war niemand. Der Sturm kommt näher!"
            else -> "Redet miteinander: Wo ist der Wanderer?"
        }
        text(hint, 718f, 27f)
        button("Hier graben!", 137f, 732f, 400f, 68f, Action.Dig, size = 36f, enabled = game.selected >= 0)
        listOf(Role.DOG to "Sturm weg", Role.GUIDE to "Fernglas", Role.RADIO to "Alles nochmal").forEachIndexed { index, (role, label) ->
            joker(role, label, 12f + index * 220f, game.canUse(role))
        }
    }

    private fun mapField(terrain: Terrain?, x: Float, y: Float, size: Float, open: Boolean, marked: Boolean) {
        frame(x, y, size, size, 2f)
        val cx = x + size / 2
        val cy = y + size / 2
        when {
            terrain == null -> pictures.camp(cx, cy, size * 0.74f)
            open -> pictures.terrain(terrain, cx, cy, size * 0.66f)
            else -> {
                pictures.fadedTerrain(terrain, cx, cy, size * 0.66f)
                pictures.cross(cx, cy, size, 5f)
            }
        }
        if (marked) frame(x + 2f, y + 2f, size - 4f, size - 4f, 9f)
    }

    private fun joker(role: Role, label: String, x: Float, enabled: Boolean) {
        frame(x, 814f, 210f, 72f, 2f, if (enabled) BLACK else GRAY)
        if (enabled) {
            pictures.role(role, x + 36f, 850f, 56f)
            pen.text(label, x + 134f, 857f, fit(label, 20f, true, 138f), BLACK, true)
            hits += Hit(x, 814f, 210f, 72f, Action.Joker(role))
        } else {
            pen.text(label, x + 105f, 857f, 20f, GRAY, true)
        }
    }

    private fun found(game: Game) {
        pictures.hiker(MID - 110f, 330f, 280f)
        pictures.role(Role.DOG, MID + 120f, 370f, 220f)
        text("Gefunden!", 580f, 66f, bold = true)
        val left = Game.ROUNDS - 1 - game.round
        text(
            when (left) {
                0 -> "Das war der letzte Wanderer!"
                1 -> "Noch 1 Wanderer wartet auf euch."
                else -> "Noch $left Wanderer warten auf euch."
            },
            640f, 30f
        )
        button("Weiter", 137f, 710f, 400f, 110f, Action.Next, size = 38f)
    }

    private fun won() {
        pictures.mountain(MID, 230f, 460f)
        for (i in 0 until Game.ROUNDS) pictures.hiker(MID + (i - 1) * 130f, 420f, 130f)
        text("Alle gerettet!", 575f, 66f, bold = true)
        text("Ihr seid ein super Team.", 630f, 32f)
        button("Nochmal spielen", 137f, 710f, 400f, 110f, Action.ToTitle, size = 38f)
    }

    private fun lost(game: Game) {
        pictures.storm(MID, 260f, 260f, BLACK)
        text("Der Sturm ist da!", 480f, 60f, bold = true)
        text("Alle sind sicher in der Hütte.", 535f, 30f)
        val saved = game.round
        text(if (saved == 1) "Ihr habt 1 Wanderer gefunden." else "Ihr habt $saved Wanderer gefunden.", 580f, 30f)
        text("Morgen sucht ihr weiter.", 625f, 30f)
        button("Nochmal versuchen", 137f, 710f, 400f, 110f, Action.ToTitle, size = 36f)
    }

    private fun morseWord(code: List<String>, y: Float) {
        val unit = 13f
        val gap = unit * 3.5f
        var x = MID - (code.sumOf { morseWidth(it, unit).toDouble() }.toFloat() + gap * (code.size - 1)) / 2
        code.forEachIndexed { index, signs ->
            morse(signs, x, y, unit)
            x += morseWidth(signs, unit) + gap
            if (index < code.size - 1) pen.line(x - gap / 2, y - 32f, x - gap / 2, y + 32f, 3f, GRAY)
        }
    }

    private fun morseWidth(signs: String, unit: Float): Float =
        signs.sumOf { if (it == '.') 1.0 else 3.0 }.toFloat() * unit + (signs.length - 1) * unit

    private fun morse(signs: String, left: Float, y: Float, unit: Float) {
        var x = left
        for (sign in signs) {
            val w = if (sign == '.') unit else unit * 3
            if (sign == '.') pen.circle(x + unit / 2, y, unit * 0.6f, BLACK) else pen.rect(x, y - unit / 2, w, unit, BLACK)
            x += w + unit
        }
    }

    private fun text(text: String, y: Float, size: Float, bold: Boolean = false) =
        pen.text(text, MID, y, fit(text, size, bold, WIDTH - 40f), BLACK, bold)

    private fun leftText(text: String, left: Float, y: Float, size: Float, bold: Boolean = false) {
        val fitted = fit(text, size, bold, WIDTH - 20f - left)
        pen.text(text, left + pen.textWidth(text, fitted, bold) / 2, y, fitted, BLACK, bold)
    }

    /** The device's font may be wider than expected; shrinking beats running off the page. */
    private fun fit(text: String, size: Float, bold: Boolean, room: Float): Float =
        minOf(1f, room / pen.textWidth(text, size, bold)) * size

    private fun button(
        label: String, x: Float, y: Float, w: Float, h: Float, action: Action,
        size: Float, bold: Boolean = true, enabled: Boolean = true
    ) {
        val ink = if (enabled) BLACK else GRAY
        frame(x, y, w, h, 4f, ink)
        pen.text(label, x + w / 2, y + h / 2 + size * 0.35f, fit(label, size, bold, w - 24f), ink, bold)
        if (enabled) hits += Hit(x, y, w, h, action)
    }

    private fun frame(x: Float, y: Float, w: Float, h: Float, line: Float, ink: Ink = BLACK) {
        pen.rect(x, y, w, line, ink)
        pen.rect(x, y + h - line, w, line, ink)
        pen.rect(x, y, line, h, ink)
        pen.rect(x + w - line, y, line, h, ink)
    }

    companion object {
        const val WIDTH = 674f
        const val HEIGHT = 896f
        private const val MID = WIDTH / 2
        /** Side of the whole map; seven fields are still wide enough for a finger. */
        private const val MAP = 500f
        private const val HELP_CELL = 82f
        private const val MAP_Y = 188f
    }
}
