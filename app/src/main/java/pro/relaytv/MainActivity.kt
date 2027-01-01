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
import android.widget.EditText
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
import androidx.core.view.isVisible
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
    private var discoveryDialog: ServerDiscoveryDialog? = null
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
        discoveryDialog?.dismiss()
        unregisterNetworkCallback()
        uiHandler.removeCallbacks(heartbeatRunnable)
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        unregisterNetworkCallback()
        discoveryDialog?.dismiss()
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

    private fun showServerPicker(force: Boolean = false) {
        if (serverPickerDialog?.isShowing == true) {
            if (!force) return
            serverPickerDialog?.dismiss()
        }

        val dialog = BottomSheetDialog(this, R.style.ThemeOverlay_RelayTV_BottomSheetDialog)
        dialog.setContentView(R.layout.bottom_sheet_server_picker)
        dialog.setCancelable(!force)
        dialog.setCanceledOnTouchOutside(!force)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.behavior.isDraggable = !force

        val sheetRoot = checkNotNull(dialog.findViewById<ViewGroup>(R.id.serverSheetRoot))
        val subtitle = sheetRoot.findViewById<TextView>(R.id.txtPickerSubtitle)
        val btnAdd = sheetRoot.findViewById<MaterialButton>(R.id.btnAdd)
        val btnDiscover = sheetRoot.findViewById<MaterialButton>(R.id.btnDiscover)
        val btnExit = sheetRoot.findViewById<MaterialButton>(R.id.btnExit)
        val btnSheetReload = sheetRoot.findViewById<View>(R.id.btnSheetReload)
        val btnSheetSettings = sheetRoot.findViewById<MaterialButton>(R.id.btnSheetSettings)
        val btnSheetPrivacy = sheetRoot.findViewById<MaterialButton>(R.id.btnSheetPrivacy)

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

        lateinit var rows: ServerPickerRows
        fun refresh() {
            val hosts = HostStore.loadHosts(this)
            val activeId = HostStore.getActiveHostId(this)
            subtitle.setText(if (hosts.isEmpty()) R.string.no_server_selected else R.string.server_picker_subtitle)
            btnSheetReload.isVisible = hosts.any { it.id == activeId }
            rows.show(hosts, activeId)
        }

        dialog.setOnDismissListener {
            rows.clear()
            if (serverPickerDialog === dialog) {
                discoveryDialog?.dismiss()
                serverPickerDialog = null
            }
        }

        btnExit.isVisible = force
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
            if (discoveryDialog?.isShowing == true) return@setOnClickListener
            val scan = ServerDiscoveryDialog(this) { selected ->
                val saved = HostStore.loadHosts(this)
                val added = HostStore.newDiscoveredHosts(saved, selected)
                if (added.isNotEmpty()) HostStore.saveHosts(this, saved + added)

                if (saved.isEmpty() && added.size == 1) {
                    val host = added.single()
                    activateHost(host)
                    loadServerBase(host.baseUrl, forcePickerOnFailure = true, manualRefresh = false)
                    dialog.dismiss()
                } else {
                    refresh()
                }
            }
            discoveryDialog = scan
            scan.setOnDismissListener {
                sheetRoot.visibility = View.VISIBLE
                if (discoveryDialog === scan) discoveryDialog = null
            }
            sheetRoot.visibility = View.INVISIBLE
            scan.show()
        }

        fun showAddEdit(existing: RelayHost? = null) {
            val builder = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_RelayTV_ServerDialog)
            val form = LayoutInflater.from(builder.context).inflate(R.layout.dialog_server_profile, sheetRoot, false)
            val nameInput = form.findViewById<EditText>(R.id.profileName)
            val urlInput = form.findViewById<EditText>(R.id.profileUrl)
            val tokenInput = form.findViewById<EditText>(R.id.profileToken)
            nameInput.setText(existing?.name.orEmpty())
            urlInput.setText(existing?.baseUrl.orEmpty())
            tokenInput.setText(existing?.apiToken.orEmpty())

            val dlg = builder
                .setTitle(if (existing == null) getString(R.string.add_server) else getString(R.string.edit_server))
                .setView(form)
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

                                    dlg.dismiss()
                                    if (existing != null && existing.id != HostStore.getActiveHostId(this@MainActivity)) {
                                        refresh()
                                        return@runOnUiThread
                                    }
                                    activateHost(host)
                                    refresh()
                                    syncWebViewApiToken(web, web.url.orEmpty())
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

        fun confirmRemove(host: RelayHost) {
            MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_RelayTV_ServerDialog)
                .setTitle(R.string.remove_server)
                .setMessage(getString(R.string.remove_server_confirm_message, host.name))
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_remove) { _, _ ->
                    HostStore.remove(this, host.id)
                    ensureMediaControlService()
                    refresh()
                }
                .show()
        }

        rows = ServerPickerRows(
            sheetRoot.findViewById(R.id.listServers),
            onPick = { host ->
                activateHost(host)
                loadServerBase(host.baseUrl, forcePickerOnFailure = true, manualRefresh = false)
                dialog.dismiss()
            },
            onEdit = ::showAddEdit,
            onRemove = ::confirmRemove,
        )
        refresh()
        serverPickerDialog = dialog
        dialog.show()
    }
}
