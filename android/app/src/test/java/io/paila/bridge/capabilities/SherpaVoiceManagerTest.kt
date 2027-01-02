package io.paila.bridge.capabilities

import io.paila.bridge.ui.PailaTheme
import io.paila.bridge.ui.UiProfile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SherpaVoiceManagerTest {

    @Test
    fun `selectAbi chooses first supported ABI`() {
        assertEquals("arm64-v8a", SherpaVoiceManager.selectAbi(arrayOf("arm64-v8a", "armeabi-v7a")))
        assertEquals("armeabi-v7a", SherpaVoiceManager.selectAbi(arrayOf("mips", "armeabi-v7a")))
        assertNull(SherpaVoiceManager.selectAbi(arrayOf("riscv64")))
    }

    @Test
    fun `apkUrl formats expected URLs for Dii, Kerstin, and Thorsten`() {
        val abis = arrayOf("arm64-v8a")
        val diiUrl = SherpaVoiceManager.apkUrl(SherpaVoiceManager.SherpaVoice.DII, abis)
        val kerstinUrl = SherpaVoiceManager.apkUrl(SherpaVoiceManager.SherpaVoice.KERSTIN, abis)
        val thorstenUrl = SherpaVoiceManager.apkUrl(SherpaVoiceManager.SherpaVoice.THORSTEN, abis)

        assertTrue(diiUrl!!.endsWith("sherpa-onnx-2.0.3-arm64-v8a-deu-tts-engine-vits-piper-de_DE-dii-high.apk"))
        assertTrue(kerstinUrl!!.endsWith("sherpa-onnx-2.0.3-arm64-v8a-deu-tts-engine-vits-piper-de_DE-kerstin-low.apk"))
        assertTrue(thorstenUrl!!.endsWith("sherpa-onnx-2.0.3-arm64-v8a-deu-tts-engine-vits-piper-de_DE-thorsten-medium.apk"))
    }

    @Test
    fun `fromId resolves dii, kerstin, thorsten and rejects unknown`() {
        assertEquals(SherpaVoiceManager.SherpaVoice.DII, SherpaVoiceManager.SherpaVoice.DEFAULT)
        assertEquals(SherpaVoiceManager.SherpaVoice.DII, SherpaVoiceManager.SherpaVoice.fromId("dii"))
        assertEquals(SherpaVoiceManager.SherpaVoice.KERSTIN, SherpaVoiceManager.SherpaVoice.fromId("kerstin"))
        assertEquals(SherpaVoiceManager.SherpaVoice.THORSTEN, SherpaVoiceManager.SherpaVoice.fromId("thorsten"))
        assertNull(SherpaVoiceManager.SherpaVoice.fromId("eva"))
        assertNull(SherpaVoiceManager.SherpaVoice.fromId("system"))
        assertNull(SherpaVoiceManager.SherpaVoice.fromId("unknown"))
    }

    @Test
    fun `resolveEffectiveVoiceId honours explicit system choice and reflects actual installed Sherpa voice`() {
        // Explicit "system" when non-Sherpa engine exists must stay "system" even if Sherpa APK is still installed.
        assertEquals(
            PailaTheme.VOICE_SYSTEM,
            SherpaVoiceManager.resolveEffectiveVoiceId(
                savedVoice = PailaTheme.VOICE_SYSTEM,
                hasExplicitPref = true,
                detectedSherpaVoice = SherpaVoiceManager.SherpaVoice.KERSTIN,
                hasNonSherpaEngine = true,
                defaultSynthPackage = SherpaVoiceManager.SHERPA_PACKAGE
            )
        )

        // Unset pref on device with Google TTS as default stays "system" even if Sherpa is installed.
        assertEquals(
            PailaTheme.VOICE_SYSTEM,
            SherpaVoiceManager.resolveEffectiveVoiceId(
                savedVoice = PailaTheme.VOICE_SYSTEM,
                hasExplicitPref = false,
                detectedSherpaVoice = SherpaVoiceManager.SherpaVoice.KERSTIN,
                hasNonSherpaEngine = true,
                defaultSynthPackage = "com.google.android.tts"
            )
        )

        // Unset pref on Sherpa-only device (e.g. Boox/LineageOS without GApps) detects installed Sherpa voice.
        assertEquals(
            PailaTheme.VOICE_DII,
            SherpaVoiceManager.resolveEffectiveVoiceId(
                savedVoice = PailaTheme.VOICE_SYSTEM,
                hasExplicitPref = false,
                detectedSherpaVoice = SherpaVoiceManager.SherpaVoice.DII,
                hasNonSherpaEngine = false,
                defaultSynthPackage = null
            )
        )

        // Stale saved voice when Sherpa was uninstalled falls back to "system".
        assertEquals(
            PailaTheme.VOICE_SYSTEM,
            SherpaVoiceManager.resolveEffectiveVoiceId(
                savedVoice = PailaTheme.VOICE_THORSTEN,
                hasExplicitPref = true,
                detectedSherpaVoice = null,
                hasNonSherpaEngine = true,
                defaultSynthPackage = null
            )
        )

        // If Sherpa APK was externally replaced with another voice, UI reflects actual installed voice.
        assertEquals(
            PailaTheme.VOICE_THORSTEN,
            SherpaVoiceManager.resolveEffectiveVoiceId(
                savedVoice = PailaTheme.VOICE_KERSTIN,
                hasExplicitPref = true,
                detectedSherpaVoice = SherpaVoiceManager.SherpaVoice.THORSTEN,
                hasNonSherpaEngine = true,
                defaultSynthPackage = SherpaVoiceManager.SHERPA_PACKAGE
            )
        )
    }

    @Test
    fun `resolvePreferredEnginePackage routes Sherpa vs fallback non-Sherpa system engine`() {
        assertEquals(
            SherpaVoiceManager.SHERPA_PACKAGE,
            SherpaVoiceManager.resolvePreferredEnginePackage(
                effectiveVoice = PailaTheme.VOICE_KERSTIN,
                sherpaInstalled = true,
                nonSherpaEnginePackage = "com.google.android.tts",
                defaultSynthPackage = "com.google.android.tts"
            )
        )

        // When user switches back to System while tts_default_synth is still Sherpa, pick non-Sherpa engine explicitly.
        assertEquals(
            "com.google.android.tts",
            SherpaVoiceManager.resolvePreferredEnginePackage(
                effectiveVoice = PailaTheme.VOICE_SYSTEM,
                sherpaInstalled = true,
                nonSherpaEnginePackage = "com.google.android.tts",
                defaultSynthPackage = SherpaVoiceManager.SHERPA_PACKAGE
            )
        )

        assertNull(
            SherpaVoiceManager.resolvePreferredEnginePackage(
                effectiveVoice = PailaTheme.VOICE_SYSTEM,
                sherpaInstalled = true,
                nonSherpaEnginePackage = "com.google.android.tts",
                defaultSynthPackage = "com.google.android.tts"
            )
        )
    }

    @Test
    fun `detectVoiceFromZipEntries and isValidApkArchive validate ZIP structure and model prefix`() {
        assertEquals(
            SherpaVoiceManager.SherpaVoice.DII,
            SherpaVoiceManager.detectVoiceFromZipEntries(
                sequenceOf("AndroidManifest.xml", "assets/vits-piper-de_DE-dii-high/tokens.txt")
            )
        )
        assertEquals(
            SherpaVoiceManager.SherpaVoice.THORSTEN,
            SherpaVoiceManager.detectVoiceFromZipEntries(
                sequenceOf("AndroidManifest.xml", "assets/vits-piper-de_DE-thorsten-medium/tokens.txt")
            )
        )
        assertNull(
            SherpaVoiceManager.detectVoiceFromZipEntries(
                sequenceOf("AndroidManifest.xml", "assets/vits-piper-de_DE-eva_k-x_low/tokens.txt")
            )
        )
        assertNull(
            SherpaVoiceManager.detectVoiceFromZipEntries(
                sequenceOf("AndroidManifest.xml", "assets/vits-piper-en_US-amy-low/tokens.txt")
            )
        )

        val tmpDir = Files.createTempDirectory("paila-apk-test").toFile()
        try {
            val validApk = File(tmpDir, "valid-dii.apk")
            ZipOutputStream(FileOutputStream(validApk)).use { zos ->
                zos.setLevel(Deflater.NO_COMPRESSION)
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(ByteArray(16))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("assets/vits-piper-de_DE-dii-high/model.onnx"))
                zos.write(ByteArray(1_050_000))
                zos.closeEntry()
            }
            assertTrue(SherpaVoiceManager.isValidApkArchive(validApk, SherpaVoiceManager.SherpaVoice.DII))
            assertFalse(SherpaVoiceManager.isValidApkArchive(validApk, SherpaVoiceManager.SherpaVoice.KERSTIN))
            assertTrue(SherpaVoiceManager.isValidApkArchive(validApk, null))

            val corruptFile = File(tmpDir, "corrupt.apk")
            corruptFile.writeBytes(ByteArray(1_100_000) { 0x41 })
            assertFalse(SherpaVoiceManager.isValidApkArchive(corruptFile, null))

            val tooSmallZip = File(tmpDir, "tiny.apk")
            ZipOutputStream(FileOutputStream(tooSmallZip)).use { zos ->
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(byteArrayOf(1, 2, 3))
                zos.closeEntry()
            }
            assertFalse(SherpaVoiceManager.isValidApkArchive(tooSmallZip, null))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `sanitizeTtsRate clamps bounds and rejects non-finite values`() {
        assertEquals(0.5f, PailaTheme.sanitizeTtsRate(0.1f))
        assertEquals(1.5f, PailaTheme.sanitizeTtsRate(3.0f))
        assertEquals(1.15f, PailaTheme.sanitizeTtsRate(1.15f))
        assertEquals(PailaTheme.DEFAULT_TTS_RATE, PailaTheme.sanitizeTtsRate(Float.NaN))
        assertEquals(PailaTheme.DEFAULT_TTS_RATE, PailaTheme.sanitizeTtsRate(Float.POSITIVE_INFINITY))
    }

    @Test
    fun `resolvePreferredEnginePackage returns null when Sherpa is uninstalled and isBusy starts false`() {
        assertFalse(SherpaVoiceManager.isBusy())
        assertNull(
            SherpaVoiceManager.resolvePreferredEnginePackage(
                effectiveVoice = PailaTheme.VOICE_KERSTIN,
                sherpaInstalled = false,
                nonSherpaEnginePackage = "com.google.android.tts",
                defaultSynthPackage = "com.google.android.tts"
            )
        )
        assertEquals(
            PailaTheme.VOICE_KERSTIN,
            SherpaVoiceManager.resolveEffectiveVoiceId(
                savedVoice = PailaTheme.VOICE_SYSTEM,
                hasExplicitPref = true,
                detectedSherpaVoice = SherpaVoiceManager.SherpaVoice.KERSTIN,
                hasNonSherpaEngine = false,
                defaultSynthPackage = null
            )
        )
    }

    @Test
    fun `NotificationBridge suppresses Device Owner TTS update alerts only`() {
        assertTrue(
            NotificationBridge.shouldSuppressSystemAlert(
                packageName = "android",
                channelId = "DEVICE_ADMIN_ALERTS",
                tag = SherpaVoiceManager.SHERPA_PACKAGE
            )
        )
        assertFalse(
            NotificationBridge.shouldSuppressSystemAlert(
                packageName = "android",
                channelId = "DEVICE_ADMIN_ALERTS",
                tag = "com.example.other"
            )
        )
        assertFalse(
            NotificationBridge.shouldSuppressSystemAlert(
                packageName = "com.whatsapp",
                channelId = "DEVICE_ADMIN_ALERTS",
                tag = SherpaVoiceManager.SHERPA_PACKAGE
            )
        )
        assertFalse(
            NotificationBridge.shouldSuppressSystemAlert(
                packageName = "android",
                channelId = "OTHER_CHANNEL",
                tag = SherpaVoiceManager.SHERPA_PACKAGE
            )
        )
        assertFalse(
            NotificationBridge.shouldSuppressSystemAlert(
                packageName = "android",
                channelId = null,
                tag = SherpaVoiceManager.SHERPA_PACKAGE
            )
        )
        assertFalse(
            NotificationBridge.shouldSuppressSystemAlert(
                packageName = "android",
                channelId = "DEVICE_ADMIN_ALERTS",
                tag = null
            )
        )
        assertFalse(
            NotificationBridge.shouldSuppressSystemAlert(
                packageName = null,
                channelId = "DEVICE_ADMIN_ALERTS",
                tag = SherpaVoiceManager.SHERPA_PACKAGE
            )
        )
    }

    @Test
    fun `legacy voice and STT prefs sanitize safely and voice input availability gates mic buttons`() {
        assertFalse(PailaTheme.isExplicitTtsVoice(null))
        assertFalse(PailaTheme.isExplicitTtsVoice(""))
        assertFalse(PailaTheme.isExplicitTtsVoice("bad voice!"))
        assertTrue(PailaTheme.isExplicitTtsVoice("eva"))
        assertTrue(PailaTheme.isExplicitTtsVoice(PailaTheme.VOICE_SYSTEM))
        assertTrue(PailaTheme.isExplicitTtsVoice(PailaTheme.VOICE_DII))
        assertEquals(PailaTheme.VOICE_SYSTEM, PailaTheme.resolveTtsVoice("bad voice!"))
        assertEquals(PailaTheme.VOICE_DII, PailaTheme.resolveTtsVoice("dii"))
        assertEquals(
            PailaTheme.VOICE_DII,
            SherpaVoiceManager.resolveEffectiveVoiceId(
                savedVoice = PailaTheme.resolveTtsVoice("bad voice!"),
                hasExplicitPref = PailaTheme.isExplicitTtsVoice("bad voice!"),
                detectedSherpaVoice = SherpaVoiceManager.SherpaVoice.DII,
                hasNonSherpaEngine = true,
                defaultSynthPackage = SherpaVoiceManager.SHERPA_PACKAGE
            )
        )

        assertEquals(PailaTheme.STT_SYSTEM, PailaTheme.resolveSttMode(null))
        assertEquals(PailaTheme.STT_SYSTEM, PailaTheme.resolveSttMode("auto"))
        assertEquals(PailaTheme.STT_SYSTEM, PailaTheme.resolveSttMode("offline"))
        assertEquals(PailaTheme.STT_IN_APP, PailaTheme.resolveSttMode(PailaTheme.STT_IN_APP))

        assertFalse(SherpaVoiceManager.resolveVoiceInputAvailable(PailaTheme.STT_SYSTEM, hasSpeechRecognizer = false))
        assertTrue(SherpaVoiceManager.resolveVoiceInputAvailable(PailaTheme.STT_SYSTEM, hasSpeechRecognizer = true))
        assertTrue(SherpaVoiceManager.resolveVoiceInputAvailable(PailaTheme.STT_IN_APP, hasSpeechRecognizer = false))
    }

    @Test
    fun `resolveTtsRate defaults to 0_7f in SIMPLE mode unless caregiver overrides`() {
        assertEquals(0.7f, PailaTheme.resolveTtsRate(storedRate = null, profile = UiProfile.SIMPLE))
        assertEquals(1.0f, PailaTheme.resolveTtsRate(storedRate = null, profile = UiProfile.STANDARD))
        assertEquals(1.15f, PailaTheme.resolveTtsRate(storedRate = 1.15f, profile = UiProfile.SIMPLE))
        assertEquals(0.85f, PailaTheme.resolveTtsRate(storedRate = 0.85f, profile = UiProfile.STANDARD))
        assertEquals(0.7f, PailaTheme.resolveTtsRate(storedRate = Float.NaN, profile = UiProfile.SIMPLE))
        assertEquals(1.0f, PailaTheme.resolveTtsRate(storedRate = Float.NaN, profile = UiProfile.STANDARD))
    }

    @Test
    fun `MediaProvider interactive silence and duration pre-check rejects taps and silence`() {
        assertEquals(12_800, MediaProvider.minInteractivePcmBytes(16_000))

        // Too short (< 0.4 s / < 12,800 bytes at 16 kHz) even if loud
        val shortLoud = pcm16Constant(sampleCount = 4_000, amplitude = 2000)
        val shortCheck = MediaProvider.evaluateInteractivePcm(shortLoud, 16_000)
        assertFalse(shortCheck.ok)
        assertEquals(MediaProvider.InteractiveRecordingRejectReason.TOO_SHORT, shortCheck.rejectReason)
        assertFalse(MediaProvider.hasAudibleSpeech(shortLoud, 16_000))

        // Long enough (>= 0.4 s) but pure silence
        val silent = ByteArray(16_000)
        val silentCheck = MediaProvider.evaluateInteractivePcm(silent, 16_000)
        assertFalse(silentCheck.ok)
        assertEquals(MediaProvider.InteractiveRecordingRejectReason.SILENT, silentCheck.rejectReason)

        // Long enough but low background hum (amplitude 40 -> ~ -58 dB)
        val lowHum = pcm16Constant(sampleCount = 8_000, amplitude = 40)
        assertFalse(MediaProvider.hasAudibleSpeech(lowHum, 16_000))

        // Long enough with audible speech (>= 12,800 bytes, amplitude 1200)
        val speech = pcm16Constant(sampleCount = 8_000, amplitude = 1200)
        val speechCheck = MediaProvider.evaluateInteractivePcm(speech, 16_000)
        assertTrue(speechCheck.ok)
        assertNull(speechCheck.rejectReason)

        // Brief speech followed by 2 seconds of silence still passes via active-frame RMS
        val briefSpeech = pcm16Constant(sampleCount = 3_200, amplitude = 900)
        val trailingSilence = ByteArray(64_000)
        val mixed = ByteArray(briefSpeech.size + trailingSilence.size)
        System.arraycopy(briefSpeech, 0, mixed, 0, briefSpeech.size)
        assertTrue(MediaProvider.hasAudibleSpeech(mixed, 16_000))

        // A few ms of tap noise in the trailing partial frame is not speech
        val tapTail = ByteArray(64_000) + pcm16Constant(sampleCount = 80, amplitude = 1000)
        assertFalse(MediaProvider.hasAudibleSpeech(tapTail, 16_000))
    }

    private fun pcm16Constant(sampleCount: Int, amplitude: Short): ByteArray {
        val bb = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            bb.putShort(amplitude)
        }
        return bb.array()
    }
}
