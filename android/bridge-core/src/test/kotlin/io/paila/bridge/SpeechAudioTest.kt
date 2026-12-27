package io.paila.bridge

import io.paila.bridge.audio.SpeechAudio
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SpeechAudioTest {
    private fun wav(channels: Int, bits: Int, data: ByteArray, declared: Int = data.size): ByteArray =
        ByteBuffer.allocate(54 + data.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(46 + data.size).put("WAVE".toByteArray())
            put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort())
            putInt(22050).putInt(22050 * channels * 2).putShort((channels * 2).toShort()).putShort(bits.toShort())
            put("LIST".toByteArray()).putInt(2).putShort(0)
            put("data".toByteArray()).putInt(declared).put(data)
        }.array()

    @Test
    fun parsesMonoStereoAndUnsetDataSize() {
        val data = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        assertArrayEquals(data, SpeechAudio.parseWav(wav(1, 16, data))!!.bytes)
        assertEquals(22050, SpeechAudio.parseWav(wav(1, 16, data))!!.sampleRate)
        assertArrayEquals(data, SpeechAudio.parseWav(wav(1, 16, data, declared = -1))!!.bytes)
        assertArrayEquals(byteArrayOf(1, 2, 5, 6), SpeechAudio.parseWav(wav(2, 16, data))!!.bytes)
        assertNull(SpeechAudio.parseWav(wav(1, 8, data)))
        assertNull(SpeechAudio.parseWav(ByteArray(3)))
    }

    @Test
    fun adtsHeaderCarriesRateChannelAndLength() {
        val h = SpeechAudio.adtsHeader(22050, 300).map { it.toInt() and 0xff }
        assertEquals(0xFFF, (h[0] shl 4) or (h[1] shr 4))
        assertEquals(1, h[2] shr 6)
        assertEquals(7, (h[2] shr 2) and 0xf)
        assertEquals(1, ((h[2] and 1) shl 2) or (h[3] shr 6))
        assertEquals(307, ((h[3] and 3) shl 11) or (h[4] shl 3) or (h[5] shr 5))
    }
}
