package pro.relaytv

import android.annotation.SuppressLint
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.atomic.AtomicReference

internal object ShareStaging {
    private val copies = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(8))
        .apply { allowCoreThreadTimeOut(true) }

    // Two active shares, plus room for two timed-out providers still blocked in native I/O.
    // Never run provider methods (including close/cancel) on the queue or deadline threads.
    private fun providerPool() = ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS, SynchronousQueue())
    private val providers = providerPool()
    private val cancellations = providerPool()
    private val deadlines = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }

    fun submit(
        cancelProvider: () -> Unit,
        copy: (track: (InputStream?) -> InputStream?) -> Result,
        complete: (Result) -> Unit,
        timeoutMs: Long = TimeUnit.MINUTES.toMillis(20),
    ) {
        val callback = AtomicReference<((Result) -> Unit)?>(complete)
        val released = CountDownLatch(1)
        val stream = AtomicReference<InputStream?>()

        fun finish(result: Result): Boolean {
            val deliver = callback.getAndSet(null) ?: return false
            released.countDown()
            deliver(result)
            return true
        }

        // Include queue time. The next share can start even if a provider ignores cancellation.
        val timeout = deadlines.schedule({
            if (finish(Failed)) {
                runCatching { cancellations.execute { runCatching { stream.getAndSet(null)?.close() } } }
                runCatching { cancellations.execute { runCatching { cancelProvider() } } }
            }
        }, timeoutMs, TimeUnit.MILLISECONDS)

        val read = Runnable {
            if (callback.get() == null) return@Runnable
            val result = try {
                copy { input ->
                    stream.set(input)
                    if (callback.get() == null) {
                        stream.getAndSet(null)?.close()
                        null
                    } else input
                }
            } catch (_: Exception) {
                Failed
            }
            stream.set(null)
            timeout.cancel(false)
            if (!finish(result) && result is Media) result.file.delete()
        }
        try {
            copies.execute {
                if (callback.get() == null) return@execute
                try {
                    providers.execute(read)
                    released.await()
                } catch (_: RejectedExecutionException) {
                    timeout.cancel(false)
                    finish(Failed)
                }
            }
        } catch (_: RejectedExecutionException) {
            timeout.cancel(false)
            finish(Failed)
        }
    }

    sealed interface Result
    data class Media(val file: File, val mimeType: String, val title: String) : Result
    object Unsupported : Result
    object Failed : Result

    // Count only immediately writable bytes. Reclaiming cache can evict other pending shares.
    @SuppressLint("UsableSpace")
    fun stage(
        cacheDir: File,
        getType: () -> String?,
        getName: () -> String,
        open: () -> InputStream?,
        freeSpace: (File) -> Long = { it.usableSpace },
    ): Result {
        var partial: File? = null
        try {
            val rawMime = getType()?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            val name = getName().substringAfterLast('/').substringAfterLast('\\').trim()
            val mime = normalizeSharedMimeType(rawMime, name)
            if (mime.isEmpty()) return Unsupported
            val title = name.substringBeforeLast('.').filterNot { it.isISOControl() }
                .trim().take(160).ifBlank { "upload" }
            val dir = File(cacheDir, "shared-media").apply { mkdirs() }
            val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2)
            dir.listFiles()?.forEach { if (it.isFile && it.lastModified() < cutoff) it.delete() }

            val file = File.createTempFile("share-", extension(name, mime), dir)
            partial = file
            val input = open() ?: throw IOException("Missing shared stream")
            input.use { source ->
                file.outputStream().use { output ->
                    // Providers can omit the size or stream past it. Leave room for app data.
                    val buffer = ByteArray(64 * 1024)
                    var budget = 0L
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        if (count == 0) throw IOException("Empty provider read")
                        if (budget < count) {
                            budget = (freeSpace(dir) - 16 * 1024 * 1024).coerceAtMost(1024 * 1024L)
                            if (budget < count) throw IOException("Insufficient space")
                        }
                        output.write(buffer, 0, count)
                        budget -= count
                    }
                }
            }
            return Media(file, mime, title)
        } catch (_: Exception) {
            partial?.delete()
            return Failed
        }
    }

    private fun extension(displayName: String, mimeType: String): String {
        val suffix = displayName.substringAfterLast('.', "").lowercase()
        return when {
            suffix.matches(Regex("[a-z0-9]{1,10}")) -> ".$suffix"
            mimeType == "audio/mpeg" -> ".mp3"
            mimeType == "audio/mp4" || mimeType == "audio/m4a" || mimeType == "audio/x-m4a" -> ".m4a"
            mimeType == "audio/aac" || mimeType == "audio/x-aac" -> ".aac"
            mimeType == "audio/wav" || mimeType == "audio/wave" || mimeType == "audio/x-wav" -> ".wav"
            mimeType == "audio/flac" || mimeType == "audio/x-flac" -> ".flac"
            mimeType == "audio/ogg" || mimeType == "application/ogg" -> ".ogg"
            mimeType == "audio/opus" -> ".opus"
            mimeType == "video/webm" -> ".webm"
            else -> ".mp4"
        }
    }

    private fun normalizeSharedMimeType(rawMimeType: String, displayName: String): String {
        val byExtension = when {
            displayName.endsWith(".mp3", ignoreCase = true) -> "audio/mpeg"
            displayName.endsWith(".m4a", ignoreCase = true) -> "audio/m4a"
            displayName.endsWith(".aac", ignoreCase = true) -> "audio/aac"
            displayName.endsWith(".wav", ignoreCase = true) -> "audio/wav"
            displayName.endsWith(".flac", ignoreCase = true) -> "audio/flac"
            displayName.endsWith(".ogg", ignoreCase = true) -> "application/ogg"
            displayName.endsWith(".opus", ignoreCase = true) -> "audio/opus"
            else -> ""
        }
        if (byExtension.isNotBlank()) return byExtension

        val byMime = when (rawMimeType) {
            "application/octet-stream" -> "application/octet-stream"
            "application/ogg" -> "application/ogg"
            "audio/aac", "audio/x-aac" -> "audio/aac"
            "audio/flac", "audio/x-flac" -> "audio/flac"
            "audio/m4a" -> "audio/m4a"
            "audio/mpeg", "audio/mp3", "audio/x-mp3" -> "audio/mpeg"
            "audio/mp4" -> "audio/mp4"
            "audio/ogg" -> "audio/ogg"
            "audio/opus" -> "audio/opus"
            "audio/wav", "audio/wave", "audio/x-wav" -> "audio/wav"
            "audio/x-m4a" -> "audio/x-m4a"
            "video/mp4" -> "video/mp4"
            "video/webm" -> "video/webm"
            else -> ""
        }
        if (byMime.isNotBlank()) return byMime

        return when {
            displayName.endsWith(".mp4", ignoreCase = true) || displayName.endsWith(".m4v", ignoreCase = true) -> "video/mp4"
            displayName.endsWith(".webm", ignoreCase = true) -> "video/webm"
            else -> ""
        }
    }
}
