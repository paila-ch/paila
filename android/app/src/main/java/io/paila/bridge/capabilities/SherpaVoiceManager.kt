package io.paila.bridge.capabilities

import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import io.paila.bridge.PailaBridgeService
import io.paila.bridge.admin.PailaDeviceAdminReceiver
import io.paila.bridge.ui.PailaTheme
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile

/**
 * Manages selectable offline German Piper voices (Dii, Kerstin, Thorsten) backed by
 * `com.k2fsa.sherpa.onnx.tts.engine`. Downloads and validates the official APK in app-private
 * storage, installs via Android PackageInstaller (silently when PAILA is Device Owner, or via
 * confirmation prompt otherwise), and rebinds TTS.
 */
object SherpaVoiceManager {

    const val SHERPA_PACKAGE = "com.k2fsa.sherpa.onnx.tts.engine"
    private const val SHERPA_APK_VERSION = "2.0.3"
    private const val SHERPA_BASE_URL =
        "https://huggingface.co/csukuangfj2/sherpa-onnx-apk/resolve/main/tts-engine-new/$SHERPA_APK_VERSION"
    private const val ACTION_VOICE_INSTALL_RESULT = "io.paila.bridge.action.SHERPA_VOICE_INSTALL_RESULT"
    private const val KEY_PREVIOUS_DEFAULT_SYNTH = "sherpa_prev_default_synth"
    private const val MIN_VALID_APK_BYTES = 1_000_000L
    private const val MAX_REDIRECTS = 6

    private val SUPPORTED_SHERPA_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
    private val LANG3_RE = Regex("^[a-z]{3}$")
    private val MODEL_ID_RE = Regex("^[A-Za-z0-9._-]{2,80}$")
    private const val MAX_CACHED_APKS = 3
    private val installExecutor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "paila-voice-install").apply { isDaemon = true }
        }
    }
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val busy = AtomicBoolean(false)

    @Volatile private var cachedVoiceSourceDir: String? = null
    @Volatile private var cachedVoiceLastUpdateMs: Long = -1L
    @Volatile private var cachedDetectedModelId: String? = null

    data class VoiceCandidate(
        val id: String,
        val displayName: String,
        val lang3: String,
        val modelDirPrefix: String,
        val apkArtifactSuffix: String,
        val sizeMb: Double = 0.0,
        val gender: String = "unknown",
        val qualityTier: String = "medium",
        val slot: String = "",
        val reason: String = ""
    )

    enum class SherpaVoice(
        val id: String,
        val displayName: String,
        val modelDirPrefix: String,
        val apkArtifactSuffix: String,
        val lang3: String = "deu",
        val gender: String = "unknown",
        val qualityTier: String = "medium",
        val sizeMb: Double = 86.0
    ) {
        DII(
            id = PailaTheme.VOICE_DII,
            displayName = "Dii",
            modelDirPrefix = "vits-piper-de_DE-dii-high",
            apkArtifactSuffix = "vits-piper-de_DE-dii-high",
            lang3 = "deu",
            gender = "female",
            qualityTier = "high",
            sizeMb = 86.0
        ),
        KERSTIN(
            id = PailaTheme.VOICE_KERSTIN,
            displayName = "Kerstin",
            modelDirPrefix = "vits-piper-de_DE-kerstin-low",
            apkArtifactSuffix = "vits-piper-de_DE-kerstin-low",
            lang3 = "deu",
            gender = "female",
            qualityTier = "low",
            sizeMb = 85.8
        ),
        THORSTEN(
            id = PailaTheme.VOICE_THORSTEN,
            displayName = "Thorsten",
            modelDirPrefix = "vits-piper-de_DE-thorsten-medium",
            apkArtifactSuffix = "vits-piper-de_DE-thorsten-medium",
            lang3 = "deu",
            gender = "male",
            qualityTier = "medium",
            sizeMb = 86.0
        );

        fun toCandidate(slot: String = ""): VoiceCandidate = VoiceCandidate(
            id = id,
            displayName = displayName,
            lang3 = lang3,
            modelDirPrefix = modelDirPrefix,
            apkArtifactSuffix = apkArtifactSuffix,
            sizeMb = sizeMb,
            gender = gender,
            qualityTier = qualityTier,
            slot = slot
        )

        companion object {
            val DEFAULT: SherpaVoice = DII
            fun fromId(id: String?): SherpaVoice? = entries.firstOrNull { it.id == id }
            fun fromModelPrefix(prefix: String?): SherpaVoice? =
                entries.firstOrNull { it.modelDirPrefix == prefix }
        }
    }

    fun isBusy(): Boolean = busy.get()

    fun selectAbi(supportedAbis: Array<String> = Build.SUPPORTED_ABIS): String? =
        supportedAbis.firstOrNull { it in SUPPORTED_SHERPA_ABIS }

    fun apkUrl(voice: SherpaVoice, supportedAbis: Array<String> = Build.SUPPORTED_ABIS): String? =
        apkUrl(voice.toCandidate(), supportedAbis)

    fun apkUrl(candidate: VoiceCandidate, supportedAbis: Array<String> = Build.SUPPORTED_ABIS): String? {
        val abi = selectAbi(supportedAbis) ?: return null
        if (!LANG3_RE.matches(candidate.lang3)) return null
        if (!MODEL_ID_RE.matches(candidate.apkArtifactSuffix)) return null
        if (!MODEL_ID_RE.matches(candidate.modelDirPrefix)) return null
        return "$SHERPA_BASE_URL/sherpa-onnx-$SHERPA_APK_VERSION-$abi-${candidate.lang3}-tts-engine-${candidate.apkArtifactSuffix}.apk"
    }

    fun isSherpaInstalled(context: Context): Boolean = getPackageInfoOrNull(context, SHERPA_PACKAGE) != null

    fun resolveVoiceInputAvailable(sttMode: String, hasSpeechRecognizer: Boolean): Boolean =
        sttMode == PailaTheme.STT_IN_APP || hasSpeechRecognizer

    fun isVoiceInputAvailable(context: Context): Boolean =
        resolveVoiceInputAvailable(PailaTheme.sttMode(context), hasAnySpeechRecognizer(context))

    fun hasAnySpeechRecognizer(context: Context): Boolean = try {
        queryIntentActivitiesCompat(
            context.packageManager,
            Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        ).isNotEmpty()
    } catch (_: Exception) {
        false
    }

    fun findNonSherpaEnginePackage(context: Context): String? = try {
        val services = queryIntentServicesCompat(context.packageManager, Intent("android.intent.action.TTS_SERVICE"))
        val pkgs = services.mapNotNull { it.serviceInfo?.packageName?.takeIf(String::isNotBlank) }
            .filter { it != SHERPA_PACKAGE }
        pkgs.firstOrNull { it == "com.google.android.tts" } ?: pkgs.firstOrNull()
    } catch (_: Exception) {
        null
    }

    fun hasNonSherpaTtsEngine(context: Context): Boolean = findNonSherpaEnginePackage(context) != null

    fun detectVoiceModelFromZipEntries(entryNames: Sequence<String>): String? {
        for (name in entryNames) {
            if (!name.startsWith("assets/")) continue
            val rest = name.removePrefix("assets/")
            val dir = rest.substringBefore('/', "")
            if (dir.isNotBlank() && MODEL_ID_RE.matches(dir) &&
                (dir.startsWith("vits-") || dir.startsWith("kitten-") || dir.startsWith("kokoro-") ||
                    dir.startsWith("matcha-") || dir.startsWith("sherpa-onnx-"))
            ) {
                return dir
            }
        }
        return null
    }

    fun detectVoiceFromZipEntries(entryNames: Sequence<String>): SherpaVoice? {
        val modelDir = detectVoiceModelFromZipEntries(entryNames) ?: return null
        return SherpaVoice.fromModelPrefix(modelDir)
    }

    fun isValidApkArchive(apkFile: File, expectedVoice: SherpaVoice? = null): Boolean =
        isValidApkArchiveForModel(apkFile, expectedVoice?.modelDirPrefix)

    fun isValidApkArchiveForModel(apkFile: File, expectedModelPrefix: String?): Boolean {
        if (!apkFile.isFile || apkFile.length() < MIN_VALID_APK_BYTES) return false
        return try {
            ZipFile(apkFile).use { zip ->
                if (zip.getEntry("AndroidManifest.xml") == null) return false
                if (expectedModelPrefix.isNullOrBlank()) return true
                detectVoiceModelInZip(zip) == expectedModelPrefix
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun detectVoiceModelInZip(zip: ZipFile): String? {
        val entries = zip.entries()
        return detectVoiceModelFromZipEntries(sequence {
            while (entries.hasMoreElements()) {
                yield(entries.nextElement().name)
            }
        })
    }

    /**
     * Inspects the installed `com.k2fsa.sherpa.onnx.tts.engine` APK's `assets/` entries to
     * identify which voice model directory is currently installed on the device. Caches the result
     * per `(sourceDir, lastUpdateTime)` so UI polling never re-parses the ZIP on the main thread.
     */
    fun detectInstalledVoiceModel(context: Context): String? {
        val pkgInfo = getPackageInfoOrNull(context, SHERPA_PACKAGE) ?: run {
            cachedVoiceSourceDir = null
            cachedVoiceLastUpdateMs = -1L
            cachedDetectedModelId = null
            return null
        }
        val sourceDir = pkgInfo.applicationInfo?.sourceDir
        if (sourceDir.isNullOrBlank()) return null
        val updatedAt = pkgInfo.lastUpdateTime
        if (sourceDir == cachedVoiceSourceDir && updatedAt == cachedVoiceLastUpdateMs) {
            return cachedDetectedModelId
        }
        val detected = try {
            ZipFile(sourceDir).use { zip -> detectVoiceModelInZip(zip) }
        } catch (_: Exception) {
            null
        }
        cachedVoiceSourceDir = sourceDir
        cachedVoiceLastUpdateMs = updatedAt
        cachedDetectedModelId = detected
        return detected
    }

    fun detectInstalledVoice(context: Context): SherpaVoice? =
        SherpaVoice.fromModelPrefix(detectInstalledVoiceModel(context))

    fun resolveEffectiveVoiceId(
        savedVoice: String,
        hasExplicitPref: Boolean,
        detectedSherpaVoice: SherpaVoice?,
        hasNonSherpaEngine: Boolean,
        defaultSynthPackage: String?
    ): String = resolveEffectiveVoiceIdForModel(
        savedVoice = savedVoice,
        hasExplicitPref = hasExplicitPref,
        detectedModelId = detectedSherpaVoice?.id,
        hasNonSherpaEngine = hasNonSherpaEngine,
        defaultSynthPackage = defaultSynthPackage
    )

    fun resolveEffectiveVoiceIdForModel(
        savedVoice: String,
        hasExplicitPref: Boolean,
        detectedModelId: String?,
        hasNonSherpaEngine: Boolean,
        defaultSynthPackage: String?
    ): String {
        if (hasExplicitPref && savedVoice == PailaTheme.VOICE_SYSTEM && hasNonSherpaEngine) {
            return PailaTheme.VOICE_SYSTEM
        }
        if (!hasExplicitPref && hasNonSherpaEngine && defaultSynthPackage != SHERPA_PACKAGE) {
            return PailaTheme.VOICE_SYSTEM
        }
        if (!detectedModelId.isNullOrBlank()) {
            return SherpaVoice.fromModelPrefix(detectedModelId)?.id ?: detectedModelId
        }
        return PailaTheme.VOICE_SYSTEM
    }

    fun resolvePreferredEnginePackage(
        effectiveVoice: String,
        sherpaInstalled: Boolean,
        nonSherpaEnginePackage: String?,
        defaultSynthPackage: String?
    ): String? = when {
        effectiveVoice != PailaTheme.VOICE_SYSTEM && sherpaInstalled -> SHERPA_PACKAGE
        effectiveVoice == PailaTheme.VOICE_SYSTEM &&
            defaultSynthPackage == SHERPA_PACKAGE &&
            !nonSherpaEnginePackage.isNullOrBlank() -> nonSherpaEnginePackage
        else -> null
    }

    /**
     * Resolves the effective voice preference, honouring an explicit `system` choice when a
     * non-Sherpa engine exists while accurately reflecting pre-installed or externally replaced
     * Sherpa-ONNX APKs (including dynamic LLM-selected models).
     */
    fun effectiveVoiceId(context: Context): String = resolveEffectiveVoiceIdForModel(
        savedVoice = PailaTheme.ttsVoice(context),
        hasExplicitPref = PailaTheme.hasExplicitTtsVoice(context),
        detectedModelId = detectInstalledVoiceModel(context),
        hasNonSherpaEngine = hasNonSherpaTtsEngine(context),
        defaultSynthPackage = readDefaultSynth(context)
    )

    fun cachedApkFile(context: Context, voice: SherpaVoice): File =
        cachedApkFile(context, voice.toCandidate())

    fun cachedApkFile(context: Context, candidate: VoiceCandidate): File {
        val dir = File(context.filesDir, "voice-apks")
        if (!dir.exists()) dir.mkdirs()
        val safeKey = "${candidate.lang3}-${candidate.apkArtifactSuffix}".replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(dir, "sherpa-$SHERPA_APK_VERSION-$safeKey.apk")
    }

    fun isCached(context: Context, voice: SherpaVoice): Boolean =
        isValidApkArchiveForModel(cachedApkFile(context, voice), voice.modelDirPrefix)

    fun isCached(context: Context, candidate: VoiceCandidate): Boolean =
        isValidApkArchiveForModel(cachedApkFile(context, candidate), candidate.modelDirPrefix)

    private fun pruneCachedApks(context: Context, keepFile: File? = null, maxKeep: Int = MAX_CACHED_APKS) {
        val dir = File(context.filesDir, "voice-apks")
        val apks = dir.listFiles { f -> f.isFile && f.name.endsWith(".apk") } ?: return
        if (apks.size <= maxKeep) return
        val sorted = apks.sortedByDescending { if (keepFile != null && it.absolutePath == keepFile.absolutePath) Long.MAX_VALUE else it.lastModified() }
        sorted.drop(maxKeep).forEach { old ->
            try { old.delete() } catch (_: Exception) {}
        }
    }

    fun preferredEnginePackage(context: Context): String? = resolvePreferredEnginePackage(
        effectiveVoice = effectiveVoiceId(context),
        sherpaInstalled = isSherpaInstalled(context),
        nonSherpaEnginePackage = findNonSherpaEnginePackage(context),
        defaultSynthPackage = readDefaultSynth(context)
    )

    /** Persists the `system` choice, restores any previous system default synth, and rebinds TTS. */
    fun switchToSystemVoice(context: Context) {
        val appContext = context.applicationContext
        PailaTheme.setTtsVoice(appContext, PailaTheme.VOICE_SYSTEM)
        PailaTheme.setTtsVoiceLabel(appContext, "System")
        restoreDefaultSynthIfDeviceOwner(appContext)
        PailaBridgeService.activeMediaProvider?.reinitTts(preferredEnginePackage(appContext))
    }

    fun switchVoiceAsync(
        context: Context,
        voice: SherpaVoice,
        onStatus: (String) -> Unit,
        onUserConfirmation: ((Intent) -> Boolean)? = null,
        onDone: (Boolean, String) -> Unit
    ) = switchVoiceCandidateAsync(context, voice.toCandidate(), onStatus, onUserConfirmation, onDone)

    /**
     * Switches to any validated [VoiceCandidate] asynchronously: skips download when already
     * installed or cached, validates the APK ZIP contains [VoiceCandidate.modelDirPrefix],
     * installs via Android PackageInstaller, binds TTS to Sherpa-ONNX, and LRU-prunes old APKs.
     */
    fun switchVoiceCandidateAsync(
        context: Context,
        candidate: VoiceCandidate,
        onStatus: (String) -> Unit,
        onUserConfirmation: ((Intent) -> Boolean)? = null,
        onDone: (Boolean, String) -> Unit
    ) {
        val appContext = context.applicationContext
        if (!busy.compareAndSet(false, true)) {
            mainHandler.post { onDone(false, "Ein Stimmwechsel läuft bereits.") }
            return
        }
        installExecutor.execute {
            var okResult = false
            var msgResult = ""
            var reinitTtsOnMain = false
            try {
                if (detectInstalledVoiceModel(appContext) == candidate.modelDirPrefix) {
                    PailaTheme.setTtsVoice(appContext, candidate.id)
                    PailaTheme.setTtsVoiceLabel(appContext, candidate.displayName)
                    ensureDefaultSynthIfDeviceOwner(appContext)
                    reinitTtsOnMain = true
                    okResult = true
                    msgResult = "${candidate.displayName} ist aktiv."
                } else {
                    val apkFile = cachedApkFile(appContext, candidate)
                    var readyToInstall = true
                    if (!isCached(appContext, candidate)) {
                        if (apkFile.exists()) apkFile.delete()
                        val url = apkUrl(candidate)
                        if (url == null) {
                            msgResult = "Nicht unterstützte Stimme oder CPU-Architektur."
                            readyToInstall = false
                        } else {
                            mainHandler.post { onStatus("Lädt ${candidate.displayName}…") }
                            val err = downloadApk(url, apkFile, expectedModelPrefix = candidate.modelDirPrefix) { pct ->
                                if (pct >= 0) {
                                    mainHandler.post { onStatus("Lädt ${candidate.displayName} ($pct %)…") }
                                }
                            }
                            if (err != null) {
                                msgResult = err
                                readyToInstall = false
                            }
                        }
                    }

                    if (readyToInstall) {
                        apkFile.setLastModified(System.currentTimeMillis())
                        mainHandler.post { onStatus("Installiert ${candidate.displayName}…") }
                        val (ok, msg) = installApkViaPackageInstaller(appContext, apkFile, SHERPA_PACKAGE, onUserConfirmation)
                        if (ok) {
                            cachedVoiceSourceDir = null
                            PailaTheme.setTtsVoice(appContext, candidate.id)
                            PailaTheme.setTtsVoiceLabel(appContext, candidate.displayName)
                            ensureDefaultSynthIfDeviceOwner(appContext)
                            pruneCachedApks(appContext, keepFile = apkFile)
                            reinitTtsOnMain = true
                            okResult = true
                            msgResult = "${candidate.displayName} ist aktiv."
                        } else {
                            msgResult = msg
                        }
                    }
                }
            } catch (e: Exception) {
                msgResult = e.message ?: e.javaClass.simpleName
            } finally {
                busy.set(false)
            }
            mainHandler.post {
                if (reinitTtsOnMain) {
                    PailaBridgeService.activeMediaProvider?.reinitTts(SHERPA_PACKAGE)
                }
                onDone(okResult, msgResult)
            }
        }
    }

    private fun downloadApk(
        urlString: String,
        target: File,
        expectedModelPrefix: String?,
        onProgress: (Int) -> Unit
    ): String? {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        var conn: HttpURLConnection? = null
        try {
            var currentUrl = urlString
            var redirects = 0
            while (true) {
                val parsed = URL(currentUrl)
                if (!parsed.protocol.equals("https", ignoreCase = true)) {
                    return "Unsichere Download-Quelle abgelehnt."
                }
                val c = (parsed.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 25_000
                    readTimeout = 120_000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "PAILA-Android/1.0")
                }
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location")
                    c.disconnect()
                    if (loc.isNullOrBlank() || ++redirects > MAX_REDIRECTS) {
                        return "Download-Weiterleitung fehlgeschlagen (HTTP $code)."
                    }
                    val nextUrl = URL(parsed, loc)
                    if (!nextUrl.protocol.equals("https", ignoreCase = true)) {
                        return "Unsichere Download-Weiterleitung abgelehnt."
                    }
                    currentUrl = nextUrl.toString()
                    continue
                }
                conn = c
                if (code != HttpURLConnection.HTTP_OK) {
                    return "Download fehlgeschlagen (HTTP $code)."
                }
                break
            }
            val total = conn!!.contentLengthLong
            var downloaded = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        if (total > 0) {
                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct && (pct - lastPct >= 5 || pct == 100)) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
            if (downloaded < MIN_VALID_APK_BYTES || (total > 0 && downloaded < total)) {
                tmp.delete()
                return "Heruntergeladene Datei ist unvollständig."
            }
            if (!isValidApkArchiveForModel(tmp, expectedModelPrefix)) {
                tmp.delete()
                return "Heruntergeladenes Paket ist ungültig."
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return "APK konnte nicht gespeichert werden."
            }
            return null
        } catch (e: Exception) {
            tmp.delete()
            return "Download-Fehler: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            conn?.disconnect()
        }
    }

    @Suppress("DEPRECATION")
    private fun installApkViaPackageInstaller(
        context: Context,
        apkFile: File,
        targetPackage: String,
        onUserConfirmation: ((Intent) -> Boolean)?
    ): Pair<Boolean, String> {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(targetPackage)
            setSize(apkFile.length())
        }
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<Pair<Boolean, String>>(false to "Installation abgelaufen.")
        val action = "$ACTION_VOICE_INSTALL_RESULT.${UUID.randomUUID()}"
        var sessionId = -1
        var receiverRegistered = false

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent == null || intent.action != action) return
                val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
                if (sessionId < 0 || id != sessionId) return
                val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                when (status) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                        } else {
                            intent.getParcelableExtra(Intent.EXTRA_INTENT)
                        }
                        if (confirmIntent != null && onUserConfirmation != null) {
                            mainHandler.post {
                                val launched = try {
                                    onUserConfirmation(confirmIntent)
                                } catch (_: Exception) {
                                    false
                                }
                                if (!launched) {
                                    resultRef.set(false to "Installations-Dialog konnte nicht geöffnet werden.")
                                    try {
                                        if (sessionId >= 0) installer.abandonSession(sessionId)
                                    } catch (_: Exception) {
                                    }
                                    latch.countDown()
                                }
                            }
                        } else {
                            resultRef.set(false to "Bestätigung für Installation erforderlich.")
                            try {
                                if (sessionId >= 0) installer.abandonSession(sessionId)
                            } catch (_: Exception) {
                            }
                            latch.countDown()
                        }
                    }
                    PackageInstaller.STATUS_SUCCESS -> {
                        resultRef.set(true to "OK")
                        latch.countDown()
                    }
                    else -> {
                        if (status == PackageInstaller.STATUS_FAILURE_INVALID) {
                            apkFile.delete()
                        }
                        resultRef.set(false to (msg.ifBlank { "Installation fehlgeschlagen (Status $status)." }))
                        latch.countDown()
                    }
                }
            }
        }

        try {
            sessionId = installer.createSession(params)
            val filter = IntentFilter(action)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            receiverRegistered = true

            installer.openSession(sessionId).use { session ->
                FileInputStream(apkFile).use { input ->
                    session.openWrite("base.apk", 0, apkFile.length()).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                        session.fsync(out)
                    }
                }
                val callbackIntent = Intent(action).setPackage(context.packageName)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val pi = PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags)
                session.commit(pi.intentSender)
            }
            val completed = latch.await(90, TimeUnit.SECONDS)
            if (!completed) {
                try {
                    if (sessionId >= 0) installer.abandonSession(sessionId)
                } catch (_: Exception) {
                }
            }
            return resultRef.get()
        } catch (e: Exception) {
            try {
                if (sessionId >= 0) installer.abandonSession(sessionId)
            } catch (_: Exception) {
            }
            return false to "Installationsfehler: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            if (receiverRegistered) {
                try {
                    context.unregisterReceiver(receiver)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun readDefaultSynth(context: Context): String? = try {
        Settings.Secure.getString(context.contentResolver, "tts_default_synth")?.trim()?.takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

    @Suppress("DEPRECATION")
    private fun ensureDefaultSynthIfDeviceOwner(context: Context) {
        try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return
            if (!dpm.isDeviceOwnerApp(context.packageName)) return
            val current = readDefaultSynth(context)
            if (!current.isNullOrBlank() && current != SHERPA_PACKAGE) {
                context.getSharedPreferences(PailaBridgeService.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_PREVIOUS_DEFAULT_SYNTH, current)
                    .apply()
            }
            val admin = ComponentName(context, PailaDeviceAdminReceiver::class.java)
            dpm.setSecureSetting(admin, "tts_default_synth", SHERPA_PACKAGE)
        } catch (_: Exception) {
            // Newer Android versions restrict setSecureSetting for some keys; TextToSpeech explicit engine binding still works.
        }
    }

    @Suppress("DEPRECATION")
    private fun restoreDefaultSynthIfDeviceOwner(context: Context) {
        try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return
            if (!dpm.isDeviceOwnerApp(context.packageName)) return
            if (readDefaultSynth(context) != SHERPA_PACKAGE) return
            val prefs = context.getSharedPreferences(PailaBridgeService.PREFS_NAME, Context.MODE_PRIVATE)
            val prev = prefs.getString(KEY_PREVIOUS_DEFAULT_SYNTH, null)?.takeIf { it.isNotBlank() && it != SHERPA_PACKAGE }
            val admin = ComponentName(context, PailaDeviceAdminReceiver::class.java)
            dpm.setSecureSetting(admin, "tts_default_synth", prev)
        } catch (_: Exception) {
        }
    }

    private fun getPackageInfoOrNull(context: Context, packageName: String): PackageInfo? = try {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, 0)
        }
    } catch (_: Exception) {
        null
    }

    private fun queryIntentServicesCompat(pm: PackageManager, intent: Intent): List<ResolveInfo> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(intent, 0)
        }

    private fun queryIntentActivitiesCompat(pm: PackageManager, intent: Intent): List<ResolveInfo> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }
}
