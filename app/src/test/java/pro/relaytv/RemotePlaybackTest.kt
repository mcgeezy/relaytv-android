package pro.relaytv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePlaybackTest {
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
