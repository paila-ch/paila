package io.paila.bridge.capabilities

import io.paila.bridge.ui.PailaTheme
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
    fun `apkUrl formats expected URLs for Kerstin, Thorsten, and Eva`() {
        val abis = arrayOf("arm64-v8a")
        val kerstinUrl = SherpaVoiceManager.apkUrl(SherpaVoiceManager.SherpaVoice.KERSTIN, abis)
        val thorstenUrl = SherpaVoiceManager.apkUrl(SherpaVoiceManager.SherpaVoice.THORSTEN, abis)
        val evaUrl = SherpaVoiceManager.apkUrl(SherpaVoiceManager.SherpaVoice.EVA, abis)

        assertTrue(kerstinUrl!!.endsWith("sherpa-onnx-2.0.3-arm64-v8a-deu-tts-engine-vits-piper-de_DE-kerstin-low.apk"))
        assertTrue(thorstenUrl!!.endsWith("sherpa-onnx-2.0.3-arm64-v8a-deu-tts-engine-vits-piper-de_DE-thorsten-medium.apk"))
        assertTrue(evaUrl!!.endsWith("sherpa-onnx-2.0.3-arm64-v8a-deu-tts-engine-vits-piper-de_DE-eva_k-x_low.apk"))
    }

    @Test
    fun `fromId resolves kerstin, thorsten, eva and rejects unknown`() {
        assertEquals(SherpaVoiceManager.SherpaVoice.KERSTIN, SherpaVoiceManager.SherpaVoice.fromId("kerstin"))
        assertEquals(SherpaVoiceManager.SherpaVoice.THORSTEN, SherpaVoiceManager.SherpaVoice.fromId("thorsten"))
        assertEquals(SherpaVoiceManager.SherpaVoice.EVA, SherpaVoiceManager.SherpaVoice.fromId("eva"))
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
            PailaTheme.VOICE_EVA,
            SherpaVoiceManager.resolveEffectiveVoiceId(
                savedVoice = PailaTheme.VOICE_SYSTEM,
                hasExplicitPref = false,
                detectedSherpaVoice = SherpaVoiceManager.SherpaVoice.EVA,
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
            SherpaVoiceManager.SherpaVoice.THORSTEN,
            SherpaVoiceManager.detectVoiceFromZipEntries(
                sequenceOf("AndroidManifest.xml", "assets/vits-piper-de_DE-thorsten-medium/tokens.txt")
            )
        )
        assertNull(
            SherpaVoiceManager.detectVoiceFromZipEntries(
                sequenceOf("AndroidManifest.xml", "assets/vits-piper-en_US-amy-low/tokens.txt")
            )
        )

        val tmpDir = Files.createTempDirectory("paila-apk-test").toFile()
        try {
            val validApk = File(tmpDir, "valid-eva.apk")
            ZipOutputStream(FileOutputStream(validApk)).use { zos ->
                zos.setLevel(Deflater.NO_COMPRESSION)
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(ByteArray(16))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("assets/vits-piper-de_DE-eva_k-x_low/model.onnx"))
                zos.write(ByteArray(1_050_000))
                zos.closeEntry()
            }
            assertTrue(SherpaVoiceManager.isValidApkArchive(validApk, SherpaVoiceManager.SherpaVoice.EVA))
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
}
