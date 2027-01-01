package pro.relaytv

import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.File
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal enum class ShareStatus { ACCEPTED, RETRY, FAILED, UNCERTAIN }

internal data class ShareOutcome(
    val status: ShareStatus,
    val code: Int = 0,
    val body: String = "",
) {
    fun finish(upload: File?, notify: () -> Unit) {
        if (status == ShareStatus.RETRY) return
        runCatching { upload?.delete() }
        // Neither service startup nor notification permissions determine delivery.
        runCatching { notify() }
    }
}

internal class ShareTarget(
    hostId: String?,
    val base: String,
    private val savedHosts: () -> List<RelayHost>,
) : Interceptor {
    val legacy = hostId == null
    private var pinnedId = hostId

    fun token(): String? {
        if (base.isBlank()) return null
        val hosts = savedHosts()
        // Old inputs have only a base. Require a unique match and keep its ID across retries.
        if (legacy) {
            val match = hosts.singleOrNull { it.baseUrl == base } ?: return null
            if (pinnedId != null && pinnedId != match.id) return null
            pinnedId = match.id
        }
        return hosts.singleOrNull { it.id == pinnedId }?.takeIf { it.baseUrl == base }?.apiToken
    }

    class Unavailable : ProtocolException("Share destination changed")

    override fun intercept(chain: Interceptor.Chain): Response {
        // Network interceptors run after connect, immediately before OkHttp writes headers.
        val current = token()?.trim() ?: throw Unavailable()
        val request = chain.request().newBuilder().removeHeader("Authorization")
        if (current.isNotEmpty()) request.header("Authorization", "Bearer $current")
        return chain.proceed(request.build())
    }
}

internal class ShareDelivery(private val marker: File, private val target: ShareTarget) {
    private val stopped = CountDownLatch(1)
    @Volatile private var activeCall: Call? = null

    fun cancel() {
        stopped.countDown()
        activeCall?.cancel()
    }

    fun send(
        client: OkHttpClient,
        upload: Boolean,
        runAttemptCount: Int,
        request: (String) -> Request?,
    ): ShareOutcome {
        // Old multipart jobs could have completed before delivery markers existed.
        val legacyUpload = target.legacy && upload
        if (legacyUpload && runAttemptCount > 0) return ShareOutcome(ShareStatus.UNCERTAIN)
        val canRetry = runAttemptCount < 3 && !legacyUpload
        var fastRetry = runAttemptCount == 0
        val shareClient = client.newBuilder()
            .followRedirects(false)
            .addNetworkInterceptor(target)
            .build()
        while (stopped.count != 0L) {
            // WorkManager can restart interrupted work without doWork returning retry().
            if (marker.exists()) return ShareOutcome(ShareStatus.UNCERTAIN)
            val token = target.token() ?: return ShareOutcome(ShareStatus.FAILED)
            val next = request(token) ?: return ShareOutcome(ShareStatus.FAILED)
            val call = shareClient.newCall(next.oneShot())
            activeCall = call
            try {
                if (stopped.count == 0L) break
                call.execute().use { response ->
                    val code = response.code
                    val status = when {
                        response.isSuccessful -> ShareStatus.ACCEPTED
                        // Explicit rejection. Other server errors can follow a side effect.
                        code == 408 || code == 429 -> {
                            if (canRetry && marker.delete()) ShareStatus.RETRY else ShareStatus.FAILED
                        }
                        code >= 500 && code != 507 -> ShareStatus.UNCERTAIN
                        else -> ShareStatus.FAILED
                    }
                    // Upload acceptance needs no JSON. URL status and error details are optional.
                    val detail = if (upload && response.isSuccessful) "" else {
                        runCatching { response.peekBody(16 * 1024L).string() }.getOrDefault("")
                    }
                    return ShareOutcome(status, code, detail)
                }
            } catch (error: IOException) {
                if (marker.exists()) return ShareOutcome(ShareStatus.UNCERTAIN)
                if (error is ShareTarget.Unavailable) return ShareOutcome(ShareStatus.FAILED)
                if (!fastRetry || !error.isConnectionFailure()) {
                    return ShareOutcome(if (canRetry) ShareStatus.RETRY else ShareStatus.FAILED)
                }
                // Give waking Wi-Fi or VPN routes one short chance before WorkManager backoff.
                fastRetry = false
                try {
                    stopped.await(1, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return ShareOutcome(ShareStatus.RETRY)
                }
            } finally {
                activeCall = null
            }
        }
        return ShareOutcome(ShareStatus.RETRY)
    }

    private fun IOException.isConnectionFailure() =
        this is SocketTimeoutException || this is SocketException || this is UnknownHostException

    private fun Request.oneShot(): Request {
        val original = requireNotNull(body)
        return newBuilder().post(object : RequestBody() {
            override fun contentType() = original.contentType()
            override fun contentLength() = original.contentLength()
            override fun isOneShot() = true

            override fun writeTo(sink: BufferedSink) {
                if (!marker.createNewFile()) throw IOException("Share already attempted")
                original.writeTo(sink)
            }
        }).build()
    }

    companion object {
        fun prune(dir: File, pending: (List<UUID>) -> Set<UUID>) {
            // Snapshot files first. A share started during the query must never lose its marker.
            val files = dir.listFiles() ?: return
            if (files.size < 32) return
            val ids = files.take(64).map { UUID.fromString(it.name) }
            val keep = pending(ids)
            ids.filterNot { it in keep }.forEach { File(dir, it.toString()).delete() }
        }
    }
}
