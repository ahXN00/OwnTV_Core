package tv.own.owntv.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest

/** How soon a Pause given somewhere else, a headset say, shows on the button of a stream still loading. */
private const val PLAY_REQUESTED_POLL_MS = 150L

/** [PlaybackEngine.playRequested] as it changes, for a Play/Pause button: Pause from the tune on, not from the first picture. */
fun PlaybackEngine.playRequestedUpdates(): Flow<Boolean> = playRequestedUpdates(isPlaying) { playRequested }

/**
 * [requested] every time it changes. The engines publish [isPlaying] but not the request, and a Pause while
 * a stream loads changes only the request, so it is asked again until the stream is really playing: from
 * there every pause moves [isPlaying] too.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun playRequestedUpdates(
    isPlaying: Flow<Boolean>,
    pollMs: Long = PLAY_REQUESTED_POLL_MS,
    requested: () -> Boolean,
): Flow<Boolean> = isPlaying.transformLatest { playing ->
    while (true) {
        val now = requested()
        emit(now)
        if (playing && now) break
        delay(pollMs)
    }
}.distinctUntilChanged()
