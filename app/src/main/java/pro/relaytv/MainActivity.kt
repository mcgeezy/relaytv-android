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
import android.os.SystemClock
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
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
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
    private lateinit var webContainer: ViewGroup
    private lateinit var web: WebView
    private lateinit var fallbackPill: View
    private lateinit var fallbackPillDot: View
    private lateinit var fallbackPillLabel: TextView

    private var appVersionName: String = "dev"
    private val navigation = RemoteNavigation()
    private var lastServiceStartMs = 0L
    private var mainFrameFailed = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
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
    private var profileDialog: AlertDialog? = null
    private var serverPickerDialog: BottomSheetDialog? = null

    private val heartbeatRunnable = Runnable { runHeartbeat() }
    private val legacyFallbackRunnable = Runnable {
        if (!bridgeReady) {
            legacyGraceElapsed = true
            updateFallbackPill()
        }
    }

    companion object {
        private const val HEARTBEAT_OK_MS = 30_000L
        private const val HEARTBEAT_BASE_RETRY_MS = 4_000L
        private const val HEARTBEAT_MAX_RETRY_MS = 60_000L
    }

    private inner class RelayTvAndroidBridge(private val owner: Long) {
        private fun runTrustedUiAction(action: () -> Unit) {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (!navigation.ownsPage(owner, web.url)) {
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
                navigate(navigation.host, manualRefresh = true)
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
        web.isSaveEnabled = false
        fallbackPill = findViewById(R.id.fallbackPill)
        fallbackPillDot = findViewById(R.id.fallbackPillDot)
        fallbackPillLabel = findViewById(R.id.fallbackPillLabel)

        fallbackPill.setOnClickListener { showServerPicker() }

        applyThemeSync(ThemeSyncState(isLight = false, backgroundColor = WebBridgePolicy.DEFAULT_DARK_BG))
        applyWindowInsets()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (navigation.host != null && web.canGoBack()) {
                    web.goBack()
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })

        val host = HostStore.getActiveHost(this)
        if (host != null) navigate(host)
        if (openServers || host == null) showServerPicker()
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
        val owner = navigation.generation
        web.addJavascriptInterface(RelayTvAndroidBridge(owner), "RelayTVAndroid")

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams
            ): Boolean {
                if (owner != navigation.generation) return false
                pendingWebFileCallback?.onReceiveValue(null)
                pendingWebFileCallback = filePathCallback

                val intent = buildFileChooserIntent(fileChooserParams)
                return try {
                    webFileChooser.launch(intent)
                    true
                } catch (_: Exception) {
                    pendingWebFileCallback = null
                    Toast.makeText(this@MainActivity, getString(R.string.file_picker_open_failed), Toast.LENGTH_SHORT).show()
                    false
                }
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (owner != navigation.generation) return true
                if (!request.isForMainFrame) return false
                val targetUri = request.url ?: return false
                if (navigation.ownsPage(owner, targetUri.toString())) {
                    return false
                }
                openExternalUrl(targetUri)
                return true
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                if (!navigation.ownsPage(owner, url)) return
                mainFrameFailed = false
                resetBridgeForPageLoad()
                syncWebViewApiToken(view, url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (!navigation.ownsPage(owner, url) || mainFrameFailed) return
                serverOffline = false
                syncWebViewApiToken(view, url)
                if (!bridgeReady) {
                    uiHandler.removeCallbacks(legacyFallbackRunnable)
                    uiHandler.postDelayed(legacyFallbackRunnable, WebBridgePolicy.LEGACY_FALLBACK_DELAY_MS)
                }
                updateFallbackPill()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame && navigation.ownsPage(owner, request.url.toString())) {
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
        val selected = HostStore.getActiveHost(this)
        if (selected != navigation.host) navigate(selected)
        if (navigation.pickerRequired) showServerPicker()
        if (selected != null) {
            ensureMediaControlService()
            scheduleHeartbeat(2_000)
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun ensureMediaControlService() {
        if (!AppSettings.isMediaControlsEnabled(this)) return
        val service = Intent(this, MediaControlService::class.java)
        // A bound service needs onStartCommand to clear controls after the last removal.
        runCatching { startService(service) }
            .onSuccess { lastServiceStartMs = SystemClock.elapsedRealtime() }
            .onFailure { if (navigation.host == null) stopService(service) }
    }

    private fun updateProfiles(
        explicitPick: Boolean = false,
        change: (ServerProfiles) -> ServerProfiles,
    ) {
        val previous = navigation.host
        val selected = HostStore.update(this, change)
        if (selected != previous || explicitPick) {
            navigate(selected)
            if (selected != previous) ensureMediaControlService()
        }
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
        navigation.navigate(null)
        uiHandler.removeCallbacksAndMessages(null)
        unregisterNetworkCallback()
        discoveryDialog?.dismiss()
        profileDialog?.dismiss()
        serverPickerDialog?.dismiss()
        serverPickerDialog = null
        if (this::web.isInitialized) destroyWebView()
        super.onDestroy()
    }

    private fun destroyWebView() {
        pendingWebFileCallback?.onReceiveValue(null)
        pendingWebFileCallback = null
        web.stopLoading()
        web.removeJavascriptInterface("RelayTVAndroid")
        webContainer.removeView(web)
        web.destroy()
    }

    private fun navigate(host: RelayHost?, manualRefresh: Boolean = false) {
        val replacePage = navigation.host != null
        navigation.navigate(host)
        uiHandler.removeCallbacks(heartbeatRunnable)
        mainFrameFailed = false
        serverOffline = false
        resetBridgeForPageLoad()

        // A fresh WebView drops the previous document, bridge and Back history immediately,
        // even when the next probe fails or the same origin is selected again.
        if (replacePage) {
            destroyWebView()
            web = WebView(this).apply {
                id = R.id.web
                isSaveEnabled = false
            }
            webContainer.addView(web)
            applyThemeSync(ThemeSyncState(isLight = false, backgroundColor = WebBridgePolicy.DEFAULT_DARK_BG))
        }
        if (host == null) {
            showServerPicker()
            return
        }
        configureWebView()
        probeServerHealth(manualRefresh)
    }

    private fun syncWebViewApiToken(view: WebView, pageUrl: String) {
        val host = navigation.host ?: return
        if (!HostStore.isSameServerUrl(host.baseUrl, pageUrl)) return
        val apiToken = host.apiToken
        val script = if (apiToken.isBlank()) {
            "window.localStorage.removeItem('relaytv_api_token');"
        } else {
            val quotedToken = JSONObject.quote(apiToken)
            "window.localStorage.setItem('relaytv_api_token', $quotedToken);"
        }
        view.evaluateJavascript(script, null)
    }

    private fun probeServerHealth(manualRefresh: Boolean = false) {
        val call = navigation.beginProbe() ?: return
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = complete(false)

            override fun onResponse(call: Call, response: Response) {
                complete(response.use { it.isSuccessful })
            }

            private fun complete(healthy: Boolean) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val recovered = navigation.failures > 0
                    if (!navigation.complete(call, healthy)) return@runOnUiThread
                    if (!healthy) {
                        onServerHealthFailed(manualRefresh)
                        return@runOnUiThread
                    }
                    serverOffline = false
                    val elapsed = SystemClock.elapsedRealtime() - lastServiceStartMs
                    if (isInForeground && shouldRefreshMediaService(recovered, elapsed)) {
                        ensureMediaControlService()
                    }
                    if (recovered && !manualRefresh) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.reconnected_to_server),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    val base = navigation.host?.baseUrl ?: return@runOnUiThread
                    if (mainFrameFailed || !HostStore.isSameServerUrl(base, web.url)) {
                        mainFrameFailed = false
                        web.loadUrl("$base/ui", buildWebViewRequestHeaders())
                    }
                    updateFallbackPill()
                    scheduleHeartbeat(HEARTBEAT_OK_MS)
                }
            }
        })
    }

    private fun onServerHealthFailed(manualRefresh: Boolean) {
        serverOffline = true
        uiHandler.removeCallbacks(legacyFallbackRunnable)
        updateFallbackPill()

        if (navigation.pickerRequired) {
            val message = if (manualRefresh) R.string.server_unreachable_now else R.string.server_unreachable_switch
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            showServerPicker()
            return
        }

        if (navigation.failures == 1) {
            Toast.makeText(this, getString(R.string.connection_lost_retrying), Toast.LENGTH_SHORT).show()
        }
        scheduleHeartbeat(nextRetryDelayMs())
    }

    private fun nextRetryDelayMs(): Long {
        val cappedPower = min(4, (navigation.failures - 1).coerceAtLeast(0))
        val delay = HEARTBEAT_BASE_RETRY_MS * (1L shl cappedPower)
        return min(delay, HEARTBEAT_MAX_RETRY_MS)
    }

    private fun runHeartbeat() {
        if (isInForeground && !navigation.pickerRequired) probeServerHealth()
    }

    private fun scheduleHeartbeat(delayMs: Long) {
        uiHandler.removeCallbacks(heartbeatRunnable)
        if (!isInForeground || navigation.pickerRequired) return
        uiHandler.postDelayed(heartbeatRunnable, delayMs)
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        runCatching {
            // Android immediately reports the current default. Keep the existing heartbeat
            // unless we actually switch networks or reconnect after losing the default.
            val callback = object : ConnectivityManager.NetworkCallback() {
                private var current = connectivityManager.activeNetwork

                override fun onAvailable(network: Network) {
                    runOnUiThread {
                        if (networkCallback !== this || current == network) return@runOnUiThread
                        current = network
                        scheduleHeartbeat(500)
                    }
                }

                override fun onLost(network: Network) {
                    runOnUiThread { if (current == network) current = null }
                }
            }
            connectivityManager.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        }
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        networkCallback = null
        runCatching { connectivityManager.unregisterNetworkCallback(callback) }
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

    private fun showServerPicker() {
        fun updateMode(dialog: BottomSheetDialog) {
            val required = navigation.pickerRequired
            dialog.setCancelable(!required)
            dialog.setCanceledOnTouchOutside(!required)
            dialog.behavior.isDraggable = !required
            dialog.findViewById<View>(R.id.btnExit)?.isVisible = required
        }

        val current = serverPickerDialog
        if (current != null && current.isShowing) {
            updateMode(current)
            return
        }

        val dialog = BottomSheetDialog(this, R.style.ThemeOverlay_RelayTV_BottomSheetDialog)
        dialog.setContentView(R.layout.bottom_sheet_server_picker)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true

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
            updateMode(dialog)
            val (hosts, activeId) = HostStore.profiles(this)
            subtitle.setText(if (hosts.isEmpty()) R.string.no_server_selected else R.string.server_picker_subtitle)
            btnSheetReload.isVisible = hosts.any { it.id == activeId }
            rows.show(hosts, activeId)
        }

        dialog.setOnDismissListener {
            rows.clear()
            if (serverPickerDialog === dialog) {
                discoveryDialog?.dismiss()
                profileDialog?.dismiss()
                serverPickerDialog = null
            }
        }

        btnExit.setOnClickListener {
            dialog.dismiss()
            finish()
        }

        btnSheetReload.setOnClickListener {
            dialog.dismiss()
            navigate(navigation.host, manualRefresh = true)
        }

        btnSheetSettings.setOnClickListener {
            if (!navigation.pickerRequired) dialog.dismiss()
            openSettings()
        }

        btnSheetPrivacy.setOnClickListener {
            if (!navigation.pickerRequired) dialog.dismiss()
            openPrivacyPolicy()
        }

        btnDiscover.setOnClickListener {
            if (discoveryDialog?.isShowing == true) return@setOnClickListener
            val scan = ServerDiscoveryDialog(this) { selected ->
                val previous = navigation.host
                updateProfiles { it.addDiscovered(selected) }
                if (previous == null && navigation.host != null) dialog.dismiss() else refresh()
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

            profileDialog = dlg
            var pending: Call? = null
            dlg.setOnDismissListener {
                pending?.cancel()
                pending = null
                if (profileDialog === dlg) profileDialog = null
            }
            dlg.setOnShowListener {
                val btn = dlg.getButton(AlertDialog.BUTTON_POSITIVE)

                fun fail(message: Int) {
                    btn.isEnabled = true
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }

                fun verify(request: Request, failure: Int, error: (Response) -> Int?, success: () -> Unit) {
                    val call = Net.client.newCall(request)
                    pending = call
                    call.enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) = complete(failure)

                        override fun onResponse(call: Call, response: Response) {
                            complete(response.use(error))
                        }

                        private fun complete(message: Int?) {
                            runOnUiThread {
                                if (pending !== call || !dlg.isShowing ||
                                    !dialog.isShowing || isFinishing || isDestroyed
                                ) return@runOnUiThread
                                pending = null
                                if (message == null) success() else fail(message)
                            }
                        }
                    })
                }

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

                    verify(Net.get("$base/health"), R.string.server_unreachable_check_address, { response ->
                        val ok = response.isSuccessful && runCatching {
                            JSONObject(response.body?.string().orEmpty()).optBoolean("ok", false)
                        }.getOrDefault(false)
                        if (ok) null else R.string.server_not_relaytv
                    }) {
                        val request = try {
                            Net.postJson("$base/auth/check", "{}", apiToken)
                        } catch (_: IllegalArgumentException) {
                            fail(R.string.server_api_token_check_failed)
                            return@verify
                        }
                        verify(request, R.string.server_api_token_check_failed, { response ->
                            when {
                                response.isSuccessful || response.code == 404 || response.code == 405 -> null
                                response.code == 401 -> R.string.server_api_token_rejected
                                else -> R.string.server_api_token_check_failed
                            }
                        }) {
                            val host = RelayHost(existing?.id ?: UUID.randomUUID().toString(), name, base, apiToken)
                            val required = navigation.pickerRequired
                            updateProfiles { it.save(host) }
                            dlg.dismiss()
                            if (required && !navigation.pickerRequired) dialog.dismiss() else refresh()
                        }
                    }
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
                    updateProfiles { it.remove(host.id) }
                    refresh()
                }
                .show()
        }

        rows = ServerPickerRows(
            sheetRoot.findViewById(R.id.listServers),
            onPick = { host ->
                updateProfiles(explicitPick = true) { it.copy(activeId = host.id) }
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
