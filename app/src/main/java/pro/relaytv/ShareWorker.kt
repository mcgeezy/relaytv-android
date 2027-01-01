package pro.relaytv

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import androidx.work.Worker
import androidx.work.WorkerParameters
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.Locale

class ShareWorker(appContext: Context, params: WorkerParameters) : Worker(appContext, params) {

    companion object {
        const val KEY_HOST_ID = "host_id"
        const val KEY_BASE = "base"
        const val KEY_URL = "url"
        const val KEY_ENDPOINT_PATH = "endpoint_path"
        const val KEY_UPLOAD_FILE_PATH = "upload_file_path"
        const val KEY_UPLOAD_MIME_TYPE = "upload_mime_type"
        const val KEY_UPLOAD_TITLE = "upload_title"
        private const val CHANNEL_ID = "relaytv_silent"

        internal fun shareRequest(
            base: String,
            endpoint: String,
            token: String,
            requestId: String,
            url: String?,
            upload: File?,
            mimeType: String?,
            title: String?,
        ): Request {
            if (upload != null) {
                val action = if (endpoint == "/play_now") "play" else "enqueue"
                return Net.postMultipartFile(
                    url = "$base/ingest/media/$action",
                    file = upload,
                    mimeType = mimeType,
                    title = title,
                    apiToken = token,
                )
            }
            val payload = JSONObject()
                .put("url", requireNotNull(url))
                .put("request_id", requestId)
            return Net.postJson(base + endpoint, payload.toString(), token)
        }

        internal fun extractDetail(body: String): String? {
            if (body.isBlank()) return null
            return runCatching {
                val json = JSONObject(body)
                json.optString("detail").takeIf { it.isNotBlank() }
                    ?: json.optString("error").takeIf { it.isNotBlank() }
            }.getOrNull()
        }

        private val SENSITIVE_QUERY_KEYS = setOf(
            "access_token",
            "apikey",
            "api_key",
            "auth",
            "authorization",
            "auth_token",
            "cookie",
            "exp",
            "expires",
            "hdnea",
            "hdnts",
            "jwt",
            "key-pair-id",
            "pass",
            "passwd",
            "password",
            "policy",
            "pwd",
            "sig",
            "signature",
            "token",
            "user",
            "username",
            "usr",
            "x-emby-token",
            "x-jellyfin-token",
            "x-plex-token",
        )

        internal fun sanitizeUrlForDisplay(rawUrl: String?): String? {
            val s = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val schemeIdx = s.indexOf("://")
            if (schemeIdx <= 0) return s
            val scheme = s.substring(0, schemeIdx).lowercase()
            val afterScheme = s.substring(schemeIdx + 3)
            val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
                .let { if (it < 0) afterScheme.length else it }
            val authority = afterScheme.substring(0, authorityEnd)
            val hostPort = authority.substringAfterLast('@')
            if (hostPort.isBlank() || hostPort.startsWith(':')) return null

            val remainder = afterScheme.substring(authorityEnd).substringBefore('#')
            val qIdx = remainder.indexOf('?')
            if (qIdx < 0) {
                return "$scheme://$hostPort$remainder"
            }
            val path = remainder.substring(0, qIdx)
            val rawQuery = remainder.substring(qIdx + 1)
            val safeParams = rawQuery.split('&').filter { pair ->
                if (pair.isEmpty()) return@filter false
                val rawKey = pair.substringBefore('=')
                val key = runCatching {
                    java.net.URLDecoder.decode(rawKey.replace("+", "%2B"), Charsets.UTF_8.name())
                }.getOrDefault(rawKey).trim().lowercase()
                key !in SENSITIVE_QUERY_KEYS && !key.startsWith("x-amz-")
            }
            val querySuffix = if (safeParams.isEmpty()) "" else "?${safeParams.joinToString("&")}"
            return "$scheme://$hostPort$path$querySuffix"
        }

        internal data class ShareMessageStrings(
            val apiTokenRequired: String = "API token required",
            val sendFailedTemplate: String = "Send failed: %s",
            val genericError: String = "Error",
            val playingNow: String = "Playing now",
            val enqueued: String = "Enqueued",
            val importingPlaylistPlay: String = "Importing playlist to play…",
            val importingPlaylistQueue: String = "Importing playlist…",
            val sent: String = "Sent",
        ) {
            fun formatSendFailed(detail: String): String =
                String.format(Locale.getDefault(), sendFailedTemplate, detail.take(80))

            companion object {
                val DEFAULT = ShareMessageStrings()

                fun fromContext(context: Context): ShareMessageStrings = ShareMessageStrings(
                    apiTokenRequired = context.getString(R.string.share_status_api_token_required),
                    sendFailedTemplate = context.getString(R.string.share_status_send_failed),
                    genericError = context.getString(R.string.share_status_error),
                    playingNow = context.getString(R.string.share_status_playing_now),
                    enqueued = context.getString(R.string.share_status_enqueued),
                    importingPlaylistPlay = context.getString(R.string.share_status_importing_playlist_play),
                    importingPlaylistQueue = context.getString(R.string.share_status_importing_playlist),
                    sent = context.getString(R.string.share_status_sent),
                )
            }
        }

        internal fun parseShareResponseMessage(
            code: Int,
            ok: Boolean,
            body: String,
            strings: ShareMessageStrings = ShareMessageStrings.DEFAULT,
        ): String {
            if (code == 401) return strings.apiTokenRequired
            if (!ok) {
                val detail = extractDetail(body)
                return if (!detail.isNullOrBlank()) strings.formatSendFailed(detail) else strings.genericError
            }
            return runCatching {
                val j = JSONObject(body)
                val status = j.optString("status").trim()
                val action = j.optString("action").trim()
                val effectiveAction = j.optString("effective_action").trim()
                val detail = j.optString("detail").trim()
                when {
                    status == "playing" || action == "played" -> strings.playingNow
                    status == "queued" -> strings.enqueued
                    status == "loading" || status == "adding" -> {
                        detail.ifBlank {
                            if (effectiveAction == "play_now") {
                                strings.importingPlaylistPlay
                            } else {
                                strings.importingPlaylistQueue
                            }
                        }
                    }
                    status == "completed" -> {
                        detail.ifBlank {
                            if (effectiveAction == "play_now") strings.playingNow else strings.enqueued
                        }
                    }
                    else -> strings.sent
                }
            }.getOrDefault(strings.sent)
        }
    }

    private val localizedContext: Context
        get() = ContextCompat.getContextForLanguage(applicationContext)

    override fun getForegroundInfo(): ForegroundInfo {
        val ctx = localizedContext
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannel(nm)
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(ctx.getString(R.string.app_name))
            .setContentText(ctx.getString(R.string.share_sending_notification))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        return ForegroundInfo(id.hashCode(), notification)
    }

    private val markerDir = File(appContext.noBackupFilesDir, "share-delivery")
    private val target = ShareTarget(
        inputData.getString(KEY_HOST_ID),
        inputData.getString(KEY_BASE)?.trim()?.trimEnd('/').orEmpty(),
    ) { HostStore.loadHosts(applicationContext) }
    private val delivery = ShareDelivery(File(markerDir, id.toString()), target)

    override fun onStopped() {
        delivery.cancel()
        super.onStopped()
    }

    override fun doWork(): Result {
        val ctx = localizedContext
        val strings = ShareMessageStrings.fromContext(ctx)
        val endpoint = inputData.getString(KEY_ENDPOINT_PATH)?.trim().orEmpty().ifBlank { "/smart" }
        val url = inputData.getString(KEY_URL)
        val upload = inputData.getString(KEY_UPLOAD_FILE_PATH)?.takeIf { it.isNotBlank() }?.let(::File)
        val title = inputData.getString(KEY_UPLOAD_TITLE)?.trim()?.takeIf { it.isNotBlank() }
        val displayText = title ?: sanitizeUrlForDisplay(url) ?: ctx.getString(R.string.share_default_item_label)
        val play = endpoint == "/play_now"

        val unavailable = upload != null && !upload.isFile
        markerDir.mkdirs()
        pruneDeliveryMarkers()
        val client = if (upload == null) Net.client else Net.uploadClient
        val outcome = delivery.send(client, upload != null, runAttemptCount) { token ->
            if (unavailable || (upload == null && url.isNullOrBlank())) return@send null
            try {
                shareRequest(
                    target.base, endpoint, token, id.toString(), url, upload,
                    inputData.getString(KEY_UPLOAD_MIME_TYPE), title,
                )
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        outcome.finish(upload) {
            if (outcome.status == ShareStatus.ACCEPTED) ensureMediaControlService()
            val message = when {
                outcome.status == ShareStatus.UNCERTAIN -> ctx.getString(R.string.share_status_uncertain)
                unavailable -> ctx.getString(R.string.share_file_unavailable)
                upload == null || outcome.code == 401 -> parseShareResponseMessage(
                    outcome.code, outcome.status == ShareStatus.ACCEPTED, outcome.body, strings,
                )
                outcome.status == ShareStatus.ACCEPTED -> if (play) strings.playingNow else strings.enqueued
                else -> strings.formatSendFailed(
                    extractDetail(outcome.body) ?: ctx.getString(
                        if (play) R.string.share_upload_play_failed else R.string.share_upload_enqueue_failed
                    )
                )
            }
            postNotification(message, displayText)
        }
        return when (outcome.status) {
            ShareStatus.ACCEPTED -> Result.success()
            ShareStatus.RETRY -> Result.retry()
            ShareStatus.FAILED, ShareStatus.UNCERTAIN -> Result.failure()
        }
    }

    // Keep markers until WorkManager has committed a terminal state, including across process death.
    private fun pruneDeliveryMarkers() {
        runCatching {
            ShareDelivery.prune(markerDir) { ids ->
                val query = WorkQuery.Builder.fromIds(ids).build()
                WorkManager.getInstance(applicationContext).getWorkInfos(query).get()
                    .filterNot { it.state.isFinished }.mapTo(mutableSetOf()) { it.id }
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun ensureMediaControlService() {
        if (!AppSettings.isMediaControlsEnabled(applicationContext)) return
        runCatching {
            applicationContext.startService(Intent(applicationContext, MediaControlService::class.java))
        }
    }

    private fun ensureNotificationChannel(nm: NotificationManager) {
        val ch = NotificationChannel(
            CHANNEL_ID,
            localizedContext.getString(R.string.app_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        nm.createNotificationChannel(ch)
    }

    private fun postNotification(title: String, text: String) {
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannel(nm)

        val builder = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(text.take(90))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)

        val openIntent = Intent(applicationContext, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pending = PendingIntent.getActivity(
            applicationContext,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.setContentIntent(pending)

        // WorkManager cancels the untagged foreground notification when this worker finishes.
        nm.notify("share-result-$id", id.hashCode(), builder.build())
    }
}
