package org.stypox.dicio.di

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.stypox.dicio.io.wake.WakeService
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates exclusive microphone (`AudioRecord`) ownership between [WakeService] and STT
 * input devices ([SttInputDeviceWrapper]).
 *
 * Ensures that [WakeService] releases its `AudioRecord` before any STT engine starts capturing
 * audio, and prevents [WakeService] from re-acquiring the microphone while STT is loading to
 * listen, actively listening, or waiting for an external STT activity result.
 */
@Singleton
class WakeMicCoordinator @Inject constructor() {
    private val lock = Any()

    private val _pauseRequested = MutableStateFlow(false)
    val pauseRequested: StateFlow<Boolean> = _pauseRequested

    private val _wakeHoldingMic = MutableStateFlow(false)
    val wakeHoldingMic: StateFlow<Boolean> = _wakeHoldingMic

    /**
     * Updates whether STT requests [WakeService] to stay paused off the microphone.
     *
     * @return `true` if [WakeService] is currently holding the microphone (`AudioRecord`) at the
     * time of this call, meaning the caller should wait via [awaitWakeMicReleased] before starting
     * STT capture.
     */
    fun setSttPaused(paused: Boolean): Boolean {
        synchronized(lock) {
            _pauseRequested.value = paused
            return _wakeHoldingMic.value
        }
    }

    /**
     * Atomically claims microphone ownership for [WakeService] if STT has not requested a pause.
     *
     * @return `true` if ownership was acquired (`wakeHoldingMic` is now `true`), `false` if STT
     * currently owns/requested the microphone.
     */
    fun tryAcquireWakeMic(): Boolean {
        synchronized(lock) {
            if (_pauseRequested.value) {
                return false
            }
            _wakeHoldingMic.value = true
            return true
        }
    }

    /**
     * Releases [WakeService]'s microphone ownership after its `AudioRecord` has been stopped and
     * released.
     */
    fun releaseWakeMic() {
        synchronized(lock) {
            _wakeHoldingMic.value = false
        }
    }

    /**
     * Suspends until [WakeService] releases its `AudioRecord`, or until [timeoutMillis] elapses.
     *
     * @return `true` if the microphone was released within the timeout, `false` on timeout.
     */
    suspend fun awaitWakeMicReleased(timeoutMillis: Long = DEFAULT_RELEASE_TIMEOUT_MILLIS): Boolean {
        if (!_wakeHoldingMic.value) {
            return true
        }
        return withTimeoutOrNull(timeoutMillis) {
            _wakeHoldingMic.first { !it }
            true
        } ?: false
    }

    companion object {
        const val DEFAULT_RELEASE_TIMEOUT_MILLIS = 2000L
    }
}
