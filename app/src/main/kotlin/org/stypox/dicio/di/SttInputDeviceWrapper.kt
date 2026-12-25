package org.stypox.dicio.di

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Log
import androidx.datastore.core.DataStore
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.stypox.dicio.R
import org.stypox.dicio.io.input.InputEvent
import org.stypox.dicio.io.input.SttInputDevice
import org.stypox.dicio.io.input.SttState
import org.stypox.dicio.io.input.external_popup.ExternalPopupInputDevice
import org.stypox.dicio.io.input.vosk.VoskInputDevice
import org.stypox.dicio.settings.datastore.InputDevice
import org.stypox.dicio.settings.datastore.InputDevice.INPUT_DEVICE_EXTERNAL_POPUP
import org.stypox.dicio.settings.datastore.InputDevice.INPUT_DEVICE_NOTHING
import org.stypox.dicio.settings.datastore.InputDevice.INPUT_DEVICE_UNSET
import org.stypox.dicio.settings.datastore.InputDevice.INPUT_DEVICE_VOSK
import org.stypox.dicio.settings.datastore.InputDevice.UNRECOGNIZED
import org.stypox.dicio.settings.datastore.SttPlaySound
import org.stypox.dicio.settings.datastore.UserSettings
import org.stypox.dicio.util.distinctUntilChangedBlockingFirst
import org.stypox.dicio.util.toStateFlowDistinctBlockingFirst


interface SttInputDeviceWrapper {
    val uiState: StateFlow<SttState?>

    fun tryLoad(thenStartListeningEventListener: ((InputEvent) -> Unit)?): Boolean

    fun stopListening()

    fun onClick(eventListener: (InputEvent) -> Unit)

    fun reinitializeToReleaseResources()
}

class SttInputDeviceWrapperImpl(
    @param:ApplicationContext private val appContext: Context,
    dataStore: DataStore<UserSettings>,
    private val localeManager: LocaleManager,
    private val okHttpClient: OkHttpClient,
    private val activityForResultManager: ActivityForResultManager,
    private val wakeMicCoordinator: WakeMicCoordinator,
) : SttInputDeviceWrapper {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private var inputDeviceSetting: InputDevice
    private var sttPlaySoundSetting: SttPlaySound
    private val silencesBeforeStop: StateFlow<Int>
    private var sttInputDevice: SttInputDevice?

    // null means that the user has not enabled any STT input device
    private val _uiState: MutableStateFlow<SttState?> = MutableStateFlow(null)
    override val uiState: StateFlow<SttState?> = _uiState
    private var uiStateJob: Job? = null

    private val pendingStartCount = AtomicInteger(0)
    private val startLock = Any()
    private var pendingStartJob: Job? = null


    init {
        // Run blocking, because the data store is always available right away since LocaleManager
        // also initializes in a blocking way from the same data store.
        val (firstSettings, nextSettingsFlow) = dataStore.data
            .map { Pair(it.inputDevice, it.sttPlaySound) }
            .distinctUntilChangedBlockingFirst()

        inputDeviceSetting = firstSettings.first
        sttPlaySoundSetting = firstSettings.second
        silencesBeforeStop = dataStore.data.map(SttInputDevice::getSttSilenceDurationOrDefault)
            .toStateFlowDistinctBlockingFirst(scope)
        sttInputDevice = buildInputDevice(inputDeviceSetting)
        scope.launch {
            restartUiStateJob()
        }

        scope.launch {
            nextSettingsFlow.collect { (inputDevice, sttPlaySound) ->
                sttPlaySoundSetting = sttPlaySound
                if (inputDeviceSetting != inputDevice) {
                    changeInputDeviceTo(inputDevice)
                }
            }
        }
    }

    private suspend fun changeInputDeviceTo(setting: InputDevice) {
        synchronized(startLock) {
            pendingStartJob?.cancel()
            pendingStartJob = null
        }
        val prevSttInputDevice = sttInputDevice
        inputDeviceSetting = setting
        sttInputDevice = buildInputDevice(setting)
        prevSttInputDevice?.destroy()
        restartUiStateJob()
        updateWakePause()
    }

    private fun buildInputDevice(setting: InputDevice): SttInputDevice? {
        return when (setting) {
            UNRECOGNIZED,
            INPUT_DEVICE_UNSET,
            INPUT_DEVICE_VOSK -> VoskInputDevice(appContext, okHttpClient, localeManager, silencesBeforeStop)
            INPUT_DEVICE_EXTERNAL_POPUP ->
                ExternalPopupInputDevice(appContext, activityForResultManager, localeManager)
            INPUT_DEVICE_NOTHING -> null
        }
    }

    private suspend fun restartUiStateJob() {
        uiStateJob?.cancel()
        val newSttInputDevice = sttInputDevice
        if (newSttInputDevice == null) {
            uiStateJob = null
            _uiState.emit(null)
            updateWakePause()
        } else {
            uiStateJob = scope.launch {
                newSttInputDevice.uiState.collect {
                    _uiState.emit(it)
                    updateWakePause()
                    if (it == SttState.Listening) {
                        playSound(R.raw.listening_sound)
                    }
                }
            }
        }
    }

    private var lastShouldPause: Boolean? = null

    private fun updateWakePause(): Boolean {
        val sttState = sttInputDevice?.uiState?.value
        val shouldPause = pendingStartCount.get() > 0 ||
            (sttState?.requiresMicrophone() == true)
        if (lastShouldPause != shouldPause) {
            lastShouldPause = shouldPause
            Log.d(TAG, "updateWakePause: shouldPause=$shouldPause (pending=${pendingStartCount.get()}, sttState=$sttState)")
        }
        return wakeMicCoordinator.setSttPaused(shouldPause)
    }

    private fun SttState.requiresMicrophone(): Boolean = when (this) {
        SttState.Listening,
        SttState.WaitingForResult -> true
        is SttState.Loading -> thenStartListening
        else -> false
    }

    private fun playSound(resid: Int) {
        val attributes = AudioAttributes.Builder()
            .setUsage(
                when (sttPlaySoundSetting) {
                    SttPlaySound.UNRECOGNIZED,
                    SttPlaySound.STT_PLAY_SOUND_UNSET,
                    SttPlaySound.STT_PLAY_SOUND_NOTIFICATION -> AudioAttributes.USAGE_NOTIFICATION
                    SttPlaySound.STT_PLAY_SOUND_ALARM -> AudioAttributes.USAGE_ALARM
                    SttPlaySound.STT_PLAY_SOUND_MEDIA -> AudioAttributes.USAGE_MEDIA
                    SttPlaySound.STT_PLAY_SOUND_NONE -> return // do not play any sound
                }
            )
            .build()
        try {
            val mediaPlayer = MediaPlayer.create(appContext, resid, attributes, 0)
            if (mediaPlayer == null) {
                Log.w(TAG, "MediaPlayer.create returned null for resid=$resid")
                return
            }
            mediaPlayer.setOnCompletionListener { it.release() }
            mediaPlayer.setOnErrorListener { mp, what, extra ->
                Log.w(TAG, "MediaPlayer error (what=$what, extra=$extra) for resid=$resid")
                mp.release()
                true
            }
            mediaPlayer.setVolume(0.75f, 0.75f)
            mediaPlayer.start()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to play STT sound resid=$resid", t)
        }
    }

    private fun wrapEventListener(eventListener: (InputEvent) -> Unit): (InputEvent) -> Unit = {
        if (it is InputEvent.None) {
            scope.launch {
                playSound(R.raw.listening_no_input_sound)
            }
        }
        eventListener(it)
    }

    override fun tryLoad(thenStartListeningEventListener: ((InputEvent) -> Unit)?): Boolean {
        val device = sttInputDevice ?: return false
        if (thenStartListeningEventListener == null) {
            return device.tryLoad(null)
        }

        val wrappedListener = wrapEventListener(thenStartListeningEventListener)
        pendingStartCount.incrementAndGet()
        val wakeHolding = updateWakePause()
        if (!wakeHolding) {
            return try {
                device.tryLoad(wrappedListener)
            } finally {
                pendingStartCount.decrementAndGet()
                updateWakePause()
            }
        }

        if (!device.canStartListening()) {
            pendingStartCount.decrementAndGet()
            updateWakePause()
            return false
        }

        synchronized(startLock) {
            pendingStartJob?.cancel()
            pendingStartJob = scope.launch {
                try {
                    if (!wakeMicCoordinator.awaitWakeMicReleased()) {
                        Log.w(TAG, "Proceeding with tryLoad after WakeService release timeout")
                    }
                    withContext(Dispatchers.Main.immediate) {
                        sttInputDevice?.takeIf { it === device }?.tryLoad(wrappedListener)
                    }
                } finally {
                    pendingStartCount.decrementAndGet()
                    updateWakePause()
                }
            }
        }
        return true
    }

    override fun stopListening() {
        synchronized(startLock) {
            pendingStartJob?.cancel()
            pendingStartJob = null
        }
        sttInputDevice?.stopListening()
    }

    override fun onClick(eventListener: (InputEvent) -> Unit) {
        val device = sttInputDevice ?: return
        val currentUiState = device.uiState.value
        if (currentUiState == SttState.Listening ||
            (currentUiState is SttState.Loading && currentUiState.thenStartListening)
        ) {
            synchronized(startLock) {
                pendingStartJob?.cancel()
                pendingStartJob = null
            }
            device.onClick(wrapEventListener(eventListener))
            return
        }

        synchronized(startLock) {
            if (pendingStartJob?.isActive == true) {
                pendingStartJob?.cancel()
                pendingStartJob = null
                return
            }

            val wrappedListener = wrapEventListener(eventListener)
            pendingStartCount.incrementAndGet()
            val wakeHolding = updateWakePause()
            if (!wakeHolding) {
                try {
                    device.onClick(wrappedListener)
                } finally {
                    pendingStartCount.decrementAndGet()
                    updateWakePause()
                }
                return
            }

            pendingStartJob = scope.launch {
                try {
                    if (!wakeMicCoordinator.awaitWakeMicReleased()) {
                        Log.w(TAG, "Proceeding with onClick after WakeService release timeout")
                    }
                    withContext(Dispatchers.Main.immediate) {
                        sttInputDevice?.takeIf { it === device }?.onClick(wrappedListener)
                    }
                } finally {
                    pendingStartCount.decrementAndGet()
                    updateWakePause()
                }
            }
        }
    }

    override fun reinitializeToReleaseResources() {
        scope.launch { changeInputDeviceTo(inputDeviceSetting) }
    }

    companion object {
        private const val TAG = "SttInputDeviceWrapper"
    }
}

@Module
@InstallIn(SingletonComponent::class)
class SttInputDeviceWrapperModule {
    @Provides
    @Singleton
    fun provideInputDeviceWrapper(
        @ApplicationContext appContext: Context,
        dataStore: DataStore<UserSettings>,
        localeManager: LocaleManager,
        okHttpClient: OkHttpClient,
        activityForResultManager: ActivityForResultManager,
        wakeMicCoordinator: WakeMicCoordinator,
    ): SttInputDeviceWrapper {
        return SttInputDeviceWrapperImpl(
            appContext,
            dataStore,
            localeManager,
            okHttpClient,
            activityForResultManager,
            wakeMicCoordinator,
        )
    }
}
