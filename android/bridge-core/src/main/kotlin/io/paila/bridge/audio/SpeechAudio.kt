package io.paila.bridge.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Mono 16-bit PCM read from a WAV file. */
class Pcm(val sampleRate: Int, val bytes: ByteArray)

object SpeechAudio {
    private val AAC_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000)
    const val ADTS_HEADER_BYTES = 7

    /** Parses a 16-bit PCM WAV; stereo is reduced to its first channel. Returns null for anything else. */
    fun parseWav(wav: ByteArray): Pcm? {
        if (wav.size < 12 || tag(wav, 0) != "RIFF" || tag(wav, 8) != "WAVE") return null
        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var channels = 0
        var rate = 0
        while (pos + 8 <= wav.size) {
            val id = tag(wav, pos)
            val declared = buf.getInt(pos + 4)
            val start = pos + 8
            if (id == "fmt ") {
                if (start + 16 > wav.size) return null
                channels = buf.getShort(start + 2).toInt()
                rate = buf.getInt(start + 4)
                if (buf.getShort(start + 14).toInt() != 16) return null
            } else if (id == "data") {
                if (channels !in 1..2 || rate <= 0) return null
                // Some engines leave the size field unset while streaming.
                val end = if (declared < 0 || declared > wav.size - start) wav.size else start + declared
                val frame = channels * 2
                val out = ByteArray((end - start) / frame * 2)
                for (i in 0 until out.size / 2) {
                    out[i * 2] = wav[start + i * frame]
                    out[i * 2 + 1] = wav[start + i * frame + 1]
                }
                return Pcm(rate, out)
            }
            if (declared < 0) return null
            pos = start + declared + (declared and 1)
        }
        return null
    }

    fun isAacRate(sampleRate: Int): Boolean = sampleRate in AAC_RATES

    /** ADTS header for one mono AAC-LC frame of [payloadBytes]. */
    fun adtsHeader(sampleRate: Int, payloadBytes: Int): ByteArray {
        val rateIndex = AAC_RATES.indexOf(sampleRate)
        require(rateIndex >= 0) { "Unsupported AAC sample rate $sampleRate" }
        val length = payloadBytes + ADTS_HEADER_BYTES
        return byteArrayOf(
            0xFF.toByte(),
            0xF1.toByte(),
            ((1 shl 6) or (rateIndex shl 2)).toByte(),
            ((1 shl 6) or (length shr 11)).toByte(),
            (length shr 3).toByte(),
            (((length and 7) shl 5) or 0x1F).toByte(),
            0xFC.toByte()
        )
    }

    private fun tag(b: ByteArray, at: Int) = String(b, at, 4, Charsets.US_ASCII)
}
