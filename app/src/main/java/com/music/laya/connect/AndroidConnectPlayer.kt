package com.music.laya.connect

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.music.laya.data.listentogether.ListenTogether
import com.music.laya.playback.ACTION_CLEAR_BOUNDED_CONTEXT
import com.music.laya.playback.PlaybackService
import com.music.laya.playback.QueueShuffle
import com.music.laya.playback.toMediaItem
import com.music.laya.playback.toQueueSong
import com.music.laya.playback.toSong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The phone's player, seen by Laya Connect: a [MediaController] on [PlaybackService], so a handoff
 * goes through the same session as every other control, and the service starts if it is not
 * running. The controller is kept while Connect is on and released when it is turned off.
 */
internal class AndroidConnectPlayer(private val context: Context) : ConnectPlayer {

    private var controller: MediaController? = null
    private val ticks = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val changes: Flow<Unit> = ticks

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(
                    Player.EVENT_IS_PLAYING_CHANGED,
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_POSITION_DISCONTINUITY,
                    Player.EVENT_TIMELINE_CHANGED,
                )
            ) {
                ticks.tryEmit(Unit)
            }
        }
    }

    /** Main thread only. */
    private suspend fun controller(): MediaController? {
        controller?.takeIf { it.isConnected }?.let { return it }
        controller?.release()
        controller = null
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val built = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
            runCatching { MediaController.Builder(context, token).buildAsync().await() }.getOrNull()
        } ?: return null
        built.addListener(listener)
        controller = built
        return built
    }

    suspend fun release() = withContext(Dispatchers.Main) {
        controller?.removeListener(listener)
        controller?.release()
        controller = null
    }

    override suspend fun snapshot(): ConnectPlayback? = withContext(Dispatchers.Main) {
        val player = controller() ?: return@withContext null
        val count = player.mediaItemCount
        if (count == 0) return@withContext null
        val index = player.currentMediaItemIndex.coerceIn(0, count - 1)
        // Only what can be sent: the window around the current track, not a thousand-song queue.
        val from = (index - ConnectPlayback.MAX_QUEUE).coerceAtLeast(0)
        val to = (index + ConnectPlayback.MAX_AHEAD + 1).coerceAtMost(count)
        val songs = (from until to).map { player.getMediaItemAt(it).toSong() }
        val playing = player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)
        ConnectTracks.snapshot(
            queue = songs,
            index = index - from,
            isPlaying = playing,
            positionMs = player.currentPosition.coerceAtLeast(0),
            currentDurationMs = player.duration.takeIf { it > 0 } ?: 0L,
            shuffle = QueueShuffle.enabled.value,
        )
    }

    override suspend fun sendBlocker(): String? {
        if (ListenTogether.state.value.inParty) return ConnectReason.IN_PARTY
        return withContext(Dispatchers.Main) {
            val player = controller() ?: return@withContext ConnectReason.UNAVAILABLE
            val item = player.currentMediaItem ?: return@withContext ConnectReason.NOTHING_PLAYING
            if (ConnectTracks.isShareable(item.toSong())) null else ConnectReason.LOCAL_TRACK
        }
    }

    override fun refusal(): String? = if (ListenTogether.state.value.inParty) ConnectReason.IN_PARTY else null

    override suspend fun apply(playback: ConnectPlayback): String? {
        if (playback.track == null) return ConnectReason.NOTHING_PLAYING
        // Built off the main thread: each item asks the downloads index whether it is on disk.
        val items: List<MediaItem> = withContext(Dispatchers.Default) {
            playback.queue.map { it.toQueueSong().toMediaItem() }
        }
        val player = withContext(Dispatchers.Main) {
            val player = controller() ?: return@withContext null
            // A handed-over queue replaces the album or playlist context, as a new queue does.
            runCatching {
                player.sendCustomCommand(SessionCommand(ACTION_CLEAR_BOUNDED_CONTEXT, Bundle.EMPTY), Bundle.EMPTY).await()
            }
            player.setMediaItems(items, playback.index, playback.positionMs)
            player.prepare()
            player.play()
            player
        } ?: return ConnectReason.UNAVAILABLE
        // Answered once it really plays, so the sender pauses at the right moment.
        val deadline = System.currentTimeMillis() + APPLY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val (playing, error) = withContext(Dispatchers.Main) { player.isPlaying to player.playerError }
            if (error != null) return ConnectReason.UNAVAILABLE
            if (playing && withContext(Dispatchers.Main) { player.currentMediaItem?.mediaId } != null) return null
            delay(100)
        }
        return ConnectReason.TIMEOUT
    }

    override suspend fun pause() = withContext(Dispatchers.Main) { controller()?.pause(); Unit }

    override suspend fun control(action: ConnectAction, positionMs: Long?) = withContext(Dispatchers.Main) {
        val player = controller() ?: return@withContext
        when (action) {
            ConnectAction.PLAY -> player.play()
            ConnectAction.PAUSE -> player.pause()
            ConnectAction.NEXT -> player.seekToNext()
            ConnectAction.PREVIOUS -> player.seekToPrevious()
            ConnectAction.SEEK -> positionMs?.let { player.seekTo(it.coerceAtLeast(0)) }
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000L
        const val APPLY_TIMEOUT_MS = 15_000L
    }
}
