package io.paila.tolino

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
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
import io.paila.tolino.core.ScreenKind
import io.paila.tolino.core.SyncEngine
import io.paila.tolino.eink.EinkRefresher
import io.paila.tolino.net.UrlConnectionTransport
import io.paila.tolino.ui.CaregiverScreen
import io.paila.tolino.ui.HomeScreen
import io.paila.tolino.ui.OverviewScreen
import io.paila.tolino.ui.ReaderScreen
import java.io.File
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var repository: EditionRepository
    private lateinit var syncEngine: SyncEngine
    private lateinit var einkRefresher: EinkRefresher
    private val debounce = PageTurnDebounce(120L)
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var rootContainer: FrameLayout
    private lateinit var homeScreen: HomeScreen
    private lateinit var overviewScreen: OverviewScreen
    private lateinit var readerScreen: ReaderScreen
    private lateinit var caregiverScreen: CaregiverScreen

    private var navigator: ReadingNavigator? = null
    private var currentEdition: Edition? = null
    private var selectedPaperId: String? = null
    private var pendingHandoffCard: Handoff? = null
    private var currentScreen: ScreenKind = ScreenKind.HOME
    private var hadInputSinceResume = false
    private var isResumed = false
    private var idleAtResumeMs = 0L
    private var retryIndex = 0
    private var pailaReachable = false
    private var pendingKeyUpCodes = HashSet<Int>()

    private var screenOnReceiver: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isResumed) return
            pollHandoffAsync()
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
        syncEngine = SyncEngine(UrlConnectionTransport(), repository)
        einkRefresher = EinkRefresher(prefs.einkMode)

        // Cold start: promote any staged edition before loading.
        if (EditionRepository.canAutoSwap(ScreenKind.COLD_START, 0L)) {
            repository.promoteStaged()
        }
        currentEdition = repository.loadCurrent()

        rootContainer = FrameLayout(this)
        homeScreen = HomeScreen(
            context = this,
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
                triggerReadAloud()
            },
            onPagePrev = {
                markUserInput()
                turnReaderPage(next = false)
            },
            onPageNext = {
                markUserInput()
                turnReaderPage(next = true)
            },
            onLayoutReady = { w, h, pGap, tGap ->
                val nav = navigator
                if (nav != null) {
                    nav.setLayout(w, h, pGap, tGap)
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
            onOpenAndroidSettings = {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        )

        rootContainer.addView(homeScreen)
        rootContainer.addView(overviewScreen)
        rootContainer.addView(readerScreen)
        rootContainer.addView(caregiverScreen)
        setContentView(rootContainer)

        applyImmersiveMode()
        showScreen(ScreenKind.HOME)
        registerSystemListeners()
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        hadInputSinceResume = false
        applyImmersiveMode()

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
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.removeCallbacks(retrySyncRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        unregisterSystemListeners()
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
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
            ScreenKind.HOME, ScreenKind.COLD_START -> {
                // Consume back key on Home launcher.
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        val scanCode = event.scanCode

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
        hadInputSinceResume = true
        prefs.lastInputTimeMs = System.currentTimeMillis()
    }

    private fun showScreen(kind: ScreenKind) {
        currentScreen = kind
        homeScreen.visibility = if (kind == ScreenKind.HOME) View.VISIBLE else View.GONE
        overviewScreen.visibility = if (kind == ScreenKind.OVERVIEW) View.VISIBLE else View.GONE
        readerScreen.visibility = if (kind == ScreenKind.READER) View.VISIBLE else View.GONE
        caregiverScreen.visibility = if (kind == ScreenKind.CAREGIVER) View.VISIBLE else View.GONE

        when (kind) {
            ScreenKind.HOME -> {
                if (repository.hasStaged()) {
                    repository.promoteStaged()?.let { currentEdition = it }
                }
                renderHome()
            }
            ScreenKind.CAREGIVER -> caregiverScreen.refresh()
            else -> Unit
        }
        einkRefresher.resetCounter()
        einkRefresher.fullRefresh(rootContainer)
    }

    /** Promotes a staged edition if the current screen allows it, then updates that screen. */
    private fun swapStagedIfAllowed(): Boolean {
        // The idle time from before this resume counts until the reader touches the device.
        val idleMs = if (hadInputSinceResume) 0L else idleAtResumeMs
        if (!repository.hasStaged() || !EditionRepository.canAutoSwap(currentScreen, idleMs)) return false
        currentEdition = repository.promoteStaged() ?: return false
        when (currentScreen) {
            ScreenKind.READER -> showScreen(ScreenKind.HOME)
            ScreenKind.HOME -> renderHome()
            // Row taps resolve by index in currentEdition, so the list must match it.
            ScreenKind.OVERVIEW -> returnToOverview()
            else -> Unit
        }
        return true
    }

    private fun renderHome() {
        homeScreen.render(currentEdition, pendingHandoffCard, prefs.fontSizeSp)
    }

    private fun openOverview(paper: Paper) {
        selectedPaperId = paper.id
        overviewScreen.showPaper(paper, prefs.fontSizeSp)
        showScreen(ScreenKind.OVERVIEW)
    }

    private fun returnToOverview() {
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
        val nav = ensureNavigator(paper)
        nav.openArticle(articleIndex, 0)
        showScreen(ScreenKind.READER)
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
            readerScreen.showEndPage(nav.endPageText())
            return
        }
        val article = nav.currentArticle ?: return
        val page = nav.currentPage() ?: return
        val total = nav.totalPagesInArticle.coerceAtLeast(1)
        readerScreen.showPage(article, page, nav.fontSizeSp, nav.pageIndex + 1, total)
        nav.warmNeighbours()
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

    private fun unreachableReason(): String {
        return if (prefs.baseUrl.isBlank() || prefs.token.isBlank()) {
            "PAILA ist noch nicht verbunden"
        } else {
            "PAILA ist gerade nicht in der Nähe"
        }
    }

    private fun updatePailaReachability(reachable: Boolean) {
        pailaReachable = reachable
        readerScreen.setReadAloudAvailable(reachable, if (reachable) null else unreachableReason())
    }

    private fun triggerReadAloud() {
        val edition = currentEdition ?: return
        val nav = navigator ?: return
        val article = nav.currentArticle ?: return
        val page = nav.currentPage() ?: return
        val paragraph = page.firstVisibleParagraph().coerceIn(0, (article.paragraphs.size - 1).coerceAtLeast(0))
        val baseUrl = prefs.baseUrl
        val token = prefs.token

        if (baseUrl.isBlank() || token.isBlank()) {
            updatePailaReachability(false)
            return
        }

        readerScreen.showReadAloudPending()
        executor.execute {
            val ok = syncEngine.sendReadAloud(baseUrl, token, edition.editionId, article.id, paragraph)
            val reachable = if (ok) true else syncEngine.pollHandoffWithStatus(baseUrl, token).reachable
            mainHandler.post {
                if (!isDestroyed) {
                    pailaReachable = reachable
                    readerScreen.showReadAloudResult(ok, reachable, unreachableReason())
                }
            }
        }
    }

    private fun triggerSync(force: Boolean, fromRetry: Boolean) {
        val baseUrl = prefs.baseUrl
        val token = prefs.token
        if (baseUrl.isBlank() || token.isBlank()) {
            updatePailaReachability(false)
            return
        }

        executor.execute {
            // Retries (2 s, 5 s) are shorter than the 10 s dedupe window and must bypass it.
            val result = syncEngine.sync(baseUrl, token, force = force || fromRetry) ?: return@execute
            prefs.lastSyncStatus = result.message
            prefs.lastSyncTimeMs = result.timestampMs
            mainHandler.post {
                if (isDestroyed) return@post
                updatePailaReachability(result.ok)
                if (currentScreen == ScreenKind.CAREGIVER) {
                    caregiverScreen.updateSyncStatus(result.message)
                }
                if (result.editionUpdated) swapStagedIfAllowed()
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

    private fun pollHandoffAsync() {
        val baseUrl = prefs.baseUrl
        val token = prefs.token
        if (baseUrl.isBlank() || token.isBlank()) {
            updatePailaReachability(false)
            return
        }
        executor.execute {
            val poll = syncEngine.pollHandoffWithStatus(baseUrl, token)
            mainHandler.post {
                if (!isDestroyed) {
                    updatePailaReachability(poll.reachable)
                    handleIncomingHandoff(poll.handoff)
                }
            }
        }
    }

    private fun handleIncomingHandoff(handoff: Handoff?) {
        val available = handoff != null && repository.findArticleInAny(handoff.articleId) != null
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
        val found = repository.findArticleInAny(handoff.articleId) ?: return
        val (_, isStaged) = found
        if (isStaged) {
            repository.promoteStaged()?.let { currentEdition = it }
        }
        val edition = currentEdition ?: return
        val (paper, _) = edition.findArticle(handoff.articleId) ?: return
        selectedPaperId = paper.id
        pendingHandoffCard = null
        prefs.lastHandoffId = handoff.id
        val nav = ensureNavigator(paper)
        nav.openArticleAtParagraph(handoff.articleId, handoff.paragraph)
        showScreen(ScreenKind.READER)
        renderReader()
    }

    private fun openStockTolinoApp() {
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
                if (intent.action == Intent.ACTION_SCREEN_ON) {
                    retryIndex = 0
                    triggerSync(force = false, fromRetry = false)
                }
            }
        }
        screenOnReceiver = receiver
        registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_ON))

        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    mainHandler.post {
                        if (isResumed) triggerSync(force = false, fromRetry = false)
                    }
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
        private const val HANDOFF_POLL_INTERVAL_MS = 30_000L
        private val OFFLINE_RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L, 20_000L)
    }
}
