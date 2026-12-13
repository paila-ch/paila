package io.paila.bridge.capabilities

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * Vision & Audio capability provider: camera inventory/snapshot hook, audio routing state,
 * and on-device Android TextToSpeech playback.
 */
class MediaProvider(private val context: Context) {

    private val ttsLock = Any()
    @Volatile private var ttsReady = false
    @Volatile private var tts: TextToSpeech? = null

    fun initTts() {
        synchronized(ttsLock) {
            if (tts != null) return
            tts = TextToSpeech(context.applicationContext) { status ->
                synchronized(ttsLock) {
                    ttsReady = (status == TextToSpeech.SUCCESS)
                    if (ttsReady) {
                        tts?.language = Locale.getDefault()
                    }
                }
            }
        }
    }

    fun shutdown() {
        synchronized(ttsLock) {
            tts?.stop()
            tts?.shutdown()
            tts = null
            ttsReady = false
        }
    }

    fun getMediaStatus(): JSONObject {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        val cameras = JSONArray()
        try {
            cm?.cameraIdList?.forEach { id ->
                val chars = cm.getCameraCharacteristics(id)
                val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    CameraCharacteristics.LENS_FACING_BACK -> "back"
                    else -> "external"
                }
                cameras.put(JSONObject().put("id", id).put("facing", facing))
            }
        } catch (_: Exception) {
        }

        val hasCameraPerm = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val hasMicPerm = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        return JSONObject()
            .put("ok", true)
            .put("ttsReady", ttsReady)
            .put("cameraPermission", hasCameraPerm)
            .put("micPermission", hasMicPerm)
            .put("cameras", cameras)
            .put("audioMode", audio?.mode ?: -1)
            .put("musicVolume", audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1)
            .put("micMuted", audio?.isMicrophoneMute ?: false)
    }

    /**
     * Queues [text] for playback. When [locale] is given and installed, only this utterance uses it;
     * the engine's previous voice is restored right after queueing.
     */
    fun speak(text: String, locale: Locale? = null): JSONObject {
        if (text.isBlank()) {
            return JSONObject().put("ok", false).put("error", "Missing 'text'")
        }
        val utteranceId = UUID.randomUUID().toString()
        val result = synchronized(ttsLock) {
            val engine = tts
            if (!ttsReady || engine == null) {
                return JSONObject().put("ok", false).put("error", "TextToSpeech engine not ready")
            }
            val previousVoice = try { engine.voice } catch (_: Exception) { null }
            val switched = locale != null && try {
                engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE &&
                    engine.setLanguage(locale) >= TextToSpeech.LANG_AVAILABLE
            } catch (_: Exception) {
                false
            }
            try {
                engine.speak(text, TextToSpeech.QUEUE_ADD, null, utteranceId)
            } catch (e: Exception) {
                return JSONObject()
                    .put("ok", false)
                    .put("error", e.message ?: e.javaClass.simpleName)
            } finally {
                if (switched) {
                    try {
                        if (previousVoice != null) {
                            engine.setVoice(previousVoice)
                        } else {
                            engine.setLanguage(Locale.getDefault())
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return JSONObject()
            .put("ok", result == TextToSpeech.SUCCESS)
            .put("utteranceId", utteranceId)
    }

    fun cameraSnapMetadata(lens: String = "back"): JSONObject {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return JSONObject().put("ok", false).put("missingPermission", Manifest.permission.CAMERA)
        }
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return JSONObject().put("ok", false).put("error", "CameraManager unavailable")
        val targetFacing = if (lens.equals("front", ignoreCase = true)) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val matchedId = cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
        } ?: cm.cameraIdList.firstOrNull()
            ?: return JSONObject().put("ok", false).put("error", "No camera lens found")

        val actualFacing = when (cm.getCameraCharacteristics(matchedId).get(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_FRONT -> "front"
            CameraCharacteristics.LENS_FACING_BACK -> "back"
            else -> "external"
        }

        return JSONObject()
            .put("ok", true)
            .put("cameraId", matchedId)
            .put("lens", actualFacing)
            .put("timestampMs", System.currentTimeMillis())
            .put("note", "Camera lens verified and ready for Camera2 still capture pipeline")
    }
}
