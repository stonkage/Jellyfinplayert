package com.github.damontecres.wholphin.util

import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.playback.CurrentPlayback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.sessionApi
import org.jellyfin.sdk.model.api.PlayMethod
import org.jellyfin.sdk.model.api.PlaybackOrder
import org.jellyfin.sdk.model.api.PlaybackProgressInfo
import org.jellyfin.sdk.model.api.PlaybackStartInfo
import org.jellyfin.sdk.model.api.PlaybackStopInfo
import org.jellyfin.sdk.model.api.RepeatMode
import org.jellyfin.sdk.model.extensions.inWholeTicks
import timber.log.Timber
import java.util.Timer
import java.util.TimerTask
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Listens to playback and periodically saves playback activity to the server
 *
 * The listener moves through [State] in one direction only: [State.NEW] -> [State.STARTING] ->
 * [State.STARTED] -> [State.RELEASED]. This guarantees that:
 * - the start report is sent at most once,
 * - no progress is reported after [release],
 * - the stop report is sent exactly once, and always after the start report if one was sent.
 *
 * The stop report tells the server to kill any transcode for the play session and to close the
 * live stream (Live TV), so it must not be skipped or sent out of order.
 */
@OptIn(UnstableApi::class)
class TrackActivityPlaybackListener(
    private val api: ApiClient,
    private val player: Player,
    private val getState: () -> PlaybackItemState?,
) : Player.Listener {
    enum class State {
        NEW,
        STARTING,
        STARTED,
        RELEASED,
    }

    private val coroutineScope = CoroutineScope(SupervisorJob() + WholphinDispatchers.Main)
    private val task: TimerTask =
        object : TimerTask() {
            override fun run() {
                try {
                    saveActivity(-1L)
                } catch (ex: Exception) {
                    Timber.w(ex, "Exception during track activity timer")
                }
            }
        }

    private val state = AtomicReference(State.NEW)

    @Volatile
    private var startJob: Job? = null

    val currentState: State get() = state.get()

    fun init() {
        if (!state.compareAndSet(State.NEW, State.STARTING)) return
        startJob =
            launch("reportPlaybackStart") {
                getState.invoke()?.let { state ->
                    Timber.v("reportPlaybackStart for ${state.itemId}")
                    api.sessionApi.reportPlaybackStart(
                        PlaybackStartInfo(
                            canSeek = true,
                            itemId = state.itemId,
                            isPaused = withContext(WholphinDispatchers.Main) { !player.isPlaying },
                            playMethod = state.playMethod,
                            repeatMode = RepeatMode.REPEAT_NONE,
                            playbackOrder = PlaybackOrder.DEFAULT,
                            isMuted = false,
                            audioStreamIndex = state.audioStreamIndex,
                            subtitleStreamIndex = state.subtitleStreamIndex,
                            playSessionId = state.playSessionId,
                            liveStreamId = state.liveStreamId,
                        ),
                    )
                }
                if (this@TrackActivityPlaybackListener.state.compareAndSet(State.STARTING, State.STARTED)) {
                    val delay = 5.seconds.inWholeMilliseconds
                    // Every x seconds, check if the video is playing
                    TIMER.schedule(task, delay, delay)
                }
            }
    }

    /**
     * Stop tracking and report playback stopped to the server. Safe to call more than once; only
     * the first call sends the stop report.
     */
    fun release() {
        val previous = state.getAndSet(State.RELEASED)
        if (previous == State.RELEASED) return
        task.cancel()
        TIMER.purge()
        val position = player.currentPosition.milliseconds
        val pendingStart = startJob
        launch("reportPlaybackStopped") {
            // Never let the stop report overtake the start report
            pendingStart?.join()
            withContext(NonCancellable) {
                getState.invoke()?.let { state ->
                    Timber.v("reportPlaybackStopped for ${state.itemId} at $position")
                    if (position < Duration.ZERO) {
                        Timber.w("Negative position when reporting playback stopped: %s", position)
                    }
                    api.sessionApi.reportPlaybackStopped(
                        PlaybackStopInfo(
                            itemId = state.itemId,
                            positionTicks = position.inWholeTicks.takeIf { it >= 0 },
                            failed = false,
                            playSessionId = state.playSessionId,
                            liveStreamId = state.liveStreamId,
                        ),
                    )
                }
            }
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        when (state.get()) {
            State.STARTED -> saveActivity(-1)
            State.NEW -> if (isPlaying) init()
            State.STARTING, State.RELEASED -> Unit
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_ENDED) {
            Timber.v("onPlaybackStateChanged STATE_ENDED")
            saveActivity(player.duration)
        }
    }

    private fun saveActivity(position: Long) {
        if (state.get() != State.STARTED) return
        launch("saveActivity") {
            getState.invoke()?.let { state ->
                val calcPosition =
                    withContext(WholphinDispatchers.Main) {
                        (if (position >= 0) position else player.currentPosition)
                    }
                if (calcPosition > 0 && this@TrackActivityPlaybackListener.state.get() == State.STARTED) {
                    val isPaused = withContext(WholphinDispatchers.Main) { !player.isPlaying }
                    Timber.v("saveActivity: itemId=${state.itemId}, pos=$calcPosition")
                    api.sessionApi.reportPlaybackProgress(
                        PlaybackProgressInfo(
                            itemId = state.itemId,
                            positionTicks = calcPosition.milliseconds.inWholeTicks,
                            canSeek = true,
                            isPaused = isPaused,
                            isMuted = false,
                            playMethod = state.playMethod,
                            repeatMode = RepeatMode.REPEAT_NONE,
                            playbackOrder = PlaybackOrder.DEFAULT,
                            audioStreamIndex = state.audioStreamIndex,
                            subtitleStreamIndex = state.subtitleStreamIndex,
                            playSessionId = state.playSessionId,
                            liveStreamId = state.liveStreamId,
                        ),
                    )
                }
            }
        }
    }

    private fun launch(
        name: String,
        block: suspend CoroutineScope.() -> Unit,
    ): Job =
        coroutineScope.launchIO {
            try {
                block.invoke(this)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.w(ex, "Exception during %s", name)
            }
        }

    companion object {
        private const val TAG = "TrackActivityPlaybackListener"

        private val TIMER by lazy { Timer("$TAG-timer", true) }
    }
}

data class PlaybackItemState(
    val itemId: UUID,
    val playMethod: PlayMethod,
    val audioStreamIndex: Int? = null,
    val subtitleStreamIndex: Int? = null,
    val playSessionId: String? = null,
    val liveStreamId: String? = null,
) {
    constructor(
        playback: CurrentPlayback,
    ) : this(
        itemId = playback.item.id,
        playMethod = playback.playMethod,
        audioStreamIndex = playback.audioIndex.takeIf { it >= 0 },
        subtitleStreamIndex = playback.subtitleIndex.takeIf { it >= 0 },
        playSessionId = playback.playSessionId,
        liveStreamId = playback.liveStreamId,
    )
}
