package io.paila.tolino

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import io.paila.tolino.core.AudioFetch
import io.paila.tolino.core.AudioKey
import io.paila.tolino.core.AudioStore
import io.paila.tolino.core.AudioSync
import io.paila.tolino.core.Edition
import io.paila.tolino.core.EditionRepository
import io.paila.tolino.core.Handoff
import io.paila.tolino.core.HandoffAction
import io.paila.tolino.core.HandoffPolicy
import io.paila.tolino.core.KeyAction
import io.paila.tolino.core.KeyMap
import io.paila.tolino.core.PageTurnDebounce
import io.paila.tolino.core.Paginator
import io.paila.tolino.core.Paper
import io.paila.tolino.core.ReadingNavigator
import io.paila.tolino.core.ReadingUsage
import io.paila.tolino.core.ScreenKind
import io.paila.tolino.core.ServerDiscoverer
import io.paila.tolino.core.Slot
import io.paila.tolino.core.SyncEngine
import io.paila.tolino.core.TapSequence
import io.paila.tolino.core.TapUsage
import io.paila.tolino.core.UsageLog
import io.paila.tolino.eink.EinkRefresher
import io.paila.tolino.net.LanServerDiscovery
import io.paila.tolino.net.UrlConnectionTransport
import io.paila.tolino.ui.CaregiverScreen
import io.paila.tolino.ui.DeviceBar
import io.paila.tolino.ui.DeviceScreen
import io.paila.tolino.ui.HomeScreen
import io.paila.tolino.ui.OverviewScreen
import io.paila.tolino.ui.ReadAloudState
import io.paila.tolino.ui.ReaderScreen
import io.paila.tolino.ui.UiStyle
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var repository: EditionRepository
    private lateinit var syncEngine: SyncEngine
    private lateinit var serverDiscoverer: ServerDiscoverer
    private lateinit var einkRefresher: EinkRefresher
    private val debounce = PageTurnDebounce(120L)
    private val gameTaps = TapSequence()
    private lateinit var usage: UsageLog
    private lateinit var readingUsage: ReadingUsage
    private lateinit var tapUsage: TapUsage
    /** Counts everything a touch can set off, to find taps that do nothing. */
    private var actionsDone = 0
    private var actionsAtDown = 0
    private var tapDownX = 0f
    private var tapDownY = 0f
    private var lastUsageUploadMs = 0L
    private val executor = Executors.newSingleThreadExecutor()
    // Audio downloads take longer than syncs and must not hold them up.
    private val audioExecutor = Executors.newSingleThreadExecutor()
    private val audioPrefetchQueued = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var audioStore: AudioStore
    private lateinit var audioSync: AudioSync
    private lateinit var player: ArticlePlayer
    private lateinit var deviceStatus: DeviceStatus

    private lateinit var rootContainer: LinearLayout
    private lateinit var homeScreen: HomeScreen
    private lateinit var overviewScreen: OverviewScreen
    private lateinit var readerScreen: ReaderScreen
    private lateinit var caregiverScreen: CaregiverScreen
    private lateinit var deviceScreen: DeviceScreen
    private lateinit var radios: Radios
    private lateinit var returnButton: ReturnButton

    private var navigator: ReadingNavigator? = null
    private var currentEdition: Edition? = null
    private var selectedPaperId: String? = null
    private var pendingHandoffCard: Handoff? = null
    // A new day arrived while an article was open; the navigator still holds it.
    private var canResumeReading = false
    private var currentScreen: ScreenKind = ScreenKind.HOME
    private var screenBeforeDevice: ScreenKind = ScreenKind.HOME
    private var audioArticleId: String? = null
    private var audioUnavailableKey: String? = null
    // PAILA answered that it has no recordings; kept across articles so the label does not flicker.
    private var readAloudInactive = false
    private var hadInputSinceResume = false
    private var isResumed = false
    // Another app is in front, as opposed to the device merely sleeping.
    private var isAway = false
    private var stockTolinoOpened = false
    private var idleAtResumeMs = 0L
    private var retryIndex = 0
    /** The last sync failed on the connection; the handoff poll repeats it once PAILA answers. */
    private var syncOwed = false
    private var pendingKeyUpCodes = HashSet<Int>()

    private var screenOnReceiver: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isResumed) return
            refreshConnection()
            pollHandoffAsync()
            requestAudio()
            mainHandler.postDelayed(this, HANDOFF_POLL_INTERVAL_MS)
        }
    }

    private val retrySyncRunnable = Runnable {
        if (isResumed) {
            triggerSync(force = false, fromRetry = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = Prefs(this)
        repository = EditionRepository(File(filesDir, "editions"))
        val transport = UrlConnectionTransport()
        syncEngine = SyncEngine(transport, repository)
        serverDiscoverer = LanServerDiscovery(this)
        audioStore = AudioStore(File(filesDir, "audio"))
        audioSync = AudioSync(transport, audioStore)
        player = ArticlePlayer { onPlayerChanged() }
        einkRefresher = EinkRefresher(prefs.einkMode)
        usage = UsageLog(File(filesDir, "usage.txt"))
        readingUsage = ReadingUsage(usage, SystemClock::elapsedRealtime)
        tapUsage = TapUsage(usage, UiStyle.dp(this, 40).toFloat())
        countCrashes(usage)

        promoteStaged()

        homeScreen = HomeScreen(
            context = this,
            onSlotSelected = { slot ->
                markUserInput()
                selectSlot(slot)
            },
            onResumeReading = {
                markUserInput()
                canResumeReading = false
                showScreen(ScreenKind.READER)
                renderReader()
            },
            onPaperSelected = { paper ->
                markUserInput()
                openOverview(paper)
            },
            onOpenHandoff = { handoff ->
                markUserInput()
                openHandoffArticle(handoff)
            },
            onOpenCaregiver = {
                markUserInput()
                showScreen(ScreenKind.CAREGIVER)
            },
            onDateTap = {
                actionsDone++
                if (gameTaps.tap(SystemClock.elapsedRealtime())) openGame()
            },
            onFontSmaller = {
                markUserInput()
                changeFontSize(Paginator.prevFontSize(prefs.fontSizeSp))
            },
            onFontLarger = {
                markUserInput()
                changeFontSize(Paginator.nextFontSize(prefs.fontSizeSp))
            }
        )
        overviewScreen = OverviewScreen(
            context = this,
            onBackHome = {
                markUserInput()
                showScreen(ScreenKind.HOME)
            },
            onArticleSelected = { articleIndex ->
                markUserInput()
                openReaderArticle(articleIndex)
            },
            onPageChanged = {
                actionsDone++
                einkRefresher.recordPageTurn(overviewScreen)
            },
            onFontSmaller = {
                markUserInput()
                changeFontSize(Paginator.prevFontSize(prefs.fontSizeSp))
            },
            onFontLarger = {
                markUserInput()
                changeFontSize(Paginator.nextFontSize(prefs.fontSizeSp))
            }
        )
        readerScreen = ReaderScreen(
            context = this,
            onBackOverview = {
                markUserInput()
                returnToOverview()
            },
            onFontSmaller = {
                markUserInput()
                changeFontSize(Paginator.prevFontSize(prefs.fontSizeSp))
            },
            onFontLarger = {
                markUserInput()
                changeFontSize(Paginator.nextFontSize(prefs.fontSizeSp))
            },
            onReadAloud = {
                markUserInput()
                toggleReadAloud()
            },
            onPagePrev = {
                markUserInput()
                usage.add("turn.touch")
                turnReaderPage(next = false)
            },
            onPageNext = {
                markUserInput()
                usage.add("turn.touch")
                turnReaderPage(next = true)
            },
            onLayoutReady = { w, h, pGap, tGap, flowGap ->
                val nav = navigator
                if (nav != null) {
                    nav.setLayout(w, h, pGap, tGap, flowGap)
                    renderReader()
                }
            }
        )
        caregiverScreen = CaregiverScreen(
            context = this,
            prefs = prefs,
            onBack = {
                markUserInput()
                showScreen(ScreenKind.HOME)
            },
            onSyncNow = {
                markUserInput()
                triggerSync(force = true, fromRetry = false)
            },
            onEinkModeChanged = { mode ->
                einkRefresher.setMode(mode)
            },
            onOpenStockTolino = {
                openStockTolinoApp()
            },
            onOpenAndroidSettings = { openSettings(Settings.ACTION_SETTINGS) },
            onOpenBluetooth = { openSettings(Settings.ACTION_BLUETOOTH_SETTINGS) },
            savedAudioCount = { audioStore.savedCount() }
        )

        radios = Radios(this, prefs)
        returnButton = ReturnButton(this, prefs) { returnToReader() }
        deviceScreen = DeviceScreen(
            context = this,
            onBack = { closeDeviceScreen() },
            onOpenWifi = { openSettings(Settings.ACTION_WIFI_SETTINGS) },
            onToggleFlightMode = {
                markUserInput()
                radios.toggleFlightMode()
                refreshConnection()
            },
            onOpenBluetooth = { openSettings(Settings.ACTION_BLUETOOTH_SETTINGS) },
            onTestConnection = {
                markUserInput()
                val msg = when {
                    prefs.token.isBlank() -> "Token fehlt"
                    prefs.baseUrl.isBlank() -> "PAILA wird im WLAN gesucht …"
                    else -> "Wird geprüft …"
                }
                deviceScreen.showPaila(msg)
                triggerSync(force = true, fromRetry = false)
            },
            onOpenDeveloper = { openSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) },
            onOpenAndroidSettings = { openSettings(Settings.ACTION_SETTINGS) },
            onOpenReaderSettings = {
                markUserInput()
                showScreen(ScreenKind.CAREGIVER)
            }
        )

        val deviceBar = DeviceBar(
            this,
            onWifiHold = {
                markUserInput()
                openDeviceScreen()
            },
            onLightStep = { step ->
                markUserInput()
                deviceStatus.stepLight(step)
            }
        )
        deviceStatus = DeviceStatus(this, deviceBar)
        val screens = FrameLayout(this).apply {
            addView(homeScreen)
            addView(overviewScreen)
            addView(readerScreen)
            addView(caregiverScreen)
            addView(deviceScreen)
        }
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(deviceBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(screens, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(rootContainer)

        applyImmersiveMode()
        showScreen(ScreenKind.HOME)
        registerSystemListeners()
    }

    override fun onStart() {
        super.onStart()
        isAway = false
        stockTolinoOpened = false
        returnButton.hide()
        importGameUsage()
    }

    override fun onStop() {
        val power = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (!isFinishing && power?.isInteractive == true) {
            isAway = true
            returnButton.show()
        }
        super.onStop()
    }

    private fun returnToReader() {
        applicationContext.startActivity(
            Intent(applicationContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        hadInputSinceResume = false
        applyImmersiveMode()
        deviceStatus.start()
        refreshConnection()

        val now = System.currentTimeMillis()
        val lastInput = prefs.lastInputTimeMs
        val idleMs = if (lastInput > 0L) (now - lastInput).coerceAtLeast(0L) else 0L
        idleAtResumeMs = idleMs
        // Refresh the date header and stale banner even when no new edition arrived.
        if (!swapStagedIfAllowed() && currentScreen == ScreenKind.HOME) renderHome()

        retryIndex = 0
        triggerSync(force = false, fromRetry = false)
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.postDelayed(pollRunnable, HANDOFF_POLL_INTERVAL_MS)
    }

    override fun onPause() {
        isResumed = false
        readingUsage.pause()
        usage.save()
        player.stop()
        deviceStatus.stop()
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.removeCallbacks(retrySyncRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        returnButton.hide()
        unregisterSystemListeners()
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        audioExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveMode()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        markUserInput()
        when (currentScreen) {
            ScreenKind.READER -> returnToOverview()
            ScreenKind.OVERVIEW -> showScreen(ScreenKind.HOME)
            ScreenKind.CAREGIVER -> showScreen(ScreenKind.HOME)
            ScreenKind.DEVICE -> closeDeviceScreen()
            ScreenKind.HOME, ScreenKind.COLD_START -> {
                // Consume back key on Home launcher.
            }
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                actionsAtDown = actionsDone
                tapDownX = event.x
                tapDownY = event.y
            }
            MotionEvent.ACTION_UP -> {
                val slop = ViewConfiguration.get(this).scaledTouchSlop
                val isTap = event.eventTime - event.downTime < MAX_TAP_MS &&
                    abs(event.x - tapDownX) <= slop && abs(event.y - tapDownY) <= slop
                val counted = currentScreen == ScreenKind.HOME || currentScreen == ScreenKind.OVERVIEW ||
                    currentScreen == ScreenKind.READER
                if (isTap && counted) {
                    val before = actionsAtDown
                    val x = event.x
                    val y = event.y
                    val time = event.eventTime
                    // Android runs click listeners after this event.
                    mainHandler.postDelayed({ tapUsage.tap(x, y, time, actionsDone != before) }, CLICK_DELAY_MS)
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        val scanCode = event.scanCode
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) usage.addButton(keyCode, scanCode)

        if (currentScreen == ScreenKind.CAREGIVER && caregiverScreen.learnTarget != CaregiverScreen.LearnTarget.NONE) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                caregiverScreen.recordKey(keyCode, scanCode)
                pendingKeyUpCodes.add(keyCode)
                return true
            }
            if (event.action == KeyEvent.ACTION_UP && pendingKeyUpCodes.remove(keyCode)) {
                return true
            }
        }

        if (currentScreen == ScreenKind.READER || currentScreen == ScreenKind.OVERVIEW) {
            val action = KeyMap.map(keyCode, scanCode, prefs.getKeyConfig())
            if (action != KeyAction.NONE) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (event.repeatCount == 0 && debounce.allow(event.eventTime)) {
                        markUserInput()
                        pendingKeyUpCodes.add(keyCode)
                        usage.add("turn.key")
                        if (currentScreen == ScreenKind.READER) {
                            turnReaderPage(next = action == KeyAction.NEXT)
                        } else {
                            if (action == KeyAction.NEXT) overviewScreen.nextPage() else overviewScreen.prevPage()
                        }
                    }
                    return true
                }
                if (event.action == KeyEvent.ACTION_UP) {
                    pendingKeyUpCodes.remove(keyCode)
                    return true
                }
            }
        }

        if (currentScreen == ScreenKind.CAREGIVER && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            caregiverScreen.recordKey(keyCode, scanCode)
        }

        return super.dispatchKeyEvent(event)
    }

    private fun markUserInput() {
        actionsDone++
        hadInputSinceResume = true
        prefs.lastInputTimeMs = System.currentTimeMillis()
    }

    private fun showScreen(kind: ScreenKind) {
        player.stop()
        readingUsage.pause()
        currentScreen = kind
        homeScreen.visibility = if (kind == ScreenKind.HOME) View.VISIBLE else View.GONE
        overviewScreen.visibility = if (kind == ScreenKind.OVERVIEW) View.VISIBLE else View.GONE
        readerScreen.visibility = if (kind == ScreenKind.READER) View.VISIBLE else View.GONE
        caregiverScreen.visibility = if (kind == ScreenKind.CAREGIVER) View.VISIBLE else View.GONE
        deviceScreen.visibility = if (kind == ScreenKind.DEVICE) View.VISIBLE else View.GONE

        when (kind) {
            ScreenKind.HOME -> {
                promoteStaged()
                renderHome()
            }
            ScreenKind.CAREGIVER -> caregiverScreen.refresh()
            ScreenKind.DEVICE -> {
                refreshConnection()
                deviceScreen.showPaila(prefs.lastSyncStatus)
            }
            else -> Unit
        }
        einkRefresher.resetCounter()
        einkRefresher.fullRefresh(rootContainer)
    }

    private fun openDeviceScreen() {
        if (currentScreen == ScreenKind.DEVICE) return
        screenBeforeDevice = currentScreen
        showScreen(ScreenKind.DEVICE)
    }

    private fun closeDeviceScreen() {
        markUserInput()
        when (screenBeforeDevice) {
            ScreenKind.READER -> {
                showScreen(ScreenKind.READER)
                renderReader()
            }
            ScreenKind.OVERVIEW -> returnToOverview()
            else -> showScreen(ScreenKind.HOME)
        }
    }

    private fun refreshConnection() {
        deviceStatus.refreshWifi()
        if (currentScreen == ScreenKind.DEVICE) deviceScreen.showConnection(radios.describeWifi(), radios.flightMode)
    }

    private fun openSettings(action: String) {
        markUserInput()
        try {
            startActivity(Intent(action))
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    /** Takes over staged editions; a new day starts with its first one. */
    private fun promoteStaged() {
        if (repository.promoteStaged()) prefs.selectedSlot = null
        currentEdition = shownSlot()?.let { repository.currentEditions()[it] }
    }

    private fun shownSlot(): Slot? {
        val slots = repository.currentEditions().keys
        return prefs.selectedSlot?.takeIf { it in slots } ?: slots.firstOrNull()
    }

    private fun selectSlot(slot: Slot) {
        val edition = repository.currentEditions()[slot] ?: return
        if (edition === currentEdition) return
        prefs.selectedSlot = slot
        currentEdition = edition
        renderHome()
        einkRefresher.fullRefresh(homeScreen)
    }

    /** Shows staged editions if the reader has just woken up on a screen that allows it. */
    private fun swapStagedIfAllowed(): Boolean {
        if (!repository.hasStaged()) return false
        if (!EditionRepository.canAutoSwap(currentScreen, idleAtResumeMs, hadInputSinceResume)) return false
        when (currentScreen) {
            ScreenKind.HOME -> {
                promoteStaged()
                renderHome()
            }
            ScreenKind.CAREGIVER -> promoteStaged()
            else -> {
                val wasReading = currentScreen == ScreenKind.READER ||
                    (currentScreen == ScreenKind.DEVICE && screenBeforeDevice == ScreenKind.READER)
                canResumeReading = wasReading && navigator?.isEndPage == false
                showScreen(ScreenKind.HOME)
            }
        }
        return true
    }

    /** After a sync: new days wait for the right moment, a new edition of today only gets its button. */
    private fun showNewEditions() {
        if (swapStagedIfAllowed()) return
        if (currentEdition == null) {
            promoteStaged()
            if (currentScreen == ScreenKind.HOME) renderHome()
        } else if (currentScreen == ScreenKind.HOME) {
            homeScreen.showSlots(repository.currentEditions().keys, shownSlot())
        }
    }

    private fun renderHome() {
        homeScreen.render(
            edition = currentEdition,
            pendingHandoff = pendingHandoffCard,
            resumeArticleTitle = if (canResumeReading) navigator?.currentArticle?.title else null,
            availableSlots = repository.currentEditions().keys,
            selectedSlot = shownSlot(),
            fontSizeSp = prefs.fontSizeSp
        )
    }

    private fun openOverview(paper: Paper) {
        selectedPaperId = paper.id
        overviewScreen.showPaper(paper, prefs.fontSizeSp)
        showScreen(ScreenKind.OVERVIEW)
    }

    private fun returnToOverview() {
        if (currentScreen == ScreenKind.READER) readingUsage.backToOverview()
        val edition = currentEdition
        val paper = selectedPaperId?.let { edition?.findPaper(it) } ?: edition?.papers?.firstOrNull()
        if (paper != null) {
            overviewScreen.showPaper(paper, prefs.fontSizeSp)
            showScreen(ScreenKind.OVERVIEW)
        } else {
            showScreen(ScreenKind.HOME)
        }
    }

    private fun openReaderArticle(articleIndex: Int) {
        val paper = selectedPaperId?.let { currentEdition?.findPaper(it) } ?: return
        canResumeReading = false
        val nav = ensureNavigator(paper)
        nav.openArticle(articleIndex, 0)
        showScreen(ScreenKind.READER)
        readingUsage.articleOpened()
        renderReader()
    }

    private fun ensureNavigator(paper: Paper): ReadingNavigator {
        val existing = navigator
        if (existing != null) {
            if (existing.currentPaper.id != paper.id || existing.currentPaper.articles != paper.articles) {
                existing.setPaper(paper)
            }
            return existing
        }
        val content = readerScreen.contentView
        val w = (content.width - content.paddingLeft - content.paddingRight).coerceAtLeast(600)
        val h = (content.height - content.paddingTop - content.paddingBottom).coerceAtLeast(800)
        val created = ReadingNavigator(
            paginator = Paginator(readerScreen.lineBreaker),
            paper = paper,
            fontSizeSp = prefs.fontSizeSp,
            widthPx = w,
            heightPx = h
        )
        navigator = created
        return created
    }

    private fun renderReader() {
        val nav = navigator ?: return
        if (nav.isEndPage) {
            readingUsage.pause()
            player.stop()
            readerScreen.showEndPage(nav.endPageText())
            return
        }
        val article = nav.currentArticle ?: return
        val page = nav.currentPage() ?: return
        val total = nav.totalPagesInArticle.coerceAtLeast(1)
        readerScreen.showPage(
            article,
            page,
            nav.fontSizeSp,
            nav.pageIndex + 1,
            total,
            nav.currentTail(),
            canGoBack = nav.articleIndex > 0 || nav.pageIndex > 0,
            paperProgress = nav.overallProgress
        )
        if (currentScreen == ScreenKind.READER) {
            readingUsage.pageShown(nav.currentPaper.id, shownSlot(), article.id, lastPage = nav.pageIndex + 1 >= total)
        }
        nav.warmNeighbours()
        if (article.id != audioArticleId) {
            audioArticleId = article.id
            requestAudio()
        }
        updateReadAloudState()
    }

    private fun turnReaderPage(next: Boolean) {
        val nav = navigator ?: return
        val changed = if (next) nav.next() else nav.prev()
        if (changed) {
            renderReader()
            einkRefresher.recordPageTurn(readerScreen.contentView)
        }
    }

    private fun changeFontSize(newSizeSp: Int) {
        if (newSizeSp != prefs.fontSizeSp) usage.add("font.change")
        prefs.fontSizeSp = newSizeSp
        navigator?.setFontSize(newSizeSp)
        when (currentScreen) {
            ScreenKind.HOME -> {
                renderHome()
                einkRefresher.fullRefresh(homeScreen)
            }
            ScreenKind.OVERVIEW -> {
                overviewScreen.setFontSize(newSizeSp)
                einkRefresher.fullRefresh(overviewScreen)
            }
            ScreenKind.READER -> {
                renderReader()
                einkRefresher.fullRefresh(readerScreen.contentView)
            }
            else -> Unit
        }
    }

    private fun currentAudioKey(): String? = navigator?.takeUnless { it.isEndPage }?.currentArticle?.let(AudioKey::of)

    private fun toggleReadAloud() {
        if (player.isActive) {
            player.stop()
            return
        }
        val key = currentAudioKey() ?: return
        val page = navigator?.currentPage() ?: return
        if (!audioStore.has(key)) {
            requestAudio()
            return
        }
        // A page showing the headline starts with the headline.
        val paragraph = if (page.anchor.paragraph < 0) 0 else page.firstVisibleParagraph()
        if (player.play(audioStore.audioFile(key), audioStore.startMs(key, paragraph))) {
            usage.add("read.aloud")
        } else {
            updateReadAloudState()
        }
    }

    private fun onPlayerChanged() {
        // Sleeping would cut the sound off, so the device stays awake while it reads aloud.
        if (player.isActive) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        updateReadAloudState()
    }

    private fun updateReadAloudState() {
        val key = currentAudioKey()
        readerScreen.setReadAloudState(
            when {
                player.isActive -> ReadAloudState.PLAYING
                key != null && audioStore.has(key) -> ReadAloudState.READY
                key == null -> ReadAloudState.UNAVAILABLE
                readAloudInactive -> ReadAloudState.INACTIVE
                key == audioUnavailableKey -> ReadAloudState.UNAVAILABLE
                else -> ReadAloudState.WAITING
            }
        )
    }

    /** Fetches the open article's audio first, then the first articles of each paper. */
    private fun requestAudio() {
        val baseUrl = prefs.baseUrl.ifBlank { prefs.fallbackUrl }
        val token = prefs.token
        val edition = currentEdition
        val openArticle = navigator?.currentArticle
        if (baseUrl.isBlank() || token.isBlank() || edition == null) return
        val openKey = if (currentScreen == ScreenKind.READER) currentAudioKey() else null
        if (openKey != null && !audioStore.has(openKey)) {
            audioExecutor.execute {
                val fetched = audioSync.fetch(baseUrl, token, openKey, urgent = true)
                mainHandler.post {
                    if (isDestroyed) return@post
                    if (fetched != AudioFetch.UNREACHABLE) readAloudInactive = fetched == AudioFetch.MISSING
                    audioUnavailableKey = if (fetched == AudioFetch.UNREACHABLE) openKey else null
                    updateReadAloudState()
                }
            }
        }
        if (!audioPrefetchQueued.compareAndSet(false, true)) return
        audioExecutor.execute {
            try {
                val staged = repository.stagedEditions().values
                val articles = (repository.currentEditions().values + staged)
                    .flatMap { it.papers }.flatMap { it.articles } + listOfNotNull(openArticle)
                audioStore.prune(articles.map(AudioKey::of).toSet())
                audioSync.prefetch(baseUrl, token, staged.firstOrNull() ?: edition)
            } finally {
                audioPrefetchQueued.set(false)
            }
        }
    }

    private fun discoverAndSaveUrl(token: String): String? {
        val found = serverDiscoverer.discover(token) ?: return null
        if (found != prefs.baseUrl) {
            prefs.baseUrl = found
            mainHandler.post {
                if (!isDestroyed && currentScreen == ScreenKind.CAREGIVER) {
                    caregiverScreen.refresh()
                }
            }
        }
        return found
    }

    private fun triggerSync(force: Boolean, fromRetry: Boolean) {
        val token = prefs.token
        if (token.isBlank()) return

        executor.execute {
            val fallbackUrl = prefs.fallbackUrl
            var baseUrl = prefs.baseUrl
            if (baseUrl.isBlank()) {
                val found = discoverAndSaveUrl(token)
                baseUrl = found ?: fallbackUrl
                if (baseUrl.isBlank()) {
                    val now = System.currentTimeMillis()
                    val msg = "PAILA im WLAN nicht gefunden"
                    prefs.lastSyncStatus = msg
                    prefs.lastSyncTimeMs = now
                    usage.add("sync.fail")
                    mainHandler.post {
                        if (isDestroyed) return@post
                        syncOwed = true
                        if (currentScreen == ScreenKind.CAREGIVER) caregiverScreen.updateSyncStatus(msg)
                        if (currentScreen == ScreenKind.DEVICE) deviceScreen.showPaila(msg)
                        if (!force && retryIndex < OFFLINE_RETRY_DELAYS_MS.size) {
                            val delay = OFFLINE_RETRY_DELAYS_MS[retryIndex++]
                            mainHandler.removeCallbacks(retrySyncRunnable)
                            mainHandler.postDelayed(retrySyncRunnable, delay)
                        }
                    }
                    return@execute
                }
            }

            // Retries (2 s, 5 s) are shorter than the 10 s dedupe window and must bypass it.
            var result = syncEngine.sync(baseUrl, token, force = force || fromRetry) ?: return@execute
            if (!result.ok && result.message == "Nicht erreichbar") {
                val rediscovered = discoverAndSaveUrl(token)
                val nextUrl = when {
                    rediscovered != null && rediscovered != baseUrl -> rediscovered
                    fallbackUrl.isNotBlank() && fallbackUrl != baseUrl -> fallbackUrl
                    else -> null
                }
                if (nextUrl != null) {
                    val loadedBefore = result.editionUpdated
                    result = syncEngine.sync(nextUrl, token, force = true) ?: result
                    result = result.copy(editionUpdated = result.editionUpdated || loadedBefore)
                }
            }
            prefs.lastSyncStatus = result.message
            prefs.lastSyncTimeMs = result.timestampMs
            usage.add(if (result.ok) "sync.ok" else "sync.fail")
            if (result.ok) uploadUsage(token)
            mainHandler.post {
                if (isDestroyed) return@post
                syncOwed = result.retryWhenReachable
                requestAudio()
                if (currentScreen == ScreenKind.CAREGIVER) {
                    caregiverScreen.updateSyncStatus(result.message)
                }
                if (currentScreen == ScreenKind.DEVICE) deviceScreen.showPaila(result.message)
                if (result.editionUpdated) showNewEditions()
                if (!result.ok && !force && retryIndex < OFFLINE_RETRY_DELAYS_MS.size) {
                    val delay = OFFLINE_RETRY_DELAYS_MS[retryIndex++]
                    mainHandler.removeCallbacks(retrySyncRunnable)
                    mainHandler.postDelayed(retrySyncRunnable, delay)
                } else if (result.ok || !fromRetry) {
                    retryIndex = 0
                }
                handleIncomingHandoff(result.handoff)
            }
        }
    }

    /** On the sync thread, after PAILA answered. */
    private fun uploadUsage(token: String) {
        lastUsageUploadMs = SystemClock.elapsedRealtime()
        val battery = getSystemService(BatteryManager::class.java)
        usage.set("battery", battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
        usage.set("font.size", prefs.fontSizeSp)
        usage.set("version", packageManager.getPackageInfo(packageName, 0).versionCode)
        val urls = listOf(prefs.baseUrl, prefs.fallbackUrl).filter { it.isNotBlank() }.distinct()
        usage.upload { json -> urls.any { syncEngine.uploadUsage(it, token, json) } }
    }

    /** Bergretter stays offline and only hands its daily counts to this app. */
    private fun importGameUsage() {
        executor.execute {
            try {
                val counts = contentResolver.call(Uri.parse("content://$GAME_PACKAGE.usage"), "counts", null, null)
                    ?: return@execute
                for (key in counts.keySet()) {
                    val (date, name) = key.split(' ').takeIf { it.size == 2 } ?: continue
                    usage.put(date, name, counts.getInt(key))
                }
            } catch (_: RuntimeException) {
                // Not installed, or it could not start.
            }
        }
    }

    private fun countCrashes(log: UsageLog) {
        val system = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            log.add("crash.reader")
            log.save()
            system?.uncaughtException(thread, error)
        }
    }

    private fun pollHandoffAsync() {
        val token = prefs.token
        if (token.isBlank()) return
        executor.execute {
            val fallbackUrl = prefs.fallbackUrl
            var baseUrl = prefs.baseUrl
            if (baseUrl.isBlank()) {
                baseUrl = discoverAndSaveUrl(token) ?: fallbackUrl
                if (baseUrl.isBlank()) return@execute
            }
            var poll = syncEngine.pollHandoffWithStatus(baseUrl, token)
            if (!poll.reachable) {
                val rediscovered = discoverAndSaveUrl(token)
                val nextUrl = when {
                    rediscovered != null && rediscovered != baseUrl -> rediscovered
                    fallbackUrl.isNotBlank() && fallbackUrl != baseUrl -> fallbackUrl
                    else -> null
                }
                if (nextUrl != null) {
                    poll = syncEngine.pollHandoffWithStatus(nextUrl, token)
                }
            }
            if (poll.reachable && SystemClock.elapsedRealtime() - lastUsageUploadMs >= USAGE_UPLOAD_INTERVAL_MS) {
                uploadUsage(token)
            }
            mainHandler.post {
                if (isDestroyed) return@post
                handleIncomingHandoff(poll.handoff)
                if (poll.reachable && syncOwed && isResumed) {
                    syncOwed = false
                    mainHandler.removeCallbacks(retrySyncRunnable)
                    triggerSync(force = false, fromRetry = true)
                }
            }
        }
    }

    private fun handleIncomingHandoff(handoff: Handoff?) {
        val available = handoff != null && repository.findArticle(handoff.articleId) != null
        val onHomeOrNoInput = currentScreen == ScreenKind.HOME || !hadInputSinceResume
        val decision = HandoffPolicy.decide(
            handoff = handoff,
            lastHandledId = prefs.lastHandoffId,
            articleAvailableLocally = available,
            onHomeOrNoInputSinceResume = onHomeOrNoInput,
            nowEpochMs = System.currentTimeMillis()
        )
        when (decision) {
            HandoffAction.IGNORE -> Unit
            HandoffAction.OPEN_NOW -> if (handoff != null) openHandoffArticle(handoff)
            HandoffAction.SHOW_CARD -> {
                pendingHandoffCard = handoff
                if (currentScreen == ScreenKind.HOME) renderHome()
            }
        }
    }

    private fun openHandoffArticle(handoff: Handoff) {
        val found = repository.findArticle(handoff.articleId, shownSlot()) ?: return
        if (found.isStaged) promoteStaged()
        val edition = repository.currentEditions()[found.slot] ?: return
        val (paper, _) = edition.findArticle(handoff.articleId) ?: return
        prefs.selectedSlot = found.slot
        currentEdition = edition
        selectedPaperId = paper.id
        canResumeReading = false
        pendingHandoffCard = null
        prefs.lastHandoffId = handoff.id
        val nav = ensureNavigator(paper)
        nav.openArticleAtParagraph(handoff.articleId, handoff.paragraph)
        showScreen(ScreenKind.READER)
        renderReader()
    }

    /** Easter egg: five taps on the date. Waking up later leads back to the newspaper; the game keeps its state. */
    private fun openGame() {
        markUserInput()
        try {
            startActivity(Intent().setClassName(GAME_PACKAGE, "$GAME_PACKAGE.GameActivity"))
        } catch (_: ActivityNotFoundException) {
            // Not installed: stays a secret.
        }
    }

    private fun openStockTolinoApp() {
        // Opened on purpose, so waking up does not lead back to the newspaper.
        stockTolinoOpened = true
        val launch = packageManager.getLaunchIntentForPackage(STOCK_TOLINO_PACKAGE)
        if (launch != null) {
            startActivity(launch)
            return
        }
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            setPackage(STOCK_TOLINO_PACKAGE)
        }
        val resolved = packageManager.queryIntentActivities(homeIntent, 0).firstOrNull()
        if (resolved != null) {
            val explicit = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                component = ComponentName(resolved.activityInfo.packageName, resolved.activityInfo.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(explicit)
        }
    }

    @Suppress("DEPRECATION")
    private fun applyImmersiveMode() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    private fun registerSystemListeners() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF) {
                    // Keeps the button off the sleep picture.
                    returnButton.hide()
                    return
                }
                if (intent.action == Intent.ACTION_SCREEN_ON) {
                    if (isAway && stockTolinoOpened) returnButton.show() else if (isAway) returnToReader()
                    retryIndex = 0
                    triggerSync(force = false, fromRetry = false)
                }
            }
        }
        screenOnReceiver = receiver
        registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) })

        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    mainHandler.post {
                        if (!isResumed) return@post
                        refreshConnection()
                        triggerSync(force = false, fromRetry = false)
                    }
                }

                override fun onLost(network: Network) {
                    mainHandler.post { if (isResumed) refreshConnection() }
                }
            }
            networkCallback = cb
            cm?.registerDefaultNetworkCallback(cb)
        } catch (_: Exception) {
            networkCallback = null
        }
    }

    private fun unregisterSystemListeners() {
        screenOnReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) {}
        }
        screenOnReceiver = null

        networkCallback?.let { cb ->
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.unregisterNetworkCallback(cb)
            } catch (_: Exception) {}
        }
        networkCallback = null
    }

    companion object {
        private const val STOCK_TOLINO_PACKAGE = "de.telekom.epub"
        private const val GAME_PACKAGE = "io.paila.bergretter"
        private const val HANDOFF_POLL_INTERVAL_MS = 30_000L
        private const val USAGE_UPLOAD_INTERVAL_MS = 5 * 60_000L
        private const val MAX_TAP_MS = 300L
        private const val CLICK_DELAY_MS = 100L
        private val OFFLINE_RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L, 20_000L)
    }
}
