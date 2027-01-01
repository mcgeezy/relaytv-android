package pro.relaytv

import okhttp3.Call
import okhttp3.Callback
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class MediaRequestTest {
    private val pending = ArrayDeque<Runnable>()
    private val request = MediaRequest { pending.addLast(it) }

    @Test
    fun interruptedAndMalformedResponsesReleasePollAndAllowRecovery() {
        val interrupted = object : ForwardingSource(Buffer().writeUtf8("""{"playing":""")) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val count = super.read(sink, byteCount)
                if (count == -1L) throw IOException("unexpected end of stream")
                return count
            }
        }
        val results = mutableListOf<RemoteStatus?>()
        fun poll(body: ResponseBody) {
            val call = TestCall()
            request.status(call) { results.add(it) }
            call.respond(body)
            pending.removeFirst().run()
            assertFalse(request.inFlight)
        }

        poll(interrupted.buffer().asResponseBody(contentLength = 100))
        poll("""{"playing":""".toResponseBody())
        poll("""{"playing":true,"title":"Recovered"}""".toResponseBody())
        assertEquals(listOf(null, null, RemoteStatus(playing = true, title = "Recovered")), results)
    }

    @Test
    fun explicitIdleIsDistinctFromInvalidStatus() {
        val invalidBodies = listOf(
            "", "null", "[]", "{}", """{"error":"failed"}""",
            """{"playing":"oops"}""", """{"paused":false} garbage""",
        )
        for (invalid in invalidBodies) {
            assertNull(invalid, RemoteStatus.parseOrNull(invalid))
        }
        assertEquals(RemoteStatus.IDLE, RemoteStatus.parseOrNull("""{"playing":false,"paused":false}"""))
        assertTrue(RemoteStatus.parseOrNull("""{"is_paused":true}""")!!.paused)
    }

    @Test
    fun transportFailureReleasesRequestBeforeRetry() {
        val first = TestCall()
        val retry = TestCall()
        val expected = byteArrayOf(1, 2, 3)
        request.artwork(first) { bytes ->
            assertNull(bytes)
            assertFalse(request.inFlight)
            request.artwork(retry) { assertArrayEquals(expected, it) }
        }
        first.fail()
        pending.removeFirst().run()
        retry.respond(expected.toResponseBody())
        pending.removeFirst().run()
        assertFalse(request.inFlight)
    }

    @Test
    fun oldCompletionCannotClearReplacementEvenForSameArtworkUrl() {
        val first = TestCall()
        val second = TestCall()
        request.artwork(first) { error("obsolete result") }
        first.respond("old".toResponseBody())
        var result: ByteArray? = null
        request.artwork(second) { result = it }
        pending.removeFirst().run()
        assertTrue(request.inFlight)
        second.respond("new".toResponseBody())
        pending.removeFirst().run()
        assertArrayEquals("new".encodeToByteArray(), result)
        assertFalse(request.inFlight)
    }

    @Test
    fun switchOrShutdownDiscardsLatePollSuccessAndFailure() {
        val first = TestCall()
        val second = TestCall()
        request.status(first) { error("old server") }
        request.status(second) { error("service stopped") }
        first.respond("""{"playing":true}""".toResponseBody())
        pending.removeFirst().run()
        assertTrue(request.inFlight)
        request.cancel()
        second.fail()
        pending.removeFirst().run()
        assertFalse(request.inFlight)
    }

    @Test
    fun commandDiscardsQueuedStatusBeforeConfirmingOptimisticSeek() {
        val player = RemotePlayback()
        val state = MediaStatusState()
        val initial = RemoteStatus(playing = true, positionSec = 42.0)
        player.update(state.acceptRealtime(initial, 1_000), 1_000)
        val old = TestCall()
        request.status(old) { player.update(requireNotNull(it), 2_000) }
        old.respond("""{"playing":true,"position":42}""".toResponseBody())
        player.seek(80_000, 2_000)
        request.cancel()
        pending.removeFirst().run()
        val patch = state.mergeRealtimePlayback(
            org.json.JSONObject("""{"volume":45}"""), 3_000, player.snapshotAt(3_000),
        )
        assertEquals(81.0, patch?.positionSec)
        val confirmation = TestCall()
        request.status(confirmation) { player.update(requireNotNull(it), 4_000) }
        confirmation.respond("""{"playing":true,"position":83}""".toResponseBody())
        pending.removeFirst().run()
        assertEquals(83_000L, player.positionMs(4_000))
    }

    @Test
    fun unknownSizeArtworkStopsAtLimitPlusOneAndExactLimitSucceeds() {
        val source = Buffer().write(ByteArray(MAX_ARTWORK_BYTES.toInt() + 100))
        val oversized = TestCall()
        request.artwork(oversized) { assertNull(it) }
        oversized.respond(source.asResponseBody())
        pending.removeFirst().run()
        assertEquals(99L, source.size)

        val exact = TestCall()
        request.artwork(exact) { assertEquals(MAX_ARTWORK_BYTES, it!!.size.toLong()) }
        exact.respond(ByteArray(MAX_ARTWORK_BYTES.toInt()).toResponseBody())
        pending.removeFirst().run()
    }

    @Test
    fun invalidDeclaredLengthAndOversizedStatusCannotPublishIdle() {
        for (length in listOf(100L, MAX_STATUS_BYTES + 1)) {
            val call = TestCall()
            val source = Buffer().writeUtf8("""{"playing":false}""")
            request.status(call) { assertNull(it) }
            call.respond(source.asResponseBody(contentLength = length))
            pending.removeFirst().run()
            if (length > MAX_STATUS_BYTES) assertTrue(source.size > 0)
        }
    }

    /** Drive OkHttp callbacks directly without opening a socket. */
    private class TestCall : Call by Net.client.newCall(Net.get("http://example.invalid/")) {
        private lateinit var callback: Callback

        override fun enqueue(responseCallback: Callback) {
            callback = responseCallback
        }

        fun fail() = callback.onFailure(this, IOException("disconnected"))

        fun respond(body: ResponseBody) {
            val response = Response.Builder().request(request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body).build()
            callback.onResponse(this, response)
        }
    }
}
