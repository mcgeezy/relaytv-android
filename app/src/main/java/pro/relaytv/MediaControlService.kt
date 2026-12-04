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
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException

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
    private var pollCall: Call? = null
    private var pollGeneration = 0L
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
    private var artworkCall: Call? = null

    private val pollRunnable = Runnable { poll() }
    private val idleStopRunnable = Runnable { stopIfStillIdle() }
    private val connectivityManager by lazy { getSystemService(ConnectivityManager::class.java) }
    private var networkCallbackRegistered = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handler.post {
                disconnectedAtMs = null
                handler.removeCallbacks(disconnectedStateExpiry)
                consecutivePollFailures = 0
                pushHealthy = false
                if (realtimeIdentity == null) {
                    synchronizeActiveHost()
                } else {
                    realtimeClient?.restart()?.let { realtimeOwner = it }
                    schedulePoll(0)
                }
            }
        }

        override fun onLost(network: Network) {
            handler.post {
                if (connectivityManager.activeNetwork == null && disconnectedAtMs == null) {
                    disconnectedAtMs = SystemClock.elapsedRealtime()
                    handler.removeCallbacks(pollRunnable)
                    retireRealtime()
                    // Retain controls briefly across handovers, then clear stale playback.
                    // No further poll failures will arrive to drive expiry while offline.
                    artworkCall?.cancel()
                    artworkCall = null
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
        private const val MAX_ARTWORK_BYTES = 3L * 1024 * 1024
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
                    if (!acceptRealtimeCallback(owner, identity)) return@post
                    pushHealthy = transport != null
                    if (pushHealthy) {
                        handler.removeCallbacks(pollRunnable)
                    } else if (pollCall == null) {
                        schedulePoll(0)
                    }
                }
            }

            override fun onEvent(owner: Long, identity: String, event: String, data: JSONObject) {
                if (event == "hello" || event == "ping") return
                handler.post {
                    if (!acceptRealtimeCallback(owner, identity)) return@post
                    applyRealtimeEvent(event, data)
                }
            }

            override fun onAuthoritativeRefreshRequired(owner: Long, identity: String) {
                handler.post {
                    if (!acceptRealtimeCallback(owner, identity)) return@post
                    requestAuthoritativeRefresh(0)
                }
            }
        })
        registerNetworkCallback()

        synchronizeActiveHost()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (!AppSettings.isMediaControlsEnabled(this)) {
            realtimeClient?.stop()
            stopSelf()
            return START_NOT_STICKY
        }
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
        pollGeneration += 1
        pollCall?.cancel()
        pollCall = null
        artworkCall?.cancel()
        artworkCall = null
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
        if (disconnectedAtMs == null) handler.postDelayed(pollRunnable, delayMs)
    }

    private fun poll() {
        if (disconnectedAtMs != null) return
        if (!AppSettings.isMediaControlsEnabled(this)) {
            realtimeClient?.stop()
            stopSelf()
            return
        }
        val host = HostStore.getActiveHost(this)
        val base = host?.let { HostStore.normalizeBaseUrl(it.baseUrl) }
        if (host == null || base.isNullOrBlank()) {
            val defaultBrand = getString(R.string.app_name)
            retireRealtime()
            clearMediaState(defaultBrand)
            renderStatus(RemoteStatus.IDLE, defaultBrand, base = null)
            stopSelf()
            return
        }
        val resolvedName = host.name.ifBlank { getString(R.string.app_name) }
        ensureRealtime(host, base)
        val owner = ++pollGeneration
        val stateOwner = mediaState.beginPoll()
        authoritativeRefreshState.beginPoll()
        pollCall?.cancel()
        val call = Net.client.newCall(Net.get("$base/status", host.apiToken))
        pollCall = call
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                handler.post {
                    if (owner != pollGeneration || pollCall !== call) return@post
                    pollCall = null
                    if (!mediaState.isCurrent(stateOwner)) {
                        authoritativeRefreshState.pollInvalidated()
                        if (!schedulePendingAuthoritativeRefresh() && !pushHealthy) schedulePoll(0)
                        return@post
                    }
                    authoritativeRefreshState.pollCompleted()
                    handlePollFailure(resolvedName, base)
                    schedulePendingAuthoritativeRefresh()
                }
            }

            override fun onResponse(call: Call, response: Response) {
                val status = response.use { resp ->
                    if (resp.isSuccessful) RemoteStatus.parse(resp.body?.string().orEmpty()) else null
                }
                handler.post {
                    if (owner != pollGeneration || pollCall !== call) return@post
                    pollCall = null
                    if (!mediaState.isCurrent(stateOwner)) {
                        authoritativeRefreshState.pollInvalidated()
                        if (!schedulePendingAuthoritativeRefresh() && !pushHealthy) schedulePoll(0)
                        return@post
                    }
                    authoritativeRefreshState.pollCompleted()
                    if (status == null) {
                        handlePollFailure(resolvedName, base)
                    } else {
                        consecutivePollFailures = 0
                        if (
                            mediaState.acceptPoll(
                                stateOwner,
                                status,
                                SystemClock.elapsedRealtime(),
                            )
                        ) {
                            renderStatus(status, resolvedName, base)
                        }
                    }
                    schedulePendingAuthoritativeRefresh()
                }
            }
        })
    }

    private fun serverName(): String {
        val defaultBrand = getString(R.string.app_name)
        return HostStore.getActiveHost(this)?.name?.ifBlank { defaultBrand } ?: defaultBrand
    }

    private fun renderStatus(status: RemoteStatus, serverName: String, base: String?) {
        val player = player ?: return

        val now = SystemClock.elapsedRealtime()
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
                player.updateStatus(RemoteStatus.IDLE, serverName, null)
                stopSelf()
                return
            }
            handler.removeCallbacks(idleStopRunnable)
            handler.postDelayed(idleStopRunnable, remaining)
        }

        ensureArtwork(base, status.thumbnail)
        player.updateStatus(status, serverName, artworkBytes)

        if (!pushHealthy) {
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
        val retained = mediaState.retained(now, STALE_STATUS_GRACE_MS)
        if (retained != null) {
            renderStatus(retained, serverName, base)
            val remaining = mediaState.remainingRetentionMs(now, STALE_STATUS_GRACE_MS) ?: 0L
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
        if (pollCall == null) schedulePoll(delayMs)
    }

    private fun applyRealtimeEvent(event: String, data: JSONObject) {
        val host = HostStore.getActiveHost(this) ?: return
        val base = HostStore.normalizeBaseUrl(host.baseUrl) ?: return
        val name = host.name.ifBlank { getString(R.string.app_name) }
        when (event) {
            "status" -> {
                consecutivePollFailures = 0
                authoritativeRefreshState.authoritativeStatusReceived()
                val status = mediaState.acceptRealtime(
                    RemoteStatus.parse(data),
                    SystemClock.elapsedRealtime(),
                )
                renderStatus(status, name, base)
            }
            "playback" -> {
                consecutivePollFailures = 0
                val status = mediaState.mergeRealtimePlayback(data, SystemClock.elapsedRealtime())
                if (status == null) {
                    requestAuthoritativeRefresh(0)
                } else {
                    renderStatus(status, name, base)
                }
            }
            "queue", "jellyfin" -> requestAuthoritativeRefresh(POLL_AFTER_COMMAND_MS)
            "hello", "ping" -> Unit
        }
    }

    private fun synchronizeActiveHost() {
        if (disconnectedAtMs != null) {
            if (runCatching { connectivityManager.activeNetwork != null }.getOrDefault(false)) {
                disconnectedAtMs = null
                handler.removeCallbacks(disconnectedStateExpiry)
                consecutivePollFailures = 0
                pushHealthy = false
                realtimeClient?.restart()?.let { realtimeOwner = it }
            } else {
                return
            }
        }
        val host = HostStore.getActiveHost(this)
        val base = host?.let { HostStore.normalizeBaseUrl(it.baseUrl) }
        if (host == null || base.isNullOrBlank()) {
            val defaultBrand = getString(R.string.app_name)
            retireRealtime()
            clearMediaState(defaultBrand)
            renderStatus(RemoteStatus.IDLE, defaultBrand, base = null)
            stopSelf()
            return
        }
        val identityChanged = ensureRealtime(host, base)
        if (
            shouldScheduleMediaPoll(
                identityChanged = identityChanged,
                pushHealthy = pushHealthy,
                pollInFlight = pollCall != null,
                hasAuthoritativeStatus = mediaState.status != null,
            )
        ) schedulePoll(0)
    }

    private fun acceptRealtimeCallback(owner: Long, identity: String): Boolean {
        val selectedIdentity = activeRealtimeIdentity()
        if (
            realtimeCallbackMatchesActiveHost(
                callbackOwner = owner,
                activeOwner = realtimeOwner,
                callbackIdentity = identity,
                connectionIdentity = realtimeIdentity,
                selectedIdentity = selectedIdentity,
            )
        ) return true
        if (realtimeOwner == owner && realtimeIdentity == identity) synchronizeActiveHost()
        return false
    }

    private fun activeRealtimeIdentity(): String? {
        val host = HostStore.getActiveHost(this) ?: return null
        val base = HostStore.normalizeBaseUrl(host.baseUrl) ?: return null
        return identityFor(host, base)
    }

    private fun identityFor(host: RelayHost, base: String): String =
        "${host.id}|$base|${host.apiToken}"

    private fun ensureRealtime(host: RelayHost, base: String): Boolean {
        val identity = identityFor(host, base)
        if (realtimeIdentity == identity) return false
        pollGeneration += 1
        pollCall?.cancel()
        pollCall = null
        consecutivePollFailures = 0
        authoritativeRefreshState.reset()
        clearMediaState(host.name.ifBlank { getString(R.string.app_name) }, refreshIdleDeadline = true)
        realtimeIdentity = identity
        pushHealthy = false
        realtimeOwner = realtimeClient?.start(
            RelayRealtimeClient.Config(
                identity = identity,
                baseUrl = base,
                apiToken = host.apiToken,
            )
        ) ?: 0L
        return true
    }

    private fun retireRealtime() {
        pollGeneration += 1
        pollCall?.cancel()
        pollCall = null
        realtimeIdentity = null
        realtimeOwner = 0L
        pushHealthy = false
        authoritativeRefreshState.reset()
        realtimeClient?.stop()
    }

    private fun clearMediaState(serverName: String, refreshIdleDeadline: Boolean = false) {
        mediaState.reset()
        artworkCall?.cancel()
        artworkCall = null
        artworkUrl = null
        artworkBytes = null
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
            player?.updateStatus(RemoteStatus.IDLE, serverName(), null)
            stopSelf()
        } else {
            handler.removeCallbacks(idleStopRunnable)
            handler.postDelayed(idleStopRunnable, remaining)
        }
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

    /** Resolve the thumbnail to an absolute URL and fetch it once per URL change. */
    private fun ensureArtwork(base: String?, thumbnail: String?) {
        val absolute = when {
            thumbnail.isNullOrBlank() -> null
            thumbnail.startsWith("http://") || thumbnail.startsWith("https://") -> thumbnail
            base.isNullOrBlank() -> null
            thumbnail.startsWith("/") -> base + thumbnail
            else -> "$base/$thumbnail"
        }
        if (absolute == artworkUrl) return
        artworkCall?.cancel()
        artworkCall = null
        artworkUrl = absolute
        artworkBytes = null
        if (absolute == null) return

        val call = Net.client.newCall(Net.get(absolute))
        artworkCall = call
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                handler.post {
                    if (artworkCall === call) artworkCall = null
                }
            }

            override fun onResponse(call: Call, response: Response) {
                val bytes = response.use { resp ->
                    val body = resp.body
                    if (!resp.isSuccessful || body == null || body.contentLength() > MAX_ARTWORK_BYTES) {
                        null
                    } else {
                        try {
                            body.bytes().takeIf { it.isNotEmpty() && it.size <= MAX_ARTWORK_BYTES }
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
                handler.post {
                    if (artworkCall === call) artworkCall = null
                    if (bytes != null && artworkUrl == absolute) {
                        artworkBytes = bytes
                        mediaState.status?.let { renderStatus(it, serverName(), base) }
                    }
                }
            }
        })
    }

    private fun post(path: String, json: String = "{}") {
        val host = HostStore.getActiveHost(this) ?: return
        val base = HostStore.normalizeBaseUrl(host.baseUrl) ?: return
        Net.client.newCall(Net.postJson(base + path, json, host.apiToken)).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                handler.post { schedulePoll(POLL_AFTER_COMMAND_MS) }
            }

            override fun onResponse(call: Call, response: Response) {
                response.close()
                handler.post { schedulePoll(POLL_AFTER_COMMAND_MS) }
            }
        })
    }
}
