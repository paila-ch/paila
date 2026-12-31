# Bergretter

Cooperative game for three children (about 5, 9 and 11) on the Tolino Vision 6. Its own app, `io.paila.bergretter`: offline, no permissions, black and white, no animation.

**Start:** five quick taps (within 3 s) on the date on the PAILA Zeitung start page. Holding the date for 3 s still opens the caregiver screen. Back: «Zurück zur Zeitung».

## Rules

Three hikers are lost on a map, one after the other. The Tolino goes around and each player alone sees one clue:

| Role | Clue | Skill |
|---|---|---|
| Barry | Picture of the terrain the hiker stands on | Remembering, no reading |
| Bergführer | Calculation; the result is the number of steps from the tent, never diagonal | Arithmetic |
| Funker | Coded word: terrain directly beside the hiker | Reversed, shifted letters or Morse |

Then they agree on a field and dig. Only all three clues together leave one field; any two leave several. Too many wrong digs in a game bring the storm and end it.

Each role has one joker per game: Barry drives back one storm cloud, the Bergführer rules out 8 wrong fields, the Funker shows all clues again. The level (`Level` in `Puzzle.kt`) changes the whole game:

| | Leicht | Mittel | Schwer |
|---|---|---|---|
| Map | 5×5 | 6×6 | 7×7 |
| The storm ends the game at wrong dig | 4 | 3 | 2 |
| Fields that any two clues leave at least | 2 | 3 | 4 |
| Arithmetic | minus | divided | times, then minus |
| Code | reversed, shifted by 1 | shifted by 1 or 2, Morse | Morse, shifted by 2 or 3 |

All terrain names have four different letters, so that the look of a coded word gives nothing away.

«So geht’s» on the title page explains this in five pages: the rules, one example solved clue by clue on a map (`Puzzle.EXAMPLE`), then the storm and the jokers.

«Menü» at the top left of every page of a running game opens the title page. The game waits there: «Weiterspielen» goes on, «Neu starten» begins a new game at the same level. After an interrupted clue, the hand-over page comes first, so that nobody else sees it.

## Code

- `android/bergretter-core`: rules, puzzles and drawing against the small `Pen` interface; plain JVM, no Android.
- `android/bergretter`: activity, view and `Canvas` pen.
- See every screen without a device: `BERGRETTER_PREVIEW=<existing folder> ./gradlew :bergretter-core:test`.
- A black page is shown briefly between pages, so that no E-Ink trace gives a clue away.
- The game is saved after every tap. Waking the Tolino leads back to the newspaper; the five taps continue the game. The screen stays on for 10 minutes after the last tap.
- Counts per day (games by level, won, lost, wrong digs, jokers, playing time, crashes) stay on the device. Only an app with the same signature can read them: PAILA Zeitung adds them to its own daily counters (`POST /usage` in `TOLINO_READER_SPEC.md`). No names and no answers.
