package io.paila.bridge.capabilities

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.ImageReader
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Size
import io.paila.bridge.ui.PailaHumanFormatter
import io.paila.bridge.ui.PailaTheme
import io.paila.bridge.ui.UiLocale
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Vision & Audio capability provider:
 * - Real headless Camera2 still JPEG capture (front, back, or both)
 * - Flashlight / torch control
 * - Real Microphone WAV recording & ambient dB level meter
 * - Enhanced Loudspeaker TTS, synthesized tone / audio playback, and full AudioManager mixer/routing
 */
class MediaProvider(private val context: Context) {

    enum class InteractiveRecordingRejectReason {
        TOO_SHORT,
        SILENT
    }

    data class InteractiveRecordingCheck(
        val ok: Boolean,
        val rejectReason: InteractiveRecordingRejectReason?,
        val durationMs: Long,
        val rmsAmplitude: Double,
        val rmsDb: Double,
        val peakFrameRms: Double
    )

    companion object {
        const val MIN_INTERACTIVE_DURATION_MS = 400L
        const val MIN_INTERACTIVE_RMS_DB = -42.0
        const val MIN_INTERACTIVE_RMS_AMPLITUDE = 350.0
        const val ACTIVE_FRAME_MS = 200L

        /** Minimum PCM16 mono bytes required for an interactive recording (12,800 bytes at 16 kHz = 0.4 s). */
        fun minInteractivePcmBytes(sampleRate: Int = 16_000): Int {
            val safeRate = sampleRate.coerceAtLeast(8_000)
            return ((safeRate.toLong() * 2L * MIN_INTERACTIVE_DURATION_MS) / 1000L).toInt()
        }

        /** Computes overall RMS amplitude and dBFS for little-endian 16-bit mono PCM bytes. */
        fun computePcm16Rms(pcm: ByteArray): Pair<Double, Double> {
            val sampleCount = pcm.size / 2
            if (sampleCount <= 0) return 0.0 to -96.0
            val bb = ByteBuffer.wrap(pcm, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
            var sumSq = 0.0
            for (i in 0 until sampleCount) {
                val s = bb.short.toDouble()
                sumSq += s * s
            }
            val rms = sqrt(sumSq / sampleCount.toDouble())
            val rmsDb = if (rms > 0.0) 20.0 * log10(rms / 32768.0) else -96.0
            return rms to rmsDb
        }

        /** Computes the maximum RMS amplitude across 200 ms frames so brief speech isn't diluted by trailing silence. */
        fun computePeakFrameRms(pcm: ByteArray, sampleRate: Int = 16_000): Double {
            val totalSamples = pcm.size / 2
            if (totalSamples <= 0) return 0.0
            val safeRate = sampleRate.coerceAtLeast(8_000)
            val frameSamples = max(1, ((safeRate.toLong() * ACTIVE_FRAME_MS) / 1000L).toInt())
            val bb = ByteBuffer.wrap(pcm, 0, totalSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
            var peakRms = 0.0
            var offset = 0
            while (offset < totalSamples) {
                val len = minOf(frameSamples, totalSamples - offset)
                // A short tail is mostly the stop tap itself and would look loud on its own.
                if (offset > 0 && len * 2 < frameSamples) break
                var sumSq = 0.0
                for (i in 0 until len) {
                    val s = bb.short.toDouble()
                    sumSq += s * s
                }
                val frameRms = sqrt(sumSq / len.toDouble())
                if (frameRms > peakRms) peakRms = frameRms
                offset += len
            }
            return peakRms
        }

        /**
         * Validates duration (>= 0.4 s / >= 12,800 bytes at 16 kHz) and speech energy
         * (overall RMS >= -42 dBFS or active-frame RMS >= 350) before uploading a voice clip.
         */
        fun evaluateInteractivePcm(pcm: ByteArray, sampleRate: Int = 16_000): InteractiveRecordingCheck {
            val safeRate = sampleRate.coerceAtLeast(8_000)
            val durationMs = (pcm.size.toLong() * 1000L) / (safeRate.toLong() * 2L)
            val minBytes = minInteractivePcmBytes(safeRate)
            if (pcm.size < minBytes) {
                return InteractiveRecordingCheck(
                    ok = false,
                    rejectReason = InteractiveRecordingRejectReason.TOO_SHORT,
                    durationMs = durationMs,
                    rmsAmplitude = 0.0,
                    rmsDb = -96.0,
                    peakFrameRms = 0.0
                )
            }
            val (rms, rmsDb) = computePcm16Rms(pcm)
            val peakFrameRms = computePeakFrameRms(pcm, safeRate)
            val audible = rmsDb >= MIN_INTERACTIVE_RMS_DB || peakFrameRms >= MIN_INTERACTIVE_RMS_AMPLITUDE
            return InteractiveRecordingCheck(
                ok = audible,
                rejectReason = if (audible) null else InteractiveRecordingRejectReason.SILENT,
                durationMs = durationMs,
                rmsAmplitude = rms,
                rmsDb = rmsDb,
                peakFrameRms = peakFrameRms
            )
        }

        fun hasAudibleSpeech(pcm: ByteArray, sampleRate: Int = 16_000): Boolean =
            evaluateInteractivePcm(pcm, sampleRate).ok
    }

    private val ttsLock = Any()
    private val cameraLock = Any()
    private val micLock = Any()
    private val interactiveMicLock = Any()
    private val micStateLock = Any()
    @Volatile private var interactiveRecording = false
    @Volatile private var micToolBusy = false
    @Volatile private var interactiveThread: Thread? = null
    @Volatile private var interactivePcmOut: ByteArrayOutputStream? = null
    @Volatile private var interactiveSampleRate: Int = 16_000
    @Volatile var lastInteractiveRejectReason: InteractiveRecordingRejectReason? = null
        private set
    @Volatile private var ttsReady = false
    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var speakingNow = false
    @Volatile private var stopPending = false
    @Volatile private var activeSpeechTagValue: String? = null
    private var speechGeneration = 0L
    private var activeLastUtteranceId: String? = null
    @Volatile private var speakingChangedListener: ((Boolean, String?) -> Unit)? = null

    private val speechFiles = SpeechFileSynthesizer(context, ::isSpeaking)

    /** Records [text] as AAC without playing it. */
    fun synthesizeSpeech(text: String, locale: Locale): JSONObject = speechFiles.synthesize(text, locale)

    fun setOnSpeakingChangedListener(listener: ((Boolean, String?) -> Unit)?) {
        speakingChangedListener = listener
    }

    fun isSpeaking(): Boolean =
        speakingNow || (!stopPending && try { tts?.isSpeaking == true } catch (_: Exception) { false })

    fun activeSpeechTag(): String? = if (speakingNow) activeSpeechTagValue else null

    private fun notifySpeakingChanged(speaking: Boolean, tag: String?) {
        try {
            speakingChangedListener?.invoke(speaking, tag)
        } catch (_: Exception) {
        }
    }

    /** Immediately halts any active or queued TTS playback. */
    fun stopSpeaking(): JSONObject {
        val wasSpeaking: Boolean
        synchronized(ttsLock) {
            wasSpeaking = speakingNow || (try { tts?.isSpeaking == true } catch (_: Exception) { false })
            speechGeneration += 1
            activeLastUtteranceId = null
            speakingNow = false
            stopPending = true
            activeSpeechTagValue = null
            try {
                tts?.stop()
            } catch (_: Exception) {
            }
        }
        notifySpeakingChanged(false, null)
        return JSONObject().put("ok", true).put("stopped", wasSpeaking)
    }

    fun initTts() {
        synchronized(ttsLock) {
            if (tts != null) return
            createTtsLocked(SherpaVoiceManager.preferredEnginePackage(context))
        }
    }

    /** Re-binds the TTS engine (e.g. after switching between System / Dii / Kerstin / Thorsten). */
    fun reinitTts(enginePackage: String? = SherpaVoiceManager.preferredEnginePackage(context)) {
        val wasSpeaking: Boolean
        synchronized(ttsLock) {
            wasSpeaking = speakingNow || (try { tts?.isSpeaking == true } catch (_: Exception) { false })
            speechGeneration += 1
            activeLastUtteranceId = null
            speakingNow = false
            stopPending = true
            activeSpeechTagValue = null
            try {
                tts?.stop()
                tts?.shutdown()
            } catch (_: Exception) {
            }
            tts = null
            ttsReady = false
            createTtsLocked(enginePackage)
        }
        if (wasSpeaking) notifySpeakingChanged(false, null)
    }

    private fun resolveSupportedLocale(engine: TextToSpeech, preferred: Locale?): Locale? {
        val candidates = buildList {
            if (preferred != null) add(preferred)
            add(Locale.getDefault())
            try { engine.voice?.locale?.let(::add) } catch (_: Exception) {}
            try { engine.defaultVoice?.locale?.let(::add) } catch (_: Exception) {}
            add(Locale.GERMAN)
            try { engine.availableLanguages?.let(::addAll) } catch (_: Exception) {}
        }
        val seen = HashSet<String>()
        for (cand in candidates) {
            if (!seen.add(cand.toLanguageTag())) continue
            val avail = try {
                engine.isLanguageAvailable(cand)
            } catch (_: Exception) {
                TextToSpeech.LANG_NOT_SUPPORTED
            }
            if (avail >= TextToSpeech.LANG_AVAILABLE) return cand
        }
        return null
    }

    private fun createTtsLocked(enginePackage: String?) {
        var instance: TextToSpeech? = null
        val listener = TextToSpeech.OnInitListener { status ->
            synchronized(ttsLock) {
                val active = tts
                if (active == null || active !== instance) return@OnInitListener
                ttsReady = (status == TextToSpeech.SUCCESS)
                if (ttsReady) {
                    resolveSupportedLocale(active, null)?.let { active.language = it }
                    active.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            val tag = synchronized(ttsLock) {
                                if (utteranceId == null || !utteranceId.startsWith("g${speechGeneration}:")) return
                                speakingNow = true
                                stopPending = false
                                activeSpeechTagValue
                            }
                            notifySpeakingChanged(true, tag)
                        }

                        override fun onDone(utteranceId: String?) {
                            val finished = synchronized(ttsLock) {
                                if (utteranceId != null && utteranceId == activeLastUtteranceId) {
                                    speakingNow = false
                                    activeSpeechTagValue = null
                                    activeLastUtteranceId = null
                                    true
                                } else {
                                    false
                                }
                            }
                            if (finished) notifySpeakingChanged(false, null)
                        }

                        @Deprecated("Deprecated in API 21")
                        override fun onError(utteranceId: String?) {
                            // One failed chunk does not end the batch; only the last utterance does.
                            onDone(utteranceId)
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            onDone(utteranceId)
                        }

                        override fun onStop(utteranceId: String?, interrupted: Boolean) {
                            val finished = synchronized(ttsLock) {
                                if (utteranceId == null || utteranceId.startsWith("g${speechGeneration}:")) {
                                    speakingNow = false
                                    activeSpeechTagValue = null
                                    activeLastUtteranceId = null
                                    true
                                } else {
                                    false
                                }
                            }
                            if (finished) notifySpeakingChanged(false, null)
                        }
                    })
                }
            }
        }
        instance = if (!enginePackage.isNullOrBlank()) {
            TextToSpeech(context.applicationContext, listener, enginePackage)
        } else {
            TextToSpeech(context.applicationContext, listener)
        }
        tts = instance
    }

    fun shutdown() {
        stopInteractiveRecording()
        speechFiles.shutdown()
        val wasSpeaking: Boolean
        synchronized(ttsLock) {
            wasSpeaking = speakingNow
            speechGeneration += 1
            activeLastUtteranceId = null
            speakingNow = false
            stopPending = true
            activeSpeechTagValue = null
            tts?.stop()
            tts?.shutdown()
            tts = null
            ttsReady = false
        }
        if (wasSpeaking) notifySpeakingChanged(false, null)
    }

    /**
     * True while an in-app recording session is open: still capturing, or auto-stopped at
     * maxDurationSec and waiting for [stopInteractiveRecording] to hand over the captured audio.
     */
    fun isInteractiveRecording(): Boolean = interactiveRecording || interactivePcmOut != null

    /**
     * Starts an in-app 16 kHz mono PCM16 microphone recording session until
     * [stopInteractiveRecording] is called or [maxDurationSec] elapses.
     */
    @SuppressLint("MissingPermission")
    fun startInteractiveRecording(maxDurationSec: Int = 60, sampleRate: Int = 16_000): Boolean =
        synchronized(interactiveMicLock) {
            synchronized(micStateLock) {
                if (interactiveRecording || interactivePcmOut != null) return true
                if (micToolBusy) return false
            }
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return false
            }
            stopSpeaking()
            val safeRate = if (sampleRate in listOf(8_000, 16_000, 22_050, 44_100)) sampleRate else 16_000
            val safeMaxSec = maxDurationSec.coerceIn(5, 120)
            val minBuf = AudioRecord.getMinBufferSize(safeRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) return false
            val bufSize = max(minBuf * 2, safeRate * 2 / 4)
            val recorder = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    safeRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )
            } catch (_: Exception) {
                return false
            }
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                return false
            }
            val out = ByteArrayOutputStream(safeRate * 2 * 5)
            synchronized(micStateLock) {
                if (micToolBusy) {
                    recorder.release()
                    return false
                }
                interactivePcmOut = out
                interactiveSampleRate = safeRate
                interactiveRecording = true
            }
            val maxBytes = safeRate * 2 * safeMaxSec
            val t = Thread({
                val chunk = ByteArray(4096)
                var totalBytes = 0
                try {
                    recorder.startRecording()
                    while (interactiveRecording && totalBytes < maxBytes) {
                        val read = recorder.read(chunk, 0, chunk.size)
                        if (read > 0) {
                            synchronized(out) { out.write(chunk, 0, read) }
                            totalBytes += read
                        } else if (read < 0) {
                            break
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    synchronized(micStateLock) { interactiveRecording = false }
                    try { recorder.stop() } catch (_: Exception) {}
                    try { recorder.release() } catch (_: Exception) {}
                }
            }, "paila-inapp-voice-rec").apply { isDaemon = true }
            interactiveThread = t
            t.start()
            true
        }

    /**
     * Stops the active in-app recording session and returns the encoded WAV bytes,
     * or null if the clip is too short (< 0.4 s) or silent (below speech energy threshold).
     */
    fun stopInteractiveRecording(): ByteArray? {
        val thread: Thread?
        val out: ByteArrayOutputStream?
        val rate: Int
        synchronized(interactiveMicLock) {
            synchronized(micStateLock) { interactiveRecording = false }
            thread = interactiveThread
            out = interactivePcmOut
            rate = interactiveSampleRate
            interactiveThread = null
            interactivePcmOut = null
        }
        try {
            thread?.join(1500)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val pcm = if (out != null) synchronized(out) { out.toByteArray() } else ByteArray(0)
        val check = evaluateInteractivePcm(pcm, rate)
        if (!check.ok) {
            lastInteractiveRejectReason = check.rejectReason
            return null
        }
        lastInteractiveRejectReason = null
        return wrapWavPcm16Mono(pcm, rate)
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
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val jpegSizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(ImageFormat.JPEG)
                val maxSize = jpegSizes?.maxByOrNull { it.width.toLong() * it.height.toLong() }
                val camObj = JSONObject()
                    .put("id", id)
                    .put("facing", facing)
                    .put("hasFlash", hasFlash)
                if (maxSize != null) {
                    camObj.put("maxResolution", "${maxSize.width}x${maxSize.height}")
                }
                cameras.put(camObj)
            }
        } catch (_: Exception) {
        }

        val hasCameraPerm = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val hasMicPerm = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        val audioDevices = JSONArray()
        try {
            audio?.getDevices(AudioManager.GET_DEVICES_ALL)?.forEach { dev ->
                audioDevices.put(
                    JSONObject()
                        .put("id", dev.id)
                        .put("type", audioDeviceTypeName(dev.type))
                        .put("productName", dev.productName?.toString() ?: "")
                        .put("isSink", dev.isSink)
                        .put("isSource", dev.isSource)
                )
            }
        } catch (_: Exception) {
        }

        val maxMusic = audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 1
        val curMusic = audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1

        return JSONObject()
            .put("ok", true)
            .put("ttsReady", ttsReady)
            .put("ttsRate", roundTwoDecimals(PailaTheme.ttsRate(context)))
            .put("ttsVoice", SherpaVoiceManager.effectiveVoiceId(context))
            .put("cameraPermission", hasCameraPerm)
            .put("micPermission", hasMicPerm)
            .put("cameras", cameras)
            .put("audioMode", audio?.mode ?: -1)
            .put("ringerMode", ringerModeName(audio?.ringerMode ?: -1))
            .put("musicVolume", curMusic)
            .put("musicVolumePct", if (curMusic >= 0) (curMusic * 100 / maxMusic) else -1)
            .put("micMuted", audio?.isMicrophoneMute ?: false)
            .put("speakerphoneOn", audio?.isSpeakerphoneOn ?: false)
            .put("audioDevices", audioDevices)
    }

    /**
     * Speaks [text] on the loudspeaker. Supports optional locale, rate, pitch, speakerphone
     * routing, and music volume percentage (0..100). With [flush] (default) it replaces any
     * current playback, otherwise it is queued after it.
     */
    fun speak(
        text: String,
        locale: Locale? = null,
        rate: Float? = null,
        pitch: Float = 1.0f,
        speakerphone: Boolean = true,
        volumePct: Int? = null,
        flush: Boolean = true,
        tag: String? = null
    ): JSONObject {
        if (text.isBlank()) {
            return JSONObject().put("ok", false).put("error", "Missing 'text'")
        }
        val spokenText = PailaHumanFormatter.formatForSpeech(text)
        if (spokenText.isBlank()) {
            return JSONObject().put("ok", false).put("error", "No speakable text")
        }
        val maxChunk = minOf(350, TextToSpeech.getMaxSpeechInputLength().coerceAtLeast(200))
        val chunks = PailaHumanFormatter.chunkForSpeech(spokenText, maxChunk)
        if (chunks.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "No speakable text")
        }
        speechFiles.cancel()
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audio != null) {
            if (volumePct != null) {
                setStreamVolumePct(audio, AudioManager.STREAM_MUSIC, volumePct)
            } else if (speakerphone && audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
                // Ensure audible loudspeaker output when explicitly asked to speak aloud.
                setStreamVolumePct(audio, AudioManager.STREAM_MUSIC, 65)
            }
        }
        val batchId = UUID.randomUUID().toString()
        val fallbackRate = PailaTheme.defaultTtsRateForProfile(PailaTheme.uiProfile(context))
        val rawRate = rate ?: PailaTheme.ttsRate(context)
        val safeRate = (if (rawRate.isFinite()) rawRate else fallbackRate).coerceIn(0.4f, 2.5f)
        val safePitch = (if (pitch.isFinite()) pitch else 1.0f).coerceIn(0.5f, 2.0f)
        var queued = 0
        var lastResult = TextToSpeech.ERROR
        var wasSpeakingBefore = false
        var errorMsg: String? = null
        val result = synchronized(ttsLock) {
            val engine = tts
            if (!ttsReady || engine == null) {
                return JSONObject().put("ok", false).put("error", "TextToSpeech engine not ready")
            }
            wasSpeakingBefore = speakingNow
            if (flush || !speakingNow) {
                speechGeneration += 1
            }
            val gen = speechGeneration
            val previousVoice = try { engine.voice } catch (_: Exception) { null }
            // Without an explicit locale (e.g. replies spoken by the Brain) the text itself picks the voice.
            val requestedLocale = locale ?: when (PailaHumanFormatter.detectSpeechLanguage(spokenText)) {
                UiLocale.DE -> Locale.GERMAN
                UiLocale.EN -> Locale.ENGLISH
                null -> null
            }
            val targetLocale = resolveSupportedLocale(engine, requestedLocale)
            val switched = targetLocale != null && try {
                engine.setLanguage(targetLocale) >= TextToSpeech.LANG_AVAILABLE
            } catch (_: Exception) {
                false
            }
            try {
                engine.setSpeechRate(safeRate)
                engine.setPitch(safePitch)
                var lastId: String? = null
                chunks.forEachIndexed { idx, chunk ->
                    val mode = if (idx == 0 && flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                    val uid = "g${gen}:${batchId}:${idx}"
                    val r = engine.speak(chunk, mode, null, uid)
                    lastResult = r
                    if (r == TextToSpeech.SUCCESS) {
                        queued += 1
                        lastId = uid
                    }
                }
                if (queued > 0) {
                    activeLastUtteranceId = lastId
                    activeSpeechTagValue = tag
                    speakingNow = true
                    stopPending = false
                } else if (flush || !speakingNow) {
                    activeLastUtteranceId = null
                    speakingNow = false
                    stopPending = flush
                    activeSpeechTagValue = null
                }
                if (queued > 0) TextToSpeech.SUCCESS else lastResult
            } catch (e: Exception) {
                if (flush) {
                    activeLastUtteranceId = null
                    speakingNow = false
                    stopPending = true
                    activeSpeechTagValue = null
                }
                errorMsg = e.message ?: e.javaClass.simpleName
                TextToSpeech.ERROR
            } finally {
                if (switched && requestedLocale != null) {
                    try {
                        val prevLoc = previousVoice?.locale
                        if (previousVoice != null && prevLoc != null &&
                            engine.isLanguageAvailable(prevLoc) >= TextToSpeech.LANG_AVAILABLE
                        ) {
                            engine.setVoice(previousVoice)
                        } else {
                            resolveSupportedLocale(engine, null)?.let { engine.setLanguage(it) }
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }
        if (result == TextToSpeech.SUCCESS) {
            notifySpeakingChanged(true, tag)
        } else if (wasSpeakingBefore && flush) {
            notifySpeakingChanged(false, null)
        }
        if (errorMsg != null) {
            return JSONObject().put("ok", false).put("error", errorMsg)
        }
        return JSONObject()
            .put("ok", result == TextToSpeech.SUCCESS)
            .put("utteranceId", batchId)
            .put("chunks", queued)
            .put("rate", roundTwoDecimals(safeRate))
            .put("pitch", roundTwoDecimals(safePitch))
    }

    /**
     * Captures a real JPEG still photo via Camera2 API (headless, no preview Activity required).
     * Supports lens="back", "front", or "both".
     */
    fun cameraSnap(
        lens: String = "back",
        maxWidth: Int = 1280,
        quality: Int = 80,
        flash: String = "off"
    ): JSONObject {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return JSONObject().put("ok", false).put("missingPermission", Manifest.permission.CAMERA)
        }
        val safeMaxWidth = maxWidth.coerceIn(320, 4096)
        val safeQuality = quality.coerceIn(30, 95)

        if (lens.equals("both", ignoreCase = true)) {
            val captures = JSONArray()
            val errors = JSONArray()
            for (side in listOf("back", "front")) {
                val res = captureSingleLens(side, safeMaxWidth, safeQuality, flash)
                if (res.optBoolean("ok")) {
                    captures.put(res)
                } else {
                    errors.put(JSONObject().put("lens", side).put("error", res.optString("error", "capture failed")))
                }
            }
            return JSONObject()
                .put("ok", captures.length() > 0)
                .put("lens", "both")
                .put("count", captures.length())
                .put("captures", captures)
                .put("errors", errors)
                .put("timestampMs", System.currentTimeMillis())
        }
        return captureSingleLens(lens, safeMaxWidth, safeQuality, flash)
    }

    @SuppressLint("MissingPermission")
    private fun captureSingleLens(
        lens: String,
        maxWidth: Int,
        quality: Int,
        flash: String
    ): JSONObject = synchronized(cameraLock) {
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

        val chars = cm.getCameraCharacteristics(matchedId)
        val actualFacing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_FRONT -> "front"
            CameraCharacteristics.LENS_FACING_BACK -> "back"
            else -> "external"
        }
        val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        if (hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY) {
            val legacyRes = captureViaLegacyCamera1(matchedId, actualFacing, maxWidth, quality, flash)
            if (legacyRes.optBoolean("ok")) return legacyRes
        }
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG)
            ?: emptyArray()
        val chosenSize = pickBestJpegSize(sizes, maxWidth)

        val thread = HandlerThread("paila-camera-$matchedId").apply { start() }
        val handler = Handler(thread.looper)
        val imageReader = ImageReader.newInstance(chosenSize.width, chosenSize.height, ImageFormat.JPEG, 2)
        val openLatch = CountDownLatch(1)
        val sessionLatch = CountDownLatch(1)
        val imageLatch = CountDownLatch(1)
        val deviceRef = AtomicReference<CameraDevice?>(null)
        val sessionRef = AtomicReference<CameraCaptureSession?>(null)
        val errorRef = AtomicReference<String?>(null)
        val bytesRef = AtomicReference<ByteArray?>(null)

        try {
            imageReader.setOnImageAvailableListener({ reader ->
                val img = try { reader.acquireLatestImage() } catch (_: Exception) { null }
                if (img != null) {
                    try {
                        val buf = img.planes[0].buffer
                        val raw = ByteArray(buf.remaining())
                        buf.get(raw)
                        bytesRef.compareAndSet(null, raw)
                    } finally {
                        img.close()
                        imageLatch.countDown()
                    }
                }
            }, handler)

            cm.openCamera(matchedId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    deviceRef.set(camera)
                    openLatch.countDown()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    errorRef.compareAndSet(null, "Camera disconnected")
                    try { camera.close() } catch (_: Exception) {}
                    openLatch.countDown()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    errorRef.compareAndSet(null, "Camera open error code=$error")
                    try { camera.close() } catch (_: Exception) {}
                    openLatch.countDown()
                }
            }, handler)

            if (!openLatch.await(5, TimeUnit.SECONDS)) {
                return JSONObject().put("ok", false).put("error", "Timed out opening camera $matchedId")
            }
            val camera = deviceRef.get()
                ?: return JSONObject().put("ok", false).put("error", errorRef.get() ?: "Failed to open camera")

            @Suppress("DEPRECATION")
            camera.createCaptureSession(listOf(imageReader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    sessionRef.set(session)
                    sessionLatch.countDown()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    errorRef.compareAndSet(null, "Camera capture session configuration failed")
                    sessionLatch.countDown()
                }
            }, handler)

            if (!sessionLatch.await(5, TimeUnit.SECONDS)) {
                return JSONObject().put("ok", false).put("error", "Timed out configuring camera session")
            }
            val session = sessionRef.get()
                ?: return JSONObject().put("ok", false).put("error", errorRef.get() ?: "Capture session unavailable")

            val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(imageReader.surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
                set(CaptureRequest.JPEG_QUALITY, quality.toByte())
                if (flash.equals("on", ignoreCase = true)) {
                    set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE)
                } else if (flash.equals("torch", ignoreCase = true)) {
                    set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                } else {
                    set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                }
            }

            // Brief AE settle pause on headless capture so the frame isn't pitch black.
            Thread.sleep(350)
            session.capture(reqBuilder.build(), null, handler)

            if (!imageLatch.await(8, TimeUnit.SECONDS)) {
                return JSONObject().put("ok", false).put("error", "Timed out waiting for JPEG frame")
            }
            val rawJpeg = bytesRef.get()
                ?: return JSONObject().put("ok", false).put("error", "Camera returned empty image")

            val (finalBytes, outW, outH) = normalizeJpeg(rawJpeg, maxWidth, quality)
            val b64 = Base64.getEncoder().encodeToString(finalBytes)

            return JSONObject()
                .put("ok", true)
                .put("cameraId", matchedId)
                .put("lens", actualFacing)
                .put("width", outW)
                .put("height", outH)
                .put("bytes", finalBytes.size)
                .put("mimeType", "image/jpeg")
                .put("imageBase64", b64)
                .put("timestampMs", System.currentTimeMillis())
        } catch (e: Exception) {
            val fallback = captureViaLegacyCamera1(matchedId, actualFacing, maxWidth, quality, flash)
            if (fallback.optBoolean("ok")) return fallback
            return JSONObject()
                .put("ok", false)
                .put("lens", actualFacing)
                .put("error", e.message ?: e.javaClass.simpleName)
        } finally {
            try { sessionRef.get()?.close() } catch (_: Exception) {}
            try { deviceRef.get()?.close() } catch (_: Exception) {}
            try { imageReader.close() } catch (_: Exception) {}
            thread.quitSafely()
        }
    }

    /**
     * Direct Camera1 API capture with a headless SurfaceTexture(0) for HAL 1.0 LEGACY devices
     * (e.g. Samsung Galaxy Tab S2 SM-T813 LineageOS) where Android's Camera2-to-HAL1 shim fails
     * with ERROR_CAMERA_DEVICE (code=4) without an active preview texture.
     */
    @Suppress("DEPRECATION")
    private fun captureViaLegacyCamera1(
        cameraIdStr: String,
        actualFacing: String,
        maxWidth: Int,
        quality: Int,
        flash: String
    ): JSONObject {
        val targetFacing = if (actualFacing == "front") {
            Camera.CameraInfo.CAMERA_FACING_FRONT
        } else {
            Camera.CameraInfo.CAMERA_FACING_BACK
        }
        var camIdx = cameraIdStr.toIntOrNull() ?: -1
        val numCams = Camera.getNumberOfCameras()
        if (camIdx !in 0 until numCams) {
            val info = Camera.CameraInfo()
            for (i in 0 until numCams) {
                Camera.getCameraInfo(i, info)
                if (info.facing == targetFacing) {
                    camIdx = i
                    break
                }
            }
        }
        if (camIdx !in 0 until numCams) {
            return JSONObject().put("ok", false).put("lens", actualFacing).put("error", "Legacy camera index not found")
        }

        var camera: Camera? = null
        var dummyTexture: SurfaceTexture? = null
        val latch = CountDownLatch(1)
        val bytesRef = AtomicReference<ByteArray?>(null)
        return try {
            camera = Camera.open(camIdx)
            val params = camera.parameters
            val supportedPic = params.supportedPictureSizes
            if (!supportedPic.isNullOrEmpty()) {
                val best = supportedPic
                    .filter { it.width <= maxWidth }
                    .maxByOrNull { it.width.toLong() * it.height.toLong() }
                    ?: supportedPic.minByOrNull { it.width.toLong() * it.height.toLong() }
                if (best != null) {
                    params.setPictureSize(best.width, best.height)
                }
            }
            params.jpegQuality = quality
            val info = Camera.CameraInfo()
            Camera.getCameraInfo(camIdx, info)
            params.setRotation(info.orientation)
            val supportedFlash = params.supportedFlashModes
            if (supportedFlash != null) {
                val wantFlash = when (flash.lowercase(Locale.ROOT)) {
                    "on" -> Camera.Parameters.FLASH_MODE_ON
                    "torch" -> Camera.Parameters.FLASH_MODE_TORCH
                    "auto" -> Camera.Parameters.FLASH_MODE_AUTO
                    else -> Camera.Parameters.FLASH_MODE_OFF
                }
                if (wantFlash in supportedFlash) params.flashMode = wantFlash
            }
            try { camera.parameters = params } catch (_: Exception) {}

            dummyTexture = SurfaceTexture(0)
            camera.setPreviewTexture(dummyTexture)
            camera.startPreview()
            // Allow AE/AWB to settle on the live preview stream before snapping.
            Thread.sleep(500)
            camera.takePicture(null, null) { data, _ ->
                if (data != null && data.isNotEmpty()) {
                    bytesRef.compareAndSet(null, data)
                }
                latch.countDown()
            }
            if (!latch.await(8, TimeUnit.SECONDS)) {
                return JSONObject().put("ok", false).put("lens", actualFacing).put("error", "Legacy Camera1 capture timed out")
            }
            val rawJpeg = bytesRef.get()
                ?: return JSONObject().put("ok", false).put("lens", actualFacing).put("error", "Legacy Camera1 returned empty JPEG")

            val (finalBytes, outW, outH) = normalizeJpeg(rawJpeg, maxWidth, quality)
            JSONObject()
                .put("ok", true)
                .put("cameraId", camIdx.toString())
                .put("lens", actualFacing)
                .put("api", "camera1-legacy")
                .put("width", outW)
                .put("height", outH)
                .put("bytes", finalBytes.size)
                .put("mimeType", "image/jpeg")
                .put("imageBase64", Base64.getEncoder().encodeToString(finalBytes))
                .put("timestampMs", System.currentTimeMillis())
        } catch (e: Exception) {
            JSONObject()
                .put("ok", false)
                .put("lens", actualFacing)
                .put("error", "Legacy Camera1 failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            try { camera?.stopPreview() } catch (_: Exception) {}
            try { camera?.release() } catch (_: Exception) {}
            try { dummyTexture?.release() } catch (_: Exception) {}
        }
    }

    /**
     * Records 16-bit PCM mono WAV audio from the device microphone.
     */
    @SuppressLint("MissingPermission")
    fun recordAudio(durationSec: Int = 5, sampleRate: Int = 16_000): JSONObject = synchronized(micLock) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return JSONObject().put("ok", false).put("missingPermission", Manifest.permission.RECORD_AUDIO)
        }
        synchronized(micStateLock) {
            if (interactiveRecording) {
                return JSONObject().put("ok", false).put("error", "Microphone busy with interactive voice recording")
            }
            micToolBusy = true
        }
        try {
        val safeSec = durationSec.coerceIn(1, 30)
        val safeRate = if (sampleRate in listOf(8_000, 16_000, 22_050, 44_100)) sampleRate else 16_000
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(safeRate, channelConfig, encoding)
        if (minBuf <= 0) {
            return JSONObject().put("ok", false).put("error", "AudioRecord unsupported for $safeRate Hz")
        }
        val bufSize = max(minBuf * 2, safeRate * 2 / 4)
        val targetBytes = safeRate * 2 * safeSec
        val pcmOut = ByteArrayOutputStream(targetBytes)
        val recorder = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, safeRate, channelConfig, encoding, bufSize)
        } catch (e: Exception) {
            return JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return JSONObject().put("ok", false).put("error", "AudioRecord failed to initialize")
        }

        val startMs = System.currentTimeMillis()
        var sumSq = 0.0
        var sampleCount = 0L
        var peakAbs = 0
        try {
            recorder.startRecording()
            val chunk = ByteArray(4096)
            val deadline = startMs + (safeSec * 1000L) + 1500L
            while (pcmOut.size() < targetBytes && System.currentTimeMillis() < deadline) {
                val want = minOf(chunk.size, targetBytes - pcmOut.size())
                val read = recorder.read(chunk, 0, want)
                if (read > 0) {
                    pcmOut.write(chunk, 0, read)
                    val bb = ByteBuffer.wrap(chunk, 0, read).order(ByteOrder.LITTLE_ENDIAN)
                    while (bb.remaining() >= 2) {
                        val s = bb.short.toInt()
                        val a = kotlin.math.abs(s)
                        if (a > peakAbs) peakAbs = a
                        sumSq += s.toDouble() * s.toDouble()
                        sampleCount++
                    }
                } else if (read < 0) {
                    break
                }
            }
        } catch (e: Exception) {
            return JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
        } finally {
            try { recorder.stop() } catch (_: Exception) {}
            recorder.release()
        }

        val pcmBytes = pcmOut.toByteArray()
        val wavBytes = wrapWavPcm16Mono(pcmBytes, safeRate)
        val rms = if (sampleCount > 0) sqrt(sumSq / sampleCount) else 0.0
        val rmsDb = if (rms > 0.0) (20.0 * log10(rms / 32768.0)) else -96.0
        val peakDb = if (peakAbs > 0) (20.0 * log10(peakAbs.toDouble() / 32768.0)) else -96.0
        val actualDurationMs = (pcmBytes.size.toLong() * 1000L) / (safeRate * 2L)

        return JSONObject()
            .put("ok", true)
            .put("durationMs", actualDurationMs)
            .put("sampleRate", safeRate)
            .put("channels", 1)
            .put("bytes", wavBytes.size)
            .put("rmsDb", (rmsDb * 10.0).roundToInt() / 10.0)
            .put("peakDb", (peakDb * 10.0).roundToInt() / 10.0)
            .put("mimeType", "audio/wav")
            .put("audioBase64", Base64.getEncoder().encodeToString(wavBytes))
            .put("timestampMs", System.currentTimeMillis())
        } finally {
            synchronized(micStateLock) { micToolBusy = false }
        }
    }

    /**
     * Tier-0 ambient audio level meter (no audio recording returned).
     */
    @SuppressLint("MissingPermission")
    fun measureAudioLevel(durationMs: Int = 500): JSONObject = synchronized(micLock) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return JSONObject().put("ok", false).put("missingPermission", Manifest.permission.RECORD_AUDIO)
        }
        synchronized(micStateLock) {
            if (interactiveRecording) {
                return JSONObject().put("ok", false).put("error", "Microphone busy with interactive voice recording")
            }
            micToolBusy = true
        }
        try {
        val safeMs = durationMs.coerceIn(100, 2000)
        val rate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) {
            return JSONObject().put("ok", false).put("error", "AudioRecord unavailable")
        }
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            rate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            max(minBuf * 2, 4096)
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return JSONObject().put("ok", false).put("error", "AudioRecord failed to initialize")
        }

        val targetSamples = (rate.toLong() * safeMs) / 1000L
        var sumSq = 0.0
        var count = 0L
        var peakAbs = 0
        try {
            recorder.startRecording()
            val buf = ShortArray(1024)
            val deadline = System.currentTimeMillis() + safeMs + 800L
            while (count < targetSamples && System.currentTimeMillis() < deadline) {
                val read = recorder.read(buf, 0, buf.size)
                if (read > 0) {
                    for (i in 0 until read) {
                        val v = buf[i].toInt()
                        val a = kotlin.math.abs(v)
                        if (a > peakAbs) peakAbs = a
                        sumSq += v.toDouble() * v.toDouble()
                        count++
                    }
                } else if (read < 0) {
                    break
                }
            }
        } catch (e: Exception) {
            return JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
        } finally {
            try { recorder.stop() } catch (_: Exception) {}
            recorder.release()
        }

        val rms = if (count > 0) sqrt(sumSq / count) else 0.0
        val rmsDb = if (rms > 0.0) (20.0 * log10(rms / 32768.0)) else -96.0
        val peakDb = if (peakAbs > 0) (20.0 * log10(peakAbs.toDouble() / 32768.0)) else -96.0

        return JSONObject()
            .put("ok", true)
            .put("durationMs", safeMs)
            .put("rmsDb", (rmsDb * 10.0).roundToInt() / 10.0)
            .put("peakDb", (peakDb * 10.0).roundToInt() / 10.0)
            .put("isQuiet", rmsDb < -45.0)
            .put("isSpeechLikely", rmsDb >= -35.0)
            .put("timestampMs", System.currentTimeMillis())
        } finally {
            synchronized(micStateLock) { micToolBusy = false }
        }
    }

    private fun roundTwoDecimals(value: Float): Double =
        (value.toDouble() * 100.0).roundToInt() / 100.0

    /**
     * Plays a synthesized tone ("chime", "alert", "ping", or custom freqHz+durationMs)
     * or base64-encoded audio file through the device loudspeaker.
     */
    fun playAudio(
        tone: String = "",
        freqHz: Int = 880,
        durationMs: Int = 350,
        audioBase64: String = "",
        volumePct: Int? = null
    ): JSONObject {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audio != null && volumePct != null) {
            setStreamVolumePct(audio, AudioManager.STREAM_MUSIC, volumePct)
        }
        if (audioBase64.isNotBlank()) {
            val raw = try {
                Base64.getDecoder().decode(audioBase64)
            } catch (e: Exception) {
                return JSONObject().put("ok", false).put("error", "Invalid audioBase64: ${e.message}")
            }
            val tmpFile = File.createTempFile("paila_play_", ".audio", context.cacheDir)
            val player = MediaPlayer()
            val done = CountDownLatch(1)
            return try {
                tmpFile.writeBytes(raw)
                player.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                player.setDataSource(tmpFile.absolutePath)
                player.setOnCompletionListener { done.countDown() }
                player.setOnErrorListener { _, _, _ ->
                    done.countDown()
                    true
                }
                player.prepare()
                val ms = player.duration
                player.start()
                done.await(minOf(maxOf(ms.toLong() + 2000L, 3000L), 32_000L), TimeUnit.MILLISECONDS)
                JSONObject().put("ok", true).put("mode", "media").put("durationMs", ms).put("bytes", raw.size)
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
            } finally {
                try { player.release() } catch (_: Exception) {}
                tmpFile.delete()
            }
        }

        val notes: List<Pair<Int, Int>> = when (tone.lowercase(Locale.ROOT)) {
            "chime" -> listOf(523 to 140, 659 to 140, 784 to 240)
            "alert" -> listOf(880 to 180, 0 to 80, 880 to 180, 0 to 80, 1046 to 260)
            "ping" -> listOf(1046 to 160)
            else -> listOf(freqHz.coerceIn(100, 4000) to durationMs.coerceIn(50, 3000))
        }
        val sampleRate = 22_050
        val pcm = synthesizeNotesPcm16(notes, sampleRate)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(pcm.size * 2)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        return try {
            track.write(pcm, 0, pcm.size)
            track.play()
            val totalMs = notes.sumOf { it.second }.toLong()
            Thread.sleep(totalMs + 60L)
            JSONObject()
                .put("ok", true)
                .put("mode", "tone")
                .put("tone", tone.ifBlank { "${freqHz}Hz" })
                .put("durationMs", totalMs)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
        } finally {
            try { track.stop() } catch (_: Exception) {}
            track.release()
        }
    }

    /**
     * Full audio mixer & routing control (volumes, ringer mode, mic mute, speakerphone).
     */
    fun audioControl(args: JSONObject): JSONObject {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return JSONObject().put("ok", false).put("error", "AudioManager unavailable")
        if (args.has("musicVolumePct") && !args.isNull("musicVolumePct")) {
            setStreamVolumePct(audio, AudioManager.STREAM_MUSIC, args.optInt("musicVolumePct"))
        }
        if (args.has("ringVolumePct") && !args.isNull("ringVolumePct")) {
            setStreamVolumePct(audio, AudioManager.STREAM_RING, args.optInt("ringVolumePct"))
        }
        if (args.has("alarmVolumePct") && !args.isNull("alarmVolumePct")) {
            setStreamVolumePct(audio, AudioManager.STREAM_ALARM, args.optInt("alarmVolumePct"))
        }
        if (args.has("voiceVolumePct") && !args.isNull("voiceVolumePct")) {
            setStreamVolumePct(audio, AudioManager.STREAM_VOICE_CALL, args.optInt("voiceVolumePct"))
        }
        if (args.has("micMute") && !args.isNull("micMute")) {
            try { audio.isMicrophoneMute = args.getBoolean("micMute") } catch (_: Exception) {}
        }
        if (args.has("speakerphone") && !args.isNull("speakerphone")) {
            try { audio.isSpeakerphoneOn = args.getBoolean("speakerphone") } catch (_: Exception) {}
        }
        if (args.has("ringerMode") && !args.isNull("ringerMode")) {
            val mode = when (args.optString("ringerMode").lowercase(Locale.ROOT)) {
                "silent" -> AudioManager.RINGER_MODE_SILENT
                "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
                "normal" -> AudioManager.RINGER_MODE_NORMAL
                else -> -1
            }
            if (mode >= 0) {
                try { audio.ringerMode = mode } catch (_: Exception) {}
            }
        }

        return JSONObject()
            .put("ok", true)
            .put("musicVolumePct", getStreamVolumePct(audio, AudioManager.STREAM_MUSIC))
            .put("ringVolumePct", getStreamVolumePct(audio, AudioManager.STREAM_RING))
            .put("alarmVolumePct", getStreamVolumePct(audio, AudioManager.STREAM_ALARM))
            .put("voiceVolumePct", getStreamVolumePct(audio, AudioManager.STREAM_VOICE_CALL))
            .put("ringerMode", ringerModeName(audio.ringerMode))
            .put("micMuted", audio.isMicrophoneMute)
            .put("speakerphoneOn", audio.isSpeakerphoneOn)
    }

    /**
     * Controls the device flashlight / torch on a camera with flash support.
     */
    fun setTorch(on: Boolean, lens: String = "back"): JSONObject {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return JSONObject().put("ok", false).put("error", "CameraManager unavailable")
        val targetFacing = if (lens.equals("front", ignoreCase = true)) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val camId = cm.cameraIdList.firstOrNull { id ->
            val chars = cm.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                chars.get(CameraCharacteristics.LENS_FACING) == targetFacing
        } ?: cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return JSONObject().put("ok", false).put("error", "No camera flash/torch available on this device")

        return try {
            cm.setTorchMode(camId, on)
            JSONObject().put("ok", true).put("cameraId", camId).put("torchOn", on)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun pickBestJpegSize(sizes: Array<Size>, maxWidth: Int): Size {
        if (sizes.isEmpty()) return Size(1280, 960)
        val under = sizes.filter { it.width <= maxWidth }.maxByOrNull { it.width.toLong() * it.height.toLong() }
        return under ?: sizes.minByOrNull { it.width.toLong() * it.height.toLong() } ?: Size(1280, 960)
    }

    private fun normalizeJpeg(raw: ByteArray, maxWidth: Int, quality: Int): Triple<ByteArray, Int, Int> {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
        val origW = opts.outWidth
        val origH = opts.outHeight
        if (origW <= 0 || origH <= 0) return Triple(raw, 0, 0)
        if (origW <= maxWidth && raw.size <= 350 * 1024) {
            return Triple(raw, origW, origH)
        }
        val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return Triple(raw, origW, origH)
        return try {
            val scale = if (bmp.width > maxWidth) maxWidth.toFloat() / bmp.width.toFloat() else 1f
            val targetW = max(1, (bmp.width * scale).roundToInt())
            val targetH = max(1, (bmp.height * scale).roundToInt())
            val scaled = if (scale < 0.99f) Bitmap.createScaledBitmap(bmp, targetW, targetH, true) else bmp
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            if (scaled !== bmp) scaled.recycle()
            Triple(baos.toByteArray(), targetW, targetH)
        } finally {
            bmp.recycle()
        }
    }

    private fun wrapWavPcm16Mono(pcm: ByteArray, sampleRate: Int): ByteArray {
        val byteRate = sampleRate * 2
        val totalDataLen = pcm.size + 36
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray(Charsets.US_ASCII))
            .putInt(totalDataLen)
            .put("WAVE".toByteArray(Charsets.US_ASCII))
            .put("fmt ".toByteArray(Charsets.US_ASCII))
            .putInt(16) // PCM chunk size
            .putShort(1) // PCM format
            .putShort(1) // mono
            .putInt(sampleRate)
            .putInt(byteRate)
            .putShort(2) // block align
            .putShort(16) // bits per sample
            .put("data".toByteArray(Charsets.US_ASCII))
            .putInt(pcm.size)
            .array()
        val out = ByteArray(header.size + pcm.size)
        System.arraycopy(header, 0, out, 0, header.size)
        System.arraycopy(pcm, 0, out, header.size, pcm.size)
        return out
    }

    private fun synthesizeNotesPcm16(notes: List<Pair<Int, Int>>, sampleRate: Int): ShortArray {
        val totalSamples = notes.sumOf { (sampleRate.toLong() * it.second) / 1000L }.toInt()
        val out = ShortArray(totalSamples)
        var offset = 0
        for ((freq, ms) in notes) {
            val n = ((sampleRate.toLong() * ms) / 1000L).toInt()
            val fade = minOf(n / 8, sampleRate / 50).coerceAtLeast(1)
            for (i in 0 until n) {
                if (offset + i >= out.size) break
                if (freq <= 0) {
                    out[offset + i] = 0
                } else {
                    val env = when {
                        i < fade -> i.toDouble() / fade
                        i > n - fade -> (n - i).toDouble() / fade
                        else -> 1.0
                    }
                    val v = sin(2.0 * PI * freq * i / sampleRate) * 0.45 * env
                    out[offset + i] = (v * Short.MAX_VALUE).roundToInt().toShort()
                }
            }
            offset += n
        }
        return out
    }

    private fun setStreamVolumePct(audio: AudioManager, stream: Int, pct: Int) {
        val maxVol = audio.getStreamMaxVolume(stream).coerceAtLeast(1)
        val target = ((pct.coerceIn(0, 100) * maxVol) / 100.0).roundToInt().coerceIn(0, maxVol)
        try {
            audio.setStreamVolume(stream, target, 0)
        } catch (_: Exception) {
        }
    }

    private fun getStreamVolumePct(audio: AudioManager, stream: Int): Int {
        val maxVol = audio.getStreamMaxVolume(stream).coerceAtLeast(1)
        val cur = audio.getStreamVolume(stream)
        return (cur * 100) / maxVol
    }

    private fun ringerModeName(mode: Int): String = when (mode) {
        AudioManager.RINGER_MODE_SILENT -> "silent"
        AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
        AudioManager.RINGER_MODE_NORMAL -> "normal"
        else -> "unknown"
    }

    private fun audioDeviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "builtin_speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "builtin_earpiece"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "builtin_mic"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired_headset"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired_headphones"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth_sco"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bluetooth_a2dp"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "usb_device"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "usb_headset"
        else -> "type_$type"
    }
}
