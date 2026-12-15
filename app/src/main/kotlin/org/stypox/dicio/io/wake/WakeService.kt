package org.stypox.dicio.io.wake

import android.Manifest.permission.RECORD_AUDIO
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.Intent.FLAG_ACTIVITY_NEW_TASK
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.ContextCompat.getSystemService
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.stypox.dicio.MainActivity
import org.stypox.dicio.MainActivity.Companion.ACTION_WAKE_WORD
import org.stypox.dicio.R
import org.stypox.dicio.di.SttInputDeviceWrapper
import org.stypox.dicio.di.WakeDeviceWrapper
import org.stypox.dicio.di.WakeMicCoordinator
import org.stypox.dicio.eval.SkillEvaluator
import org.stypox.dicio.io.input.SttState
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject

@AndroidEntryPoint
class WakeService : Service() {

    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.Default + job)

    private val listening = AtomicBoolean(false)
    private val listeningFlow = MutableStateFlow(false)

    @Inject
    lateinit var skillEvaluator: SkillEvaluator
    @Inject
    lateinit var sttInputDevice: SttInputDeviceWrapper
    @Inject
    lateinit var wakeDevice: WakeDeviceWrapper
    @Inject
    lateinit var wakeMicCoordinator: WakeMicCoordinator

    private val handler = Handler(Looper.getMainLooper())
    private val releaseSttResourcesRunnable = Runnable {
        if (MainActivity.isCreated <= 0) {
            // if the main activity is neither visible nor in the background,
            // then unload the STT after a while because it would be using resources uselessly
            sttInputDevice.reinitializeToReleaseResources()
        }
    }

    private lateinit var notificationManager: NotificationManager

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(this, NotificationManager::class.java)!!

        scope.launch {
            // Recreate the notification so that it says the correct thing (i.e. there is a
            // different string for the "Hey Dicio" wake word and for a custom one).
            // Ignore the first one (i.e. the current value), which is handled in onStartCommand.
            wakeDevice.isHeyDicio.drop(1).collect { isHeyDicio ->
                createForegroundNotification(isHeyDicio)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_WAKE_SERVICE) {
            listening.set(false)
            listeningFlow.value = false
            return START_NOT_STICKY
        }

        try {
            createForegroundNotification(wakeDevice.isHeyDicio.value)
        } catch (t: Throwable) {
            stopWithMessage("could not create WakeService foreground notification", t)
            return START_NOT_STICKY
        }

        if (listening.getAndSet(true)) {
            return START_STICKY // if we were already listening, do nothing more
        }
        listeningFlow.value = true

        if (ContextCompat.checkSelfPermission(this, RECORD_AUDIO) != PERMISSION_GRANTED) {
            listening.set(false)
            listeningFlow.value = false
            stopWithMessage("Could not start WakeService: microphone permission not granted")
            return START_NOT_STICKY
        }

        when (wakeDevice.state.value) {
            WakeState.NotLoaded,
            WakeState.Loading,
            WakeState.Loaded -> {}
            else -> {
                listening.set(false)
                listeningFlow.value = false
                stopWithMessage("Could not start WakeService: wake word device not ready")
                return START_NOT_STICKY
            }
        }

        isServiceActive.set(true)
        scope.launch {
            try {
                listenForWakeWord()
                stopWithMessage() // exit normally, as the user just stopped the service
            } catch (t: Throwable) {
                stopWithMessage("Cannot continue listening for wake word", t)
            } finally {
                isServiceActive.set(false)
                listening.set(false)
                listeningFlow.value = false
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        isServiceActive.set(false)
        listening.set(false)
        listeningFlow.value = false
        wakeMicCoordinator.releaseWakeMic()
        job.cancel()
        wakeDevice.reinitializeToReleaseResources()
        super.onDestroy()
    }

    private fun stopWithMessage(message: String = "", throwable: Throwable? = null) {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()

        if (throwable != null) {
            Log.e(TAG, message, throwable)
        } else if (message.isNotEmpty()) {
            Log.e(TAG, message)
        }
    }

    private fun createForegroundNotification(isHeyDicio: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                FOREGROUND_NOTIFICATION_CHANNEL_ID,
                getString(R.string.wake_service_label),
                NotificationManager.IMPORTANCE_LOW,
            )
            channel.description = getString(R.string.wake_service_foreground_notification_summary)
            notificationManager.createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(this, FOREGROUND_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_hearing_white)
            .setContentTitle(
                getString(
                    if (isHeyDicio) R.string.wake_service_foreground_notification
                    else R.string.wake_custom_service_foreground_notification
                )
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(NotificationCompat.Action(
                R.drawable.ic_stop_circle_white,
                getString(R.string.stop),
                PendingIntent.getService(
                    this,
                    0,
                    Intent(this, WakeService::class.java)
                        .apply { action = ACTION_STOP_WAKE_SERVICE },
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            ))
            .build()

        startForeground(FOREGROUND_NOTIFICATION_ID, notification)
    }

    private data class RecordLoopResult(
        val wakeWordTriggered: Boolean,
        val audioRecordOk: Boolean,
    )

    private suspend fun listenForWakeWord() {
        var nextWakeWordAllowed = Instant.MIN
        var consecutiveAudioFailures = 0

        while (listening.get()) {
            // Wait until STT no longer needs the microphone (or the service is stopped)
            if (wakeMicCoordinator.pauseRequested.value) {
                Log.d(TAG, "WakeService paused waiting for STT to finish")
            }
            combine(wakeMicCoordinator.pauseRequested, listeningFlow) { paused, isListening ->
                !paused || !isListening
            }.first { it }

            if (!listening.get()) {
                break
            }

            if (ContextCompat.checkSelfPermission(this, RECORD_AUDIO) != PERMISSION_GRANTED) {
                throw SecurityException("Microphone permission revoked while WakeService was running")
            }

            if (!wakeMicCoordinator.tryAcquireWakeMic()) {
                continue
            }

            val result = try {
                wakeDevice.reset()
                recordUntilPauseOrWakeWord(nextWakeWordAllowed)
            } finally {
                wakeMicCoordinator.releaseWakeMic()
            }

            if (result.wakeWordTriggered) {
                nextWakeWordAllowed = Instant.now().plusMillis(WAKE_WORD_BACKOFF_MILLIS)
                consecutiveAudioFailures = 0
                onWakeWordDetected()
            } else if (!result.audioRecordOk && listening.get() && !wakeMicCoordinator.pauseRequested.value) {
                consecutiveAudioFailures += 1
                val retryDelay = (AUDIO_FAILURE_RETRY_DELAY_MILLIS shl minOf(consecutiveAudioFailures - 1, 3))
                    .coerceAtMost(MAX_AUDIO_FAILURE_RETRY_DELAY_MILLIS)
                Log.w(TAG, "AudioRecord unavailable (attempt $consecutiveAudioFailures), retrying in ${retryDelay}ms")
                delay(retryDelay)
            } else {
                consecutiveAudioFailures = 0
            }
        }
    }

    private fun recordUntilPauseOrWakeWord(nextWakeWordAllowed: Instant): RecordLoopResult {
        val minBufferSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = if (minBufferSize > 0) {
            maxOf(MIN_AUDIO_BUFFER_BYTES, minBufferSize)
        } else {
            MIN_AUDIO_BUFFER_BYTES
        }

        @SuppressLint("MissingPermission")
        val ar = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSize,
        )

        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "AudioRecord failed to initialize (state=${ar.state})")
            ar.release()
            return RecordLoopResult(wakeWordTriggered = false, audioRecordOk = false)
        }

        var audio = ShortArray(0)
        try {
            try {
                ar.startRecording()
            } catch (e: IllegalStateException) {
                Log.w(TAG, "AudioRecord.startRecording() failed", e)
                return RecordLoopResult(wakeWordTriggered = false, audioRecordOk = false)
            }

            if (ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                Log.w(TAG, "AudioRecord not in recording state (${ar.recordingState})")
                return RecordLoopResult(wakeWordTriggered = false, audioRecordOk = false)
            }
            Log.d(TAG, "WakeService AudioRecord started")

            var consecutiveZeroReads = 0
            while (listening.get() && !wakeMicCoordinator.pauseRequested.value) {
                val frameSize = wakeDevice.frameSize()
                if (frameSize <= 0) {
                    return RecordLoopResult(wakeWordTriggered = false, audioRecordOk = false)
                }
                if (audio.size != frameSize) {
                    audio = ShortArray(frameSize)
                }

                var offset = 0
                while (offset < audio.size &&
                    listening.get() &&
                    !wakeMicCoordinator.pauseRequested.value
                ) {
                    val read = try {
                        ar.read(audio, offset, audio.size - offset)
                    } catch (e: IllegalStateException) {
                        Log.w(TAG, "AudioRecord.read() threw IllegalStateException", e)
                        return RecordLoopResult(wakeWordTriggered = false, audioRecordOk = false)
                    }
                    if (read < 0) {
                        Log.w(TAG, "AudioRecord.read() returned error code $read")
                        return RecordLoopResult(wakeWordTriggered = false, audioRecordOk = false)
                    } else if (read == 0) {
                        consecutiveZeroReads += 1
                        if (consecutiveZeroReads >= MAX_CONSECUTIVE_ZERO_READS) {
                            Log.w(TAG, "AudioRecord.read() returned 0 $consecutiveZeroReads times, reinitializing")
                            return RecordLoopResult(wakeWordTriggered = false, audioRecordOk = false)
                        }
                        Thread.sleep(10)
                        break
                    }
                    consecutiveZeroReads = 0
                    offset += read
                }

                if (offset < audio.size) {
                    // Interrupted mid-frame by pause/stop or empty read
                    continue
                }

                val wakeWordDetected = wakeDevice.processFrame(audio)
                lastHeard.set(Instant.now())
                if (wakeWordDetected && Instant.now() > nextWakeWordAllowed) {
                    return RecordLoopResult(wakeWordTriggered = true, audioRecordOk = true)
                }
            }

            return RecordLoopResult(wakeWordTriggered = false, audioRecordOk = true)
        } finally {
            try {
                if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    ar.stop()
                }
            } catch (e: IllegalStateException) {
                Log.w(TAG, "AudioRecord.stop() failed", e)
            }
            ar.release()
            Log.d(TAG, "WakeService AudioRecord released")
        }
    }

    private fun onWakeWordDetected() {
        Log.d(TAG, "Wake word detected")

        // Start listening and pass STT events to the skill evaluator.
        // Note that this works even if the MainActivity is opened later!
        val sttStarted = sttInputDevice.tryLoad(skillEvaluator::processInputEvent)

        val intent = Intent(this, MainActivity::class.java).apply {
            action = ACTION_WAKE_WORD
            flags = FLAG_ACTIVITY_NEW_TASK
            if (!sttStarted && sttInputDevice.uiState.value == SttState.Loaded) {
                putExtra(MainActivity.EXTRA_RETRY_START_STT, true)
            }
        }

        // Unload the STT after a while because it would be using RAM uselessly
        handler.removeCallbacks(releaseSttResourcesRunnable)
        handler.postDelayed(releaseSttResourcesRunnable, RELEASE_STT_RESOURCES_MILLIS)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || MainActivity.isInForeground > 0) {
            // start the activity directly on versions prior to Android 10,
            // or if the MainActivity is already running in the foreground
            startActivity(intent)

        } else {
            // Android 10+ does not allow starting activities from the background,
            // so show a full-screen notification instead, which does actually result in starting
            // the activity from the background if the phone is off and Do Not Disturb is not active
            // Maybe we could also use the "Display over other apps" permission?

            val channel = NotificationChannel(
                TRIGGERED_NOTIFICATION_CHANNEL_ID,
                getString(R.string.wake_service_triggered_notification),
                NotificationManager.IMPORTANCE_HIGH
            )
            channel.description = getString(R.string.wake_service_triggered_notification_summary)
            notificationManager.createNotificationChannel(channel)

            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val notification = NotificationCompat.Builder(this, TRIGGERED_NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_hearing_white)
                .setContentTitle(getString(R.string.wake_service_triggered_notification))
                .setStyle(NotificationCompat.BigTextStyle().bigText(
                    getString(R.string.wake_service_triggered_notification_summary)))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setFullScreenIntent(pendingIntent, true)
                .build()

            notificationManager.cancel(TRIGGERED_NOTIFICATION_ID)
            notificationManager.notify(TRIGGERED_NOTIFICATION_ID, notification)
        }
    }

    companion object {
        /**
         * Starting from Android 11, it is not possible to start a foreground service
         * that accesses the microphone from a BOOT_COMPLETED broadcast. So we show a
         * notification instead, which starts the foreground service when clicked.
         * https://developer.android.com/about/versions/15/behavior-changes-15#fgs-boot-completed
         */
        @RequiresApi(Build.VERSION_CODES.R)
        fun createNotificationToStartLater(context: Context) {
            val notificationManager = getSystemService(context, NotificationManager::class.java)
                ?: return

            val channel = NotificationChannel(
                START_NOTIFICATION_CHANNEL_ID,
                context.getString(R.string.wake_service_start_notification),
                NotificationManager.IMPORTANCE_DEFAULT
            )
            channel.description = context.getString(R.string.wake_service_start_notification_summary)
            notificationManager.createNotificationChannel(channel)

            val pendingIntent = PendingIntent.getForegroundService(
                context,
                0,
                Intent(context, WakeService::class.java),
                PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, START_NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_hearing_white)
                .setContentTitle(context.getString(R.string.wake_service_start_notification))
                .setStyle(NotificationCompat.BigTextStyle().bigText(
                    context.getString(R.string.wake_service_start_notification_summary)))
                .setOngoing(false)
                .setShowWhen(false)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            notificationManager.notify(START_NOTIFICATION_ID, notification)
        }

        /**
         * Start the service. Call this only from a foreground part of the app (e.g. the main
         * activity), or from BOOT_COMPLETED only before Android 11. For BOOT_COMPLETED on Android
         * 11+ use [createNotificationToStartLater] instead.
         */
        fun start(context: Context) {
            Log.d(TAG, "WakeService.start() called from ${Throwable().stackTrace[1]}")
            val intent = Intent(context, WakeService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            try {
                context.startService(Intent(context, WakeService::class.java)
                    .apply { action = ACTION_STOP_WAKE_SERVICE })
            } catch (_: IllegalStateException) {
                // Must not have been running. No problem with that.
            }
        }

        // Consider the service running while active (even if paused for STT) or recently heard.
        fun isRunning(): Boolean =
            isServiceActive.get() || lastHeard.get()?.isAfter(Instant.now().minusMillis(500)) == true

        /**
         * On Android 10+ cancels any notification telling the user that the Dicio wake word was
         * triggered, which is not needed anymore after the main activity starts.
         */
        fun cancelTriggeredNotification(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                getSystemService(context, NotificationManager::class.java)
                    ?.cancel(TRIGGERED_NOTIFICATION_ID)
            }
        }

        private val isServiceActive = AtomicBoolean(false)
        private val lastHeard = AtomicReference<Instant>()

        private val TAG = WakeService::class.simpleName
        private const val SAMPLE_RATE_HZ = 16000
        private const val MIN_AUDIO_BUFFER_BYTES = 6400
        private const val MAX_CONSECUTIVE_ZERO_READS = 20
        private const val AUDIO_FAILURE_RETRY_DELAY_MILLIS = 500L
        private const val MAX_AUDIO_FAILURE_RETRY_DELAY_MILLIS = 4000L
        private const val FOREGROUND_NOTIFICATION_CHANNEL_ID =
            "org.stypox.dicio.io.wake.WakeService.FOREGROUND"
        private const val START_NOTIFICATION_CHANNEL_ID =
            "org.stypox.dicio.io.wake.WakeService.START"
        private const val TRIGGERED_NOTIFICATION_CHANNEL_ID =
            "org.stypox.dicio.io.wake.WakeService.TRIGGERED"
        private const val FOREGROUND_NOTIFICATION_ID = 19803672
        private const val START_NOTIFICATION_ID = 48019274
        private const val TRIGGERED_NOTIFICATION_ID = 601398647
        private const val WAKE_WORD_BACKOFF_MILLIS = 4000L
        private const val ACTION_STOP_WAKE_SERVICE =
            "org.stypox.dicio.io.wake.WakeService.ACTION_STOP"
        private const val RELEASE_STT_RESOURCES_MILLIS = 1000L * 60 * 5 // 5 minutes
    }
}
