package pro.relaytv

import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okio.Buffer
import java.io.IOException

internal const val MAX_STATUS_BYTES = 1024L * 1024
internal const val MAX_ARTWORK_BYTES = 3L * 1024 * 1024

/** One main-thread-owned request. Decode on OkHttp's thread, check ownership after dispatch. */
internal class MediaRequest(private val dispatch: (Runnable) -> Unit) {
    private var current: Call? = null
    val inFlight: Boolean get() = current != null

    fun cancel() {
        current?.cancel()
        current = null
    }

    fun status(call: Call, complete: (RemoteStatus?) -> Unit) =
        start(call, MAX_STATUS_BYTES, { bytes ->
            RemoteStatus.parseOrNull(bytes.decodeToString(throwOnInvalidSequence = true))
        }, complete)

    fun artwork(call: Call, complete: (ByteArray?) -> Unit) =
        start(call, MAX_ARTWORK_BYTES, { it }, complete)

    private fun <T> start(call: Call, limit: Long, decode: (ByteArray) -> T?, complete: (T?) -> Unit) {
        cancel()
        current = call
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = finish(call, null)

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use { it.readBounded(limit)?.let(decode) }
                } catch (_: IOException) {
                    null
                }
                finish(call, result)
            }

            private fun finish(call: Call, result: T?) {
                dispatch(Runnable {
                    if (current !== call) return@Runnable
                    current = null
                    complete(result)
                })
            }
        })
    }
}

private fun Response.readBounded(limit: Long): ByteArray? {
    if (!isSuccessful) return null
    val body = body ?: return null
    val length = body.contentLength()
    if (length > limit) return null

    val source = body.source()
    val buffer = Buffer()
    while (buffer.size <= limit) {
        if (source.read(buffer, limit + 1 - buffer.size) == -1L) {
            if (buffer.size == 0L || (length >= 0 && length != buffer.size)) return null
            return buffer.readByteArray()
        }
    }
    return null
}
