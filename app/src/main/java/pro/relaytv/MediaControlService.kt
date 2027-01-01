package pro.relaytv

import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException

// The profile name belongs to the session metadata and can change mid-connection.
internal fun RelayHost.mediaIdentity(): String = "$id|$baseUrl|$apiToken"

/**
 * Publishes a MediaSession that mirrors playback on the active RelayTV server,
 * giving lock screen / quick settings media controls for the TV. All transport
 * actions are forwarded to the server's HTTP API; nothing plays locally.
 *
 * The service bootstraps from GET /status, prefers realtime push delivery,
 * and polls only while WebSocket and SSE are unavailable.
 */
@UnstableApi
class MediaControlService : MediaSessionService() {

    private val handler = Handler(Looper.getMainLooper())
    private var player: RelayRemotePlayer? = null
    private var session: MediaSession? = null
    private var realtimeClient: RelayRealtimeClient? = null
    private var realtimeIdentity: String? = null
    private var realtimeOwner = 0L
    private var pushHealthy = false
    private val pollRequest = MediaRequest { handler.post(it) }
    private val mediaState = MediaStatusState()
    private val authoritativeRefreshState = AuthoritativeRefreshState()

    private var lastActiveAt = SystemClock.elapsedRealtime()
    private var consecutivePollFailures = 0
    private var disconnectedAtMs: Long? = null
    private val disconnectedStateExpiry = Runnable {
        if (disconnectedAtMs != null) {
            clearMediaState(serverName())
            renderStatus(RemoteStatus.IDLE, serverName(), base = null)
        }
    }
    private var artworkUrl: String? = null
    private var artworkBytes: ByteArray? = null
    private val artworkRequest = MediaRequest { handler.post(it) }
    private val retryArtwork = Runnable { artworkUrl?.let(::loadArtwork) }

    private val pollRunnable = Runnable { poll() }
    private val idleStopRunnable = Runnable { stopIfStillIdle() }
    private val connectivityManager by lazy { getSystemService(ConnectivityManager::class.java) }
    private var networkCallbackRegistered = false
    private var currentNetwork: Network? = null
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handler.post {
                if (!networkCallbackRegistered || currentNetwork == network) return@post
                currentNetwork = network
                synchronizeActiveHost(networkChanged = true)
            }
        }

        override fun onLost(network: Network) {
            handler.post {
                if (!networkCallbackRegistered || currentNetwork != network) return@post
                currentNetwork = null
                if (connectivityManager.activeNetwork == null && disconnectedAtMs == null) {
                    disconnectedAtMs = SystemClock.elapsedRealtime()
                    retireRealtime()
                    // Retain controls briefly across handovers, then clear stale playback.
                    // No further poll failures will arrive to drive expiry while offline.
                    handler.postDelayed(disconnectedStateExpiry, STALE_STATUS_GRACE_MS)
                    handler.removeCallbacks(idleStopRunnable)
                    handler.postDelayed(idleStopRunnable, UNREACHABLE_STOP_MS)
                }
            }
        }
    }

    companion object {
        private const val POLL_PLAYING_MS = 3_000L
        private const val POLL_PAUSED_MS = 5_000L
        private const val POLL_IDLE_MS = 10_000L
        private const val POLL_MAX_BACKOFF_MS = 60_000L
        private const val POLL_AFTER_COMMAND_MS = 700L
        private const val IDLE_STOP_MS = 5 * 60_000L
        private const val UNREACHABLE_STOP_MS = 90_000L
        private const val STALE_STATUS_GRACE_MS = 30_000L
        private const val ARTWORK_RETRY_MS = 30_000L
    }

    private val playerListener = object : RelayRemotePlayer.Listener {
        override fun onSetPaused(paused: Boolean) = post(if (paused) "/pause" else "/resume")
        override fun onNext() = post("/next")
        override fun onPrevious() = post("/previous")
        override fun onSeekTo(seconds: Double) = post("/seek_abs", """{"sec":$seconds}""")
        override fun onStop() = post("/stop")
        override fun onSetVolume(percent: Int) = post("/volume", """{"set":$percent}""")
    }

    override fun onCreate() {
        super.onCreate()
        val player = RelayRemotePlayer(
            looper = Looper.getMainLooper(),
            listener = playerListener,
            fallbackTitleFormatter = { name ->
                ContextCompat.getContextForLanguage(this)
                    .getString(R.string.media_playing_on_server, name)
            },
        )
        this.player = player

        val sessionActivity = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val session = MediaSession.Builder(this, player)
            .setSessionActivity(sessionActivity)
            .build()
        this.session = session
        // Nothing external binds to this service (playback starts on the server),
        // so the session must be registered explicitly for the media notification
        // manager to track it.
        addSession(session)

        realtimeClient = RelayRealtimeClient(listener = object : RelayRealtimeClient.Listener {
            override fun onTransportChanged(
                owner: Long,
                identity: String,
                transport: RelayRealtimeClient.Transport?,
            ) {
                handler.post {
                    if (hostForCallback(owner, identity) == null) return@post
                    pushHealthy = transport != null
                    if (pushHealthy && !authoritativeRefreshState.followUpRequired() && mediaState.status != null) {
                        handler.removeCallbacks(pollRunnable)
                    } else if (!pollRequest.inFlight) {
                        schedulePoll(0)
                    }
                }
            }

            override fun onEvent(owner: Long, identity: String, event: String, data: JSONObject) {
                if (event != "status" && event != "playback" && event != "queue" && event != "jellyfin") return
                handler.post {
                    val host = hostForCallback(owner, identity) ?: return@post
                    applyRealtimeEvent(host, event, data)
                }
            }

            override fun onAuthoritativeRefreshRequired(owner: Long, identity: String) {
                handler.post {
                    if (hostForCallback(owner, identity) == null) return@post
                    requestAuthoritativeRefresh(0)
                }
            }
        })
        if (AppSettings.isMediaControlsEnabled(this)) {
            registerNetworkCallback()
            synchronizeActiveHost()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (!AppSettings.isMediaControlsEnabled(this)) {
            stopMonitoring()
            return START_NOT_STICKY
        }
        registerNetworkCallback()
        // Keep the idle timer fresh while the app keeps nudging us.
        lastActiveAt = SystemClock.elapsedRealtime()
        if (disconnectedAtMs == null) {
            consecutivePollFailures = 0
        }
        synchronizeActiveHost()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        pollRequest.cancel()
        artworkRequest.cancel()
        realtimeIdentity = null
        realtimeOwner = 0L
        pushHealthy = false
        authoritativeRefreshState.reset()
        realtimeClient?.close()
        realtimeClient = null
        unregisterNetworkCallback()
        session?.let {
            removeSession(it)
            it.release()
        }
        session = null
        player?.release()
        player = null
        super.onDestroy()
    }

    private fun schedulePoll(delayMs: Long) {
        handler.removeCallbacks(pollRunnable)
        if (disconnectedAtMs == null && realtimeIdentity != null) handler.postDelayed(pollRunnable, delayMs)
    }

    private fun poll() {
        if (disconnectedAtMs != null) return
        if (!AppSettings.isMediaControlsEnabled(this)) {
            stopMonitoring()
            return
        }
        val host = HostStore.getActiveHost(this)
        val base = host?.baseUrl
        if (host == null || base.isNullOrBlank()) {
            stopMonitoring()
            return
        }
        ensureRealtime(host)
        val owner = realtimeOwner
        val identity = host.mediaIdentity()
        val stateOwner = mediaState.beginPoll()
        authoritativeRefreshState.beginPoll()
        val call = Net.client.newCall(Net.get("$base/status", host.apiToken))
        pollRequest.status(call) { status ->
            val selected = hostForCallback(owner, identity) ?: return@status
            if (!mediaState.isCurrent(stateOwner)) {
                authoritativeRefreshState.pollInvalidated()
                if (!schedulePendingAuthoritativeRefresh() && !pushHealthy) schedulePoll(0)
                return@status
            }
            authoritativeRefreshState.pollCompleted()
            val resolvedName = selected.name.ifBlank { getString(R.string.app_name) }
            if (status == null) {
                handlePollFailure(resolvedName, base)
            } else {
                consecutivePollFailures = 0
                mediaState.acceptPoll(stateOwner, status, SystemClock.elapsedRealtime())
                renderStatus(status, resolvedName, base)
            }
            schedulePendingAuthoritativeRefresh()
        }
    }

    private fun serverName(): String {
        val defaultBrand = getString(R.string.app_name)
        return HostStore.getActiveHost(this)?.name?.ifBlank { defaultBrand } ?: defaultBrand
    }

    private fun renderStatus(
        status: RemoteStatus,
        serverName: String,
        base: String?,
        now: Long = SystemClock.elapsedRealtime(),
    ) {
        val player = player ?: return

        if (status.active) {
            lastActiveAt = now
            handler.removeCallbacks(idleStopRunnable)
        } else {
            val remaining = remainingIdleStopDelayMs(
                status = status,
                nowElapsedMs = now,
                lastActiveElapsedMs = lastActiveAt,
                idleStopMs = IDLE_STOP_MS,
                consecutivePollFailures = consecutivePollFailures,
                unreachableStopMs = UNREACHABLE_STOP_MS,
                disconnectedAtMs = disconnectedAtMs,
            ) ?: 0L
            if (remaining <= 0L) {
                stopMonitoring()
                return
            }
            handler.removeCallbacks(idleStopRunnable)
            handler.postDelayed(idleStopRunnable, remaining)
        }

        ensureArtwork(base, status.thumbnail.takeIf { status.active })
        player.updateStatus(status, serverName, artworkBytes, now)

        if (!pushHealthy || consecutivePollFailures > 0) {
            val delay = pollDelayForStatusMs(
                status = status,
                consecutiveFailures = consecutivePollFailures,
                playingDelayMs = POLL_PLAYING_MS,
                pausedDelayMs = POLL_PAUSED_MS,
                idleDelayMs = POLL_IDLE_MS,
                maxBackoffDelayMs = POLL_MAX_BACKOFF_MS,
            )
            schedulePoll(delay)
        }
    }

    private fun handlePollFailure(serverName: String, base: String) {
        val now = SystemClock.elapsedRealtime()
        val remaining = mediaState.remainingRetentionMs(now, STALE_STATUS_GRACE_MS)
        if (remaining != null) {
            // Leave the player and its advancing position alone until the grace period expires.
            schedulePoll(retainedStatusRecheckDelayMs(remaining, POLL_PLAYING_MS))
        } else {
            consecutivePollFailures += 1
            mediaState.reset()
            renderStatus(RemoteStatus.IDLE, serverName, base)
        }
    }

    private fun schedulePendingAuthoritativeRefresh(): Boolean {
        if (!authoritativeRefreshState.followUpRequired()) return false
        schedulePoll(0)
        return true
    }

    private fun requestAuthoritativeRefresh(delayMs: Long) {
        authoritativeRefreshState.request()
        if (!pollRequest.inFlight) schedulePoll(delayMs)
    }

    private fun applyRealtimeEvent(host: RelayHost, event: String, data: JSONObject) {
        val base = host.baseUrl
        val name = host.name.ifBlank { getString(R.string.app_name) }
        when (event) {
            "status" -> {
                val status = RemoteStatus.parseOrNull(data) ?: return
                consecutivePollFailures = 0
                authoritativeRefreshState.authoritativeStatusReceived()
                if (pushHealthy) handler.removeCallbacks(pollRunnable)
                mediaState.acceptRealtime(status, SystemClock.elapsedRealtime())
                renderStatus(status, name, base)
            }
            "playback" -> {
                consecutivePollFailures = 0
                val now = SystemClock.elapsedRealtime()
                val status = mediaState.mergeRealtimePlayback(data, now, player?.snapshotAt(now))
                if (status == null) {
                    requestAuthoritativeRefresh(0)
                } else {
                    renderStatus(status, name, base, now)
                }
            }
            "queue", "jellyfin" -> requestAuthoritativeRefresh(POLL_AFTER_COMMAND_MS)
        }
    }

    private fun synchronizeActiveHost(networkChanged: Boolean = false) {
        val host = HostStore.getActiveHost(this)
        val base = host?.baseUrl
        if (host == null || base.isNullOrBlank()) {
            stopMonitoring()
            return
        }
        if (disconnectedAtMs != null) {
            if (!networkChanged) currentNetwork = connectivityManager.activeNetwork ?: return
            disconnectedAtMs = null
            handler.removeCallbacks(disconnectedStateExpiry)
        }
        if (networkChanged && realtimeIdentity == host.mediaIdentity()) {
            pollRequest.cancel()
            authoritativeRefreshState.request()
            if (artworkBytes == null) clearArtwork()
            consecutivePollFailures = 0
            pushHealthy = false
            realtimeClient?.restart()?.let { realtimeOwner = it }
        }
        val identityChanged = ensureRealtime(host)
        if (
            shouldScheduleMediaPoll(
                identityChanged = identityChanged,
                pushHealthy = pushHealthy,
                pollInFlight = pollRequest.inFlight,
                hasAuthoritativeStatus = mediaState.status != null,
            )
        ) schedulePoll(0)
    }

    private fun hostForCallback(owner: Long, identity: String): RelayHost? {
        if (realtimeClient == null || owner != realtimeOwner) return null
        val host = HostStore.getActiveHost(this)
        if (
            realtimeCallbackMatchesActiveHost(
                callbackOwner = owner,
                activeOwner = realtimeOwner,
                callbackIdentity = identity,
                connectionIdentity = realtimeIdentity,
                selectedIdentity = host?.mediaIdentity(),
            )
        ) return host
        if (realtimeIdentity == identity) synchronizeActiveHost()
        return null
    }

    private fun ensureRealtime(host: RelayHost): Boolean {
        val identity = host.mediaIdentity()
        if (realtimeIdentity == identity) {
            player?.updateServerName(host.name.ifBlank { getString(R.string.app_name) })
            return false
        }
        pollRequest.cancel()
        consecutivePollFailures = 0
        authoritativeRefreshState.reset()
        clearMediaState(host.name.ifBlank { getString(R.string.app_name) }, refreshIdleDeadline = true)
        realtimeIdentity = identity
        pushHealthy = false
        realtimeOwner = realtimeClient?.start(
            RelayRealtimeClient.Config(
                identity = identity,
                baseUrl = host.baseUrl,
                apiToken = host.apiToken,
            )
        ) ?: 0L
        return true
    }

    private fun stopMonitoring() {
        // A controller can keep the service bound after stopSelf().
        unregisterNetworkCallback()
        handler.removeCallbacks(disconnectedStateExpiry)
        disconnectedAtMs = null
        retireRealtime()
        clearMediaState(getString(R.string.app_name))
        stopSelf()
    }

    private fun retireRealtime() {
        handler.removeCallbacks(pollRunnable)
        pollRequest.cancel()
        clearArtwork()
        realtimeIdentity = null
        realtimeOwner = 0L
        pushHealthy = false
        authoritativeRefreshState.reset()
        realtimeClient?.stop()
    }

    private fun clearMediaState(serverName: String, refreshIdleDeadline: Boolean = false) {
        mediaState.reset()
        clearArtwork()
        if (refreshIdleDeadline) lastActiveAt = SystemClock.elapsedRealtime()
        handler.removeCallbacks(idleStopRunnable)
        player?.updateStatus(RemoteStatus.IDLE, serverName, null)
    }

    private fun stopIfStillIdle() {
        val remaining = remainingIdleStopDelayMs(
            status = mediaState.status,
            nowElapsedMs = SystemClock.elapsedRealtime(),
            lastActiveElapsedMs = lastActiveAt,
            idleStopMs = IDLE_STOP_MS,
            consecutivePollFailures = consecutivePollFailures,
            unreachableStopMs = UNREACHABLE_STOP_MS,
            disconnectedAtMs = disconnectedAtMs,
        ) ?: return
        if (remaining <= 0L) {
            stopMonitoring()
        } else {
            handler.removeCallbacks(idleStopRunnable)
            handler.postDelayed(idleStopRunnable, remaining)
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        runCatching {
            // Registration reports the existing default too. Discovery already starts on it.
            currentNetwork = connectivityManager.activeNetwork
            connectivityManager.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
        networkCallbackRegistered = false
    }

    private fun clearArtwork() {
        handler.removeCallbacks(retryArtwork)
        artworkRequest.cancel()
        artworkUrl = null
        artworkBytes = null
    }

    private fun ensureArtwork(base: String?, thumbnail: String?) {
        val absolute = when {
            thumbnail.isNullOrBlank() -> null
            thumbnail.startsWith("http://") || thumbnail.startsWith("https://") -> thumbnail
            base.isNullOrBlank() -> null
            thumbnail.startsWith("/") -> base + thumbnail
            else -> "$base/$thumbnail"
        }
        if (absolute == artworkUrl) return
        clearArtwork()
        artworkUrl = absolute
        if (absolute != null) loadArtwork(absolute)
    }

    private fun loadArtwork(url: String) {
        val identity = realtimeIdentity ?: return
        val owner = realtimeOwner
        if (url.toHttpUrlOrNull() == null || hostForCallback(owner, identity) == null) return
        val call = Net.client.newCall(Net.get(url))
        artworkRequest.artwork(call) { bytes ->
            if (hostForCallback(owner, identity) == null) return@artwork
            if (bytes == null) {
                handler.postDelayed(retryArtwork, ARTWORK_RETRY_MS)
            } else {
                artworkBytes = bytes
                player?.updateArtwork(bytes)
            }
        }
    }

    private fun post(path: String, json: String = "{}") {
        if (!AppSettings.isMediaControlsEnabled(this)) return
        val host = HostStore.getActiveHost(this) ?: return
        val base = host.baseUrl
        val owner = realtimeOwner
        val identity = host.mediaIdentity()
        if (identity != realtimeIdentity) return
        // A pre-command response can undo the player's optimistic seek or pause.
        // Both command outcomes below schedule a new authoritative status request.
        handler.removeCallbacks(pollRunnable)
        pollRequest.cancel()
        authoritativeRefreshState.pollInvalidated()
        Net.client.newCall(Net.postJson(base + path, json, host.apiToken)).enqueue(object : Callback {
            private fun refresh() {
                handler.post {
                    if (hostForCallback(owner, identity) != null) {
                        requestAuthoritativeRefresh(POLL_AFTER_COMMAND_MS)
                    }
                }
            }

            override fun onFailure(call: Call, e: IOException) = refresh()

            override fun onResponse(call: Call, response: Response) {
                response.close()
                refresh()
            }
        })
    }
}
