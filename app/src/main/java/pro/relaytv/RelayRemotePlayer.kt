package pro.relaytv

import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlin.math.roundToLong

/**
 * A [SimpleBasePlayer] that mirrors playback happening on the RelayTV server.
 * It never plays audio locally: state comes from realtime snapshots or
 * /status polling, and every transport control is forwarded to the server
 * over HTTP via [Listener].
 */
@UnstableApi
class RelayRemotePlayer(
    looper: Looper,
    private val listener: Listener,
    private val fallbackTitleFormatter: (String) -> String = { "Playing on $it" },
) : SimpleBasePlayer(looper) {

    interface Listener {
        fun onSetPaused(paused: Boolean)
        fun onNext()
        fun onPrevious()
        fun onSeekTo(seconds: Double)
        fun onStop()
        fun onSetVolume(percent: Int)
    }

    private val playback = RemotePlayback()
    private val status get() = playback.status
    private var artworkBytes: ByteArray? = null
    private var hasPublishedInitialState = false

    private var cachedMetadataTitle: String? = null
    private var cachedMetadataArtist: String? = null
    private var cachedMetadataArtwork: ByteArray? = null
    private var cachedMediaMetadata: MediaMetadata? = null

    companion object {
        // Placeholder neighbours let controllers issue next/previous, which we
        // forward to the server's queue instead of a local playlist.
        private val PREVIOUS_ITEM = MediaItemData.Builder("previous")
            .setMediaItem(MediaItem.Builder().setMediaId("previous").build())
            .build()
        private val NEXT_ITEM = MediaItemData.Builder("next")
            .setMediaItem(MediaItem.Builder().setMediaId("next").build())
            .build()
    }

    /** Must be called on the application looper. */
    fun updateStatus(
        newStatus: RemoteStatus,
        newServerName: String,
        artwork: ByteArray?,
        now: Long = SystemClock.elapsedRealtime(),
    ) {
        val nameChanged = playback.updateServerName(newServerName)
        val shouldInvalidate = !hasPublishedInitialState || nameChanged ||
            artwork !== artworkBytes ||
            shouldInvalidatePlayerState(
                previous = status,
                next = newStatus,
                extrapolatedPositionMs = playback.positionMs(now),
            )
        playback.update(newStatus, now)
        artworkBytes = artwork
        if (!newStatus.active) {
            cachedMediaMetadata = null
            cachedMetadataArtwork = null
        }
        if (shouldInvalidate) {
            hasPublishedInitialState = true
            invalidateState()
        }
    }

    internal fun snapshotAt(nowMs: Long): RemoteStatus = playback.snapshotAt(nowMs)

    internal fun updateServerName(name: String) {
        if (playback.updateServerName(name)) invalidateState()
    }

    internal fun updateArtwork(bytes: ByteArray) {
        if (!status.active || artworkBytes === bytes) return
        artworkBytes = bytes
        invalidateState()
    }

    override fun getState(): State {
        val s = status
        if (!s.active) {
            return State.Builder()
                .setAvailableCommands(Player.Commands.EMPTY)
                .setPlaybackState(Player.STATE_IDLE)
                .build()
        }

        val durationUs = s.effectiveDurationSec
            ?.let { (it * C.MICROS_PER_SECOND).toLong() }
            ?: C.TIME_UNSET
        val seekable = s.isSeekable && durationUs != C.TIME_UNSET

        val serverName = playback.serverName
        val resolvedTitle = playback.title(fallbackTitleFormatter)
        val metadata = if (
            cachedMediaMetadata != null &&
            cachedMetadataTitle == resolvedTitle &&
            cachedMetadataArtist == serverName &&
            cachedMetadataArtwork === artworkBytes
        ) {
            cachedMediaMetadata!!
        } else {
            MediaMetadata.Builder()
                .setTitle(resolvedTitle)
                .setArtist(serverName)
                .apply {
                    artworkBytes?.let { setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
                }
                .build()
                .also {
                    cachedMetadataTitle = resolvedTitle
                    cachedMetadataArtist = serverName
                    cachedMetadataArtwork = artworkBytes
                    cachedMediaMetadata = it
                }
        }

        val currentItem = MediaItemData.Builder("current")
            .setMediaItem(
                MediaItem.Builder()
                    .setMediaId("current")
                    .setMediaMetadata(metadata)
                    .build()
            )
            .setDurationUs(durationUs)
            .setIsSeekable(seekable)
            .build()

        val commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_STOP,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA,
            )
            .addIf(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, seekable)
            .addIf(Player.COMMAND_SEEK_BACK, seekable)
            .addIf(Player.COMMAND_SEEK_FORWARD, seekable)
            .addIf(Player.COMMAND_GET_DEVICE_VOLUME, s.volumePercent != null)
            .addIf(Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS, s.volumePercent != null)
            .addIf(Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS, s.volumePercent != null)
            .build()

        val builder = State.Builder()
            .setAvailableCommands(commands)
            .setPlaylist(listOf(PREVIOUS_ITEM, currentItem, NEXT_ITEM))
            .setCurrentMediaItemIndex(1)
            .setPlaybackState(Player.STATE_READY)
            .setPlayWhenReady(!s.paused, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
            .setContentPositionMs { playback.positionMs(SystemClock.elapsedRealtime()) }
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(30_000)
            .setMaxSeekToPreviousPositionMs(3_000)

        if (s.volumePercent != null) {
            builder
                .setDeviceInfo(
                    DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE)
                        .setMinVolume(0)
                        .setMaxVolume(100)
                        .build()
                )
                .setDeviceVolume(s.volumePercent)
        }

        return builder.build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        // Optimistic local update; the next poll confirms the real state.
        playback.setPlayWhenReady(playWhenReady, SystemClock.elapsedRealtime())
        listener.onSetPaused(!playWhenReady)
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> {
        when {
            mediaItemIndex > 1 -> listener.onNext()
            mediaItemIndex < 1 -> listener.onPrevious()
            else -> {
                val rawTargetMs = if (positionMs == C.TIME_UNSET) 0L else positionMs.coerceAtLeast(0)
                val targetSec = status.clampSeekSec(rawTargetMs / 1000.0)
                playback.seek((targetSec * 1000).toLong(), SystemClock.elapsedRealtime())
                listener.onSeekTo(targetSec)
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        playback.update(RemoteStatus.IDLE, SystemClock.elapsedRealtime())
        listener.onStop()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetDeviceVolume(deviceVolume: Int, flags: Int): ListenableFuture<*> {
        val vol = deviceVolume.coerceIn(0, 100)
        playback.setVolume(vol)
        listener.onSetVolume(vol)
        return Futures.immediateVoidFuture()
    }

    override fun handleIncreaseDeviceVolume(flags: Int): ListenableFuture<*> =
        handleSetDeviceVolume((status.volumePercent ?: 0) + 5, flags)

    override fun handleDecreaseDeviceVolume(flags: Int): ListenableFuture<*> =
        handleSetDeviceVolume((status.volumePercent ?: 0) - 5, flags)

    override fun handleRelease(): ListenableFuture<*> = Futures.immediateVoidFuture()
}

/** Playback clock between server snapshots, including optimistic local controls. */
internal class RemotePlayback {
    var status = RemoteStatus.IDLE
        private set
    var serverName = "RelayTV"
        private set
    private var anchoredAtMs = 0L

    fun updateServerName(name: String): Boolean {
        if (serverName == name) return false
        serverName = name
        return status.active
    }

    fun title(fallback: (String) -> String): String = status.title ?: fallback(serverName)

    fun positionMs(nowMs: Long): Long = (status.positionAfter(nowMs - anchoredAtMs) * 1000).roundToLong()

    fun snapshotAt(nowMs: Long): RemoteStatus = status.snapshotAfter(nowMs - anchoredAtMs)

    fun update(next: RemoteStatus, nowMs: Long) {
        status = next
        anchoredAtMs = nowMs
    }

    fun seek(positionMs: Long, nowMs: Long) {
        update(status.copy(positionSec = positionMs.coerceAtLeast(0L) / 1000.0), nowMs)
    }

    fun setPlayWhenReady(play: Boolean, nowMs: Long) {
        update(snapshotAt(nowMs).copy(paused = !play, playing = true), nowMs)
    }

    fun setVolume(percent: Int) {
        status = status.copy(volumePercent = percent)
    }
}
