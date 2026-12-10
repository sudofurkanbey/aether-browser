package com.aether.browser

import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.aether.browser.core.downloader.AetherVaultManager
import com.aether.browser.core.downloader.MediaSnifferEngine
import com.aether.browser.core.downloader.ScopedDownloadManager
import com.aether.browser.core.storage.AetherLocalStore
import com.aether.browser.core.network.AetherApplicationContext
import com.aether.browser.core.network.AetherTunnelState
import com.aether.browser.core.network.AetherVpnService
import com.aether.browser.core.network.AetherVpnWidgetProvider
import com.aether.browser.core.network.DohResolver
import com.aether.browser.core.network.LocalDpiProxyServer
import com.aether.browser.core.player.AetherLocalVideoPlayer
import com.aether.browser.core.security.MalwareShieldEngine
import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * FlutterActivity Bridge + Memory-Safe Multi-Tab WebView Engine.
 */
class MainActivity : FlutterFragmentActivity() {

    companion object {
        const val ACTION_REQUEST_VPN = "com.aether.browser.ACTION_REQUEST_VPN"
        private const val ENGINE_CHANNEL = "com.aether.browser/engine"
        private const val WEBVIEW_VIEW_TYPE = "com.aether.browser/webview"
        private const val LOCAL_PLAYER_VIEW_TYPE = "com.aether.browser/local_player"
        private const val VPN_REQUEST_CODE = 7701
        private const val INCOGNITO_PROFILE_NAME = "aether_incognito"
        private const val HARDENED_MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
        private const val HARDENED_DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
    }

    private lateinit var dohResolver: DohResolver
    private lateinit var malwareShield: MalwareShieldEngine
    private lateinit var dpiProxyServer: LocalDpiProxyServer
    private lateinit var mediaSniffer: MediaSnifferEngine
    private lateinit var vaultManager: AetherVaultManager
    private lateinit var localStore: AetherLocalStore
    private lateinit var downloadManager: ScopedDownloadManager
    private var localVideoPlayer: AetherLocalVideoPlayer? = null
    private val vaultExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun getOrCreateLocalPlayer(): AetherLocalVideoPlayer =
        localVideoPlayer ?: AetherLocalVideoPlayer(applicationContext).also { localVideoPlayer = it }

    private fun isVaultAccessAllowed(): Boolean =
        !vaultManager.isPasswordEnabled() ||
            (vaultSessionUnlocked && vaultManager.isVaultUnlockedInMemory())

    private fun lockVaultSession() {
        vaultSessionUnlocked = false
        vaultBackgroundedAtMs = 0L
        if (::vaultManager.isInitialized) {
            vaultManager.lockVault()
            vaultManager.clearPreviewCache()
        }
    }

    private fun isAllowedPublicFilePath(path: String): Boolean {
        return try {
            val baseDir = java.io.File(
                getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS),
                "Aether"
            ).canonicalPath + java.io.File.separator
            java.io.File(path).canonicalPath.startsWith(baseDir)
        } catch (_: Exception) {
            false
        }
    }

    private fun isSafeHttpUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return false
        }
        return try {
            val host = java.net.URI(trimmed).host?.lowercase()?.trim('[', ']') ?: ""
            host.isNotBlank() &&
                host != "localhost" &&
                host != "127.0.0.1" &&
                host != "0.0.0.0" &&
                host != "::1" &&
                host != "169.254.169.254" &&
                !host.endsWith(".local")
        } catch (_: Exception) {
            false
        }
    }

    private var tabContainer: FrameLayout? = null
    private val tabWebViews = LinkedHashMap<String, WebView>(8, 0.75f, true)
    private val isolatedIncognitoTabs = mutableSetOf<String>()
    private val incognitoTabIds = mutableSetOf<String>()
    private val tabUrls = ConcurrentHashMap<String, String>()
    private val tabTitles = ConcurrentHashMap<String, String>()
    private val tabProgress = ConcurrentHashMap<String, Int>()
    private val tabPreviews = ConcurrentHashMap<String, String>()
    private val tabBridgeTokens = ConcurrentHashMap<String, String>()
    private val pendingProxyLoadTabs = ConcurrentHashMap.newKeySet<String>()
    private val desktopModeTabs = ConcurrentHashMap.newKeySet<String>()
    private val readerModeTabs = ConcurrentHashMap.newKeySet<String>()
    private val suggestExecutor = Executors.newFixedThreadPool(2)
    @Volatile
    private var vaultSessionUnlocked: Boolean = false
    @Volatile
    private var vaultSecureScreenActive: Boolean = false
    @Volatile
    private var vaultBackgroundedAtMs: Long = 0L
    @Volatile
    private var isBiometricPromptShowing: Boolean = false
    private var activeTabId: String = "tab_init"
    private var isContainerVisible: Boolean = false
    private var methodChannel: MethodChannel? = null
    private var isSystemVpnEnabled = false
    @Volatile
    private var proxyBoundReady = false
    @Volatile
    private var cinemaModeActive = false
    @Volatile
    private var cinemaEnterTimestampMs: Long = 0L
    @Volatile
    private var lastToastEvent: Map<String, Any>? = null

    private fun newBridgeToken(): String {
        val bytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun isValidBridgeToken(tabId: String, candidate: String?): Boolean {
        if (candidate.isNullOrBlank()) return false
        val expected = tabBridgeTokens[tabId] ?: return false
        return java.security.MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            candidate.toByteArray(Charsets.UTF_8)
        )
    }

    private fun isLaunchedFromHistory(intent: Intent?): Boolean =
        intent != null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0

    private fun updateSecureWindowFlags() {
        val enable = vaultSecureScreenActive || activeTabId.startsWith("incognito_")
        runOnUiThread {
            if (enable) {
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    setRecentsScreenshotEnabled(false)
                }
            } else {
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    setRecentsScreenshotEnabled(true)
                }
            }
        }
    }

    private fun currentWebView(): WebView? = tabWebViews[activeTabId]

    private fun supportsWebViewProfiles(): Boolean = try {
        androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE)
    } catch (_: Exception) {
        false
    }

    private fun clearStaleIncognitoProfile() {
        if (!supportsWebViewProfiles()) return
        try {
            val store = androidx.webkit.ProfileStore.getInstance()
            if (INCOGNITO_PROFILE_NAME in store.allProfileNames) {
                store.deleteProfile(INCOGNITO_PROFILE_NAME)
            }
        } catch (_: Exception) {
        }
    }

    private val tunnelStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val isRunning = intent?.getBooleanExtra(com.aether.browser.core.network.AetherTunnelState.EXTRA_IS_RUNNING, false) ?: false
            isSystemVpnEnabled = isRunning
        }
    }

    private var connectivityManager: ConnectivityManager? = null
    private val networkWatchdog = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            super.onAvailable(network)
            dpiProxyServer.ensureHealthyOrHeal()
        }

        override fun onLost(network: Network) {
            super.onLost(network)
            dohResolver.clearCache()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        clearStaleIncognitoProfile()
        AetherApplicationContext.appContext = applicationContext
        isSystemVpnEnabled = AetherTunnelState.isTunnelRunning(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                tunnelStateReceiver,
                android.content.IntentFilter(AetherTunnelState.ACTION_TUNNEL_STATE_CHANGED),
                Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            registerReceiver(
                tunnelStateReceiver,
                android.content.IntentFilter(AetherTunnelState.ACTION_TUNNEL_STATE_CHANGED)
            )
        }

        localStore = AetherLocalStore(applicationContext)
        localStore.applyColdStartPolicies()
        defaultSearchEngine = localStore.getSearchEngine()

        dohResolver = DohResolver().apply {
            activeProvider = DohResolver.DohProvider.fromId(AetherTunnelState.loadDohProviderId(this@MainActivity))
        }
        malwareShield = MalwareShieldEngine().apply {
            strictShieldEnabled = localStore.isStrictShield()
            blockExecutableDownloads = localStore.isBlockApk()
        }
        dpiProxyServer = LocalDpiProxyServer(dohResolver, malwareShield).apply {
            currentStrategy = LocalDpiProxyServer.FragmentationStrategy.fromId(AetherTunnelState.loadStrategyId(this@MainActivity))
        }
        AetherTunnelState.saveConfig(
            this,
            dpiProxyServer.currentStrategy.id,
            dohResolver.activeProvider.id,
            localStore.getLanguage()
        )
        mediaSniffer = MediaSnifferEngine()
        vaultManager = AetherVaultManager(applicationContext)
        vaultExecutor.execute {
            vaultManager.clearAllTempCaches()
        }
        downloadManager = ScopedDownloadManager(applicationContext, malwareShield, vaultManager).apply {
            webViewFetchFallback = { taskId, url, _, _, _, desiredHeight, originTabId ->
                triggerWebViewFetchDownload(taskId, url, desiredHeight, originTabId)
            }
        }

        val onProxyReadyUi = Runnable {
            proxyBoundReady = true
            val toFlush = pendingProxyLoadTabs.toList()
            pendingProxyLoadTabs.clear()
            for (tid in toFlush) {
                val url = tabUrls[tid] ?: ""
                if (url.isNotEmpty()) {
                    val wv = tabWebViews[tid]
                    if (wv != null && wv.url.isNullOrBlank()) {
                        wv.loadUrl(url)
                    } else if (tid == activeTabId) {
                        activateTabNative(tid, url, isHomePage = false, forceLoad = true)
                    }
                }
            }
            val curUrl = tabUrls[activeTabId] ?: ""
            if (curUrl.isNotEmpty() && isContainerVisible) {
                currentWebView()?.let { wv ->
                    if (wv.url.isNullOrBlank()) {
                        wv.loadUrl(curUrl)
                    }
                }
            }
        }

        // Start Local Loopback DPI Proxy and wait for Chromium ProxyController binding
        dpiProxyServer.startAndBind {
            mediaSniffer.localProxyPort = dpiProxyServer.listenPort
            runOnUiThread(onProxyReadyUi)
        }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (!proxyBoundReady) {
                onProxyReadyUi.run()
            }
        }, 1200L)

        connectivityManager = getSystemService(ConnectivityManager::class.java)
        try {
            connectivityManager?.registerDefaultNetworkCallback(networkWatchdog)
        } catch (_: Exception) {
        }

        super.onCreate(savedInstanceState)

        if (!isLaunchedFromHistory(intent)) {
            if (intent?.action == ACTION_REQUEST_VPN) {
                handleSystemVpnToggle(true)
            }
            handleIncomingShareIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!isLaunchedFromHistory(intent)) {
            if (intent.action == ACTION_REQUEST_VPN) {
                handleSystemVpnToggle(true)
            }
            handleIncomingShareIntent(intent)
        }
    }

    private fun canUseBiometricAuth(): Boolean {
        return try {
            BiometricManager.from(this).canAuthenticate(
                BiometricManager.Authenticators.BIOMETRIC_STRONG
            ) == BiometricManager.BIOMETRIC_SUCCESS
        } catch (_: Exception) {
            false
        }
    }

    private fun checkAutoLockTimeoutOnForeground() {
        if (!::vaultManager.isInitialized) return
        if (!vaultManager.isPasswordEnabled()) return
        val bgAt = vaultBackgroundedAtMs
        vaultBackgroundedAtMs = 0L
        if (bgAt <= 0L || !vaultSessionUnlocked) return
        val timeoutSec = vaultManager.getAutoLockSeconds()
        if (timeoutSec >= 0 && (System.currentTimeMillis() - bgAt) >= timeoutSec * 1000L) {
            lockVaultSession()
        }
    }

    private fun handleIncomingShareIntent(incoming: Intent?) {
        val intent = incoming ?: return
        if (isLaunchedFromHistory(intent)) return
        val action = intent.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return

        val uris = LinkedHashSet<Uri>()
        if (action == Intent.ACTION_SEND) {
            val single = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            }
            if (single != null) uris.add(single)
        } else {
            val multi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            }
            if (multi != null) uris.addAll(multi)
        }
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        }
        intent.action = null
        if (uris.isEmpty()) return

        val snapshot = uris.toList()
        suggestExecutor.execute {
            var okCount = 0
            var failCount = 0
            var lastMsg = ""
            for (u in snapshot) {
                val (ok, msg) = vaultManager.importSharedUriToVault(u)
                if (ok) okCount++ else failCount++
                lastMsg = msg
            }
            val tr = localStore.isTurkish()
            val title = if (okCount > 0) {
                if (tr) "Gizli Kasa'ya Eklendi" else "Added to Private Vault"
            } else {
                if (tr) "Kasa Aktarımı Başarısız" else "Vault Import Failed"
            }
            val summary = when {
                snapshot.size == 1 -> lastMsg
                okCount > 0 && failCount == 0 ->
                    if (tr) "$okCount medya şifrelenerek Gizli Kasa'ya eklendi."
                    else "$okCount media items encrypted into Private Vault."
                okCount > 0 ->
                    if (tr) "$okCount eklendi, $failCount aktarılamadı."
                    else "$okCount imported, $failCount failed."
                else -> lastMsg.ifBlank {
                    if (tr) "Paylaşılan medya aktarılamadı." else "Unable to import shared media."
                }
            }
            lastToastEvent = mapOf(
                "title" to title,
                "subtitle" to summary,
                "isWarning" to (okCount == 0)
            )
            runOnUiThread {
                methodChannel?.invokeMethod(
                    "onSharedMediaImported",
                    mapOf(
                        "imported" to okCount,
                        "failed" to failCount,
                        "title" to title,
                        "message" to summary,
                        "isWarning" to (okCount == 0)
                    )
                )
            }
        }
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        flutterEngine.platformViewsController.registry.registerViewFactory(
            WEBVIEW_VIEW_TYPE,
            object : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
                override fun create(context: Context, viewId: Int, args: Any?): PlatformView {
                    val container = getOrCreateTabContainer()
                    (container.parent as? android.view.ViewGroup)?.removeView(container)
                    container.visibility = if (isContainerVisible) View.VISIBLE else View.GONE
                    container.post { container.requestLayout() }
                    return object : PlatformView {
                        override fun getView(): View = container
                        override fun dispose() {
                            (container.parent as? android.view.ViewGroup)?.removeView(container)
                        }
                    }
                }
            }
        )

        flutterEngine.platformViewsController.registry.registerViewFactory(
            LOCAL_PLAYER_VIEW_TYPE,
            object : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
                override fun create(context: Context, viewId: Int, args: Any?): PlatformView {
                    val playerView = getOrCreateLocalPlayer().attachForPlatformView()
                    return object : PlatformView {
                        override fun getView(): View = playerView
                        override fun dispose() {
                            (playerView.parent as? android.view.ViewGroup)?.removeView(playerView)
                        }
                    }
                }
            }
        )

        val channel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, ENGINE_CHANNEL)
        methodChannel = channel

        channel.setMethodCallHandler { call, result ->
            when (call.method) {
                "getSnapshot" -> {
                    val runtime = Runtime.getRuntime()
                    val usedHeapMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
                    val streams = mediaSniffer.getDetectedStreams().map { s ->
                        mapOf(
                            "id" to s.id,
                            "url" to s.url,
                            "title" to s.title,
                            "badge" to s.format.badge,
                            "quality" to s.qualityHint,
                            "durationSec" to s.durationSec,
                            "width" to s.width,
                            "height" to s.height,
                            "exactSizeMb" to s.exactSizeMb,
                            "variants" to s.variants.map { v ->
                                mapOf(
                                    "id" to v.id,
                                    "label" to v.label,
                                    "resolution" to v.resolution,
                                    "url" to v.url,
                                    "estimatedMb" to v.estimatedMb,
                                    "maxBytesLimit" to v.maxBytesLimit
                                )
                            }
                        )
                    }
                    val active = mediaSniffer.activePlayingVideo?.let { a ->
                        mapOf(
                            "id" to a.id,
                            "url" to a.url,
                            "title" to a.title,
                            "badge" to a.format.badge,
                            "quality" to a.qualityHint,
                            "durationSec" to a.durationSec,
                            "width" to a.width,
                            "height" to a.height,
                            "exactSizeMb" to a.exactSizeMb,
                            "currentTimeSec" to a.currentTimeSec,
                            "isPaused" to a.isPaused,
                            "isMuted" to a.isMuted,
                            "playbackRate" to a.playbackRate,
                            "variants" to a.variants.map { v ->
                                mapOf(
                                    "id" to v.id,
                                    "label" to v.label,
                                    "resolution" to v.resolution,
                                    "url" to v.url,
                                    "estimatedMb" to v.estimatedMb,
                                    "maxBytesLimit" to v.maxBytesLimit
                                )
                            }
                        )
                    }
                    val consumedToast = lastToastEvent
                    if (consumedToast != null) {
                        lastToastEvent = null
                    }
                    result.success(
                        mapOf(
                            "isRunning" to dpiProxyServer.isRunning.get(),
                            "listenPort" to dpiProxyServer.listenPort,
                            "fragmentedCount" to dpiProxyServer.fragmentedCounter.get(),
                            "blockedCount" to malwareShield.blockedCount.get(),
                            "autoHealCount" to dpiProxyServer.autoHealCounter.get(),
                            "cacheHitCount" to dohResolver.cacheHitCounter.get(),
                            "lastDnsDebug" to dohResolver.lastResolvedDebug,
                            "strategyId" to dpiProxyServer.currentStrategy.id,
                            "dohProviderId" to dohResolver.activeProvider.id,
                            "isSystemVpnActive" to AetherTunnelState.isTunnelRunning(this),
                            "strictShield" to malwareShield.strictShieldEnabled,
                            "blockApk" to malwareShield.blockExecutableDownloads,
                            "usedHeapMb" to usedHeapMb,
                            "activeTabId" to activeTabId,
                            "currentUrl" to (tabUrls[activeTabId] ?: ""),
                            "currentTitle" to (tabTitles[activeTabId] ?: if (localStore.isTurkish()) "Yeni Sekme" else "New Tab"),
                            "progress" to (tabProgress[activeTabId] ?: 100),
                            "activeVideo" to active,
                            "streams" to streams,
                            "downloads" to downloadManager.getDownloadsList(),
                            "auditEvents" to malwareShield.getRecentAuditEvents(),
                            "frequentDomains" to localStore.getFrequentDomains(),
                            "bookmarks" to localStore.getBookmarks(),
                            "vaultStatus" to vaultManager.getStatus(),
                            "isCinemaModeActive" to cinemaModeActive,
                            "isDesktopModeActive" to desktopModeTabs.contains(activeTabId),
                            "isReaderModeActive" to readerModeTabs.contains(activeTabId),
                            "toastEvent" to consumedToast
                        )
                    )
                }
                "setWebViewVisible" -> {
                    val visible = call.argument<Boolean>("visible") ?: true
                    isContainerVisible = visible
                    runOnUiThread {
                        tabContainer?.visibility = if (visible) View.VISIBLE else View.GONE
                    }
                    result.success(true)
                }
                "activateTab" -> {
                    val tabId = call.argument<String>("tabId") ?: activeTabId
                    val url = call.argument<String>("url") ?: ""
                    val isHome = call.argument<Boolean>("isHomePage") ?: url.isEmpty()
                    runOnUiThread {
                        activateTabNative(tabId, url, isHome)
                    }
                    result.success(true)
                }
                "closeTab" -> {
                    val tabId = call.argument<String>("tabId") ?: ""
                    if (tabId.isNotBlank()) {
                        runOnUiThread { closeTabNative(tabId) }
                    }
                    result.success(true)
                }
                "closeAllTabs" -> {
                    runOnUiThread { closeAllTabsNative() }
                    result.success(true)
                }
                "getBootstrapState" -> {
                    val (tabs, activeIdx) = localStore.loadTabsWithRetention()
                    val settings = HashMap<String, Any>(localStore.getSettingsMap()).apply {
                        put("strategyId", dpiProxyServer.currentStrategy.id)
                        put("dohProviderId", dohResolver.activeProvider.id)
                    }
                    result.success(
                        mapOf(
                            "tabs" to tabs,
                            "activeTabIndex" to activeIdx,
                            "frequentDomains" to localStore.getFrequentDomains(),
                            "bookmarks" to localStore.getBookmarks(),
                            "settings" to settings,
                            "vaultStatus" to vaultManager.getStatus()
                        )
                    )
                }
                "saveTabsState" -> {
                    @Suppress("UNCHECKED_CAST")
                    val rawTabs = call.argument<List<Map<String, Any?>>>("tabs") ?: emptyList()
                    val activeIdx = call.argument<Number>("activeTabIndex")?.toInt() ?: 0
                    localStore.saveTabs(rawTabs, activeIdx)
                    result.success(true)
                }
                "updateSettings" -> {
                    @Suppress("UNCHECKED_CAST")
                    val updates = (call.arguments as? Map<String, Any?>) ?: emptyMap()
                    localStore.updateSettings(updates)
                    (updates["searchEngine"] as? String)?.let { defaultSearchEngine = it }
                    (updates["strictShield"] as? Boolean)?.let { malwareShield.strictShieldEnabled = it }
                    (updates["blockApk"] as? Boolean)?.let { malwareShield.blockExecutableDownloads = it }
                    (updates["language"] as? String)?.let { lang ->
                        AetherTunnelState.saveLanguage(this, lang)
                    }
                    result.success(localStore.getSettingsMap())
                }
                "setLanguage" -> {
                    val lang = call.argument<String>("language") ?: "en"
                    localStore.setLanguage(lang)
                    AetherTunnelState.saveLanguage(this, lang)
                    val homeTitle = if (localStore.isTurkish()) "Yeni Sekme" else "New Tab"
                    tabTitles.entries.forEach { entry ->
                        if (entry.value == "Yeni Sekme" || entry.value == "New Tab") {
                            entry.setValue(homeTitle)
                        }
                    }
                    result.success(localStore.getLanguage())
                }
                "getFrequentDomains" -> {
                    result.success(localStore.getFrequentDomains())
                }
                "getBookmarks" -> result.success(localStore.getBookmarks())
                "saveBookmark" -> {
                    val saved = localStore.saveBookmark(
                        call.argument<String>("url") ?: "",
                        call.argument<String>("title") ?: ""
                    )
                    result.success(mapOf("ok" to saved, "items" to localStore.getBookmarks()))
                }
                "removeBookmark" -> {
                    localStore.removeBookmark(call.argument<String>("url") ?: "")
                    result.success(localStore.getBookmarks())
                }
                "reorderBookmarks" -> {
                    localStore.reorderBookmarks(call.argument<List<String>>("urls") ?: emptyList())
                    result.success(localStore.getBookmarks())
                }
                "resetDefaultBookmarks" -> {
                    localStore.resetDefaultBookmarks()
                    result.success(localStore.getBookmarks())
                }
                "getReadingList" -> result.success(localStore.getReadingList())
                "saveToReadingList" -> {
                    val saved = localStore.saveToReadingList(
                        call.argument<String>("url") ?: "",
                        call.argument<String>("title") ?: ""
                    )
                    result.success(mapOf("ok" to saved, "items" to localStore.getReadingList()))
                }
                "removeFromReadingList" -> {
                    localStore.removeFromReadingList(call.argument<String>("url") ?: "")
                    result.success(localStore.getReadingList())
                }
                "findInPage" -> {
                    val query = call.argument<String>("query") ?: ""
                    runOnUiThread {
                        val wv = currentWebView()
                        if (query.isBlank()) {
                            wv?.clearMatches()
                        } else {
                            wv?.findAllAsync(query)
                        }
                    }
                    result.success(true)
                }
                "findNext" -> {
                    val forward = call.argument<Boolean>("forward") ?: true
                    runOnUiThread {
                        currentWebView()?.findNext(forward)
                    }
                    result.success(true)
                }
                "clearFind" -> {
                    runOnUiThread { currentWebView()?.clearMatches() }
                    result.success(true)
                }
                "setDesktopMode" -> {
                    val enabled = call.argument<Boolean>("enabled") ?: false
                    val tid = activeTabId
                    if (enabled) desktopModeTabs.add(tid) else desktopModeTabs.remove(tid)
                    runOnUiThread {
                        currentWebView()?.let { wv ->
                            wv.settings.userAgentString = if (enabled) HARDENED_DESKTOP_UA else HARDENED_MOBILE_UA
                            wv.settings.useWideViewPort = enabled
                            wv.settings.loadWithOverviewMode = enabled
                            if (!wv.url.isNullOrBlank()) {
                                wv.reload()
                            }
                        }
                    }
                    result.success(true)
                }
                "toggleReaderMode" -> {
                    val tid = activeTabId
                    val wv = currentWebView()
                    val curUrl = tabUrls[tid] ?: ""
                    if (wv == null || curUrl.isBlank()) {
                        readerModeTabs.remove(tid)
                        result.success(false)
                        return@setMethodCallHandler
                    }
                    val readerCss =
                        "html.__aether_reader{background:#0A0A0B!important;color-scheme:dark!important}" +
                        "html.__aether_reader body{max-width:740px!important;margin:0 auto!important;padding:28px 22px 110px!important;background:#0A0A0B!important;color:#F3F2EE!important;font:19px/1.78 Georgia,serif!important}" +
                        "html.__aether_reader body *{background-color:transparent!important;color:#F3F2EE!important;font-family:Georgia,serif!important;box-shadow:none!important;border-color:#2C2C32!important}" +
                        "html.__aether_reader h1,html.__aether_reader h2,html.__aether_reader h3{color:#F3F2EE!important;line-height:1.3!important;font-weight:700!important}" +
                        "html.__aether_reader a{color:#3DA66E!important;text-decoration:underline!important}" +
                        "html.__aether_reader pre,html.__aether_reader code,html.__aether_reader blockquote{background:#151518!important;border:1px solid #2C2C32!important;border-radius:10px!important;padding:10px 14px!important;color:#F3F2EE!important}" +
                        "html.__aether_reader p,html.__aether_reader li{color:#E4E2DC!important}" +
                        "html.__aether_reader img,html.__aether_reader video{max-width:100%!important;height:auto!important;border-radius:10px!important}" +
                        "html.__aether_reader nav,html.__aether_reader header,html.__aether_reader footer,html.__aether_reader aside,[role=navigation],[role=banner],[role=contentinfo],[data-aether-reader-hidden]{display:none!important}" +
                        "html.__aether_reader .__aether_reader_content{display:block!important;max-width:700px!important;margin:0 auto!important}"
                    val quotedCss = org.json.JSONObject.quote(readerCss)
                    val script =
                        "(function(){var s=document.getElementById('__aether_reader_style');if(s){s.remove();document.documentElement.classList.remove('__aether_reader');document.querySelectorAll('[data-aether-reader-hidden]').forEach(function(e){e.removeAttribute('data-aether-reader-hidden')});document.querySelectorAll('.__aether_reader_content').forEach(function(e){e.classList.remove('__aether_reader_content')});return false;}var r=document.querySelector('article')||document.querySelector('[role=main]')||document.querySelector('main');if(r){r.classList.add('__aether_reader_content');for(var n=r;n&&n!==document.body;n=n.parentElement){Array.from(n.parentElement?n.parentElement.children:[]).forEach(function(sib){if(sib!==n)sib.setAttribute('data-aether-reader-hidden','')})}}s=document.createElement('style');s.id='__aether_reader_style';s.textContent=$quotedCss;(document.head||document.documentElement).appendChild(s);document.documentElement.classList.add('__aether_reader');return true;})()"
                    runOnUiThread {
                        wv.evaluateJavascript(script) { value ->
                            val active = value?.trim() == "true"
                            if (active) readerModeTabs.add(tid) else readerModeTabs.remove(tid)
                            result.success(active)
                        }
                    }
                }
                "removeFrequentDomain" -> {
                    val host = call.argument<String>("host") ?: ""
                    if (host.isNotBlank()) {
                        localStore.removeFrequentDomain(host)
                    }
                    result.success(localStore.getFrequentDomains())
                }
                "clearFrequentDomains" -> {
                    localStore.clearFrequentDomains()
                    result.success(true)
                }
                "loadUrl" -> {
                    val raw = call.argument<String>("url") ?: "https://1.1.1.1/help"
                    val targetTabId = call.argument<String>("tabId") ?: activeTabId
                    val normalized = normalizeUrlOrSearch(raw)
                    forceExitCinemaUi()
                    mediaSniffer.clearForNewPage()
                    dpiProxyServer.ensureHealthyOrHeal()
                    runOnUiThread {
                        activateTabNative(targetTabId, normalized, isHomePage = false, forceLoad = true)
                    }
                    result.success(normalized)
                }
                "loadDemoStreamPage" -> {
                    loadDemoStreamPage()
                    result.success(true)
                }
                "reload" -> {
                    dpiProxyServer.ensureHealthyOrHeal()
                    currentWebView()?.reload()
                    result.success(true)
                }
                "stopLoading" -> {
                    currentWebView()?.stopLoading()
                    tabProgress[activeTabId] = 100
                    result.success(true)
                }
                "fetchSuggestions" -> {
                    val query = call.argument<String>("query")?.trim() ?: ""
                    if (query.isEmpty() || activeTabId.startsWith("incognito_")) {
                        result.success(emptyList<String>())
                    } else {
                        val isTr = localStore.isTurkish()
                        suggestExecutor.execute {
                            try {
                                val encoded = java.net.URLEncoder.encode(query, "UTF-8")
                                val hlParam = if (isTr) "hl=tr&gl=tr" else "hl=en&gl=us"
                                val url = java.net.URL("https://suggestqueries.google.com/complete/search?client=firefox&$hlParam&q=$encoded")
                                val conn = url.openConnection() as java.net.HttpURLConnection
                                conn.connectTimeout = 1800
                                conn.readTimeout = 1800
                                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android; Mobile)")
                                conn.setRequestProperty(
                                    "Accept-Language",
                                    if (isTr) "tr-TR,tr;q=0.9,en-US;q=0.8" else "en-US,en;q=0.9"
                                )
                                if (conn.responseCode == 200) {
                                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                                    val jsonArray = org.json.JSONArray(body)
                                    val suggestions = mutableListOf<String>()
                                    if (jsonArray.length() > 1) {
                                        val arr = jsonArray.getJSONArray(1)
                                        val limit = kotlin.math.min(arr.length(), 6)
                                        for (i in 0 until limit) {
                                            suggestions.add(arr.getString(i))
                                        }
                                    }
                                    runOnUiThread {
                                        result.success(suggestions)
                                    }
                                } else {
                                    runOnUiThread {
                                        result.success(emptyList<String>())
                                    }
                                }
                            } catch (_: Exception) {
                                runOnUiThread {
                                    result.success(emptyList<String>())
                                }
                            }
                        }
                    }
                }
                "supportsPrivateTabs" -> {
                    if (!supportsWebViewProfiles()) {
                        result.success(false)
                    } else {
                        var probe: WebView? = null
                        val supported = try {
                            val view = WebView(this)
                            probe = view
                            androidx.webkit.WebViewCompat.setProfile(view, INCOGNITO_PROFILE_NAME)
                            true
                        } catch (_: Exception) {
                            false
                        } finally {
                            probe?.destroy()
                        }
                        result.success(supported)
                    }
                }
                "goBack" -> {
                    forceExitCinemaUi()
                    mediaSniffer.onMainVideoCleared()
                    readerModeTabs.remove(activeTabId)
                    val wv = currentWebView()
                    if (wv?.canGoBack() == true) {
                        wv.goBack()
                        result.success(true)
                    } else {
                        result.success(false)
                    }
                }
                "goForward" -> {
                    forceExitCinemaUi()
                    mediaSniffer.onMainVideoCleared()
                    if (currentWebView()?.canGoForward() == true) currentWebView()?.goForward()
                    result.success(true)
                }
                "enterCinemaMode" -> {
                    cinemaModeActive = true
                    cinemaEnterTimestampMs = System.currentTimeMillis()
                    currentWebView()?.evaluateJavascript(
                        "window.__aetherEnterCinemaMode && window.__aetherEnterCinemaMode();",
                        null
                    )
                    val audioMgr = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                    val maxVol = (audioMgr?.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)
                    val curVol = audioMgr?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) ?: (maxVol / 2)
                    val normVol = (curVol.toDouble() / maxVol.toDouble()).coerceIn(0.0, 1.0)
                    val curBright = window.attributes.screenBrightness.let { b ->
                        if (b in 0.01f..1.0f) b.toDouble() else 0.65
                    }
                    result.success(mapOf("volume" to normVol, "brightness" to curBright))
                }
                "exitCinemaMode" -> {
                    forceExitCinemaUi()
                    result.success(true)
                }
                "releaseWebViewFocus" -> {
                    runOnUiThread {
                        currentWebView()?.clearFocus()
                    }
                    result.success(true)
                }
                "setScreenBrightness" -> {
                    val rawB = call.argument<Number>("brightness")?.toFloat() ?: 0.65f
                    val lp = window.attributes
                    lp.screenBrightness = if (rawB < 0f) {
                        android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    } else {
                        rawB.coerceIn(0.02f, 1.0f)
                    }
                    window.attributes = lp
                    result.success(true)
                }
                "getDeviceMediaLevels" -> {
                    val audioMgr = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                    val maxVol = (audioMgr?.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)
                    val curVol = audioMgr?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) ?: (maxVol / 2)
                    val normVol = (curVol.toDouble() / maxVol.toDouble()).coerceIn(0.0, 1.0)
                    val curBright = window.attributes.screenBrightness.let { b ->
                        if (b in 0.01f..1.0f) b.toDouble() else 0.65
                    }
                    result.success(mapOf("volume" to normVol, "brightness" to curBright))
                }
                "setDeviceVolume" -> {
                    val v = (call.argument<Number>("volume")?.toDouble() ?: 0.5).coerceIn(0.0, 1.0)
                    val audioMgr = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                    if (audioMgr != null) {
                        val maxVol = audioMgr.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                        val targetStep = kotlin.math.round(v * maxVol).toInt().coerceIn(0, maxVol)
                        audioMgr.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, targetStep, 0)
                    }
                    if (v > 0.01) {
                        currentWebView()?.evaluateJavascript(
                            "(function(){ var vid = window.__aetherFocusedVideo || document.querySelector('video'); if(vid){ vid.muted = false; vid.volume = 1.0; } })();",
                            null
                        )
                    }
                    result.success(true)
                }
                "playerCommand" -> {
                    val cmd = call.argument<String>("cmd") ?: ""
                    val value = call.argument<String>("value") ?: "0"
                    val safeCmd = org.json.JSONObject.quote(cmd)
                    val safeVal = org.json.JSONObject.quote(value)
                    currentWebView()?.evaluateJavascript(
                        "window.__aetherPlayerCommand && window.__aetherPlayerCommand($safeCmd, $safeVal);",
                        null
                    )
                    result.success(true)
                }
                "setStrategy" -> {
                    val id = call.argument<String>("id") ?: "adaptive_sni"
                    dpiProxyServer.currentStrategy = LocalDpiProxyServer.FragmentationStrategy.fromId(id)
                    AetherTunnelState.saveConfig(this, dpiProxyServer.currentStrategy.id, dohResolver.activeProvider.id)
                    if (AetherTunnelState.isTunnelRunning(this)) {
                        startService(Intent(this, AetherVpnService::class.java).apply {
                            action = AetherVpnService.ACTION_RELOAD_CONFIG
                        })
                    }
                    result.success(true)
                }
                "setDohProvider" -> {
                    val id = call.argument<String>("id") ?: "cloudflare"
                    dohResolver.activeProvider = DohResolver.DohProvider.fromId(id)
                    dohResolver.clearCache()
                    AetherTunnelState.saveConfig(this, dpiProxyServer.currentStrategy.id, dohResolver.activeProvider.id)
                    if (AetherTunnelState.isTunnelRunning(this)) {
                        startService(Intent(this, AetherVpnService::class.java).apply {
                            action = AetherVpnService.ACTION_RELOAD_CONFIG
                        })
                    }
                    result.success(true)
                }
                "setSearchEngine" -> {
                    val engine = call.argument<String>("engine") ?: "google"
                    defaultSearchEngine = engine
                    localStore.setSearchEngine(engine)
                    result.success(true)
                }
                "clearBrowserData" -> {
                    mediaSniffer.clearForNewPage()
                    tabWebViews.values.forEach { wv ->
                        wv.clearCache(true)
                        wv.clearHistory()
                    }
                    android.webkit.CookieManager.getInstance().removeAllCookies(null)
                    android.webkit.WebStorage.getInstance().deleteAllData()
                    dohResolver.clearCache()
                    localStore.clearFrequentDomains()
                    result.success(true)
                }
                "toggleSystemVpn" -> {
                    val enable = call.argument<Boolean>("enable") ?: false
                    handleSystemVpnToggle(enable)
                    AetherVpnWidgetProvider.updateAllWidgets(this)
                    result.success(AetherTunnelState.isTunnelRunning(this))
                }
                "setSecurityFlags" -> {
                    val strict = call.argument<Boolean>("strictShield")
                    val blockApk = call.argument<Boolean>("blockApk")
                    if (strict != null) {
                        malwareShield.strictShieldEnabled = strict
                        localStore.setStrictShield(strict)
                    }
                    if (blockApk != null) {
                        malwareShield.blockExecutableDownloads = blockApk
                        localStore.setBlockApk(blockApk)
                    }
                    result.success(true)
                }
                "downloadStream" -> {
                    ensureNotificationPermissionIfNeeded()
                    val streamId = call.argument<String>("id") ?: ""
                    val variantUrl = call.argument<String>("variantUrl")
                    val maxBytesLimit = call.argument<Number>("maxBytesLimit")?.toLong() ?: 0L
                    val customLabel = call.argument<String>("customLabel")
                    val saveToVault = if (activeTabId.startsWith("incognito_")) {
                        true
                    } else {
                        call.argument<Boolean>("saveToVault")
                            ?: localStore.isDownloadToVaultByDefault()
                    }
                    val stream = mediaSniffer.findStreamById(streamId)
                        ?: mediaSniffer.activePlayingVideo
                    if (stream != null) {
                        val effectiveTarget = variantUrl?.takeIf { it.isNotBlank() } ?: stream.url
                        val curTabUrl = tabUrls[activeTabId] ?: ""
                        val streamHeaders = HashMap(mediaSniffer.getHeadersForUrl(effectiveTarget))
                        if (activeTabId.startsWith("incognito_")) streamHeaders["X-Aether-Private-Session"] = "true"
                        val exactReferer = streamHeaders["Referer"]?.takeIf { it.isNotBlank() } ?: curTabUrl
                        val (msg, isWarn) = downloadManager.enqueueDownload(
                            stream = stream,
                            localProxyPort = dpiProxyServer.listenPort,
                            overrideUrl = variantUrl,
                            maxBytesLimit = maxBytesLimit,
                            customLabel = customLabel,
                            fallbackHttpUrl = stream.fallbackDirectUrl,
                            fallbackTsSegments = mediaSniffer.recentTsSegments,
                            refererUrl = exactReferer,
                            extraHeaders = streamHeaders,
                            saveToVault = saveToVault,
                            candidateUrls = mediaSniffer.getCandidateUrlsForStream(stream),
                            originTabId = activeTabId
                        )
                        result.success(mapOf("message" to msg, "isWarning" to isWarn))
                    } else {
                        result.success(
                            mapOf(
                                "message" to if (localStore.isTurkish()) "Akış bulunamadı." else "Stream not found.",
                                "isWarning" to true
                            )
                        )
                    }
                }
                "dismissDownloadTask" -> {
                    val id = call.argument<String>("id") ?: ""
                    if (id.isNotBlank()) downloadManager.dismissTask(id)
                    result.success(true)
                }
                "pauseDownload" -> {
                    val id = call.argument<String>("id") ?: ""
                    result.success(id.isNotBlank() && downloadManager.pauseDownload(id))
                }
                "resumeDownload" -> {
                    val id = call.argument<String>("id") ?: ""
                    result.success(id.isNotBlank() && downloadManager.resumeDownload(id))
                }
                "cancelDownload" -> {
                    val id = call.argument<String>("id") ?: ""
                    result.success(id.isNotBlank() && downloadManager.cancelDownload(id))
                }
                "clearFailedDownloads" -> {
                    downloadManager.clearFailedTasks()
                    result.success(true)
                }
                "getPublicDownloads" -> {
                    Thread {
                        val files = downloadManager.listPublicDownloadFiles()
                        runOnUiThread { result.success(files) }
                    }.start()
                }
                "deletePublicDownload" -> {
                    val uri = call.argument<String>("uri") ?: ""
                    Thread {
                        val ok = downloadManager.deletePublicDownloadFile(uri)
                        runOnUiThread { result.success(ok) }
                    }.start()
                }
                "openPublicFileUri" -> {
                    val uriStr = call.argument<String>("uri") ?: ""
                    val mime = call.argument<String>("mimeType") ?: "video/*"
                    val fileName = call.argument<String>("fileName") ?: ""
                    if (uriStr.startsWith("content://") || isAllowedPublicFilePath(uriStr)) {
                        openExternalMediaUri(uriStr, mime, fileName)
                        result.success(true)
                    } else {
                        result.success(false)
                    }
                }
                "movePublicUriToVault" -> {
                    val uriStr = call.argument<String>("uri") ?: ""
                    val fileName = call.argument<String>("fileName") ?: "media.mp4"
                    val mime = call.argument<String>("mimeType") ?: "video/mp4"
                    Thread {
                        val (ok, msg) = vaultManager.importUriToVault(uriStr, fileName, mime)
                        if (ok) {
                            downloadManager.removeTaskByUri(uriStr)
                        }
                        runOnUiThread {
                            result.success(
                                mapOf(
                                    "ok" to ok,
                                    "message" to msg,
                                    "status" to vaultManager.getStatus(),
                                    "files" to if (isVaultAccessAllowed()) vaultManager.listVaultFiles() else emptyList<Any>()
                                )
                            )
                        }
                    }.start()
                }
                "getVaultData" -> {
                    checkAutoLockTimeoutOnForeground()
                    val unlocked = isVaultAccessAllowed()
                    val bioSupported = canUseBiometricAuth()
                    vaultExecutor.execute {
                        val status = vaultManager.getStatus()
                        val files = if (unlocked) vaultManager.listVaultFiles() else emptyList<Any>()
                        runOnUiThread {
                            result.success(
                                mapOf(
                                    "status" to status,
                                    "files" to files,
                                    "isVaultUnlocked" to unlocked,
                                    "canUseBiometric" to bioSupported
                                )
                            )
                        }
                    }
                }
                "authenticateVaultBiometric" -> {
                    val enableMode = call.argument<Boolean>("enableMode") ?: false
                    val tr = localStore.isTurkish()
                    if (!canUseBiometricAuth()) {
                        result.success(
                            mapOf(
                                "ok" to false,
                                "message" to if (tr) "Cihazda Class 3 (Güçlü) biyometrik doğrulama bulunamadı." else "No Class 3 (Strong) biometric credentials enrolled on this device."
                            )
                        )
                        return@setMethodCallHandler
                    }
                    if (enableMode && (!isVaultAccessAllowed() || !vaultManager.isPasswordEnabled())) {
                        result.success(
                            mapOf(
                                "ok" to false,
                                "status" to vaultManager.getStatus(),
                                "message" to if (tr) "Önce Kasa parolanızla kilidi açın." else "Unlock Vault with your PIN first."
                            )
                        )
                        return@setMethodCallHandler
                    }

                    vaultExecutor.execute {
                        val preparedCipher: javax.crypto.Cipher?
                        if (enableMode) {
                            preparedCipher = vaultManager.prepareBiometricEncryptCipher()
                            if (preparedCipher == null) {
                                val status = vaultManager.getStatus()
                                runOnUiThread {
                                    result.success(
                                        mapOf(
                                            "ok" to false,
                                            "status" to status,
                                            "message" to if (tr) "Biyometrik donanım anahtarı oluşturulamadı." else "Unable to prepare hardware biometric key."
                                        )
                                    )
                                }
                                return@execute
                            }
                        } else {
                            val (decCipher, invalidated) = vaultManager.prepareBiometricDecryptCipher()
                            if (invalidated) {
                                val status = vaultManager.getStatus()
                                runOnUiThread {
                                    result.success(
                                        mapOf(
                                            "ok" to false,
                                            "invalidated" to true,
                                            "status" to status,
                                            "message" to if (tr) {
                                                "Cihaz biyometri kayıtları değişti. Kasa parolasıyla açıp biyometriyi yeniden etkinleştirin."
                                            } else {
                                                "Device biometrics changed. Unlock with PIN and re-enable biometric unlock."
                                            }
                                        )
                                    )
                                }
                                return@execute
                            }
                            if (decCipher == null) {
                                val status = vaultManager.getStatus()
                                runOnUiThread {
                                    result.success(
                                        mapOf(
                                            "ok" to false,
                                            "status" to status,
                                            "message" to if (tr) "Biyometrik kasa anahtarı hazır değil. Parola ile kilidi açın." else "Biometric vault key is unavailable. Unlock with PIN."
                                        )
                                    )
                                }
                                return@execute
                            }
                            preparedCipher = decCipher
                        }

                        runOnUiThread {
                            var replied = false
                            fun replyOnce(payload: Map<String, Any>) {
                                if (!replied) {
                                    replied = true
                                    isBiometricPromptShowing = false
                                    result.success(payload)
                                }
                            }
                            try {
                                isBiometricPromptShowing = true
                                val executor = ContextCompat.getMainExecutor(this)
                                val prompt = BiometricPrompt(
                                    this,
                                    executor,
                                    object : BiometricPrompt.AuthenticationCallback() {
                                        override fun onAuthenticationSucceeded(authResult: BiometricPrompt.AuthenticationResult) {
                                            val authedCipher = authResult.cryptoObject?.cipher
                                            vaultExecutor.execute {
                                                val ok = if (authedCipher == null) {
                                                    false
                                                } else if (enableMode) {
                                                    vaultManager.completeBiometricEnrollment(authedCipher)
                                                } else {
                                                    vaultManager.unlockWithBiometricCipher(authedCipher)
                                                }
                                                val status = vaultManager.getStatus()
                                                runOnUiThread {
                                                    if (!ok) {
                                                        replyOnce(
                                                            mapOf(
                                                                "ok" to false,
                                                                "status" to status,
                                                                "message" to if (tr) {
                                                                    "Kasa anahtarı biyometri ile çözülemedi. Parolayı deneyin."
                                                                } else {
                                                                    "Unable to unlock vault key with biometrics. Please use your PIN."
                                                                }
                                                            )
                                                        )
                                                        return@runOnUiThread
                                                    }
                                                    vaultSessionUnlocked = true
                                                    vaultBackgroundedAtMs = 0L
                                                    replyOnce(
                                                        mapOf(
                                                            "ok" to true,
                                                            "status" to status,
                                                            "isVaultUnlocked" to isVaultAccessAllowed()
                                                        )
                                                    )
                                                }
                                            }
                                        }

                                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                                            replyOnce(
                                                mapOf(
                                                    "ok" to false,
                                                    "errorCode" to errorCode,
                                                    "message" to errString.toString()
                                                )
                                            )
                                        }
                                    }
                                )
                                val info = BiometricPrompt.PromptInfo.Builder()
                                    .setTitle(if (tr) "Aether Gizli Kasa" else "Aether Private Vault")
                                    .setSubtitle(
                                        if (enableMode) {
                                            if (tr) "Kasa anahtarını donanım biyometrisine bağla" else "Bind vault key to hardware biometrics"
                                        } else {
                                            if (tr) "Şifreli kasa anahtarının kilidini açın" else "Verify biometrics to unlock vault key"
                                        }
                                    )
                                    .setNegativeButtonText(if (tr) "İptal" else "Cancel")
                                    .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                                    .build()
                                prompt.authenticate(info, BiometricPrompt.CryptoObject(preparedCipher))
                            } catch (e: Exception) {
                                replyOnce(
                                    mapOf(
                                        "ok" to false,
                                        "message" to (e.localizedMessage ?: if (tr) "Biyometrik istem başlatılamadı." else "Unable to start biometric prompt.")
                                    )
                                )
                            }
                        }
                    }
                }
                "setVaultBiometric" -> {
                    val enabled = call.argument<Boolean>("enabled") ?: false
                    if (!isVaultAccessAllowed()) {
                        result.success(mapOf("ok" to false, "status" to vaultManager.getStatus()))
                        return@setMethodCallHandler
                    }
                    if (!enabled) {
                        vaultExecutor.execute {
                            vaultManager.clearBiometricWrapper()
                            val status = vaultManager.getStatus()
                            runOnUiThread {
                                result.success(mapOf("ok" to true, "status" to status))
                            }
                        }
                        return@setMethodCallHandler
                    }
                    if (!vaultManager.isPasswordEnabled() || !canUseBiometricAuth() || !vaultManager.hasBiometricWrappedDek()) {
                        result.success(mapOf("ok" to false, "status" to vaultManager.getStatus()))
                        return@setMethodCallHandler
                    }
                    vaultManager.setBiometricEnabled(true)
                    result.success(mapOf("ok" to true, "status" to vaultManager.getStatus()))
                }
                "setVaultAutoLock" -> {
                    if (!isVaultAccessAllowed()) {
                        result.success(mapOf("ok" to false, "status" to vaultManager.getStatus()))
                        return@setMethodCallHandler
                    }
                    val seconds = call.argument<Number>("seconds")?.toInt() ?: 60
                    vaultManager.setAutoLockSeconds(seconds)
                    result.success(mapOf("ok" to true, "status" to vaultManager.getStatus()))
                }
                "setVaultPassword" -> {
                    val newPin = call.argument<String>("newPin") ?: ""
                    val currentPin = call.argument<String>("currentPin")
                    vaultExecutor.execute {
                        val (ok, msg) = vaultManager.setPassword(newPin, currentPin)
                        if (ok) vaultSessionUnlocked = true
                        val status = vaultManager.getStatus()
                        runOnUiThread {
                            result.success(mapOf("ok" to ok, "message" to msg, "status" to status))
                        }
                    }
                }
                "disableVaultPassword" -> {
                    val currentPin = call.argument<String>("currentPin") ?: ""
                    vaultExecutor.execute {
                        val (ok, msg) = vaultManager.disablePassword(currentPin)
                        if (ok) vaultSessionUnlocked = false
                        val status = vaultManager.getStatus()
                        runOnUiThread {
                            result.success(mapOf("ok" to ok, "message" to msg, "status" to status))
                        }
                    }
                }
                "verifyVaultPassword" -> {
                    val pin = call.argument<String>("pin") ?: ""
                    vaultExecutor.execute {
                        val (ok, msg) = vaultManager.verifyPassword(pin)
                        if (ok) vaultSessionUnlocked = true
                        val status = vaultManager.getStatus()
                        runOnUiThread {
                            result.success(mapOf("ok" to ok, "message" to msg, "status" to status))
                        }
                    }
                }
                "lockVaultPreview" -> {
                    lockVaultSession()
                    result.success(true)
                }
                "setSecureScreenMode" -> {
                    vaultSecureScreenActive = call.argument<Boolean>("enabled") ?: false
                    updateSecureWindowFlags()
                    result.success(true)
                }
                "moveDownloadToVault" -> {
                    val taskId = call.argument<String>("id")
                    val item = downloadManager.getTaskById(taskId)
                    val uri = item?.fileUri
                    if (item == null || uri.isNullOrBlank()) {
                        result.success(
                            mapOf(
                                "ok" to false,
                                "message" to if (localStore.isTurkish()) "Dosya bulunamadı." else "File not found."
                            )
                        )
                    } else {
                        Thread {
                            val (ok, msg) = vaultManager.importUriToVault(uri, item.fileName, item.mimeType)
                            if (ok) {
                                downloadManager.removeTask(item.id)
                            }
                            runOnUiThread {
                                result.success(
                                    mapOf(
                                        "ok" to ok,
                                        "message" to msg,
                                        "status" to vaultManager.getStatus(),
                                        "files" to if (isVaultAccessAllowed()) vaultManager.listVaultFiles() else emptyList<Any>()
                                    )
                                )
                            }
                        }.start()
                    }
                }
                "exportVaultFile" -> {
                    if (!isVaultAccessAllowed()) {
                        result.success(
                            mapOf(
                                "ok" to false,
                                "message" to if (localStore.isTurkish()) "Gizli Kasa kilitli." else "Private Vault is locked.",
                                "status" to vaultManager.getStatus()
                            )
                        )
                        return@setMethodCallHandler
                    }
                    val vaultId = call.argument<String>("id") ?: ""
                    Thread {
                        val (ok, msg) = vaultManager.exportVaultFileToPublicDownloads(vaultId)
                        runOnUiThread {
                            result.success(
                                mapOf(
                                    "ok" to ok,
                                    "message" to msg,
                                    "status" to vaultManager.getStatus()
                                )
                            )
                        }
                    }.start()
                }
                "deleteVaultFile" -> {
                    if (!isVaultAccessAllowed()) {
                        result.success(mapOf("ok" to false, "status" to vaultManager.getStatus(), "files" to emptyList<Any>()))
                        return@setMethodCallHandler
                    }
                    val vaultId = call.argument<String>("id") ?: ""
                    val ok = vaultManager.deleteVaultFile(vaultId)
                    result.success(
                        mapOf(
                            "ok" to ok,
                            "status" to vaultManager.getStatus(),
                            "files" to vaultManager.listVaultFiles()
                        )
                    )
                }
                "openVaultFile" -> {
                    if (!isVaultAccessAllowed()) {
                        result.success(false)
                        return@setMethodCallHandler
                    }
                    val vaultId = call.argument<String>("id") ?: ""
                    Thread {
                        val decrypted = vaultManager.decryptToPreviewFile(vaultId)
                        runOnUiThread {
                            if (decrypted == null) {
                                result.success(false)
                            } else {
                                openDecryptedVaultPreview(decrypted.first, decrypted.second)
                                result.success(true)
                            }
                        }
                    }.start()
                }
                "openDownloadedFile" -> {
                    val taskId = call.argument<String>("id")
                    val item = downloadManager.getTaskById(taskId)
                    if (item?.fileUri?.startsWith("vault://") == true) {
                        if (!isVaultAccessAllowed()) {
                            result.success(false)
                            return@setMethodCallHandler
                        }
                        val vaultId = item.fileUri.removePrefix("vault://")
                        Thread {
                            val decrypted = vaultManager.decryptToPreviewFile(vaultId)
                            runOnUiThread {
                                if (decrypted != null) {
                                    openDecryptedVaultPreview(decrypted.first, decrypted.second)
                                }
                                result.success(decrypted != null)
                            }
                        }.start()
                    } else if (item?.fileUri != null) {
                        try {
                            val uri = if (item.fileUri.startsWith("content://")) {
                                android.net.Uri.parse(item.fileUri)
                            } else {
                                android.net.Uri.fromFile(java.io.File(item.fileUri))
                            }
                            val playbackMime = item.mimeType.ifBlank {
                                if (item.fileName.endsWith(".ts", ignoreCase = true)) {
                                    "video/mp2t"
                                } else {
                                    "video/mp4"
                                }
                            }
                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, playbackMime)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(intent)
                            result.success(true)
                        } catch (_: Exception) {
                            try {
                                val uri = android.net.Uri.parse(item.fileUri)
                                val fallbackIntent = Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(uri, "video/*")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                startActivity(fallbackIntent)
                                result.success(true)
                            } catch (_: Exception) {
                                openDownloadsFolder()
                                result.success(true)
                            }
                        }
                    } else {
                        openDownloadsFolder()
                        result.success(true)
                    }
                }
                "openDownloadsFolder" -> {
                    openDownloadsFolder()
                    result.success(true)
                }
                "trimRam" -> {
                    dohResolver.clearCache()
                    tabWebViews.values.forEach { it.clearCache(false) }
                    System.gc()
                    result.success(true)
                }
                "getMediaThumbnail" -> {
                    val isVault = call.argument<Boolean>("isVault") ?: false
                    val id = call.argument<String>("id") ?: ""
                    val uri = call.argument<String>("uri") ?: ""
                    val mimeType = call.argument<String>("mimeType") ?: "video/mp4"
                    if (isVault) {
                        val pwdEnabled = vaultManager.getStatus()["isPasswordEnabled"] == true
                        if (pwdEnabled && !vaultSessionUnlocked) {
                            result.success(mapOf("thumbB64" to null, "durationMs" to 0L))
                        } else {
                            suggestExecutor.execute {
                                val (b64, dur) = vaultManager.getVaultThumbnailData(id)
                                runOnUiThread {
                                    result.success(mapOf("thumbB64" to b64, "durationMs" to dur))
                                }
                            }
                        }
                    } else {
                        suggestExecutor.execute {
                            val (b64, dur) = downloadManager.getPublicMediaThumbnailData(uri, mimeType)
                            runOnUiThread {
                                result.success(mapOf("thumbB64" to b64, "durationMs" to dur))
                            }
                        }
                    }
                }
                "getTabPreviews" -> {
                    val activeWv = tabWebViews[activeTabId]
                    if (activeWv != null && isContainerVisible) {
                        captureTabSnapshot(activeTabId, activeWv)
                    }
                    result.success(HashMap<String, String>(tabPreviews))
                }
                "openBackgroundTab" -> {
                    val tabId = call.argument<String>("tabId") ?: ""
                    val rawUrl = call.argument<String>("url") ?: ""
                    if (tabId.isBlank() || rawUrl.isBlank()) {
                        result.success(false)
                    } else {
                        val normalized = normalizeUrlOrSearch(rawUrl)
                        dpiProxyServer.ensureHealthyOrHeal()
                        tabUrls[tabId] = normalized
                        tabTitles[tabId] = if (localStore.isTurkish()) "Yükleniyor..." else "Loading..."
                        tabProgress[tabId] = 15
                        runOnUiThread {
                            if (proxyBoundReady) {
                                val container = getOrCreateTabContainer()
                                val wv = getOrCreateTabWebView(tabId)
                                if (wv.parent !== container) {
                                    (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                                    container.addView(
                                        wv,
                                        FrameLayout.LayoutParams(
                                            FrameLayout.LayoutParams.MATCH_PARENT,
                                            FrameLayout.LayoutParams.MATCH_PARENT
                                        )
                                    )
                                }
                                if (tabId != activeTabId) {
                                    wv.visibility = View.GONE
                                }
                                wv.onResume()
                                wv.loadUrl(normalized)
                            } else {
                                pendingProxyLoadTabs.add(tabId)
                            }
                        }
                        result.success(normalized)
                    }
                }
                "downloadDirectUrl" -> {
                    ensureNotificationPermissionIfNeeded()
                    val targetUrl = call.argument<String>("url")?.trim() ?: ""
                    if (targetUrl.isEmpty() || !isSafeHttpUrl(targetUrl)) {
                        result.success(
                            mapOf(
                                "message" to if (localStore.isTurkish()) {
                                    "Güvenlik politikası: Geçersiz veya kısıtlı bağlantı."
                                } else {
                                    "Security policy: Invalid or restricted URL."
                                },
                                "isWarning" to true
                            )
                        )
                    } else {
                        val lower = targetUrl.substringBefore("?").lowercase()
                        val guessedMime = when {
                            lower.endsWith(".png") -> "image/png"
                            lower.endsWith(".webp") -> "image/webp"
                            lower.endsWith(".gif") -> "image/gif"
                            else -> "image/jpeg"
                        }
                        val fileName = URLUtil.guessFileName(targetUrl, null, guessedMime)
                        val saveToVault = activeTabId.startsWith("incognito_") || localStore.isDownloadToVaultByDefault()
                        val curTabUrl = tabUrls[activeTabId] ?: ""
                        val headers = HashMap(mediaSniffer.getHeadersForUrl(targetUrl))
                        if (activeTabId.startsWith("incognito_")) headers["X-Aether-Private-Session"] = "true"
                        val (msg, isWarn) = downloadManager.enqueueDirectFileDownload(
                            url = targetUrl,
                            fileName = fileName,
                            mimeType = guessedMime,
                            localProxyPort = dpiProxyServer.listenPort,
                            refererUrl = headers["Referer"]?.takeIf { it.isNotBlank() } ?: curTabUrl,
                            extraHeaders = headers,
                            saveToVault = saveToVault,
                            originTabId = activeTabId
                        )
                        result.success(mapOf("message" to msg, "isWarning" to isWarn))
                    }
                }
                "localPlayerLoad" -> {
                    val isVault = call.argument<Boolean>("isVault") ?: false
                    val id = call.argument<String>("id") ?: ""
                    val uri = call.argument<String>("uri") ?: ""
                    val player = getOrCreateLocalPlayer()
                    val tr = localStore.isTurkish()
                    if (isVault) {
                        if (!isVaultAccessAllowed()) {
                            result.success(mapOf("ok" to false, "error" to if (tr) "Gizli Kasa kilitli." else "Private Vault is locked."))
                            return@setMethodCallHandler
                        }
                        suggestExecutor.execute {
                            val decrypted = vaultManager.decryptToPreviewFile(id)
                            runOnUiThread {
                                if (decrypted == null) {
                                    result.success(mapOf("ok" to false, "error" to if (tr) "Gizli dosya çözülemedi." else "Unable to decrypt vault file."))
                                } else {
                                    player.loadSource(decrypted.first.absolutePath, isContentUri = false)
                                    result.success(mapOf("ok" to true))
                                }
                            }
                        }
                    } else if (uri.isNotBlank() && (uri.startsWith("content://") || isAllowedPublicFilePath(uri))) {
                        player.loadSource(uri, isContentUri = uri.startsWith("content://"))
                        result.success(mapOf("ok" to true))
                    } else {
                        result.success(mapOf("ok" to false, "error" to if (tr) "Geçersiz veya izinsiz medya adresi." else "Invalid or unauthorized media path."))
                    }
                }
                "localPlayerPlay" -> {
                    getOrCreateLocalPlayer().play()
                    result.success(true)
                }
                "localPlayerPause" -> {
                    getOrCreateLocalPlayer().pause()
                    result.success(true)
                }
                "localPlayerSeekTo" -> {
                    val posMs = call.argument<Number>("positionMs")?.toInt() ?: 0
                    getOrCreateLocalPlayer().seekTo(posMs)
                    result.success(true)
                }
                "localPlayerSetSpeed" -> {
                    val speed = call.argument<Number>("speed")?.toFloat() ?: 1.0f
                    getOrCreateLocalPlayer().setSpeed(speed)
                    result.success(true)
                }
                "localPlayerSetMuted" -> {
                    val muted = call.argument<Boolean>("muted") ?: false
                    getOrCreateLocalPlayer().setMuted(muted)
                    result.success(true)
                }
                "localPlayerSetFitCover" -> {
                    val cover = call.argument<Boolean>("cover") ?: false
                    getOrCreateLocalPlayer().setFitCover(cover)
                    result.success(true)
                }
                "localPlayerGetState" -> {
                    result.success(localVideoPlayer?.getStateMap() ?: emptyMap<String, Any>())
                }
                "localPlayerDispose" -> {
                    localVideoPlayer?.releasePlayer()
                    vaultManager.clearPreviewCache()
                    result.success(true)
                }
                "getLocalImageBytes" -> {
                    val isVault = call.argument<Boolean>("isVault") ?: false
                    val id = call.argument<String>("id") ?: ""
                    val uri = call.argument<String>("uri") ?: ""
                    if (isVault && !isVaultAccessAllowed()) {
                        result.success(null)
                        return@setMethodCallHandler
                    }
                    suggestExecutor.execute {
                        val b64 = try {
                            val bytes = if (isVault) {
                                val dec = vaultManager.decryptToPreviewFile(id)
                                val raw = dec?.first?.takeIf { it.exists() && it.length() <= 24 * 1024 * 1024L }?.readBytes()
                                vaultManager.clearPreviewCache()
                                raw
                            } else if (uri.startsWith("content://")) {
                                contentResolver.openInputStream(android.net.Uri.parse(uri))?.use { it.readBytes() }
                            } else if (uri.isNotBlank() && isAllowedPublicFilePath(uri)) {
                                java.io.File(uri).takeIf { it.exists() }?.readBytes()
                            } else null
                            bytes?.takeIf { it.isNotEmpty() }?.let { Base64.encodeToString(it, Base64.NO_WRAP) }
                        } catch (_: Exception) {
                            null
                        }
                        runOnUiThread {
                            result.success(b64)
                        }
                    }
                }
                else -> result.notImplemented()
            }
        }
    }

    private fun getOrCreateTabContainer(): FrameLayout {
        tabContainer?.let { existing ->
            existing.visibility = if (isContainerVisible) View.VISIBLE else View.GONE
            return existing
        }
        val frame = FrameLayout(this).apply {
            setBackgroundColor(0xFF0A0A0B.toInt())
            visibility = if (isContainerVisible) View.VISIBLE else View.GONE
        }
        tabContainer = frame
        val activeUrl = tabUrls[activeTabId] ?: ""
        if (activeUrl.isNotEmpty()) {
            activateTabNative(activeTabId, activeUrl, isHomePage = false)
        }
        return frame
    }

    private fun triggerSiteCinemaModeNative(tabId: String) {
        if (tabId != activeTabId || !isContainerVisible) return
        cinemaModeActive = true
        cinemaEnterTimestampMs = System.currentTimeMillis()
        currentWebView()?.evaluateJavascript(
            "window.__aetherEnterCinemaMode && window.__aetherEnterCinemaMode();",
            null
        )
        val audioMgr = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
        val maxVol = (audioMgr?.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)
        val curVol = audioMgr?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) ?: (maxVol / 2)
        val normVol = (curVol.toDouble() / maxVol.toDouble()).coerceIn(0.0, 1.0)
        val curBright = window.attributes.screenBrightness.let { b ->
            if (b in 0.01f..1.0f) b.toDouble() else 0.65
        }
        methodChannel?.invokeMethod(
            "onSiteCinemaEntered",
            mapOf("volume" to normVol, "brightness" to curBright)
        )
    }

    private fun captureTabSnapshot(tabId: String, wv: WebView?) {
        if (wv == null || tabId.startsWith("incognito_")) return
        val tabUrl = tabUrls[tabId] ?: ""
        if (tabUrl.isBlank() || wv.width <= 0 || wv.height <= 0) return
        try {
            val targetW = 270
            val scale = targetW.toFloat() / wv.width.toFloat()
            val targetH = (wv.height * scale).toInt().coerceIn(160, 480)
            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.RGB_565)
            val canvas = Canvas(bmp)
            canvas.scale(scale, scale)
            wv.draw(canvas)
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 68, baos)
            bmp.recycle()
            val bytes = baos.toByteArray()
            if (bytes.isNotEmpty()) {
                tabPreviews[tabId] = Base64.encodeToString(bytes, Base64.NO_WRAP)
            }
        } catch (_: Throwable) {
        }
    }

    private fun activateTabNative(
        tabId: String,
        url: String,
        isHomePage: Boolean,
        forceLoad: Boolean = false
    ) {
        if (tabId.startsWith("incognito_")) incognitoTabIds.add(tabId)
        if (!supportsWebViewProfiles()) {
            if (tabId.startsWith("incognito_") && tabId !in isolatedIncognitoTabs) {
                android.webkit.CookieManager.getInstance().setAcceptCookie(false)
            } else if (!tabId.startsWith("incognito_")) {
                android.webkit.CookieManager.getInstance().setAcceptCookie(true)
            }
        }
        val prevId = activeTabId
        if (prevId != tabId) {
            tabWebViews[prevId]?.apply {
                captureTabSnapshot(prevId, this)
                evaluateJavascript(
                    "(function(){try{document.querySelectorAll('video,audio').forEach(function(m){m.pause();});}catch(e){}})();",
                    null
                )
                onPause()
                visibility = View.GONE
            }
            mediaSniffer.clearForNewPage()
        }
        activeTabId = tabId
        isContainerVisible = !isHomePage
        updateSecureWindowFlags()
        val container = getOrCreateTabContainer()
        container.visibility = if (isHomePage) View.GONE else View.VISIBLE

        if (isHomePage) {
            pendingProxyLoadTabs.remove(tabId)
            tabUrls[tabId] = ""
            tabTitles[tabId] = if (localStore.isTurkish()) "Yeni Sekme" else "New Tab"
            tabProgress[tabId] = 100
            container.requestLayout()
            return
        }

        val wv = getOrCreateTabWebView(tabId)
        if (wv.parent !== container) {
            (wv.parent as? android.view.ViewGroup)?.removeView(wv)
            container.addView(
                wv,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        wv.visibility = View.VISIBLE
        wv.onResume()
        container.requestLayout()
        wv.requestLayout()

        val loadingLabel = if (localStore.isTurkish()) "Yükleniyor..." else "Loading..."
        if (url.isNotEmpty() && !proxyBoundReady) {
            tabUrls[tabId] = url
            tabTitles[tabId] = tabTitles[tabId] ?: loadingLabel
            tabProgress[tabId] = 15
            pendingProxyLoadTabs.add(tabId)
            return
        }

        if (forceLoad) {
            pendingProxyLoadTabs.remove(tabId)
            tabUrls[tabId] = url
            tabTitles[tabId] = loadingLabel
            tabProgress[tabId] = 15
            wv.stopLoading()
            wv.loadUrl(url)
        } else if (url.isNotEmpty() && wv.url.isNullOrBlank()) {
            pendingProxyLoadTabs.remove(tabId)
            tabUrls[tabId] = url
            tabTitles[tabId] = loadingLabel
            tabProgress[tabId] = 15
            wv.loadUrl(url)
        }
    }

    private fun closeTabNative(tabId: String) {
        val removed = tabWebViews.remove(tabId)
        tabUrls.remove(tabId)
        tabTitles.remove(tabId)
        tabProgress.remove(tabId)
        tabPreviews.remove(tabId)
        tabBridgeTokens.remove(tabId)
        isolatedIncognitoTabs.remove(tabId)
        incognitoTabIds.remove(tabId)
        desktopModeTabs.remove(tabId)
        readerModeTabs.remove(tabId)
        if (removed != null) {
            (removed.parent as? android.view.ViewGroup)?.removeView(removed)
            if (tabId.startsWith("incognito_")) {
                removed.clearCache(true)
                removed.clearFormData()
                removed.clearHistory()
            }
            removed.stopLoading()
            removed.destroy()
        }
        if (tabId.startsWith("incognito_")) clearIncognitoData()
        updateSecureWindowFlags()
    }

    private fun clearIncognitoData() {
        if (incognitoTabIds.isEmpty()) {
            if (supportsWebViewProfiles()) {
                try {
                    val store = androidx.webkit.ProfileStore.getInstance()
                    runCatching {
                        store.getProfile(INCOGNITO_PROFILE_NAME)?.let { profile ->
                            profile.cookieManager.removeAllCookies(null)
                            profile.cookieManager.flush()
                            profile.webStorage.deleteAllData()
                        }
                    }
                    store.deleteProfile(INCOGNITO_PROFILE_NAME)
                } catch (_: Exception) {
                }
            } else {
                android.webkit.CookieManager.getInstance().setAcceptCookie(true)
            }
        }
    }

    private fun closeAllTabsNative() {
        val all = tabWebViews.values.toList()
        val hadIncognito = incognitoTabIds.isNotEmpty()
        tabWebViews.clear()
        tabUrls.clear()
        tabTitles.clear()
        tabProgress.clear()
        tabPreviews.clear()
        tabBridgeTokens.clear()
        isolatedIncognitoTabs.clear()
        incognitoTabIds.clear()
        desktopModeTabs.clear()
        readerModeTabs.clear()
        isContainerVisible = false
        tabContainer?.visibility = View.GONE
        for (wv in all) {
            (wv.parent as? android.view.ViewGroup)?.removeView(wv)
            wv.stopLoading()
            wv.destroy()
        }
        if (hadIncognito) clearIncognitoData()
        updateSecureWindowFlags()
    }

    private fun getOrCreateTabWebView(tabId: String): WebView {
        tabWebViews[tabId]?.let { return it }

        // Cap live WebViews to 5 on memory-constrained devices to avoid OS kills
        while (tabWebViews.size >= 5) {
            val eldestKey = tabWebViews.entries.firstOrNull { it.key != tabId }?.key ?: break
            val victim = tabWebViews.remove(eldestKey)
            tabBridgeTokens.remove(eldestKey)
            if (victim != null) {
                (victim.parent as? android.view.ViewGroup)?.removeView(victim)
                if (eldestKey.startsWith("incognito_")) {
                    victim.clearCache(true)
                    victim.clearFormData()
                    victim.clearHistory()
                }
                victim.stopLoading()
                victim.destroy()
            }
        }

        val bridgeToken = newBridgeToken()
        tabBridgeTokens[tabId] = bridgeToken
        val webView = WebView(this).apply {
            if (tabId.startsWith("incognito_")) {
                check(supportsWebViewProfiles()) { "Private WebView profiles unavailable" }
                androidx.webkit.WebViewCompat.setProfile(this, INCOGNITO_PROFILE_NAME)
                isolatedIncognitoTabs.add(tabId)
            }
            setBackgroundColor(0xFF0A0B0E.toInt())
            malwareShield.hardenWebView(this)
            if (tabId.startsWith("incognito_")) {
                runCatching {
                    androidx.webkit.ProfileStore.getInstance()
                        .getProfile(INCOGNITO_PROFILE_NAME)
                        ?.cookieManager
                        ?.setAcceptThirdPartyCookies(this, false)
                }
            }
            if (tabId in desktopModeTabs) {
                settings.userAgentString = HARDENED_DESKTOP_UA
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true
            }
            if (tabId.startsWith("incognito_")) {
                settings.domStorageEnabled = false
                settings.databaseEnabled = false
                settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                settings.saveFormData = false
            }
            setFindListener { activeMatchOrdinal, numberOfMatches, isDoneCounting ->
                if (tabId == activeTabId) {
                    runOnUiThread {
                        methodChannel?.invokeMethod(
                            "onFindMatches",
                            mapOf(
                                "active" to activeMatchOrdinal,
                                "total" to numberOfMatches,
                                "done" to isDoneCounting
                            )
                        )
                    }
                }
            }

            addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun onRealVideoPlayback(
                        token: String,
                        srcUrl: String,
                        title: String,
                        durationSec: Double,
                        width: Int,
                        height: Int,
                        currentTimeSec: Double,
                        isPaused: Boolean,
                        isMuted: Boolean,
                        playbackRate: Double
                    ) {
                        if (!isValidBridgeToken(tabId, token) || tabId != activeTabId) return
                        val lower = srcUrl.trim().lowercase()
                        if (lower.startsWith("file:") || lower.startsWith("content:") || lower.startsWith("javascript:")) return
                        mediaSniffer.onRealVideoPlaybackStarted(
                            rawUrl = srcUrl,
                            title = title,
                            durationSec = durationSec,
                            width = width,
                            height = height,
                            currentTimeSec = currentTimeSec,
                            isPaused = isPaused,
                            isMuted = isMuted,
                            playbackRate = playbackRate
                        )
                    }

                    @JavascriptInterface
                    fun onMainVideoCleared(token: String) {
                        if (!isValidBridgeToken(tabId, token) || tabId != activeTabId) return
                        mediaSniffer.onMainVideoCleared()
                    }

                    @JavascriptInterface
                    fun onCinemaAutoExited(token: String) {
                        if (!isValidBridgeToken(tabId, token) || tabId != activeTabId) return
                        cinemaModeActive = false
                    }

                    @JavascriptInterface
                    fun onSiteRequestedCinemaMode(token: String) {
                        if (!isValidBridgeToken(tabId, token) || tabId != activeTabId) return
                        runOnUiThread {
                            triggerSiteCinemaModeNative(tabId)
                        }
                    }

                    @JavascriptInterface
                    fun onNetworkMediaCandidate(token: String, url: String) {
                        if (!isValidBridgeToken(tabId, token) || tabId != activeTabId) return
                        val lower = url.trim().lowercase()
                        if (lower.startsWith("file:") || lower.startsWith("content:") || lower.startsWith("javascript:")) return
                        mediaSniffer.inspectNetworkStream(url, null, tabUrls[tabId] ?: "")
                    }

                    @JavascriptInterface
                    fun onExplicitPlayerSource(token: String, url: String, label: String?, qualityHint: String?) {
                        if (!isValidBridgeToken(tabId, token) || tabId != activeTabId) return
                        val lower = url.trim().lowercase()
                        if (lower.startsWith("file:") || lower.startsWith("content:") || lower.startsWith("javascript:")) return
                        mediaSniffer.registerExplicitPlayerSource(url, label, qualityHint)
                    }

                    @JavascriptInterface
                    fun onWebViewDownloadChunk(
                        token: String,
                        taskId: String,
                        b64: String?,
                        isLast: Boolean,
                        totalBytes: Long,
                        errorMsg: String?
                    ) {
                        if (!isValidBridgeToken(tabId, token)) return
                        downloadManager.handleWebViewDownloadChunk(
                            taskId = taskId,
                            base64Chunk = b64,
                            isLast = isLast,
                            totalBytes = totalBytes,
                            errorMsg = errorMsg,
                            callerTabId = tabId
                        )
                    }

                    @JavascriptInterface
                    fun onCardLongPress(token: String, payloadJson: String) {
                        if (!isValidBridgeToken(tabId, token) || tabId != activeTabId) return
                        try {
                            val obj = org.json.JSONObject(payloadJson)
                            val rawUrl = obj.optString("url", "")
                            val rawImgUrl = obj.optString("imgUrl", "")
                            val safeUrl = if (isSafeHttpUrl(rawUrl)) rawUrl.trim() else ""
                            val safeImgUrl = if (isSafeHttpUrl(rawImgUrl)) rawImgUrl.trim() else ""
                            if (safeUrl.isEmpty() && safeImgUrl.isEmpty()) return
                            val payload = mapOf(
                                "url" to safeUrl,
                                "imgUrl" to safeImgUrl,
                                "title" to obj.optString("title", "").trim().take(140),
                                "nx" to obj.optDouble("nx", 0.5).coerceIn(0.05, 0.95),
                                "ny" to obj.optDouble("ny", 0.45).coerceIn(0.08, 0.90)
                            )
                            runOnUiThread {
                                methodChannel?.invokeMethod("onCardLongPress", payload)
                            }
                        } catch (_: Exception) {
                        }
                    }
                },
                "AetherMediaBridge"
            )

            setDownloadListener { url, userAgent, contentDisposition, mimeType, contentLength ->
                val curPage = this.url ?: (tabUrls[tabId] ?: "")
                // Guard 1: Never allow hidden ad redirects or media attachment events during Cinema Mode transitions
                if (cinemaModeActive || (System.currentTimeMillis() - cinemaEnterTimestampMs) < 2200L) {
                    return@setDownloadListener
                }
                // Guard 2: Block malware hosts and VAST/ad trackers completely
                if (malwareShield.shouldBlockRequestUrl(url) || mediaSniffer.isLikelyAdOrTrackerUrl(url, curPage)) {
                    return@setDownloadListener
                }
                // Guard 3: Never auto-download inline/ad video triggers unless explicitly attachment-disposed & realistic size;
                // instead register as candidate stream so user explicitly starts download via bottom panel
                val cleanUrlLower = url.substringBefore("?").lowercase()
                val mimeLower = (mimeType ?: "").lowercase()
                val isVideoTrigger = mimeLower.startsWith("video/") ||
                    cleanUrlLower.endsWith(".mp4") || cleanUrlLower.endsWith(".webm") ||
                    cleanUrlLower.endsWith(".m3u8") || cleanUrlLower.endsWith(".m4v")
                if (isVideoTrigger) {
                    val hasAttachmentDisp = contentDisposition?.contains("attachment", ignoreCase = true) == true
                    val isTooSmallClip = contentLength in 1L..1_500_000L
                    if (!hasAttachmentDisp || isTooSmallClip) {
                        mediaSniffer.inspectNetworkStream(url, null, curPage)
                        return@setDownloadListener
                    }
                }
                // Guard 4: Reject anonymous .bin / php click-tracker payloads triggered by overlay scripts
                val urlLower = url.lowercase()
                val guessed = URLUtil.guessFileName(url, contentDisposition, mimeType)
                if ((guessed.endsWith(".bin", ignoreCase = true) || mimeLower == "application/octet-stream") &&
                    (urlLower.contains("click") || urlLower.contains(".php") || urlLower.contains("zone") || urlLower.contains("track"))
                ) {
                    return@setDownloadListener
                }

                ensureNotificationPermissionIfNeeded()
                val cleanName = guessed
                    .ifBlank {
                        val titleBase = (tabTitles[tabId] ?: "dosya")
                            .replace(Regex("[^a-zA-Z0-9ğüşıöçĞÜŞİÖÇ _-]"), "")
                            .trim()
                            .take(28)
                            .ifBlank { "aether_dosya" }
                        "$titleBase.bin"
                    }
                val hdrs = HashMap(mediaSniffer.getHeadersForUrl(url))
                if (tabId.startsWith("incognito_")) hdrs["X-Aether-Private-Session"] = "true"
                if (!userAgent.isNullOrBlank()) hdrs["User-Agent"] = userAgent
                val (msg, isWarn) = downloadManager.enqueueDirectFileDownload(
                    url = url,
                    fileName = cleanName,
                    mimeType = mimeType ?: "application/octet-stream",
                    localProxyPort = dpiProxyServer.listenPort,
                    refererUrl = curPage,
                    extraHeaders = hdrs,
                    saveToVault = tabId.startsWith("incognito_") || localStore.isDownloadToVaultByDefault(),
                    originTabId = tabId
                )
                val isTr = localStore.isTurkish()
                lastToastEvent = mapOf(
                    "title" to if (isWarn) {
                        if (isTr) "Güvenlik Uyarısı" else "Security Warning"
                    } else {
                        if (isTr) "İndirme Başlatıldı" else "Download Started"
                    },
                    "subtitle" to msg,
                    "isWarning" to isWarn
                )
            }

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    tabProgress[tabId] = newProgress
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    super.onReceivedTitle(view, title)
                    if (!title.isNullOrBlank()) {
                        tabTitles[tabId] = title
                    }
                }

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    runCatching { callback?.onCustomViewHidden() }
                    runOnUiThread {
                        triggerSiteCinemaModeNative(tabId)
                    }
                }

                override fun onHideCustomView() {
                    super.onHideCustomView()
                    if (cinemaModeActive && tabId == activeTabId) {
                        forceExitCinemaUi()
                    }
                }

                override fun onPermissionRequest(request: android.webkit.PermissionRequest?) {
                    request?.deny()
                }

                override fun onGeolocationPermissionsShowPrompt(
                    origin: String?,
                    callback: android.webkit.GeolocationPermissions.Callback?
                ) {
                    callback?.invoke(origin, false, false)
                }

                override fun onJsAlert(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: android.webkit.JsResult?
                ): Boolean {
                    if (tabId != activeTabId) {
                        result?.cancel()
                        return true
                    }
                    return super.onJsAlert(view, url, message, result)
                }

                override fun onJsConfirm(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: android.webkit.JsResult?
                ): Boolean {
                    if (tabId != activeTabId) {
                        result?.cancel()
                        return true
                    }
                    return super.onJsConfirm(view, url, message, result)
                }

                override fun onJsPrompt(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    defaultValue: String?,
                    result: android.webkit.JsPromptResult?
                ): Boolean {
                    if (tabId != activeTabId) {
                        result?.cancel()
                        return true
                    }
                    return super.onJsPrompt(view, url, message, defaultValue, result)
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val targetUrl = request?.url?.toString() ?: return false
                    if (targetUrl.startsWith("https://") || targetUrl.startsWith("http://")) {
                        val targetHost = request.url?.host ?: ""
                        if (malwareShield.isBlockedLocalOrPrivateHost(targetHost)) {
                            return true
                        }
                        val prevUrl = tabUrls[tabId] ?: ""
                        if (tabId == activeTabId && mediaSniffer.shouldClearForUrlChange(prevUrl, targetUrl)) {
                            mediaSniffer.clearForNewPage()
                        }
                        tabUrls[tabId] = targetUrl
                        return false
                    }
                    return true
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    readerModeTabs.remove(tabId)
                    if (tabId == activeTabId) forceExitCinemaUi()
                    if (url != null) {
                        val prevUrl = tabUrls[tabId] ?: ""
                        if (tabId == activeTabId && mediaSniffer.shouldClearForUrlChange(prevUrl, url)) {
                            mediaSniffer.clearForNewPage()
                        }
                        tabUrls[tabId] = url
                    }
                    view?.evaluateJavascript(malwareShield.getPrivacyInjectionScript(bridgeToken), null)
                }

                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    super.doUpdateVisitedHistory(view, url, isReload)
                    val prevUrl = tabUrls[tabId] ?: ""
                    if (url != null && url != prevUrl && !isReload) {
                        readerModeTabs.remove(tabId)
                        if (tabId == activeTabId) {
                            forceExitCinemaUi()
                            if (mediaSniffer.shouldClearForUrlChange(prevUrl, url)) {
                                mediaSniffer.clearForNewPage()
                            }
                        }
                        tabUrls[tabId] = url
                        view?.evaluateJavascript(mediaSniffer.getDomVideoSnifferScript(bridgeToken), null)
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (url != null) tabUrls[tabId] = url
                    val domTitle = view?.title
                    if (!domTitle.isNullOrBlank()) {
                        tabTitles[tabId] = domTitle
                    }
                    if (!tabId.startsWith("incognito_") && !url.isNullOrBlank() && (url.startsWith("https://") || url.startsWith("http://"))) {
                        localStore.recordDomainVisit(url, domTitle ?: (tabTitles[tabId] ?: ""))
                    }
                    tabProgress[tabId] = 100
                    view?.evaluateJavascript(mediaSniffer.getDomVideoSnifferScript(bridgeToken), null)
                    captureTabSnapshot(tabId, view)
                    view?.postDelayed({
                        if (tabWebViews[tabId] === view) {
                            captureTabSnapshot(tabId, view)
                        }
                    }, 650L)
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val reqUrl = request?.url?.toString() ?: return null
                    if (malwareShield.shouldBlockRequestUrl(reqUrl)) {
                        return WebResourceResponse(
                            "text/plain",
                            "UTF-8",
                            403,
                            "Blocked by Aether Shield",
                            emptyMap(),
                            ByteArrayInputStream(ByteArray(0))
                        )
                    }
                    if (tabId == activeTabId && request.method.equals("GET", ignoreCase = true)) {
                        mediaSniffer.inspectNetworkStream(reqUrl, request.requestHeaders, tabUrls[tabId] ?: "")
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun onReceivedSslError(
                    view: WebView?,
                    handler: android.webkit.SslErrorHandler?,
                    error: android.net.http.SslError?
                ) {
                    handler?.cancel()
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: android.webkit.RenderProcessGoneDetail?
                ): Boolean {
                    runOnUiThread {
                        val stored = tabWebViews.remove(tabId)
                        tabBridgeTokens.remove(tabId)
                        (stored?.parent as? android.view.ViewGroup)?.removeView(stored)
                        runCatching { stored?.destroy() }
                        val savedUrl = tabUrls[tabId] ?: ""
                        if (tabId == activeTabId && isContainerVisible && savedUrl.isNotEmpty()) {
                            activateTabNative(tabId, savedUrl, isHomePage = false, forceLoad = true)
                        }
                    }
                    return true
                }
            }
        }
        tabWebViews[tabId] = webView
        return webView
    }

    private fun triggerWebViewFetchDownload(
        taskId: String,
        targetUrl: String,
        desiredHeight: Int = 720,
        originTabId: String = ""
    ) {
        runOnUiThread {
            val wv = (originTabId.takeIf { it.isNotBlank() }?.let { tabWebViews[it] }) ?: currentWebView()
            if (wv == null) {
                downloadManager.handleWebViewDownloadChunk(
                    taskId,
                    null,
                    true,
                    0L,
                    if (localStore.isTurkish()) "Tarayıcı sekmesi kapalı" else "Browser tab is closed"
                )
                return@runOnUiThread
            }
            wv.onResume()
            wv.resumeTimers()
            val ownerTabId = tabWebViews.entries.firstOrNull { it.value === wv }?.key
                ?: originTabId.ifBlank { activeTabId }
            val bridgeTok = org.json.JSONObject.quote(tabBridgeTokens[ownerTabId] ?: "")
            val safeTask = org.json.JSONObject.quote(taskId)
            val safeUrl = org.json.JSONObject.quote(targetUrl)
            val isTr = localStore.isTurkish()
            val script = """
                (async function(){
                  const __aetherTok = $bridgeTok;
                  const tid = $safeTask;
                  const target = $safeUrl;
                  const desiredH = $desiredHeight;
                  const isTr = $isTr;
                  function bridgeErr(msg) {
                    if (window.AetherMediaBridge && window.AetherMediaBridge.onWebViewDownloadChunk) {
                      window.AetherMediaBridge.onWebViewDownloadChunk(__aetherTok, tid, '', true, 0, msg);
                    }
                  }
                  function u8ToB64(u8){
                    let s = '';
                    const step = 0x8000;
                    for(let i = 0; i < u8.length; i += step){
                      s += String.fromCharCode.apply(null, u8.subarray(i, i + step));
                    }
                    return btoa(s);
                  }
                  async function fetchWithTimeout(u, creds) {
                    const ctrl = new AbortController();
                    const timer = setTimeout(function(){ try { ctrl.abort(); } catch(_) {} }, 15000);
                    try {
                      const parsed = new URL(u, location.href);
                      if (parsed.protocol === 'blob:' && parsed.origin === location.origin) {
                        return await fetch(parsed.href, { credentials: creds, signal: ctrl.signal, redirect: 'error' });
                      }
                      if (!['http:', 'https:'].includes(parsed.protocol) ||
                          parsed.hostname === 'localhost' || parsed.hostname.endsWith('.local') ||
                          parsed.hostname === '::1' || parsed.hostname === '[::1]' ||
                          /^(?:127|10|0)\./.test(parsed.hostname) ||
                          /^169\.254\./.test(parsed.hostname) ||
                          /^192\.168\./.test(parsed.hostname) ||
                          /^172\.(?:1[6-9]|2\d|3[01])\./.test(parsed.hostname) ||
                          /^100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7])\./.test(parsed.hostname)) {
                        throw new Error('Blocked network address');
                      }
                      return await fetch(parsed.href, { credentials: creds, signal: ctrl.signal, redirect: 'error' });
                    } finally {
                      clearTimeout(timer);
                    }
                  }
                  async function fetchSmart(u) {
                    try {
                      const r1 = await fetchWithTimeout(u, 'omit');
                      if (r1 && r1.ok) return r1;
                    } catch (e1) {}
                    return await fetchWithTimeout(u, 'include');
                  }
                  function resolveRel(base, rel) {
                    try { return new URL(rel, base).href; } catch (e) { return rel; }
                  }
                  async function streamHlsFromText(manifestText, baseUrl) {
                    manifestText = (manifestText || '').replace(/^\uFEFF/, '').trim();
                    let lines = manifestText.split(/\r?\n/).map(function(l){ return l.trim(); }).filter(Boolean);
                    if (manifestText.indexOf('#EXT-X-STREAM-INF') !== -1) {
                      let candidates = [];
                      let pH = 720, pBw = 0, expectNext = false;
                      for (let i = 0; i < lines.length; i++) {
                        const l = lines[i];
                        if (l.indexOf('#EXT-X-STREAM-INF:') === 0) {
                          const bwM = l.match(/BANDWIDTH=(\d+)/);
                          pBw = bwM ? parseInt(bwM[1], 10) : 0;
                          const rM = l.match(/RESOLUTION=\d+x(\d+)/);
                          pH = rM ? parseInt(rM[1], 10) : 720;
                          expectNext = true;
                        } else if (l.charAt(0) !== '#' && expectNext) {
                          candidates.push({ url: resolveRel(baseUrl, l), h: pH, bw: pBw });
                          expectNext = false;
                        }
                      }
                      if (candidates.length > 0) {
                        candidates.sort(function(a, b){ return Math.abs(a.h - desiredH) - Math.abs(b.h - desiredH); });
                        baseUrl = candidates[0].url;
                        const subResp = await fetchSmart(baseUrl);
                        if (!subResp.ok) { bridgeErr('HTTP ' + subResp.status); return; }
                        manifestText = (await subResp.text()).replace(/^\uFEFF/, '').trim();
                        lines = manifestText.split(/\r?\n/).map(function(l){ return l.trim(); }).filter(Boolean);
                      }
                    }
                    if (manifestText.indexOf('SAMPLE-AES') !== -1 || manifestText.indexOf('PLAYREADY') !== -1 || manifestText.indexOf('FAIRPLAY') !== -1) {
                      bridgeErr(isTr ? 'DRM korumalı HLS akışı indirilemiyor' : 'DRM-protected HLS stream cannot be downloaded');
                      return;
                    }
                    let mediaSeq = 0;
                    for (let i = 0; i < lines.length; i++) {
                      if (lines[i].indexOf('#EXT-X-MEDIA-SEQUENCE:') === 0) {
                        mediaSeq = parseInt(lines[i].split(':')[1], 10) || 0;
                        break;
                      }
                    }
                    const segSpecs = [];
                    const keyCache = {};
                    let curKey = null;
                    let curIv = null;
                    let segIdx = 0;
                    for (let i = 0; i < lines.length; i++) {
                      const l = lines[i];
                      if (l.indexOf('#EXT-X-KEY:') === 0) {
                        if (l.indexOf('METHOD=NONE') !== -1) {
                          curKey = null; curIv = null;
                        } else if (l.indexOf('METHOD=AES-128') !== -1) {
                          const km = l.match(/URI="([^"]+)"/);
                          if (km && km[1]) {
                            const kUrl = resolveRel(baseUrl, km[1]);
                            if (!keyCache[kUrl]) {
                              try {
                                const kr = await fetchSmart(kUrl);
                                if (kr && kr.ok) {
                                  const kb = await kr.arrayBuffer();
                                  if (kb.byteLength === 16 && window.crypto && crypto.subtle) {
                                    keyCache[kUrl] = await crypto.subtle.importKey('raw', kb, { name: 'AES-CBC' }, false, ['decrypt']);
                                  }
                                }
                              } catch (_) {}
                            }
                            curKey = keyCache[kUrl] || null;
                          }
                          const ivM = l.match(/IV=0[xX]([0-9a-fA-F]{32})/);
                          if (ivM && ivM[1]) {
                            const arr = new Uint8Array(16);
                            for (let x = 0; x < 16; x++) arr[x] = parseInt(ivM[1].substr(x * 2, 2), 16);
                            curIv = arr;
                          } else {
                            curIv = null;
                          }
                        }
                      } else if (l.indexOf('#EXT-X-MAP:') === 0) {
                        const m = l.match(/URI="([^"]+)"/);
                        if (m && m[1]) segSpecs.push({ url: resolveRel(baseUrl, m[1]), key: null, iv: null, seq: segIdx });
                      } else if (l.charAt(0) !== '#') {
                        segSpecs.push({ url: resolveRel(baseUrl, l), key: curKey, iv: curIv, seq: mediaSeq + segIdx });
                        segIdx++;
                      }
                    }
                    if (segSpecs.length === 0) { bridgeErr(isTr ? 'Boş HLS listesi' : 'Empty HLS playlist'); return; }
                    const estTotal = segSpecs.length * 420 * 1024;
                    const FLUSH_SIZE = 192 * 1024;
                    let acc = new Uint8Array(0);
                    for (let i = 0; i < segSpecs.length; i += 3) {
                      const batch = segSpecs.slice(i, i + 3);
                      const bufs = await Promise.all(batch.map(async function(spec) {
                        const r = await fetchSmart(spec.url);
                        if (!r.ok) throw new Error('Parça HTTP ' + r.status);
                        const ab = await r.arrayBuffer();
                        if (spec.key) {
                          let ivBytes = spec.iv;
                          if (!ivBytes) {
                            ivBytes = new Uint8Array(16);
                            let s = spec.seq;
                            for (let b = 15; b >= 8; b--) { ivBytes[b] = s & 0xff; s = Math.floor(s / 256); }
                          }
                          const dec = await crypto.subtle.decrypt({ name: 'AES-CBC', iv: ivBytes }, spec.key, ab);
                          return new Uint8Array(dec);
                        }
                        return new Uint8Array(ab);
                      }));
                      for (let b = 0; b < bufs.length; b++) {
                        const val = bufs[b];
                        const merged = new Uint8Array(acc.length + val.length);
                        merged.set(acc);
                        merged.set(val, acc.length);
                        acc = merged;
                        while (acc.length >= FLUSH_SIZE) {
                          const slice = acc.subarray(0, FLUSH_SIZE);
                          acc = acc.subarray(FLUSH_SIZE);
                          window.AetherMediaBridge.onWebViewDownloadChunk(__aetherTok, tid, u8ToB64(slice), false, estTotal, '');
                        }
                      }
                    }
                    window.AetherMediaBridge.onWebViewDownloadChunk(__aetherTok, tid, acc.length ? u8ToB64(acc) : '', true, estTotal, '');
                  }
                  async function downloadWithResp(resp, activeUrl) {
                    const ct = (resp.headers.get('content-type') || '').toLowerCase();
                    if (activeUrl.toLowerCase().indexOf('.m3u8') !== -1 || ct.indexOf('mpegurl') !== -1) {
                      const txt = (await resp.text()).replace(/^\uFEFF/, '').trim();
                      if (txt && txt.indexOf('#EXTM3U') === 0) {
                        await streamHlsFromText(txt, resp.url || activeUrl);
                        return true;
                      }
                      bridgeErr(isTr ? 'Geçersiz HLS yanıtı' : 'Invalid HLS response');
                      return true;
                    }
                    const total = parseInt(resp.headers.get('content-length') || '0', 10) || 0;
                    if (resp.body && resp.body.getReader) {
                      const reader = resp.body.getReader();
                      let acc = new Uint8Array(0);
                      const FLUSH_SIZE = 192 * 1024;
                      let firstChecked = false;
                      while (true) {
                        const res = await reader.read();
                        if (res.done) break;
                        const val = res.value;
                        const merged = new Uint8Array(acc.length + val.length);
                        merged.set(acc);
                        merged.set(val, acc.length);
                        acc = merged;
                        if (!firstChecked && acc.length >= 64) {
                          firstChecked = true;
                          let head = '';
                          for (let k = 0; k < Math.min(acc.length, 32); k++) head += String.fromCharCode(acc[k]);
                          if (head.replace(/^\uFEFF/, '').trim().indexOf('#EXTM3U') === 0) {
                            let restChunks = [acc];
                            while (true) {
                              const r2 = await reader.read();
                              if (r2.done) break;
                              restChunks.push(r2.value);
                            }
                            const dec = new TextDecoder('utf-8');
                            let fullTxt = '';
                            for (let c = 0; c < restChunks.length; c++) fullTxt += dec.decode(restChunks[c], { stream: c + 1 < restChunks.length });
                            await streamHlsFromText(fullTxt, resp.url || activeUrl);
                            return true;
                          }
                        }
                        while (acc.length >= FLUSH_SIZE) {
                          const slice = acc.subarray(0, FLUSH_SIZE);
                          acc = acc.subarray(FLUSH_SIZE);
                          window.AetherMediaBridge.onWebViewDownloadChunk(__aetherTok, tid, u8ToB64(slice), false, total, '');
                        }
                      }
                      window.AetherMediaBridge.onWebViewDownloadChunk(__aetherTok, tid, acc.length ? u8ToB64(acc) : '', true, total, '');
                    } else {
                      const buf = await resp.arrayBuffer();
                      const u8 = new Uint8Array(buf);
                      let head = '';
                      for (let k = 0; k < Math.min(u8.length, 32); k++) head += String.fromCharCode(u8[k]);
                      if (head.replace(/^\uFEFF/, '').trim().indexOf('#EXTM3U') === 0) {
                        const txt = new TextDecoder('utf-8').decode(u8);
                        await streamHlsFromText(txt, resp.url || activeUrl);
                        return true;
                      }
                      const FLUSH_SIZE = 192 * 1024;
                      for (let off = 0; off < u8.length; off += FLUSH_SIZE) {
                        const slice = u8.subarray(off, Math.min(off + FLUSH_SIZE, u8.length));
                        const isLast = (off + FLUSH_SIZE >= u8.length);
                        window.AetherMediaBridge.onWebViewDownloadChunk(__aetherTok, tid, u8ToB64(slice), isLast, u8.length, '');
                      }
                      if (u8.length === 0) {
                        bridgeErr(isTr ? 'Boş yanıt' : 'Empty response');
                      }
                    }
                    return true;
                  }
                  try {
                    let resp = await fetchSmart(target).catch(function(){ return null; });
                    let chosenUrl = target;
                    if (!resp || !resp.ok) {
                      const domVid = window.__aetherFocusedVideo || document.querySelector('video');
                      const altSrc = domVid && domVid.currentSrc ? domVid.currentSrc : '';
                      if (altSrc && altSrc !== target && (altSrc.indexOf('http') === 0 || altSrc.indexOf('blob:') === 0)) {
                        const resp2 = await fetchSmart(altSrc).catch(function(){ return null; });
                        if (resp2 && resp2.ok) {
                          resp = resp2;
                          chosenUrl = altSrc;
                        }
                      }
                    }
                    if (!resp || !resp.ok) {
                      bridgeErr(resp ? ('HTTP ' + resp.status) : (isTr ? 'Sunucu tarayıcı indirmesini engelledi' : 'Server blocked browser download'));
                      return;
                    }
                    await downloadWithResp(resp, chosenUrl);
                  } catch (e) {
                    bridgeErr((e && e.message) ? e.message : (isTr ? 'CORS/Ağ engeli' : 'CORS/Network error'));
                  }
                })();
            """.trimIndent()
            wv.evaluateJavascript(script, null)
        }
    }

    private fun loadDemoStreamPage() {
        val sampleMp4 = "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/ForBiggerBlazes.mp4"
        val sampleHls = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"
        mediaSniffer.inspectUrl(sampleMp4, "Aether 1080p MP4 Test Akışı")
        mediaSniffer.inspectUrl(sampleHls, "Aether HLS (.m3u8) Test Akışı")

        val html = """
            <!DOCTYPE html>
            <html>
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <style>
                    body { background: #0A0B0E; color: #EDEFF3; font-family: sans-serif; padding: 20px; }
                    .card { background: #191D26; border: 1px solid #252B38; border-radius: 16px; padding: 16px; margin-bottom: 16px; }
                    video { width: 100%; border-radius: 12px; background: #000; }
                    h3 { margin-top: 0; color: #6B7AE8; }
                    p { color: #8E96A8; font-size: 13px; line-height: 1.5; }
                </style>
            </head>
            <body>
                <div class="card">
                    <h3>Aether Medya Yakalayıcı & DPI Test Sahnesi</h3>
                    <p>Bu sayfa açıldığı anda Aether'in DOM & Ağ dinleyicisi <b>MP4</b> ve <b>HLS (.m3u8)</b> akışlarını yakaladı. Sağ alttaki <b>Medya Yakalandı</b> butonuna dokunarak Scoped Storage (0 İzin) ile indirebilirsin.</p>
                    <video controls preload="metadata" src="$sampleMp4"></video>
                </div>
            </body>
            </html>
        """.trimIndent()

        currentWebView()?.loadDataWithBaseURL("https://demo.aether.local", html, "text/html", "UTF-8", null)
    }

    private var defaultSearchEngine: String = "google"

    private fun normalizeUrlOrSearch(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "https://www.google.com"
        if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) return trimmed
        if (!trimmed.contains(" ") && trimmed.contains(".")) return "https://$trimmed"
        val encoded = java.net.URLEncoder.encode(trimmed, "UTF-8")
        return when (defaultSearchEngine) {
            "duckduckgo" -> "https://duckduckgo.com/?q=$encoded"
            "brave" -> "https://search.brave.com/search?q=$encoded"
            "yandex" -> "https://yandex.com/search/?text=$encoded"
            "bing" -> "https://www.bing.com/search?q=$encoded"
            else -> "https://www.google.com/search?q=$encoded"
        }
    }

    private fun openDownloadsFolder() {
        try {
            val intent = Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                val fileIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "*/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(fileIntent)
            } catch (_: Exception) {
            }
        }
    }

    private fun ensureNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7702)
            }
        }
    }

    private fun forceExitCinemaUi() {
        cinemaModeActive = false
        runOnUiThread {
            currentWebView()?.evaluateJavascript(
                "window.__aetherExitCinemaMode && window.__aetherExitCinemaMode();",
                null
            )
            val lp = window.attributes
            if (lp.screenBrightness != android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
                lp.screenBrightness = android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = lp
            }
        }
    }

    private fun openExternalMediaUri(uriStr: String, mimeType: String, fileName: String) {
        if (uriStr.isBlank()) {
            openDownloadsFolder()
            return
        }
        try {
            val uri = if (uriStr.startsWith("content://")) {
                android.net.Uri.parse(uriStr)
            } else {
                FileProvider.getUriForFile(this, "${packageName}.fileprovider", java.io.File(uriStr))
            }
            val playbackMime = mimeType.ifBlank {
                if (fileName.endsWith(".ts", ignoreCase = true)) "video/mp2t" else "video/mp4"
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, playbackMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Exception) {
            openDownloadsFolder()
        }
    }

    private fun openDecryptedVaultPreview(file: java.io.File, mimeType: String) {
        try {
            val contentUri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            val playbackMime = mimeType.ifBlank {
                if (file.name.endsWith(".ts", ignoreCase = true)) "video/mp2t" else "video/mp4"
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, playbackMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                val contentUri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
                val fallbackIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(contentUri, "video/*")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(fallbackIntent)
            } catch (_: Exception) {
            }
        }
    }

    override fun onStart() {
        super.onStart()
        checkAutoLockTimeoutOnForeground()
    }

    override fun onPause() {
        localVideoPlayer?.pause()
        super.onPause()
    }

    override fun onStop() {
        if (::vaultManager.isInitialized && vaultManager.isPasswordEnabled() && vaultSessionUnlocked && !isBiometricPromptShowing) {
            val timeoutSec = vaultManager.getAutoLockSeconds()
            if (timeoutSec == 0) {
                lockVaultSession()
            } else if (timeoutSec > 0) {
                vaultBackgroundedAtMs = System.currentTimeMillis()
            }
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        checkAutoLockTimeoutOnForeground()
        updateSecureWindowFlags()
        if (localVideoPlayer == null) {
            vaultManager.clearPreviewCache()
        }
        isSystemVpnEnabled = AetherTunnelState.isTunnelRunning(this)
        dpiProxyServer.ensureHealthyOrHeal()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        ) {
            dohResolver.clearCache()
            tabWebViews.values.forEach { it.clearCache(false) }
        }
    }

    override fun onDestroy() {
        localVideoPlayer?.releasePlayer()
        localVideoPlayer = null
        vaultExecutor.shutdownNow()
        if (::vaultManager.isInitialized) {
            vaultManager.lockVault()
            vaultManager.clearAllTempCaches()
        }
        try {
            unregisterReceiver(tunnelStateReceiver)
        } catch (_: Exception) {
        }
        try {
            connectivityManager?.unregisterNetworkCallback(networkWatchdog)
        } catch (_: Exception) {
        }
        dpiProxyServer.stopServer()
        closeAllTabsNative()
        tabContainer = null
        super.onDestroy()
    }

    private fun handleSystemVpnToggle(enable: Boolean) {
        if (enable) {
            val prepareIntent = VpnService.prepare(this)
            if (prepareIntent != null) {
                @Suppress("DEPRECATION")
                startActivityForResult(prepareIntent, VPN_REQUEST_CODE)
            } else {
                startIsolatedVpnService()
            }
        } else {
            val stopIntent = Intent(this, AetherVpnService::class.java).apply {
                action = AetherVpnService.ACTION_STOP_TUNNEL
            }
            startService(stopIntent)
            isSystemVpnEnabled = false
            AetherTunnelState.setTunnelRunning(this, false)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == VPN_REQUEST_CODE) {
            if (resultCode == Activity.RESULT_OK) {
                startIsolatedVpnService()
            } else {
                isSystemVpnEnabled = false
                AetherTunnelState.setTunnelRunning(this, false)
            }
        }
    }

    private fun startIsolatedVpnService() {
        val startIntent = Intent(this, AetherVpnService::class.java).apply {
            action = AetherVpnService.ACTION_START_TUNNEL
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(startIntent)
        } else {
            startService(startIntent)
        }
        isSystemVpnEnabled = true
        AetherTunnelState.setTunnelRunning(this, true)
    }
}
