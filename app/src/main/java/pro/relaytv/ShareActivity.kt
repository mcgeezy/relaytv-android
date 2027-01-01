package pro.relaytv

import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.appcompat.app.AppCompatActivity
import androidx.work.BackoffPolicy
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkRequest
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

class ShareActivity : AppCompatActivity() {

    companion object {
        private const val META_ENDPOINT_PATH = "pro.relaytv.SHARE_ENDPOINT_PATH"
        private const val META_SUCCESS_TEMPLATE = "pro.relaytv.SHARE_SUCCESS_TEMPLATE"

        internal fun workInput(host: RelayHost, endpoint: String, input: Data.Builder): Data =
            input.putString(ShareWorker.KEY_HOST_ID, host.id)
                .putString(ShareWorker.KEY_BASE, host.baseUrl)
                .putString(ShareWorker.KEY_ENDPOINT_PATH, endpoint)
                .build()

        internal fun extractUrl(text: String?): String? {
            if (text.isNullOrBlank()) return null
            val m = Regex("""(?<![A-Za-z0-9+-])(?:https?|rtsps?)://\S+""", RegexOption.IGNORE_CASE).find(text)
            val cleaned = m?.value?.trim()?.trimEnd(')', ']', '>', '"', '\'', ',', ';')
                ?: return null
            val colonIdx = cleaned.indexOf("://")
            if (colonIdx <= 0) return null
            val rest = cleaned.substring(colonIdx + 3)
            val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
            val hostPort = authority.substringAfterLast('@')
            if (hostPort.isEmpty() || hostPort.startsWith(':')) return null
            return cleaned.substring(0, colonIdx).lowercase() + cleaned.substring(colonIdx)
        }

        internal fun isLocalStreamScheme(scheme: String?): Boolean =
            scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true) ||
                scheme.equals(ContentResolver.SCHEME_FILE, ignoreCase = true)

        internal fun extractSharedHttpUrl(
            extraText: String?,
            clipCandidates: List<String> = emptyList(),
            extraStreamUri: String? = null,
            dataUri: String? = null,
            extraSubject: String? = null,
        ): String? {
            extractUrl(extraText)?.let { return it }
            for (candidate in clipCandidates) {
                extractUrl(candidate)?.let { return it }
            }
            extractUrl(extraStreamUri)?.let { return it }
            extractUrl(dataUri)?.let { return it }
            extractUrl(extraSubject)?.let { return it }
            return null
        }

        private fun queryDisplayName(resolver: ContentResolver, uri: Uri, signal: CancellationSignal): String {
            val fallback = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "upload"
            val cursor: Cursor = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null, signal)
                ?: return fallback
            cursor.use {
                if (!it.moveToFirst()) return fallback
                val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx < 0) return fallback
                return it.getString(idx)?.takeIf { value -> value.isNotBlank() } ?: fallback
            }
        }
    }

    private var activeStagingCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            handleShareIntent(intent)
        } else {
            finishIfIdle()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(shareIntent: Intent?) {
        if (shareIntent == null) {
            finishIfIdle()
            return
        }

        val host = HostStore.getActiveHost(this)
        if (host == null) {
            // No server selected yet; open app so user can configure.
            startActivity(Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("open_servers", true)
            })
            finishIfIdle()
            return
        }

        val endpoint = resolveMetaString(META_ENDPOINT_PATH).ifBlank { "/smart" }
        val streamUri = extractStreamUri(shareIntent)
        if (streamUri == null) {
            extractRemoteUrl(shareIntent)?.let { url ->
                val template = resolveMetaString(META_SUCCESS_TEMPLATE).ifBlank { getString(R.string.share_sent_toast) }
                dispatch(host, endpoint, template, Data.Builder().putString(ShareWorker.KEY_URL, url))
            }
            finishIfIdle()
            return
        }

        // Hold the activity's temporary URI grant until this copy and any queued copies finish.
        activeStagingCount++
        val signal = CancellationSignal()
        val resolver = applicationContext.contentResolver
        val cache = cacheDir
        ShareStaging.submit(
            cancelProvider = signal::cancel,
            copy = { track ->
                ShareStaging.stage(
                    cache,
                    getType = { resolver.getType(streamUri) },
                    getName = { queryDisplayName(resolver, streamUri, signal) },
                    open = {
                        val descriptor = resolver.openAssetFileDescriptor(streamUri, "r", signal)
                        track(descriptor?.createInputStream())
                    },
                )
            },
            complete = { result -> runOnUiThread { onStaged(host, endpoint, result) } },
        )
    }

    private fun onStaged(host: RelayHost, endpoint: String, result: ShareStaging.Result) {
        activeStagingCount--
        when (result) {
            is ShareStaging.Media -> {
                val template = if (endpoint == "/play_now") {
                    R.string.share_media_play_started
                } else {
                    R.string.share_media_queue_started
                }
                val input = Data.Builder()
                    .putString(ShareWorker.KEY_UPLOAD_FILE_PATH, result.file.absolutePath)
                    .putString(ShareWorker.KEY_UPLOAD_MIME_TYPE, result.mimeType)
                    .putString(ShareWorker.KEY_UPLOAD_TITLE, result.title)
                dispatch(host, endpoint, getString(template), input, result.file)
            }
            ShareStaging.Unsupported -> Toast.makeText(this, R.string.share_media_unsupported, Toast.LENGTH_LONG).show()
            ShareStaging.Failed -> Toast.makeText(this, R.string.share_media_read_failed, Toast.LENGTH_LONG).show()
        }
        finishIfIdle()
    }

    private fun finishIfIdle() {
        if (activeStagingCount <= 0) {
            finishAndRemoveTask()
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun ensureMediaControlService() {
        if (!AppSettings.isMediaControlsEnabled(this)) return
        runCatching { startService(Intent(this, MediaControlService::class.java)) }
    }

    private fun dispatch(
        host: RelayHost,
        endpoint: String,
        template: String,
        input: Data.Builder,
        stagedFile: File? = null,
    ) {
        val context = applicationContext
        fun enqueueFailed() {
            stagedFile?.delete()
            Toast.makeText(context, R.string.share_status_error, Toast.LENGTH_LONG).show()
        }

        // WorkManager limits serialized input to 10 KiB, including the URL and profile.
        val data = try {
            workInput(host, endpoint, input)
        } catch (_: IllegalStateException) {
            enqueueFailed()
            return
        }

        // Do not attach NetworkType.CONNECTED: JobScheduler requires NET_CAPABILITY_VALIDATED,
        // which blocks LAN/Tailscale shares when upstream internet is unvalidated and defers
        // execution until after ShareActivity finishes. Expedited work runs immediately.
        val req = OneTimeWorkRequestBuilder<ShareWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS,
            )
            .setInputData(data)
            .build()

        val manager = WorkManager.getInstance(context)
        val main = ContextCompat.getMainExecutor(context)
        val queued = manager.enqueue(req).result
        queued.addListener({
            runCatching { queued.get() }.onFailure {
                // Scheduling may fail after persistence. Keep the file if the job may still run.
                val work = manager.getWorkInfoById(req.id)
                work.addListener({
                    runCatching { work.get() }.onSuccess { if (it == null) enqueueFailed() }
                }, main)
            }
        }, main)
        ensureMediaControlService()
        val defaultServerName = getString(R.string.default_server_name)
        val serverName = host.name.ifBlank { defaultServerName }
        Toast.makeText(this, String.format(Locale.getDefault(), template, serverName), Toast.LENGTH_SHORT).show()
    }

    private fun resolveMetaString(key: String): String {
        return try {
            val flags = PackageManager.GET_META_DATA
            val info = packageManager.getActivityInfo(intent.component ?: componentName, flags)
            val resId = info.metaData?.getInt(key, 0) ?: 0
            if (resId != 0) {
                getString(resId)
            } else {
                info.metaData?.getString(key).orEmpty()
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractRemoteUrl(shareIntent: Intent): String? {
        @Suppress("DEPRECATION")
        val extraStream = shareIntent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.toString()
        val clip = shareIntent.clipData
        val clipCandidates = buildList {
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    val item = clip.getItemAt(i) ?: continue
                    item.text?.toString()?.takeIf { it.isNotBlank() }?.let { add(it) }
                    item.uri?.toString()?.takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }
        }
        return extractSharedHttpUrl(
            extraText = shareIntent.getStringExtra(Intent.EXTRA_TEXT),
            clipCandidates = clipCandidates,
            extraStreamUri = extraStream,
            dataUri = shareIntent.dataString,
            extraSubject = shareIntent.getStringExtra(Intent.EXTRA_SUBJECT),
        )
    }

    private fun extractStreamUri(shareIntent: Intent): Uri? {
        @Suppress("DEPRECATION")
        val extra = shareIntent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        if (extra != null && isLocalStreamScheme(extra.scheme)) return extra
        if (!shareIntent.getStringExtra(Intent.EXTRA_TEXT).isNullOrBlank()) return null
        val clip = shareIntent.clipData
        if (clip != null && clip.itemCount > 0) {
            val clipUri = clip.getItemAt(0)?.uri
            if (clipUri != null && isLocalStreamScheme(clipUri.scheme)) {
                return clipUri
            }
        }
        return null
    }
}
