package io.paila.bergretter

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import kotlin.random.Random

class GameActivity : Activity() {
    private lateinit var view: GameView
    private val letSleep = Runnable { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getPreferences(MODE_PRIVATE)
        view = GameView(this, Game.load(prefs.getString(KEY_GAME, null))) { action ->
            stayAwake()
            if (action == Action.Leave) {
                finish()
            } else {
                view.game = view.game.reduce(action) { Random.nextInt() }
                // Saved at once: waking up leads back to the newspaper, and the game goes on later.
                prefs.edit().putString(KEY_GAME, view.game.save()).apply()
            }
        }
        setContentView(view)
    }

    override fun onResume() {
        super.onResume()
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
    }
}
