package pro.relaytv

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaStatusStateTest {
    @Test
    fun serverSwitchClearsCachedStatusAndRejectsOldPoll() {
        val state = MediaStatusState()
        state.acceptRealtime(
            RemoteStatus(playing = true, title = "Server A movie", thumbnail = "/a.jpg"),
            nowMs = 100,
        )
        val oldPoll = state.beginPoll()

        state.reset()

        assertNull(state.status)
        assertNull(state.retained(nowMs = 110, graceMs = 30_000))
        assertNull(
            state.mergeRealtimePlayback(
                JSONObject("""{"playing":false,"paused":true}"""),
                nowMs = 120,
            )
        )
        assertFalse(
            state.acceptPoll(
                oldPoll,
                RemoteStatus(playing = true, title = "Server A movie"),
                nowMs = 130,
            )
        )
    }

    @Test
    fun realtimeStateRejectsPollThatStartedBeforeIt() {
        val state = MediaStatusState()
        val bootstrap = state.beginPoll()
        assertTrue(
            state.acceptPoll(
                bootstrap,
                RemoteStatus(playing = true, paused = false, positionSec = 10.0),
                nowMs = 100,
            )
        )
        val stalePoll = state.beginPoll()

        state.acceptRealtime(
            RemoteStatus(playing = true, paused = true, positionSec = 25.0),
            nowMs = 200,
        )

        assertFalse(
            state.acceptPoll(
                stalePoll,
                RemoteStatus(playing = true, paused = false, positionSec = 10.0),
                nowMs = 300,
            )
        )
        assertTrue(state.status?.paused == true)
        assertTrue(state.status?.positionSec == 25.0)
    }

    @Test
    fun unmergeablePlaybackPreservesAuthoritativeBootstrapPoll() {
        val state = MediaStatusState()
        val bootstrap = state.beginPoll()

        assertNull(
            state.mergeRealtimePlayback(
                JSONObject("""{"playing":true,"position":12.0}"""),
                nowMs = 100,
            )
        )
        assertTrue(state.isCurrent(bootstrap))
        assertTrue(
            state.acceptPoll(
                bootstrap,
                RemoteStatus(playing = true, title = "Bootstrapped"),
                nowMs = 200,
            )
        )
    }

    @Test
    fun healthyPushNudgesDoNotSchedulePolls() {
        assertFalse(
            shouldScheduleMediaPoll(
                identityChanged = false,
                pushHealthy = true,
                pollInFlight = false,
                hasAuthoritativeStatus = true,
            )
        )
        assertTrue(
            shouldScheduleMediaPoll(
                identityChanged = true,
                pushHealthy = true,
                pollInFlight = false,
                hasAuthoritativeStatus = false,
            )
        )
        assertTrue(
            shouldScheduleMediaPoll(
                identityChanged = false,
                pushHealthy = false,
                pollInFlight = false,
                hasAuthoritativeStatus = true,
            )
        )
    }

    @Test
    fun callbackMustMatchConnectionAndSelectedHost() {
        assertTrue(
            realtimeCallbackMatchesActiveHost(
                callbackOwner = 2,
                activeOwner = 2,
                callbackIdentity = "server-b",
                connectionIdentity = "server-b",
                selectedIdentity = "server-b",
            )
        )
        assertFalse(
            realtimeCallbackMatchesActiveHost(
                callbackOwner = 2,
                activeOwner = 2,
                callbackIdentity = "server-a",
                connectionIdentity = "server-a",
                selectedIdentity = "server-b",
            )
        )
    }

    @Test
    fun refreshRequestedDuringPollRequiresFollowUp() {
        val state = AuthoritativeRefreshState()
        state.request()

        state.beginPoll()
        assertFalse(state.followUpRequired())

        state.request()
        state.pollCompleted()
        assertTrue(state.followUpRequired())

        state.beginPoll()
        state.pollCompleted()
        assertFalse(state.followUpRequired())
    }

    @Test
    fun invalidatedRequiredPollRestoresRefreshObligation() {
        val state = AuthoritativeRefreshState()
        state.request()
        state.beginPoll()

        state.pollInvalidated()

        assertTrue(state.followUpRequired())
        state.beginPoll()
        state.pollCompleted()
        assertFalse(state.followUpRequired())
    }

    @Test
    fun authoritativePushSatisfiesInvalidatedPollObligation() {
        val state = AuthoritativeRefreshState()
        state.request()
        state.beginPoll()

        state.authoritativeStatusReceived()
        state.pollInvalidated()

        assertFalse(state.followUpRequired())
    }

    @Test
    fun retainedStatusIsRecheckedUntilItExpires() {
        val state = MediaStatusState()
        state.acceptRealtime(RemoteStatus(playing = true), nowMs = 100)

        assertEquals(29_999L, state.remainingRetentionMs(nowMs = 101, graceMs = 30_000))
        assertEquals(3_000L, retainedStatusRecheckDelayMs(29_999, 3_000))
        assertEquals(1L, state.remainingRetentionMs(nowMs = 30_099, graceMs = 30_000))
        assertEquals(2L, retainedStatusRecheckDelayMs(1, 3_000))
        assertNull(state.retained(nowMs = 30_101, graceMs = 30_000))
    }

    @Test
    fun liveDvrStatusControlsSeekabilityAndBounds() {
        val seekableLive = RemoteStatus.parse(
            """
            {
              "playing": true,
              "paused": false,
              "position": 95.0,
              "duration": null,
              "dvr": {
                "supported": true,
                "seekable": true,
                "buffer_start": 30.0,
                "buffer_end": 120.0,
                "live_edge": 120.0
              }
            }
            """.trimIndent()
        )
        assertTrue(seekableLive.isSeekable)
        assertEquals(120.0, seekableLive.effectiveDurationSec ?: 0.0, 0.001)
        assertEquals(30.0, seekableLive.clampSeekSec(10.0), 0.001)
        assertEquals(85.0, seekableLive.clampSeekSec(85.0), 0.001)
        assertEquals(120.0, seekableLive.clampSeekSec(150.0), 0.001)

        val unseekableLiveWithNominalDuration = RemoteStatus.parse(
            """
            {
              "playing": true,
              "paused": false,
              "position": 5.0,
              "duration": 3600.0,
              "dvr": {
                "supported": true,
                "seekable": false,
                "buffer_start": null,
                "live_edge": null
              }
            }
            """.trimIndent()
        )
        assertFalse(unseekableLiveWithNominalDuration.isSeekable)
        assertNull(unseekableLiveWithNominalDuration.effectiveDurationSec)
    }

    @Test
    fun mergePlaybackClearsStaleMetricsAndMetadataWhenStopped() {
        val active = RemoteStatus(
            playing = true,
            paused = false,
            positionSec = 42.0,
            durationSec = 180.0,
            title = "Live Channel",
            thumbnail = "/thumbs/ch.jpg",
            volumePercent = 70,
            dvr = RemoteDvrStatus(supported = true, seekable = true, bufferStartSec = 0.0, liveEdgeSec = 60.0),
        )

        val transientNullWhilePlaying = active.mergePlayback(
            JSONObject("""{"playing":true,"paused":false,"position":null,"duration":null}""")
        )
        assertEquals(42.0, transientNullWhilePlaying.positionSec ?: 0.0, 0.001)
        assertEquals(180.0, transientNullWhilePlaying.durationSec ?: 0.0, 0.001)

        val stopped = active.mergePlayback(
            JSONObject("""{"playing":false,"paused":false,"has_now_playing":false,"position":null,"duration":null,"dvr":null}""")
        )
        assertFalse(stopped.active)
        assertNull(stopped.positionSec)
        assertNull(stopped.durationSec)
        assertNull(stopped.title)
        assertNull(stopped.thumbnail)
        assertNull(stopped.dvr)
        assertEquals(70, stopped.volumePercent)
    }

    @Test
    fun shareResponseMessagesCoverPlayNowPlaylistJobsAndErrors() {
        assertEquals(
            "Playing now",
            ShareWorker.parseShareResponseMessage(200, true, """{"ok":true,"action":"played"}"""),
        )
        assertEquals(
            "Enqueued",
            ShareWorker.parseShareResponseMessage(200, true, """{"status":"queued"}"""),
        )
        assertEquals(
            "Reading playlist…",
            ShareWorker.parseShareResponseMessage(
                202,
                true,
                """{"job_id":"abc","status":"loading","effective_action":"play_now","detail":"Reading playlist…"}""",
            ),
        )
        assertEquals(
            "API token required",
            ShareWorker.parseShareResponseMessage(401, false, """{"detail":"Unauthorized"}"""),
        )
        assertEquals(
            "Send failed: Dynamic YouTube mixes cannot be imported as a playlist",
            ShareWorker.parseShareResponseMessage(
                400,
                false,
                """{"detail":"Dynamic YouTube mixes cannot be imported as a playlist"}""",
            ),
        )

        val localizedStrings = ShareWorker.Companion.ShareMessageStrings(
            apiTokenRequired = "Se requiere token de API",
            sendFailedTemplate = "Error al enviar: %s",
            genericError = "Error",
            playingNow = "Reproduciendo ahora",
            enqueued = "Añadido a la cola",
            importingPlaylistPlay = "Importando lista para reproducir…",
            importingPlaylistQueue = "Importando lista de reproducción…",
            sent = "Enviado",
        )
        assertEquals(
            "Reproduciendo ahora",
            ShareWorker.parseShareResponseMessage(
                200,
                true,
                """{"ok":true,"action":"played"}""",
                localizedStrings,
            ),
        )
        assertEquals(
            "Se requiere token de API",
            ShareWorker.parseShareResponseMessage(
                401,
                false,
                """{"detail":"Unauthorized"}""",
                localizedStrings,
            ),
        )
        assertEquals(
            "Error al enviar: Timeout",
            ShareWorker.parseShareResponseMessage(
                502,
                false,
                """{"detail":"Timeout"}""",
                localizedStrings,
            ),
        )
    }

    @Test
    fun sameServerUrlMatchesOnlyActiveServerOriginAndPrefix() {
        assertTrue(HostStore.isSameServerUrl("http://10.0.55.2:8787", "http://10.0.55.2:8787/ui"))
        assertTrue(HostStore.isSameServerUrl("http://10.0.55.2:8787/", "http://10.0.55.2:8787/ui?share=1"))
        assertFalse(
            HostStore.isSameServerUrl(
                "http://10.0.55.2:8787",
                "https://app.plex.tv/auth#?clientID=abc&code=123",
            )
        )
        assertFalse(
            HostStore.isSameServerUrl(
                "http://10.0.55.2:8787",
                "https://github.com/markmcgee/relaytv",
            )
        )
        assertTrue(
            HostStore.isSameServerUrl(
                "http://example.com/relaytv",
                "http://example.com/relaytv/ui",
            )
        )
        assertFalse(
            HostStore.isSameServerUrl(
                "http://example.com/relaytv",
                "http://example.com/other",
            )
        )
    }

    @Test
    fun shareExceptionPolicySeparatesRemoteTimeoutsFromUploadTimeoutsAndCapsRetries() {
        assertEquals(
            ShareWorker.Companion.ExceptionAction.SUCCESS_PROCESSING,
            ShareWorker.resolveExceptionAction(
                isLocalUpload = false,
                isTimeout = true,
                runAttemptCount = 0,
            ),
        )
        assertEquals(
            ShareWorker.Companion.ExceptionAction.RETRY,
            ShareWorker.resolveExceptionAction(
                isLocalUpload = true,
                isTimeout = true,
                runAttemptCount = 0,
            ),
        )
        assertEquals(
            ShareWorker.Companion.ExceptionAction.FAILURE,
            ShareWorker.resolveExceptionAction(
                isLocalUpload = true,
                isTimeout = true,
                runAttemptCount = 3,
            ),
        )
        assertEquals(
            ShareWorker.Companion.ExceptionAction.FAILURE,
            ShareWorker.resolveExceptionAction(
                isLocalUpload = false,
                isTimeout = false,
                runAttemptCount = 3,
            ),
        )
        assertTrue(ShareWorker.isTimeoutError(java.net.SocketTimeoutException()))
    }

    @Test
    fun playerStateInvalidationSkipsSmallPositionTicksAndFiresOnMeaningfulChanges() {
        val base = RemoteStatus(
            playing = true,
            paused = false,
            positionSec = 10.0,
            durationSec = 120.0,
            title = "Episode 1",
            thumbnail = "/thumb.jpg",
            volumePercent = 50,
        )

        // Position advanced by 1s and matches local extrapolation within 1.5s -> skip invalidation
        assertFalse(
            shouldInvalidatePlayerState(
                previous = base,
                next = base.copy(positionSec = 11.0),
                extrapolatedPositionMs = 10_950L,
            )
        )

        // Position jumped by > 1.5s (seek) -> invalidate
        assertTrue(
            shouldInvalidatePlayerState(
                previous = base,
                next = base.copy(positionSec = 30.0),
                extrapolatedPositionMs = 11_000L,
            )
        )

        // Pause state changed -> invalidate
        assertTrue(
            shouldInvalidatePlayerState(
                previous = base,
                next = base.copy(paused = true),
                extrapolatedPositionMs = 10_000L,
            )
        )

        // Volume changed -> invalidate
        assertTrue(
            shouldInvalidatePlayerState(
                previous = base,
                next = base.copy(volumePercent = 55),
                extrapolatedPositionMs = 10_000L,
            )
        )

        // Repeated IDLE -> IDLE does not re-invalidate
        assertFalse(
            shouldInvalidatePlayerState(
                previous = RemoteStatus.IDLE,
                next = RemoteStatus.IDLE,
                extrapolatedPositionMs = 0L,
            )
        )
    }

    @Test
    fun pollDelayBacksOffExponentiallyAcrossIdleFailures() {
        val playing = RemoteStatus(playing = true, paused = false)
        val paused = RemoteStatus(playing = true, paused = true)

        assertEquals(3_000L, pollDelayForStatusMs(playing, consecutiveFailures = 0))
        assertEquals(5_000L, pollDelayForStatusMs(paused, consecutiveFailures = 0))
        assertEquals(10_000L, pollDelayForStatusMs(RemoteStatus.IDLE, consecutiveFailures = 0))
        assertEquals(10_000L, pollDelayForStatusMs(RemoteStatus.IDLE, consecutiveFailures = 1))
        assertEquals(20_000L, pollDelayForStatusMs(RemoteStatus.IDLE, consecutiveFailures = 2))
        assertEquals(40_000L, pollDelayForStatusMs(RemoteStatus.IDLE, consecutiveFailures = 3))
        assertEquals(60_000L, pollDelayForStatusMs(RemoteStatus.IDLE, consecutiveFailures = 4))
        assertEquals(60_000L, pollDelayForStatusMs(RemoteStatus.IDLE, consecutiveFailures = 8))
    }

    @Test
    fun idleStopDelayHandlesNullStatusAndAcceleratesWhenUnreachable() {
        assertNull(
            remainingIdleStopDelayMs(
                status = RemoteStatus(playing = true),
                nowElapsedMs = 50_000L,
                lastActiveElapsedMs = 0L,
                idleStopMs = 300_000L,
            )
        )
        assertEquals(
            200_000L,
            remainingIdleStopDelayMs(
                status = RemoteStatus.IDLE,
                nowElapsedMs = 100_000L,
                lastActiveElapsedMs = 0L,
                idleStopMs = 300_000L,
                consecutivePollFailures = 1,
                unreachableStopMs = 90_000L,
            ),
        )
        // Null status after poll failure still expires on the unreachable threshold
        assertEquals(
            0L,
            remainingIdleStopDelayMs(
                status = null,
                nowElapsedMs = 95_000L,
                lastActiveElapsedMs = 0L,
                idleStopMs = 300_000L,
                consecutivePollFailures = 3,
                unreachableStopMs = 90_000L,
            ),
        )
    }

    @Test
    fun disconnectedPlaybackExpiresEvenWhenActiveOrNudgedByForeground() {
        val playing = RemoteStatus(playing = true)
        // Disconnect at 10s. A foreground start at 80s must not extend the 100s deadline.
        assertEquals(
            20_000L,
            remainingIdleStopDelayMs(
                status = playing,
                nowElapsedMs = 80_000L,
                lastActiveElapsedMs = 80_000L,
                idleStopMs = 300_000L,
                unreachableStopMs = 90_000L,
                disconnectedAtMs = 10_000L,
            ),
        )
        for (status in listOf(playing, RemoteStatus.IDLE, null)) {
            assertEquals(
                0L,
                remainingIdleStopDelayMs(
                    status = status,
                    nowElapsedMs = 100_000L,
                    lastActiveElapsedMs = 99_000L,
                    idleStopMs = 300_000L,
                    unreachableStopMs = 90_000L,
                    disconnectedAtMs = 10_000L,
                ),
            )
        }
        // Reconnecting removes the offline deadline and restores normal playback lifetime.
        assertNull(
            remainingIdleStopDelayMs(
                status = playing,
                nowElapsedMs = 100_000L,
                lastActiveElapsedMs = 99_000L,
                idleStopMs = 300_000L,
                unreachableStopMs = 90_000L,
                disconnectedAtMs = null,
            ),
        )
    }

    @Test
    fun hostStoreParsesAndNormalizesSavedHostsJson() {
        val parsed = HostStore.parseHostsJson(
            """[
                {"id":"h1","name":"Living Room","baseUrl":"10.0.55.2:8787/","apiToken":"  tok1 "},
                {"id":"","name":"Invalid","baseUrl":"http://10.0.55.3:8787"}
            ]"""
        )
        assertEquals(1, parsed.size)
        assertEquals("h1", parsed.first().id)
        assertEquals("http://10.0.55.2:8787", parsed.first().baseUrl)
        assertEquals("tok1", parsed.first().apiToken)
    }

    @Test
    fun shareActivityExtractsHttpUrlsAcrossIntentFieldsAndFiltersLocalStreamSchemes() {
        assertEquals(
            "https://youtu.be/dQw4w9WgXcQ",
            ShareActivity.extractSharedHttpUrl(
                extraText = "Watch this (https://youtu.be/dQw4w9WgXcQ),",
            ),
        )
        assertEquals(
            "https://example.com/video.mp4",
            ShareActivity.extractSharedHttpUrl(
                extraText = null,
                clipCandidates = listOf("not a link", "HTTPS://example.com/video.mp4"),
            ),
        )
        assertEquals(
            "http://10.0.55.2:8096/Items/123",
            ShareActivity.extractSharedHttpUrl(
                extraText = null,
                extraStreamUri = "content://media/external/video/1",
                dataUri = "http://10.0.55.2:8096/Items/123",
            ),
        )
        assertNull(
            ShareActivity.extractSharedHttpUrl(
                extraText = "plain text without link",
                extraStreamUri = "content://media/external/video/1",
            ),
        )

        assertTrue(ShareActivity.isLocalStreamScheme("content"))
        assertTrue(ShareActivity.isLocalStreamScheme("FILE"))
        assertFalse(ShareActivity.isLocalStreamScheme("https"))
        assertFalse(ShareActivity.isLocalStreamScheme("http"))
        assertFalse(ShareActivity.isLocalStreamScheme(null))
    }

    @Test
    fun shareWorkerClassifiesTransientConnectionFailuresSeparatelyFromReadTimeouts() {
        assertTrue(ShareWorker.isTransientConnectionError(java.net.ConnectException("Connection refused")))
        assertTrue(ShareWorker.isTransientConnectionError(java.net.UnknownHostException("relaytv.lan")))
        assertTrue(ShareWorker.isTransientConnectionError(java.net.NoRouteToHostException("No route to host")))
        assertTrue(ShareWorker.isTransientConnectionError(java.net.SocketException("Network is unreachable")))

        assertFalse(ShareWorker.isTransientConnectionError(java.net.SocketTimeoutException("Read timed out")))
        assertFalse(ShareWorker.isTransientConnectionError(java.io.InterruptedIOException("timeout")))
        assertFalse(ShareWorker.isTransientConnectionError(IllegalStateException("bad payload")))
    }
}
