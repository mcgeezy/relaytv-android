package pro.relaytv

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.os.ConfigurationCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* no-op */ }

    private val webFileChooser =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = pendingWebFileCallback ?: return@registerForActivityResult
            pendingWebFileCallback = null
            val uris = if (result.resultCode == Activity.RESULT_OK) {
                parseFileChooserResult(result.data)
            } else {
                null
            }
            callback.onReceiveValue(uris)
        }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val connectivityManager by lazy { getSystemService(ConnectivityManager::class.java) }

    private lateinit var rootContainer: View
    private lateinit var webContainer: View
    private lateinit var web: WebView
    private lateinit var fallbackPill: View
    private lateinit var fallbackPillDot: View
    private lateinit var fallbackPillLabel: TextView

    private var appVersionName: String = "dev"
    private var activeBaseUrl: String? = null
    private var consecutiveHealthFailures = 0
    private var healthRequestInFlight = false
    private var mainFrameFailed = false
    private var initialLoadComplete = false
    private var networkCallbackRegistered = false
    private var isInForeground = false
    private var bridgeReady = false
    private var serverOffline = false
    private var legacyGraceElapsed = false
    private var lastLeftInsetPx = 0
    private var lastTopInsetPx = 0
    private var lastRightInsetPx = 0
    private var lastBottomInsetPx = 0
    private var mdnsScanner: NsdRelayTvScanner? = null
    private var pendingWebFileCallback: ValueCallback<Array<Uri>>? = null
    private var serverPickerDialog: BottomSheetDialog? = null

    private val heartbeatRunnable = Runnable { runHeartbeat() }
    private val legacyFallbackRunnable = Runnable {
        if (!bridgeReady) {
            legacyGraceElapsed = true
            updateFallbackPill()
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            runOnUiThread { scheduleHeartbeat(500) }
        }
    }

    companion object {
        private const val HEARTBEAT_OK_MS = 30_000L
        private const val HEARTBEAT_BASE_RETRY_MS = 4_000L
        private const val HEARTBEAT_MAX_RETRY_MS = 60_000L
    }

    private enum class ApiTokenCheckResult {
        ACCEPTED,
        REJECTED,
        UNSUPPORTED,
        FAILED,
    }

    private inner class RelayTvAndroidBridge {
        private fun runTrustedUiAction(action: () -> Unit) {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (!WebBridgePolicy.isTrustedBridgeOrigin(activeBaseUrl, web.url)) {
                    return@runOnUiThread
                }
                action()
            }
        }

        @JavascriptInterface
        fun onBridgeReady() {
            runTrustedUiAction { markBridgeReady() }
        }

        @JavascriptInterface
        fun openServers() {
            runTrustedUiAction { showServerPicker() }
        }

        @JavascriptInterface
        fun openSettings() {
            runTrustedUiAction { this@MainActivity.openSettings() }
        }

        @JavascriptInterface
        fun reload() {
            runTrustedUiAction {
                loadActiveServer(forcePickerOnFailure = false, manualRefresh = true)
            }
        }

        @JavascriptInterface
        fun openPrivacy() {
            runTrustedUiAction { openPrivacyPolicy() }
        }

        @JavascriptInterface
        fun onThemeChanged(effectiveTheme: String?, bgColorHex: String?) {
            runTrustedUiAction {
                applyThemeSync(WebBridgePolicy.resolveThemeSync(effectiveTheme, bgColorHex))
            }
        }

        @JavascriptInterface
        fun getAppVersion(): String = appVersionName
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)

        // Android 13+ requires runtime permission for notifications.
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        setContentView(R.layout.activity_main)
        val openServers = intent.getBooleanExtra("open_servers", false)
        rootContainer = findViewById(R.id.rootContainer)
        webContainer = findViewById(R.id.webContainer)
        web = findViewById(R.id.web)
        fallbackPill = findViewById(R.id.fallbackPill)
        fallbackPillDot = findViewById(R.id.fallbackPillDot)
        fallbackPillLabel = findViewById(R.id.fallbackPillLabel)

        fallbackPill.setOnClickListener { showServerPicker() }

        applyThemeSync(ThemeSyncState(isLight = false, backgroundColor = WebBridgePolicy.DEFAULT_DARK_BG))
        applyWindowInsets()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (this@MainActivity::web.isInitialized && web.canGoBack()) {
                    web.goBack()
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })

        configureWebView()

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams
            ): Boolean {
                pendingWebFileCallback?.onReceiveValue(null)
                pendingWebFileCallback = filePathCallback

                val intent = buildFileChooserIntent(fileChooserParams)
                return try {
                    webFileChooser.launch(intent)
                    true
                } catch (_: Exception) {
                    pendingWebFileCallback = null
                    filePathCallback.onReceiveValue(null)
                    Toast.makeText(this@MainActivity, getString(R.string.file_picker_open_failed), Toast.LENGTH_SHORT).show()
                    false
                }
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                val targetUri = request.url ?: return false
                if (HostStore.isSameServerUrl(activeBaseUrl, targetUri.toString())) {
                    return false
                }
                openExternalUrl(targetUri)
                return true
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                resetBridgeForPageLoad()
                syncWebViewApiToken(view, url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                mainFrameFailed = false
                serverOffline = false
                syncWebViewApiToken(view, url)
                if (!bridgeReady) {
                    uiHandler.removeCallbacks(legacyFallbackRunnable)
                    uiHandler.postDelayed(legacyFallbackRunnable, WebBridgePolicy.LEGACY_FALLBACK_DELAY_MS)
                }
                updateFallbackPill()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    mainFrameFailed = true
                    serverOffline = true
                    uiHandler.removeCallbacks(legacyFallbackRunnable)
                    updateFallbackPill()
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.connection_lost_retrying),
                        Toast.LENGTH_SHORT,
                    ).show()
                    scheduleHeartbeat(1_500)
                }
            }
        }

        val base = HostStore.getActiveBaseUrl(this)
        if (openServers) {
            showServerPicker(force = base.isNullOrBlank())
        }

        if (base.isNullOrBlank()) {
            showServerPicker(force = true)
            return
        }
        loadServerBase(base.trimEnd('/'), forcePickerOnFailure = true, manualRefresh = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("open_servers", false)) {
            showServerPicker()
        }
    }

    private fun buildFileChooserIntent(fileChooserParams: WebChromeClient.FileChooserParams): Intent {
        val acceptTypes = fileChooserParams.acceptTypes
            .orEmpty()
            .flatMap { it.split(",") }
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
        val mimeTypes = acceptTypes
            .filter { !it.startsWith(".") && "/" in it }
            .distinct()
            .ifEmpty { listOf("*/*") }
            .toTypedArray()

        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (mimeTypes.size == 1) mimeTypes.first() else "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
            putExtra(
                Intent.EXTRA_ALLOW_MULTIPLE,
                fileChooserParams.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
            )
        }

        return Intent.createChooser(intent, fileChooserParams.title ?: getString(R.string.select_file))
    }

    private fun parseFileChooserResult(data: Intent?): Array<Uri>? {
        if (data == null) return null
        val clipData = data.clipData
        if (clipData != null && clipData.itemCount > 0) {
            return Array(clipData.itemCount) { index -> clipData.getItemAt(index).uri }
                .filterNotNull()
                .takeIf { it.isNotEmpty() }
                ?.toTypedArray()
        }
        return data.data?.let { arrayOf(it) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        appVersionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "dev"
        web.setBackgroundColor(WebBridgePolicy.DEFAULT_DARK_BG)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.settings.userAgentString = web.settings.userAgentString + " RelayTV/$appVersionName"
        web.addJavascriptInterface(RelayTvAndroidBridge(), "RelayTVAndroid")
    }

    private fun applyWindowInsets() {
        val pillLp = fallbackPill.layoutParams as? ViewGroup.MarginLayoutParams
        val initialPillBottomMargin = pillLp?.bottomMargin ?: 0

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _: View, insets: WindowInsetsCompat ->
            val contentInsets = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            lastLeftInsetPx = contentInsets.left
            lastTopInsetPx = contentInsets.top
            lastRightInsetPx = contentInsets.right
            lastBottomInsetPx = contentInsets.bottom
            applyWebContainerInsets()

            val systemBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val lp = fallbackPill.layoutParams as? ViewGroup.MarginLayoutParams
            if (lp != null) {
                lp.bottomMargin = initialPillBottomMargin + systemBars.bottom
                fallbackPill.layoutParams = lp
            }
            insets
        }
        ViewCompat.requestApplyInsets(rootContainer)
    }

    private fun applyWebContainerInsets() {
        if (!this::webContainer.isInitialized) return
        if (bridgeReady && this::web.isInitialized) {
            webContainer.setPadding(
                lastLeftInsetPx,
                0,
                lastRightInsetPx,
                lastBottomInsetPx,
            )
            val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
            val topDp = kotlin.math.ceil(lastTopInsetPx / density).toInt()
            web.evaluateJavascript(
                "document.documentElement.style.setProperty('--relaytv-android-top','${topDp}px');",
                null,
            )
        } else {
            webContainer.setPadding(
                lastLeftInsetPx,
                lastTopInsetPx,
                lastRightInsetPx,
                lastBottomInsetPx,
            )
        }
    }

    private fun applyThemeSync(state: ThemeSyncState) {
        rootContainer.setBackgroundColor(state.backgroundColor)
        web.setBackgroundColor(state.backgroundColor)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = state.isLight
            isAppearanceLightNavigationBars = state.isLight
        }
    }

    private fun resetBridgeForPageLoad() {
        bridgeReady = false
        legacyGraceElapsed = false
        uiHandler.removeCallbacks(legacyFallbackRunnable)
        applyWebContainerInsets()
        updateFallbackPill()
    }

    private fun markBridgeReady() {
        bridgeReady = true
        serverOffline = false
        legacyGraceElapsed = false
        uiHandler.removeCallbacks(legacyFallbackRunnable)
        applyWebContainerInsets()
        updateFallbackPill()
    }

    private fun activeServerDisplayName(): String {
        val host = HostStore.getActiveHost(this)
        return host?.name?.takeIf { it.isNotBlank() } ?: getString(R.string.servers)
    }

    private fun updateFallbackPill() {
        when (
            WebBridgePolicy.resolveFallbackPillState(
                bridgeReady = bridgeReady,
                isOffline = serverOffline,
                legacyGraceElapsed = legacyGraceElapsed,
            )
        ) {
            FallbackPillState.HIDDEN -> {
                fallbackPill.visibility = View.GONE
            }
            FallbackPillState.LEGACY_CONNECTED -> {
                fallbackPillLabel.text = activeServerDisplayName()
                ViewCompat.setBackgroundTintList(
                    fallbackPillDot,
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.relaytv_status_online)),
                )
                fallbackPill.visibility = View.VISIBLE
            }
            FallbackPillState.OFFLINE -> {
                fallbackPillLabel.text = getString(R.string.fallback_server_offline)
                ViewCompat.setBackgroundTintList(
                    fallbackPillDot,
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.relaytv_status_offline)),
                )
                fallbackPill.visibility = View.VISIBLE
            }
        }
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun openPrivacyPolicy() {
        openExternalUrl(
            Uri.parse(getString(R.string.privacy_policy_url)),
            R.string.privacy_open_failed,
        )
    }

    private fun openExternalUrl(
        uri: Uri,
        failureMessageResId: Int = R.string.external_link_open_failed,
    ) {
        val browserIntent = Intent(Intent.ACTION_VIEW, uri)
        runCatching {
            startActivity(browserIntent)
        }.onFailure {
            Toast.makeText(this, getString(failureMessageResId), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        isInForeground = true
        if (this::web.isInitialized) {
            web.onResume()
            web.resumeTimers()
        }
        registerNetworkCallback()
        ensureMediaControlService()
        if (!activeBaseUrl.isNullOrBlank()) {
            scheduleHeartbeat(2_000)
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun ensureMediaControlService() {
        if (!AppSettings.isMediaControlsEnabled(this)) return
        runCatching { startService(Intent(this, MediaControlService::class.java)) }
    }

    private fun activateHost(host: RelayHost) {
        HostStore.setActiveHostId(this, host.id)
        ensureMediaControlService()
    }

    override fun onPause() {
        if (this::web.isInitialized) {
            web.onPause()
            web.pauseTimers()
        }
        super.onPause()
        isInForeground = false
        mdnsScanner?.stop()
        unregisterNetworkCallback()
        uiHandler.removeCallbacks(heartbeatRunnable)
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        unregisterNetworkCallback()
        mdnsScanner?.stop()
        serverPickerDialog?.dismiss()
        serverPickerDialog = null
        pendingWebFileCallback?.onReceiveValue(null)
        pendingWebFileCallback = null
        if (this::web.isInitialized) {
            web.removeJavascriptInterface("RelayTVAndroid")
            web.destroy()
        }
        super.onDestroy()
    }

    private fun loadServerBase(base: String, forcePickerOnFailure: Boolean, manualRefresh: Boolean) {
        val normalized = base.trimEnd('/')
        if (normalized.isBlank()) {
            return
        }
        activeBaseUrl = normalized
        serverOffline = false
        resetBridgeForPageLoad()
        syncWebViewApiToken(web, web.url.orEmpty())
        probeServerHealth(
            base = normalized,
            forcePickerOnFailure = forcePickerOnFailure,
            loadUiOnSuccess = true,
            manualRefresh = manualRefresh
        )
    }

    private fun syncWebViewApiToken(view: WebView, pageUrl: String) {
        val base = activeBaseUrl ?: return
        if (!HostStore.isSameServerUrl(base, pageUrl)) return
        val apiToken = HostStore.getApiTokenForBase(this, base)
        val script = if (apiToken.isBlank()) {
            "window.localStorage.removeItem('relaytv_api_token');"
        } else {
            val quotedToken = JSONObject.quote(apiToken)
            "window.localStorage.setItem('relaytv_api_token', $quotedToken);"
        }
        view.evaluateJavascript(script, null)
    }

    private fun checkApiToken(
        base: String,
        apiToken: String,
        callback: (ApiTokenCheckResult) -> Unit,
    ) {
        val request = try {
            Net.postJson("$base/auth/check", "{}", apiToken)
        } catch (_: Exception) {
            callback(ApiTokenCheckResult.FAILED)
            return
        }
        Net.client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                callback(ApiTokenCheckResult.FAILED)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = response.use {
                    when {
                        it.isSuccessful -> ApiTokenCheckResult.ACCEPTED
                        it.code == 401 -> ApiTokenCheckResult.REJECTED
                        it.code == 404 || it.code == 405 -> ApiTokenCheckResult.UNSUPPORTED
                        else -> ApiTokenCheckResult.FAILED
                    }
                }
                callback(result)
            }
        })
    }

    private fun loadActiveServer(forcePickerOnFailure: Boolean, manualRefresh: Boolean) {
        val base = activeBaseUrl ?: HostStore.getActiveBaseUrl(this)?.trimEnd('/')
        if (base.isNullOrBlank()) {
            showServerPicker(force = true)
            return
        }
        loadServerBase(base, forcePickerOnFailure = forcePickerOnFailure, manualRefresh = manualRefresh)
    }

    private fun probeServerHealth(
        base: String,
        forcePickerOnFailure: Boolean,
        loadUiOnSuccess: Boolean,
        manualRefresh: Boolean,
        fromHeartbeat: Boolean = false,
    ) {
        if (healthRequestInFlight) return
        if (fromHeartbeat && !isInForeground) return

        val req = Net.get(base + "/health")
        healthRequestInFlight = true
        Net.client.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    healthRequestInFlight = false
                    onServerHealthFailed(
                        forcePickerOnFailure = forcePickerOnFailure,
                        manualRefresh = manualRefresh
                    )
                }
            }

            override fun onResponse(call: Call, response: Response) {
                val healthy = response.use { it.isSuccessful }
                runOnUiThread {
                    healthRequestInFlight = false
                    if (!healthy) {
                        onServerHealthFailed(
                            forcePickerOnFailure = forcePickerOnFailure,
                            manualRefresh = manualRefresh
                        )
                        return@runOnUiThread
                    }
                    val recovered = consecutiveHealthFailures > 0
                    consecutiveHealthFailures = 0
                    serverOffline = false
                    // Keep observing playback while the UI is visible: playback started in
                    // the WebView does not otherwise wake a service that stopped while idle.
                    if (isInForeground) {
                        ensureMediaControlService()
                    }
                    if (recovered && !manualRefresh) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.reconnected_to_server),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }

                    if (loadUiOnSuccess) {
                        val uiUrl = "$base/ui"
                        val shouldLoad = manualRefresh || mainFrameFailed || web.url.isNullOrBlank() || !web.url.orEmpty().startsWith(uiUrl)
                        if (shouldLoad) {
                            val headers = buildWebViewRequestHeaders()
                            if (headers.isEmpty()) {
                                web.loadUrl(uiUrl)
                            } else {
                                web.loadUrl(uiUrl, headers)
                            }
                        }
                    }

                    mainFrameFailed = false
                    initialLoadComplete = true
                    updateFallbackPill()
                    scheduleHeartbeat(HEARTBEAT_OK_MS)
                }
            }
        })
    }

    private fun onServerHealthFailed(forcePickerOnFailure: Boolean, manualRefresh: Boolean) {
        consecutiveHealthFailures += 1
        serverOffline = true
        uiHandler.removeCallbacks(legacyFallbackRunnable)
        updateFallbackPill()

        if (forcePickerOnFailure && !initialLoadComplete) {
            Toast.makeText(this, getString(R.string.server_unreachable_switch), Toast.LENGTH_LONG).show()
            showServerPicker(force = true)
            return
        }

        if (manualRefresh) {
            Toast.makeText(this, getString(R.string.server_unreachable_now), Toast.LENGTH_SHORT).show()
        } else if (consecutiveHealthFailures == 1) {
            Toast.makeText(this, getString(R.string.connection_lost_retrying), Toast.LENGTH_SHORT).show()
        }
        scheduleHeartbeat(nextRetryDelayMs())
    }

    private fun nextRetryDelayMs(): Long {
        val cappedPower = min(4, (consecutiveHealthFailures - 1).coerceAtLeast(0))
        val delay = HEARTBEAT_BASE_RETRY_MS * (1L shl cappedPower)
        return min(delay, HEARTBEAT_MAX_RETRY_MS)
    }

    private fun runHeartbeat() {
        if (!isInForeground) return
        val base = activeBaseUrl ?: HostStore.getActiveBaseUrl(this)?.trimEnd('/') ?: return
        probeServerHealth(
            base = base,
            forcePickerOnFailure = false,
            loadUiOnSuccess = mainFrameFailed || web.url.isNullOrBlank(),
            manualRefresh = false,
            fromHeartbeat = true
        )
    }

    private fun scheduleHeartbeat(delayMs: Long) {
        uiHandler.removeCallbacks(heartbeatRunnable)
        if (!isInForeground) return
        if (activeBaseUrl.isNullOrBlank()) return
        uiHandler.postDelayed(heartbeatRunnable, delayMs)
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        runCatching {
            connectivityManager.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
        networkCallbackRegistered = false
    }

    // Passes normalized Accept-Language (e.g. legacy Android iw -> he) on the initial
    // /ui document navigation so server-rendered /ui negotiates the active locale when
    // no explicit relaytv_lang cookie/localStorage override is set.
    private fun buildWebViewRequestHeaders(): Map<String, String> {
        val appLocales = AppCompatDelegate.getApplicationLocales()
        val activeLocales = if (!appLocales.isEmpty) {
            appLocales
        } else {
            ConfigurationCompat.getLocales(resources.configuration)
        }
        val tags = buildList {
            for (index in 0 until activeLocales.size()) {
                activeLocales[index]?.toLanguageTag()?.let { add(it) }
            }
        }
        val acceptLanguage = WebBridgePolicy.buildAcceptLanguageHeader(tags) ?: return emptyMap()
        return mapOf("Accept-Language" to acceptLanguage)
    }

    private fun upsertDiscoveredServer(server: DiscoveredRelayTvServer): RelayHost {
        val normalized = HostStore.normalizeBaseUrl(server.baseUrl) ?: server.baseUrl
        val hosts = HostStore.loadHosts(this)
        val existing = hosts.firstOrNull {
            HostStore.normalizeBaseUrl(it.baseUrl) == normalized
        }
        return if (existing != null) {
            existing
        } else {
            HostStore.create(this, server.name.ifBlank { getString(R.string.app_name) }, normalized)
        }
    }

    private fun showDiscoveredServersDialog(
        servers: List<DiscoveredRelayTvServer>,
        onPick: (DiscoveredRelayTvServer) -> Unit,
    ) {
        val labels = servers.map { "${it.name}  •  ${it.baseUrl}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.discovered_servers))
            .setItems(labels) { _, which ->
                val chosen = servers.getOrNull(which) ?: return@setItems
                onPick(chosen)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showServerPicker(force: Boolean = false) {
        if (serverPickerDialog?.isShowing == true) {
            if (!force) return
            serverPickerDialog?.dismiss()
        }

        val view = LayoutInflater.from(this).inflate(R.layout.bottom_sheet_server_picker, null)
        val sheetRoot = view.findViewById<View>(R.id.serverSheetRoot)
        val list = view.findViewById<ListView>(R.id.listServers)
        val btnAdd = view.findViewById<MaterialButton>(R.id.btnAdd)
        val btnEdit = view.findViewById<MaterialButton>(R.id.btnEdit)
        val btnRemove = view.findViewById<MaterialButton>(R.id.btnRemove)
        val btnDiscover = view.findViewById<MaterialButton>(R.id.btnDiscover)
        val btnExit = view.findViewById<MaterialButton>(R.id.btnExit)
        val btnSheetReload = view.findViewById<MaterialButton>(R.id.btnSheetReload)
        val btnSheetSettings = view.findViewById<MaterialButton>(R.id.btnSheetSettings)
        val btnSheetPrivacy = view.findViewById<MaterialButton>(R.id.btnSheetPrivacy)
        val txtActiveServer = view.findViewById<TextView>(R.id.txtActiveServer)

        val initialSheetBottomPadding = sheetRoot.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(sheetRoot) { v: View, insets: WindowInsetsCompat ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(
                v.paddingLeft,
                v.paddingTop,
                v.paddingRight,
                initialSheetBottomPadding + systemBars.bottom,
            )
            insets
        }

        val hostStatuses = mutableMapOf<String, String>()
        val statusChecksInFlight = mutableSetOf<String>()
        lateinit var refresh: (String?) -> Unit

        fun selectedHostIdFromList(): String? {
            val hosts = HostStore.loadHosts(this)
            val pos = list.checkedItemPosition
            return hosts.getOrNull(pos)?.id
        }

        fun renderActiveServer(selectionId: String?) {
            val hosts = HostStore.loadHosts(this)
            val active = hosts.firstOrNull { it.id == selectionId }
                ?: hosts.firstOrNull { it.id == HostStore.getActiveHostId(this) }
                ?: hosts.firstOrNull()
            txtActiveServer.text = if (active != null) {
                val tokenStatus = if (active.apiToken.isNotBlank()) {
                    "\n${getString(R.string.api_token_configured)}"
                } else {
                    ""
                }
                "${active.name}\n${active.baseUrl}$tokenStatus"
            } else {
                getString(R.string.no_server_selected)
            }
        }

        fun statusLabelFor(host: RelayHost): String {
            return hostStatuses[host.id] ?: getString(R.string.status_checking)
        }

        fun scheduleHostStatusCheck(host: RelayHost) {
            if (statusChecksInFlight.contains(host.id)) return
            if (hostStatuses.containsKey(host.id)) return
            statusChecksInFlight.add(host.id)
            hostStatuses[host.id] = getString(R.string.status_checking)

            val req = Net.get(host.baseUrl.trimEnd('/') + "/health")
            Net.client.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    runOnUiThread {
                        statusChecksInFlight.remove(host.id)
                        hostStatuses[host.id] = getString(R.string.status_offline)
                        refresh(selectedHostIdFromList() ?: HostStore.getActiveHostId(this@MainActivity))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val ok = response.use { it.isSuccessful }
                    runOnUiThread {
                        statusChecksInFlight.remove(host.id)
                        hostStatuses[host.id] = if (ok) {
                            getString(R.string.status_online)
                        } else {
                            getString(R.string.status_offline)
                        }
                        refresh(selectedHostIdFromList() ?: HostStore.getActiveHostId(this@MainActivity))
                    }
                }
            })
        }

        val dialog = BottomSheetDialog(this, R.style.ThemeOverlay_RelayTV_BottomSheetDialog)
        dialog.setContentView(view)
        dialog.setCancelable(!force)
        dialog.setCanceledOnTouchOutside(!force)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.behavior.isDraggable = !force

        refresh = { selectionIdInput ->
            val selectionId = selectionIdInput ?: HostStore.getActiveHostId(this)
            val hosts = HostStore.loadHosts(this)
            val activeId = HostStore.getActiveHostId(this)
            val labels = hosts.map { host ->
                val prefix = if (host.id == activeId) {
                    getString(R.string.status_active_prefix) + " • "
                } else {
                    ""
                }
                val tokenStatus = if (host.apiToken.isNotBlank()) {
                    " • ${getString(R.string.status_token)}"
                } else {
                    ""
                }
                "${host.name}  •  ${prefix}${statusLabelFor(host)}$tokenStatus\n${host.baseUrl}"
            }
            list.adapter = ArrayAdapter(this, R.layout.item_server_picker_choice, android.R.id.text1, labels)
            list.choiceMode = ListView.CHOICE_MODE_SINGLE
            val idx = hosts.indexOfFirst { it.id == selectionId }.let { if (it >= 0) it else 0 }
            if (hosts.isNotEmpty()) list.setItemChecked(idx, true)
            btnEdit.isEnabled = hosts.isNotEmpty()
            btnRemove.isEnabled = hosts.isNotEmpty()
            btnSheetReload.isEnabled = hosts.isNotEmpty()
            btnSheetReload.alpha = if (hosts.isNotEmpty()) 1.0f else 0.4f
            btnExit.visibility = if (force) View.VISIBLE else View.GONE
            renderActiveServer(selectionId)
            hosts.forEach { scheduleHostStatusCheck(it) }
        }

        refresh(HostStore.getActiveHostId(this))
        btnDiscover.text = getString(R.string.scan_lan)

        dialog.setOnDismissListener {
            mdnsScanner?.stop()
            btnDiscover.text = getString(R.string.scan_lan)
            btnDiscover.isEnabled = true
            if (serverPickerDialog === dialog) {
                serverPickerDialog = null
            }
        }

        btnExit.setOnClickListener {
            dialog.dismiss()
            if (force && (HostStore.getActiveBaseUrl(this).isNullOrBlank() || !initialLoadComplete)) {
                finish()
            }
        }

        btnSheetReload.setOnClickListener {
            dialog.dismiss()
            loadActiveServer(forcePickerOnFailure = false, manualRefresh = true)
        }

        btnSheetSettings.setOnClickListener {
            dialog.dismiss()
            openSettings()
        }

        btnSheetPrivacy.setOnClickListener {
            dialog.dismiss()
            openPrivacyPolicy()
        }

        btnDiscover.setOnClickListener {
            btnDiscover.isEnabled = false
            btnDiscover.text = getString(R.string.scanning_lan)

            val scanner = mdnsScanner ?: NsdRelayTvScanner(this).also { mdnsScanner = it }
            scanner.scan(callback = object : NsdRelayTvScanner.Callback {
                override fun onUpdate(servers: List<DiscoveredRelayTvServer>) = Unit

                override fun onFinished(servers: List<DiscoveredRelayTvServer>) {
                    btnDiscover.text = getString(R.string.scan_lan)
                    btnDiscover.isEnabled = true
                    if (!dialog.isShowing) return
                    if (servers.isEmpty()) {
                        Toast.makeText(this@MainActivity, getString(R.string.discovery_none), Toast.LENGTH_SHORT).show()
                        return
                    }
                    showDiscoveredServersDialog(servers) { selected ->
                        val host = upsertDiscoveredServer(selected)
                        activateHost(host)
                        hostStatuses.remove(host.id)
                        statusChecksInFlight.remove(host.id)
                        refresh(host.id)
                        loadServerBase(host.baseUrl, forcePickerOnFailure = false, manualRefresh = false)
                        dialog.dismiss()
                    }
                }

                override fun onError(message: String) {
                    btnDiscover.text = getString(R.string.scan_lan)
                    btnDiscover.isEnabled = true
                    if (!dialog.isShowing) return
                    val msg = message.ifBlank { getString(R.string.discovery_failed) }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                }
            })
        }

        list.setOnItemClickListener { _, _, position, _ ->
            val hosts = HostStore.loadHosts(this)
            val chosen = hosts.getOrNull(position) ?: return@setOnItemClickListener
            activateHost(chosen)
            renderActiveServer(chosen.id)
            loadServerBase(chosen.baseUrl, forcePickerOnFailure = true, manualRefresh = false)
            dialog.dismiss()
        }

        fun showAddEdit(existing: RelayHost? = null) {
            val nameInput = EditText(this).apply {
                hint = getString(R.string.server_name)
                setText(existing?.name ?: "")
            }
            val urlInput = EditText(this).apply {
                hint = getString(R.string.server_url)
                setText(existing?.baseUrl ?: "")
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                setSingleLine(true)
            }
            val tokenInput = EditText(this).apply {
                hint = getString(R.string.server_api_token)
                setText(existing?.apiToken ?: "")
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setSingleLine(true)
            }

            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val pad = (16 * resources.displayMetrics.density).toInt()
                setPadding(pad, (8 * resources.displayMetrics.density).toInt(), pad, 0)
                addView(nameInput)
                addView(urlInput)
                addView(tokenInput)
            }

            val dlg = MaterialAlertDialogBuilder(this)
                .setTitle(if (existing == null) getString(R.string.add_server) else getString(R.string.edit_server))
                .setView(container)
                .setNegativeButton(R.string.action_cancel, null)
                // We override the positive click to keep the dialog open on validation errors.
                .setPositiveButton(R.string.action_save, null)
                .create()

            dlg.setOnShowListener {
                val btn = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
                btn.setOnClickListener {
                    val name = nameInput.text.toString().trim().ifBlank {
                        getString(R.string.default_server_name)
                    }
                    val raw = urlInput.text.toString()
                    val base = HostStore.normalizeBaseUrl(raw)
                    val apiToken = tokenInput.text.toString().trim()

                    if (base.isNullOrBlank()) {
                        Toast.makeText(this, getString(R.string.server_url_invalid), Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    if (apiToken.any { it == '\r' || it == '\n' }) {
                        Toast.makeText(this, getString(R.string.server_api_token_invalid), Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }

                    btn.isEnabled = false
                    Toast.makeText(this, getString(R.string.verifying_server), Toast.LENGTH_SHORT).show()

                    val req = Net.get(base + "/health")
                    Net.client.newCall(req).enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            runOnUiThread {
                                btn.isEnabled = true
                                Toast.makeText(
                                    this@MainActivity,
                                    getString(R.string.server_unreachable_check_address),
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                        }

                        override fun onResponse(call: Call, response: Response) {
                            val ok = response.use { resp ->
                                resp.isSuccessful && try {
                                    val body = resp.body?.string() ?: ""
                                    JSONObject(body).optBoolean("ok", false)
                                } catch (_: Exception) {
                                    false
                                }
                            }

                            if (!ok) {
                                runOnUiThread {
                                    btn.isEnabled = true
                                    Toast.makeText(
                                        this@MainActivity,
                                        getString(R.string.server_not_relaytv),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                                return
                            }

                            checkApiToken(base, apiToken) { result ->
                                runOnUiThread {
                                    if (!dlg.isShowing) return@runOnUiThread
                                    when (result) {
                                        ApiTokenCheckResult.REJECTED -> {
                                            btn.isEnabled = true
                                            Toast.makeText(
                                                this@MainActivity,
                                                getString(R.string.server_api_token_rejected),
                                                Toast.LENGTH_LONG,
                                            ).show()
                                            return@runOnUiThread
                                        }
                                        ApiTokenCheckResult.FAILED -> {
                                            btn.isEnabled = true
                                            Toast.makeText(
                                                this@MainActivity,
                                                getString(R.string.server_api_token_check_failed),
                                                Toast.LENGTH_LONG,
                                            ).show()
                                            return@runOnUiThread
                                        }
                                        ApiTokenCheckResult.ACCEPTED,
                                        ApiTokenCheckResult.UNSUPPORTED -> Unit
                                    }

                                    val wasWithoutServer = activeBaseUrl.isNullOrBlank()
                                    val host = if (existing == null) {
                                        HostStore.create(this@MainActivity, name, base, apiToken)
                                    } else {
                                        val updated = existing.copy(
                                            name = name,
                                            baseUrl = base,
                                            apiToken = apiToken,
                                        )
                                        HostStore.upsert(this@MainActivity, updated)
                                        updated
                                    }

                                    activateHost(host)
                                    hostStatuses.remove(host.id)
                                    statusChecksInFlight.remove(host.id)
                                    refresh(host.id)
                                    syncWebViewApiToken(web, web.url.orEmpty())
                                    dlg.dismiss()
                                    if (wasWithoutServer || force) {
                                        loadServerBase(host.baseUrl, forcePickerOnFailure = false, manualRefresh = false)
                                        dialog.dismiss()
                                    }
                                }
                            }
                        }
                    })
                }
            }

            dlg.show()
        }

        btnAdd.setOnClickListener { showAddEdit(null) }

        btnEdit.setOnClickListener {
            val hosts = HostStore.loadHosts(this)
            val pos = list.checkedItemPosition.coerceAtLeast(0)
            val existing = hosts.getOrNull(pos) ?: return@setOnClickListener
            showAddEdit(existing)
        }

        btnRemove.setOnClickListener {
            val hosts = HostStore.loadHosts(this)
            val pos = list.checkedItemPosition.coerceAtLeast(0)
            val existing = hosts.getOrNull(pos) ?: return@setOnClickListener
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.remove_server))
                .setMessage(getString(R.string.remove_server_confirm_message, existing.name))
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_remove) { _, _ ->
                    HostStore.remove(this, existing.id)
                    ensureMediaControlService()
                    hostStatuses.remove(existing.id)
                    refresh(HostStore.getActiveHostId(this))
                }
                .show()
        }

        serverPickerDialog = dialog
        dialog.show()
    }
}
