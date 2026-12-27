package io.paila.tolino

import android.media.AudioAttributes
import android.media.MediaPlayer
import java.io.File

/** Plays saved article audio on whatever output Android routes to: speaker, wired, USB or Bluetooth. */
class ArticlePlayer(private val onStateChanged: () -> Unit) {
    private var player: MediaPlayer? = null

    val isActive: Boolean
        get() = player != null

    fun play(file: File, startMs: Int): Boolean {
        stop()
        val mp = MediaPlayer()
        return try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(file.path)
            mp.setOnPreparedListener {
                if (player === it) {
                    if (startMs > 0) it.seekTo(startMs)
                    it.start()
                }
            }
            mp.setOnCompletionListener { finish(it) }
            mp.setOnErrorListener { failed, _, _ ->
                finish(failed)
                true
            }
            mp.prepareAsync()
            player = mp
            onStateChanged()
            true
        } catch (_: Exception) {
            mp.release()
            false
        }
    }

    fun stop() {
        player?.let(::finish)
    }

    private fun finish(mp: MediaPlayer) {
        if (player !== mp) return
        player = null
        mp.release()
        onStateChanged()
    }
}
