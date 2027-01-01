package pro.relaytv

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePlaybackTest {
    @Test
    fun compactUpdatesSampleElapsedTimeBeforePauseAndExcludeTimePaused() {
        val state = MediaStatusState()
        state.acceptRealtime(RemoteStatus(playing = true, positionSec = 42.0), nowMs = 1_000)
        fun patch(json: String, nowMs: Long) =
            state.mergeRealtimePlayback(JSONObject(json), nowMs)!!.positionSec

        assertEquals(50.0, patch("""{"volume":70}""", 9_000))
        assertEquals(50.0, patch("""{"playing":false,"paused":true,"position":null}""", 9_000))
        assertEquals(50.0, patch("""{"playing":true,"paused":false}""", 69_000))
        assertEquals(51.0, patch("""{"position":"Infinity"}""", 70_000))
        assertEquals(52.0, patch("""{"position":"NaN"}""", 71_000))
        assertEquals(0.0, patch("""{"position":0}""", 72_000))
        assertEquals(12.0, patch("""{"position":12}""", 73_000))
        assertEquals(13.0, patch("""{"duration":13}""", 80_000))
        assertNull(patch("""{"playing":false,"paused":false}""", 81_000))
        assertNull(patch("""{"playing":true}""", 82_000))
    }

    @Test
    fun compactPatchUsesOptimisticSeekAndPauseUntilExplicitCorrection() {
        val state = MediaStatusState()
        val playback = RemotePlayback()
        val initial = RemoteStatus(playing = true, positionSec = 42.0)
        playback.update(state.acceptRealtime(initial, nowMs = 1_000), nowMs = 1_000)
        fun applyPatch(json: String, nowMs: Long) {
            val next = state.mergeRealtimePlayback(JSONObject(json), nowMs, playback.snapshotAt(nowMs))
            playback.update(requireNotNull(next), nowMs)
        }

        playback.seek(80_000, nowMs = 2_000)
        applyPatch("""{"volume":25}""", 4_000)
        assertEquals(82_000L, playback.positionMs(4_000))
        playback.setPlayWhenReady(false, nowMs = 5_000)
        applyPatch("""{"position":null,"title":"Episode"}""", 15_000)
        assertTrue(playback.status.paused)
        assertEquals(83_000L, playback.positionMs(20_000))
        applyPatch("""{"paused":false,"position":0}""", 20_000)
        assertEquals(1_000L, playback.positionMs(21_000))
    }

    @Test
    fun healthyPushRenameRefreshesArtistAndFallbackWithoutReplayingSnapshot() {
        val host = RelayHost("a", "Old", "http://example.invalid")
        val renamed = host.copy(name = "Living Room")
        val playback = RemotePlayback()
        playback.updateServerName(host.name)
        playback.update(RemoteStatus(playing = true, positionSec = 42.0), nowMs = 1_000)
        assertEquals(host.mediaIdentity(), renamed.mediaIdentity())
        assertFalse(
            shouldScheduleMediaPoll(
                identityChanged = host.mediaIdentity() != renamed.mediaIdentity(),
                pushHealthy = true,
                pollInFlight = false,
                hasAuthoritativeStatus = true,
            )
        )
        assertTrue(playback.updateServerName(renamed.name))
        assertEquals("Living Room", playback.serverName)
        assertEquals("Playing on Living Room", playback.title { "Playing on $it" })
        assertEquals(50_000L, playback.positionMs(9_000))
        assertFalse(playback.updateServerName("Living Room"))

        playback.update(RemoteStatus(playing = true, title = "Episode"), nowMs = 10_000)
        playback.seek(75_000, nowMs = 11_000)
        assertTrue(playback.updateServerName("Office"))
        assertEquals("Episode", playback.title { error("Unexpected fallback") })
        assertEquals(78_000L, playback.positionMs(14_000))
    }

    @Test
    fun pauseSamplesAdvancingPositionAndResumeExcludesPausedTime() {
        val playback = RemotePlayback()
        playback.update(RemoteStatus(playing = true, positionSec = 10.0), nowMs = 1_000)

        playback.setPlayWhenReady(false, nowMs = 4_000)
        assertTrue(playback.status.paused)
        assertEquals(13_000L, playback.positionMs(4_000))
        assertEquals(13_000L, playback.positionMs(64_000))

        playback.setPlayWhenReady(true, nowMs = 64_000)
        assertFalse(playback.status.paused)
        assertEquals(13_000L, playback.positionMs(64_000))
        assertEquals(14_000L, playback.positionMs(65_000))
    }

    @Test
    fun pausedSeekSurvivesResumeAndPlaybackStopsAtDuration() {
        val playback = RemotePlayback()
        playback.update(RemoteStatus(paused = true, positionSec = 1.0, durationSec = 20.0), nowMs = 0)
        playback.seek(18_000, nowMs = 1_000)
        playback.setPlayWhenReady(true, nowMs = 5_000)
        assertEquals(18_000L, playback.positionMs(5_000))
        assertEquals(20_000L, playback.positionMs(10_000))
    }
}
