package io.paila.bridge.capabilities

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import io.paila.bridge.audio.Pcm
import io.paila.bridge.audio.SpeechAudio
import io.paila.bridge.ui.PailaHumanFormatter
import io.paila.bridge.ui.PailaTheme
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Turns text into an AAC (ADTS) recording without playing anything, for readers such as the Tolino
 * that play articles themselves. Uses its own TTS connection so PAILA's voice keeps its own queue.
 */
class SpeechFileSynthesizer(private val context: Context, private val isSpeaking: () -> Boolean) {
    private val jobLock = Any()
    @Volatile private var engine: TextToSpeech? = null
    private var enginePackage: String? = null
    @Volatile private var cancelled = false
    @Volatile private var pending: Pending? = null

    private class Pending(val id: String) {
        val done = CountDownLatch(1)
        @Volatile var ok = false
        fun finish(ok: Boolean) {
            this.ok = ok
            done.countDown()
        }
    }

    /** Called when PAILA is about to speak: both share one synthesis thread, so the recording yields. */
    fun cancel() {
        cancelled = true
        try { engine?.stop() } catch (_: Exception) {}
        pending?.finish(false)
    }

    fun shutdown() {
        cancel()
        synchronized(jobLock) { releaseEngine() }
    }

    fun synthesize(text: String, locale: Locale): JSONObject {
        if (text.length > MAX_TEXT_CHARS) return failure("Text too long")
        val spoken = PailaHumanFormatter.formatForSpeech(text)
        // Short chunks keep the shared synthesis thread responsive.
        val chunks = PailaHumanFormatter.chunkForSpeech(spoken, MAX_CHUNK_CHARS)
        if (chunks.isEmpty()) return failure("No speakable text")
        return synchronized(jobLock) {
            cancelled = false
            if (isSpeaking()) return@synchronized failure("busy")
            val dir = File(context.cacheDir, "speech-file")
            try {
                val tts = engineFor(SherpaVoiceManager.preferredEnginePackage(context))
                    ?: return@synchronized failure("TextToSpeech engine not ready")
                if (tts.setLanguage(locale) < TextToSpeech.LANG_AVAILABLE &&
                    tts.setLanguage(Locale(locale.language)) < TextToSpeech.LANG_AVAILABLE
                ) {
                    return@synchronized failure("Voice for ${locale.toLanguageTag()} not available")
                }
                tts.setSpeechRate(PailaTheme.ttsRate(context).takeIf { it.isFinite() }?.coerceIn(0.4f, 2.5f) ?: 1f)
                dir.mkdirs()
                val pcm = ByteArrayOutputStream()
                var sampleRate = 0
                for (chunk in chunks) {
                    val part = synthesizeChunk(tts, chunk, File(dir, "chunk.wav"))
                        ?: return@synchronized failure(if (cancelled) "busy" else "Synthesis failed")
                    if (sampleRate != 0 && part.sampleRate != sampleRate) {
                        return@synchronized failure("Sample rate changed")
                    }
                    sampleRate = part.sampleRate
                    pcm.write(part.bytes)
                }
                if (pcm.size() == 0 || !SpeechAudio.isAacRate(sampleRate)) {
                    return@synchronized failure("Unsupported voice output")
                }
                JSONObject()
                    .put("ok", true)
                    .put("mimeType", "audio/aac")
                    .put("sampleRate", sampleRate)
                    .put("audioBase64", Base64.getEncoder().encodeToString(encodeAac(Pcm(sampleRate, pcm.toByteArray()))))
            } catch (e: Exception) {
                failure(e.message ?: e.javaClass.simpleName)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    private fun synthesizeChunk(tts: TextToSpeech, text: String, file: File): Pcm? {
        val job = Pending(UUID.randomUUID().toString())
        pending = job
        try {
            if (cancelled || tts.synthesizeToFile(text, null, file, job.id) != TextToSpeech.SUCCESS) return null
            val finished = job.done.await(CHUNK_TIMEOUT_SEC, TimeUnit.SECONDS)
            if (!finished) tts.stop()
            return if (finished && job.ok && !cancelled) SpeechAudio.parseWav(file.readBytes()) else null
        } finally {
            pending = null
        }
    }

    private fun engineFor(packageName: String?): TextToSpeech? {
        engine?.let { if (enginePackage == packageName) return it }
        releaseEngine()
        val ready = CountDownLatch(1)
        var status = TextToSpeech.ERROR
        val created = TextToSpeech(context.applicationContext, { s ->
            status = s
            ready.countDown()
        }, packageName?.ifBlank { null })
        if (!ready.await(ENGINE_TIMEOUT_SEC, TimeUnit.SECONDS) || status != TextToSpeech.SUCCESS) {
            created.shutdown()
            return null
        }
        created.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = finish(utteranceId, true)
            @Deprecated("Deprecated in API 21")
            override fun onError(utteranceId: String?) = finish(utteranceId, false)
            override fun onError(utteranceId: String?, errorCode: Int) = finish(utteranceId, false)
            override fun onStop(utteranceId: String?, interrupted: Boolean) = finish(utteranceId, false)
            private fun finish(id: String?, ok: Boolean) {
                pending?.takeIf { it.id == id }?.finish(ok)
            }
        })
        engine = created
        enginePackage = packageName
        return created
    }

    private fun releaseEngine() {
        try { engine?.shutdown() } catch (_: Exception) {}
        engine = null
        enginePackage = null
    }

    private fun encodeAac(pcm: Pcm): ByteArray {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, pcm.sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val out = ByteArrayOutputStream(pcm.bytes.size / 8)
            val info = MediaCodec.BufferInfo()
            var fed = 0
            var inputDone = false
            var idleRounds = 0
            while (true) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(CODEC_WAIT_US)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx) ?: throw IllegalStateException("No codec buffer")
                        val n = minOf(buf.capacity() and 1.inv(), pcm.bytes.size - fed)
                        buf.clear()
                        buf.put(pcm.bytes, fed, n)
                        val timeUs = fed / 2 * 1_000_000L / pcm.sampleRate
                        fed += n
                        inputDone = fed >= pcm.bytes.size
                        codec.queueInputBuffer(
                            inIdx, 0, n, timeUs, if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                        )
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, CODEC_WAIT_US)
                if (outIdx < 0) {
                    if (inputDone && outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && ++idleRounds > MAX_IDLE_ROUNDS) {
                        throw IllegalStateException("AAC encoder stalled")
                    }
                    continue
                }
                idleRounds = 0
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val frame = ByteArray(info.size)
                    codec.getOutputBuffer(outIdx)?.apply { position(info.offset) }?.get(frame)
                    out.write(SpeechAudio.adtsHeader(pcm.sampleRate, frame.size))
                    out.write(frame)
                }
                codec.releaseOutputBuffer(outIdx, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return out.toByteArray()
            }
        } finally {
            codec.release()
        }
    }

    private fun failure(message: String) = JSONObject().put("ok", false).put("error", message)

    private companion object {
        const val MAX_TEXT_CHARS = 2_000
        const val MAX_CHUNK_CHARS = 200
        const val CHUNK_TIMEOUT_SEC = 60L
        const val ENGINE_TIMEOUT_SEC = 20L
        const val BIT_RATE = 32_000
        const val CODEC_WAIT_US = 10_000L
        const val MAX_IDLE_ROUNDS = 500
    }
}
