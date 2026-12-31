package io.paila.bergretter

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import kotlin.random.Random

class GameActivity : Activity() {
    private lateinit var view: GameView
    private lateinit var counts: GameCounts
    private var lastTapMs = 0L
    private val letSleep = Runnable { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getPreferences(MODE_PRIVATE)
        counts = GameCounts(this)
        val system = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            counts.add(mapOf("game.crash" to 1))
            system?.uncaughtException(thread, error)
        }
        view = GameView(this, Game.load(prefs.getString(KEY_GAME, null))) { action ->
            stayAwake()
            if (action == Action.Leave) {
                finish()
            } else {
                val before = view.game
                view.game = before.reduce(action) { Random.nextInt() }
                counts.add(GameStats.changes(before, view.game) + playedSeconds())
                // Saved at once: waking up leads back to the newspaper, and the game goes on later.
                prefs.edit().putString(KEY_GAME, view.game.save()).apply()
            }
        }
        setContentView(view)
    }

    /** Time since the last tap; a break counts for five minutes at most. */
    private fun playedSeconds(): Map<String, Int> {
        val now = SystemClock.elapsedRealtime()
        val seconds = ((now - lastTapMs).coerceAtMost(MAX_THINKING_MS) / 1000).toInt()
        lastTapMs = now
        return mapOf("game.seconds" to seconds)
    }

    override fun onResume() {
        super.onResume()
        lastTapMs = SystemClock.elapsedRealtime()
        stayAwake()
    }

    override fun onPause() {
        view.removeCallbacks(letSleep)
        letSleep.run()
        super.onPause()
    }

    @Suppress("DEPRECATION")
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
    }

    /** Long discussions must not put the reader to sleep, but a forgotten game may. */
    private fun stayAwake() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view.removeCallbacks(letSleep)
        view.postDelayed(letSleep, AWAKE_MS)
    }

    private companion object {
        const val KEY_GAME = "game"
        const val AWAKE_MS = 10 * 60_000L
        const val MAX_THINKING_MS = 5 * 60_000L
    }
}
