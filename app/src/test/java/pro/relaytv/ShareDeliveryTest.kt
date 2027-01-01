package pro.relaytv

import androidx.work.Data
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSink
import okio.buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.UUID

class ShareDeliveryTest {
    @get:Rule val files = TemporaryFolder()
    private val base = "http://relay.lan:8787"
    private val id = UUID.randomUUID().toString()
    private val marker get() = File(files.root, id)
    private val host = RelayHost("a", "A", base, "original")
    private val destination = ShareTarget(host.id, base) { listOf(host) }

    private fun request(upload: File? = null, play: Boolean = false, token: String = "") =
        ShareWorker.shareRequest(
            base, if (play) "/play_now" else "/smart", token, id, "rtsp://cam.lan/live",
            upload, "audio/mpeg", "Café mix",
        )

    // Intercept before DNS. The fixture decides exactly how much of the body reaches the sink.
    private fun fixture(handler: (Interceptor.Chain) -> Response) =
        OkHttpClient.Builder().addInterceptor(handler).build()

    private fun Request.response(code: Int, text: String = ""): Response =
        Response.Builder().request(this).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .body(text.toResponseBody()).build()

    @Test
    fun connectTimeoutRetriesOnceImmediatelyThenDefersWithStableUrlRequestIdAndCap() {
        val ids = mutableListOf<String>()
        val client = fixture {
            assertTrue(it.request().body!!.isOneShot())
            throw SocketTimeoutException("connect")
        }
        val delivery = ShareDelivery(marker, destination)
        fun attempt(count: Int) = delivery.send(client, false, count) {
            request().also {
                val buffer = Buffer()
                it.body!!.writeTo(buffer)
                ids += JSONObject(buffer.readUtf8()).getString("request_id")
            }
        }.status
        assertEquals(ShareStatus.RETRY, attempt(0))
        assertEquals(2, ids.size)
        assertEquals(ShareStatus.RETRY, attempt(1))
        assertEquals(ShareStatus.FAILED, attempt(3))
        assertEquals(List(4) { id }, ids)
        assertFalse(marker.exists())
    }

    @Test
    fun workInputPinsProfileAndBaseWithoutPersistingCredentials() {
        val host = RelayHost("a", "A", base, "never-persist")
        val payload = Data.Builder().putString(ShareWorker.KEY_URL, "rtsp://cam.lan/live")
        val data = ShareActivity.workInput(host, "/play_now", payload)
        assertEquals(
            mapOf("host_id" to "a", "base" to base, "endpoint_path" to "/play_now", "url" to "rtsp://cam.lan/live"),
            data.keyValueMap,
        )
    }

    @Test
    fun exactProfileSuppliesCurrentTokenAndIsRecheckedOnRetry() {
        val other = RelayHost("b", "B", base, "other")
        val target = RelayHost("a", "A", base, "updated")
        var hosts = listOf(other, target)
        val pinned = ShareTarget(target.id, base) { hosts }
        var calls = 0
        val client = fixture {
            calls++
            assertEquals("Bearer updated", it.request().header("Authorization"))
            hosts = listOf(other, target.copy(baseUrl = "http://elsewhere"))
            throw SocketException("unreachable")
        }
        val outcome = ShareDelivery(marker, pinned).send(client, false, 0) { request(token = it) }
        assertEquals(ShareStatus.FAILED, outcome.status)
        assertEquals(1, calls)
    }

    @Test
    fun afterConnectRefreshesOrClearsTokenAndRejectsRemovedOrReassignedProfiles() {
        val changes = listOf(
            host.copy(apiToken = "new"), host.copy(apiToken = ""), null,
            host.copy(baseUrl = "http://elsewhere"), host.copy(id = "b"),
        )
        for (current in changes) {
            var hosts = listOf(host)
            val pinned = ShareTarget(host.id, base) { hosts }
            var sent = false
            // Run the actual network interceptor in a simulated connection, without opening a socket.
            val client = OkHttpClient.Builder()
                .addInterceptor {
                    assertEquals("Bearer original", it.request().header("Authorization"))
                    hosts = listOfNotNull(current)
                    it.proceed(it.request())
                }
                .addInterceptor(pinned)
                .addInterceptor {
                    sent = true
                    val expected = if (current?.apiToken == "new") "Bearer new" else null
                    assertEquals(expected, it.request().header("Authorization"))
                    it.request().response(204)
                }.build()
            val outcome = ShareDelivery(marker, pinned).send(client, false, 0) { request(token = it) }
            val valid = current != null && current.id == host.id && current.baseUrl == base
            assertEquals(valid, sent)
            assertEquals(if (valid) ShareStatus.ACCEPTED else ShareStatus.FAILED, outcome.status)
        }
    }

    @Test
    fun legacyWorkRequiresOneSavedProfileAndCannotChangeIdentityDuringConnect() {
        val other = host.copy(id = "b", apiToken = "other")
        var hosts = emptyList<RelayHost>()
        val legacy = ShareTarget(null, base) { hosts }
        assertNull(legacy.token())
        hosts = listOf(host, other)
        assertNull(legacy.token())
        hosts = listOf(host)
        assertEquals("original", legacy.token())
        hosts = listOf(other)
        assertNull(legacy.token())
    }

    @Test
    fun previouslyAttemptedLegacyUploadIsUncertainEvenWithoutMarker() {
        val legacy = ShareTarget(null, base) { error("should not resolve") }
        val outcome = ShareDelivery(marker, legacy).send(fixture { error("replayed") }, true, 1) {
            error("should not build request")
        }
        assertEquals(ShareStatus.UNCERTAIN, outcome.status)
    }

    @Test
    fun timeoutAfterUrlSendIsUncertainEvenAfterWorkerRestart() {
        val client = fixture {
            it.request().body!!.writeTo(Buffer())
            throw SocketTimeoutException("read")
        }
        val result = ShareDelivery(marker, destination).send(client, false, 0) { request() }
        assertEquals(ShareStatus.UNCERTAIN, result.status)
        val restarted = ShareDelivery(marker, destination).send(client, false, 1) { error("replayed") }
        assertEquals(ShareStatus.UNCERTAIN, restarted.status)
    }

    @Test
    fun midUploadResetNeverReplays() {
        val file = files.newFile().apply { writeBytes(ByteArray(32768)) }
        val client = fixture {
            val sink = object : ForwardingSink(Buffer()) {
                override fun write(source: Buffer, byteCount: Long) {
                    super.write(source, 100)
                    throw SocketException("reset")
                }
            }
            it.request().body!!.writeTo(sink.buffer())
            error("expected interrupted write")
        }
        val result = ShareDelivery(marker, destination).send(client, true, 0) { request(file) }
        assertEquals(ShareStatus.UNCERTAIN, result.status)
        assertTrue(marker.exists())
    }

    @Test
    fun uploadAcceptanceSurvivesEmptyOrMalformedBodyAndNotificationFailure() {
        for (play in listOf(true, false)) {
            val file = files.newFile().apply { writeText("media") }
            val client = fixture {
                val req = it.request()
                assertEquals(if (play) "/ingest/media/play" else "/ingest/media/enqueue", req.url.encodedPath)
                val buffer = Buffer()
                req.body!!.writeTo(buffer)
                val form = buffer.readUtf8()
                assertTrue(form.contains("Café mix"))
                assertTrue(form.contains("audio/mpeg"))
                if (play) req.response(204) else req.response(200, "{broken")
            }
            val result = ShareDelivery(File(files.root, "marker-$play"), destination).send(client, true, 0) { request(file, play) }
            result.finish(file) { throw SecurityException("notifications denied") }
            assertEquals(ShareStatus.ACCEPTED, result.status)
            assertFalse(file.exists())
        }
    }

    @Test
    fun retryOnlyRetainsFileForExplicitTemporaryRejections() {
        val file = files.newFile()
        fun attempt(code: Int, count: Int = 0): ShareStatus {
            val client = fixture {
                it.request().body!!.writeTo(Buffer())
                it.request().response(code)
            }
            return ShareDelivery(marker, destination).send(client, true, count) { request(file) }.status
        }
        val retry = attempt(429)
        assertEquals(ShareStatus.RETRY, retry)
        ShareOutcome(retry).finish(file) { error("premature notification") }
        assertTrue(file.exists())
        assertEquals(ShareStatus.RETRY, attempt(408))
        assertEquals(ShareStatus.FAILED, attempt(507))
        assertTrue(marker.delete())
        assertEquals(ShareStatus.UNCERTAIN, attempt(503))
        assertTrue(marker.delete())
        assertEquals(ShareStatus.FAILED, attempt(429, 3))
    }

    @Test
    fun stoppingCancelsTheActiveCallAndPreventsFurtherAttempts() {
        val delivery = ShareDelivery(marker, destination)
        val client = fixture {
            delivery.cancel()
            assertTrue(it.call().isCanceled())
            throw SocketException("cancelled")
        }
        assertEquals(ShareStatus.RETRY, delivery.send(client, true, 0) { request() }.status)
        assertFalse(marker.exists())
    }

    @Test
    fun pruningProtectsBothPendingWorkAndNewMarkersCreatedDuringLookup() {
        val pending = UUID.randomUUID()
        File(files.root, pending.toString()).createNewFile()
        repeat(31) { File(files.root, UUID.randomUUID().toString()).createNewFile() }
        ShareDelivery.prune(files.root) { ids ->
            assertTrue(pending in ids)
            marker.createNewFile()
            setOf(pending)
        }
        assertEquals(setOf(pending.toString(), id), files.root.list()!!.toSet())
    }
}
