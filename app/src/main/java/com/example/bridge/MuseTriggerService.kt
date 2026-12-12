package com.example.bridge

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothHeadset
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioTrack
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import android.Manifest
import com.example.MainActivity
import com.example.R
import com.example.data.GestureAction
import com.example.data.MuseBridgePreferences
import com.example.data.MuseBridgeSettings
import com.example.data.TargetAssistant
import com.example.meetings.MeetingRecordingMode
import com.example.meetings.MeetingSessionController
import com.example.meetings.MeetingTriggerOrigin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MuseTriggerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var preferences: MuseBridgePreferences
    private lateinit var audioManager: AudioManager
    private var mediaSession: MediaSession? = null
    private var currentSettings: MuseBridgeSettings = MuseBridgeSettings()
    private var lastRawKeyHandledMs: Long = 0L
    private var hfpAudioConnectedAtMs: Long = 0L
    private var scoAudioConnectedAtMs: Long = 0L
    private var audioStateReceiverRegistered: Boolean = false
    private var commDeviceListener: AudioManager.OnCommunicationDeviceChangedListener? = null
    private var modeChangedListener: AudioManager.OnModeChangedListener? = null
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    private var reclaimFocusJob: Job? = null
    private var externalMusicWatcherJob: Job? = null
    private var postCallMusicWatcherJob: Job? = null
    private var pendingDoubleTapJob: Job? = null
    private var lastMediaNextPressAtMs: Long = 0L
    private var heldMediaFocusRequest: AudioFocusRequest? = null
    @Volatile
    private var hasHeldMediaFocus: Boolean = false
    @Volatile
    private var isYieldedToMusic: Boolean = false
    @Volatile
    private var postCallYieldUntilMs: Long = 0L
    @Volatile
    private var lastCallEndedAtMs: Long = 0L
    private var externalMediaWasPlaying: Boolean = false
    private var lastAutoReclaimAtMs: Long = 0L
    private var lastSingleTapPassThroughMs: Long = 0L
    @Volatile
    private var isSelfPrimingAudio: Boolean = false
    private var firstVolumeSwipeDownAtMs: Long = 0L
    private var firstVolumeSwipeStream: Int = -1
    private var firstVolumeSwipeNewVol: Int = -1
    private var lastSameVolEventAtMs: Long = 0L
    private var lastSameVolStream: Int = -1
    private var lastSameVolValue: Int = -1
    private var lastProcessedVolAtMs: Long = 0L
    private var lastProcessedVolStream: Int = -1
    private var lastProcessedVolValue: Int = -1
    private var ignoreVolumeEventsUntilMs: Long = 0L
    private var selfNudgeStream: Int = -1
    private var selfNudgeTargetVol: Int = -1
    private var selfNudgeExpiresAtMs: Long = 0L
    private var floorRestoreJob: Job? = null
    private var volumeSettingsObserver: ContentObserver? = null
    private var swipeWindowWakeLock: PowerManager.WakeLock? = null
    private val preSwipeVolumes = LinkedHashMap<Int, Int>()
    private val lastKnownStreamVolumes = LinkedHashMap<Int, Int>()

    private val mediaAudioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (ToolkitSoundEffects.isChimeAudioActive()) {
                    return@OnAudioFocusChangeListener
                }
                hasHeldMediaFocus = false
                if (!isSelfPrimingAudio &&
                    !isActiveMuseCall() &&
                    BridgeRuntimeState.getActivePendingAction() == PendingAccessibilityAction.NONE
                ) {
                    // Immediately yield STATE_PLAYING so the active music player owns transport buttons while playing
                    mediaSession?.setPlaybackState(buildPlaybackState(PlaybackState.STATE_PAUSED))
                    onExternalMediaStartedPlaying()
                }
            }
        }
    }

    private val inCallBluetoothAudioReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val now = SystemClock.elapsedRealtime()
            when (intent?.action) {
                BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED -> {
                    val state = intent.getIntExtra(
                        BluetoothHeadset.EXTRA_STATE,
                        BluetoothHeadset.STATE_AUDIO_DISCONNECTED
                    )
                    val prevState = intent.getIntExtra(
                        BluetoothHeadset.EXTRA_PREVIOUS_STATE,
                        BluetoothHeadset.STATE_AUDIO_DISCONNECTED
                    )
                    when (state) {
                        BluetoothHeadset.STATE_AUDIO_CONNECTED -> {
                            hfpAudioConnectedAtMs = now
                            if (isActiveMuseCall()) {
                                BridgeRuntimeState.addLog(
                                    title = "In-Call HFP Audio",
                                    detail = "Glasses HFP audio link connected",
                                    severity = LogSeverity.INFO
                                )
                            }
                        }
                        BluetoothHeadset.STATE_AUDIO_DISCONNECTED -> {
                            val connectedDurationMs = if (hfpAudioConnectedAtMs > 0L) {
                                now - hfpAudioConnectedAtMs
                            } else {
                                0L
                            }
                            val wasConnected = prevState == BluetoothHeadset.STATE_AUDIO_CONNECTED ||
                                hfpAudioConnectedAtMs > 0L
                            hfpAudioConnectedAtMs = 0L
                            if (wasConnected) {
                                handlePossibleGlassesHfpHangUp(
                                    sourceDetail = "HFP audio disconnected after ${connectedDurationMs / 1000}s",
                                    connectedDurationMs = connectedDurationMs,
                                    now = now
                                )
                            }
                        }
                    }
                }

                AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED -> {
                    val state = intent.getIntExtra(
                        AudioManager.EXTRA_SCO_AUDIO_STATE,
                        AudioManager.SCO_AUDIO_STATE_DISCONNECTED
                    )
                    val prevState = intent.getIntExtra(
                        AudioManager.EXTRA_SCO_AUDIO_PREVIOUS_STATE,
                        AudioManager.SCO_AUDIO_STATE_DISCONNECTED
                    )
                    when (state) {
                        AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                            scoAudioConnectedAtMs = now
                        }
                        AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> {
                            val connectedDurationMs = if (scoAudioConnectedAtMs > 0L) {
                                now - scoAudioConnectedAtMs
                            } else {
                                0L
                            }
                            val wasConnected = prevState == AudioManager.SCO_AUDIO_STATE_CONNECTED ||
                                scoAudioConnectedAtMs > 0L
                            scoAudioConnectedAtMs = 0L
                            if (wasConnected) {
                                handlePossibleGlassesHfpHangUp(
                                    sourceDetail = "SCO audio disconnected after ${connectedDurationMs / 1000}s",
                                    connectedDurationMs = connectedDurationMs,
                                    now = now
                                )
                            }
                        }
                    }
                }

                ACTION_VOLUME_CHANGED -> {
                    handleInCallVolumeChanged(intent, now)
                }

                ACTION_STREAM_MUTE_CHANGED -> {
                    val streamType = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
                    val isMuted = intent.getBooleanExtra(EXTRA_STREAM_VOLUME_MUTED, false)
                    val isSupportedStream = streamType in WATCHED_VOLUME_STREAMS || streamType == STREAM_ASSISTANT
                    if (isSupportedStream && isMuted) {
                        val prevVol = lastKnownStreamVolumes[streamType] ?: 1
                        processVolumeStep(
                            streamType = streamType,
                            prevVol = prevVol,
                            newVol = 0,
                            now = now,
                            fromObserver = false
                        )
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        preferences = MuseBridgePreferences(applicationContext)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        createNotificationChannel()
        setupMediaSession()
        registerInCallAudioMonitors()
        ToolkitSoundEffects.warmUpVocalCues(applicationContext)

        serviceScope.launch {
            preferences.settingsFlow.collectLatest { settings ->
                val gesturesChanged = settings.doubleTapAction != currentSettings.doubleTapAction ||
                    settings.tripleTapAction != currentSettings.tripleTapAction ||
                    settings.doubleDoubleTapAction != currentSettings.doubleDoubleTapAction ||
                    settings.doubleDoubleTapDebounceMs != currentSettings.doubleDoubleTapDebounceMs
                currentSettings = settings
                updateMediaSessionMetadata(settings)
                if (gesturesChanged) {
                    mediaSession?.let { session ->
                        val state = if (hasHeldMediaFocus && settings.autoReclaimMediaFocus) {
                            PlaybackState.STATE_PLAYING
                        } else {
                            PlaybackState.STATE_PAUSED
                        }
                        session.setPlaybackState(buildPlaybackState(state))
                    }
                }
                if (BridgeRuntimeState.isServiceRunning.value) {
                    updateNotification(settings)
                    if (!settings.keepMusicFocusedAfterHangUp && postCallYieldUntilMs == Long.MAX_VALUE) {
                        postCallYieldUntilMs = 0L
                        postCallMusicWatcherJob?.cancel()
                        postCallMusicWatcherJob = null
                        if (!audioManager.isMusicActive && !isActiveMuseCall()) {
                            isYieldedToMusic = false
                            scheduleMediaFocusReclaim()
                        }
                    } else if (gesturesChanged && settings.requiresMediaSession && settings.primeSilentAudio) {
                        primeSilentAudioSession()
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                BridgeRuntimeState.addLog(
                    title = "Bridge Stopped",
                    detail = "Foreground hardware listener paused by user",
                    severity = LogSeverity.INFO
                )
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_TRIGGER_NOW -> {
                val target = currentSettings.defaultTargetAction.toTargetAssistant()
                if (target != null) {
                    MuseTriggerController.handleTrigger(
                        context = applicationContext,
                        source = TriggerSource.NOTIFICATION_ACTION,
                        settings = currentSettings,
                        targetAssistant = target
                    )
                } else {
                    BridgeRuntimeState.addLog(
                        title = "Default Target is None",
                        detail = "Select Muse Call, Gemini Live, Google Meet, or Meeting Notes in Settings",
                        severity = LogSeverity.INFO
                    )
                }
                return START_STICKY
            }

            ACTION_PRIME_SESSION -> {
                if (currentSettings.primeSilentAudio) {
                    primeSilentAudioSession()
                }
                return START_STICKY
            }

            ACTION_START_MEETING_PROJECTION -> {
                instance = this
                val resultCode = intent.getIntExtra(EXTRA_PROJECTION_RESULT_CODE, 0)
                val projectionData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
                }
                val mode = MeetingRecordingMode.fromWire(intent.getStringExtra(EXTRA_RECORDING_MODE))
                val origin = MeetingTriggerOrigin.fromWire(intent.getStringExtra(EXTRA_TRIGGER_ORIGIN))

                // Android 14+ requires foreground service with mediaProjection type BEFORE getMediaProjection()
                startForegroundSafely(
                    settings = currentSettings,
                    includeMicrophone = true,
                    includeMediaProjection = true
                )
                BridgeRuntimeState.setServiceRunning(true)
                ensureMediaSession()

                if (projectionData != null) {
                    MeetingSessionController.startDualStreamRecordingAfterFgsReady(
                        context = applicationContext,
                        mode = mode,
                        resultCode = resultCode,
                        projectionData = projectionData,
                        origin = origin
                    )
                } else {
                    startForegroundSafely(currentSettings, includeMicrophone = false, includeMediaProjection = false)
                }
                return START_STICKY
            }
        }

        instance = this
        startForegroundSafely(currentSettings)
        BridgeRuntimeState.setServiceRunning(true)

        if (currentSettings.requiresMediaSession && currentSettings.primeSilentAudio) {
            if (audioManager.isMusicActive) {
                onExternalMediaStartedPlaying()
            } else {
                ensureMediaSession()
                primeSilentAudioSession()
            }
        } else {
            ensureMediaSession()
        }

        BridgeRuntimeState.addLog(
            title = "Bridge Listener Active",
            detail = "Monitoring ${currentSettings.gestureSummaryBadge} via MediaSession",
            severity = LogSeverity.SUCCESS
        )

        return START_STICKY
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        pendingDoubleTapJob?.cancel()
        pendingDoubleTapJob = null
        abandonHeldMediaFocus()
        unregisterInCallAudioMonitors()
        BridgeRuntimeState.setServiceRunning(false)
        releaseMediaSession()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundSafely(
        settings: MuseBridgeSettings,
        includeMicrophone: Boolean = false,
        includeMediaProjection: Boolean = false
    ) {
        val notification = buildNotification(settings, isRecordingMeeting = includeMicrophone || includeMediaProjection)
        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val foregroundType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            if (includeMicrophone && hasMicPerm) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (includeMediaProjection) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            types
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (includeMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            }
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, foregroundType)
        }.onFailure {
            // Fallback to mediaPlayback (+ mediaProjection if requested) if OEM restricts microphone upgrade
            val fallbackType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (includeMediaProjection) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                }
            } else {
                0
            }
            runCatching {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fallbackType)
            }.onFailure {
                val minimalType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                } else {
                    0
                }
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, minimalType)
            }
        }
    }

    private fun ensureMediaSession(): MediaSession {
        mediaSession?.let { existing ->
            existing.isActive = true
            return existing
        }
        return setupMediaSession()
    }

    private fun releaseMediaSession() {
        mediaSession?.let { session ->
            runCatching {
                session.setCallback(null)
                session.setPlaybackState(buildPlaybackState(PlaybackState.STATE_NONE))
                session.isActive = false
                session.release()
            }
        }
        mediaSession = null
    }

    private fun setupMediaSession(): MediaSession {
        val session = MediaSession(this, "MuseBridgeMediaSession")
        session.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                } ?: return false

                val isLongPress = keyEvent.isLongPress ||
                    (keyEvent.flags and KeyEvent.FLAG_LONG_PRESS) != 0

                // Capture explicit long-press hold on HEADSETHOOK or PLAY_PAUSE for Slot 4,
                // while leaving short Single-Tap Play/Pause completely unconsumed for phone media.
                when (keyEvent.keyCode) {
                    KeyEvent.KEYCODE_MEDIA_PLAY,
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> return false

                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                        if (isLongPress) {
                            return handleHoldAssistKeyImmediate()
                        }
                        return false
                    }

                    KeyEvent.KEYCODE_HEADSETHOOK -> {
                        if (isLongPress || (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount > 0)) {
                            return handleHoldAssistKeyImmediate()
                        }
                        return false
                    }
                }

                if (keyEvent.action != KeyEvent.ACTION_DOWN || keyEvent.repeatCount > 0) {
                    return keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_NEXT ||
                        keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS
                }

                return when (keyEvent.keyCode) {
                    KeyEvent.KEYCODE_MEDIA_NEXT -> handleMediaNextWithComboDebounce()
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> handleMediaPreviousImmediate()
                    KeyEvent.KEYCODE_ASSIST,
                    KeyEvent.KEYCODE_VOICE_ASSIST,
                    KeyEvent.KEYCODE_SEARCH -> handleHoldAssistKeyImmediate()
                    else -> {
                        val handled = dispatchKeyCode(keyEvent.keyCode)
                        if (!handled) {
                            BridgeRuntimeState.addLog(
                                title = "Observed Media Key",
                                detail = "${KeyEvent.keyCodeToString(keyEvent.keyCode)} (flags=${keyEvent.flags})",
                                severity = LogSeverity.INFO
                            )
                        }
                        handled
                    }
                }
            }

            override fun onPlay() {
                // Single-tap Play/Pause is intentionally left unconsumed for phone media playback.
                if (!isActiveMuseCall()) {
                    passThroughPlayToExternalMusic()
                }
            }

            override fun onPause() {
                // Single-tap Play/Pause is intentionally left unconsumed for phone media playback.
                if (!isActiveMuseCall()) {
                    passThroughPlayToExternalMusic()
                }
            }

            override fun onStop() {
                if (isActiveMuseCall()) {
                    BridgeRuntimeState.addLog(
                        title = "In-Call Media Callback",
                        detail = "Ignored onStop() · double-swipe back to end active session",
                        severity = LogSeverity.INFO
                    )
                }
            }

            override fun onSkipToNext() {
                handleMediaNextWithComboDebounce()
            }

            override fun onSkipToPrevious() {
                handleMediaPreviousImmediate()
            }

            override fun onPlayFromSearch(query: String?, extras: Bundle?) {
                handleHoldAssistKeyImmediate()
            }

            override fun onPrepareFromSearch(query: String?, extras: Bundle?) {
                handleHoldAssistKeyImmediate()
            }
        })

        session.setPlaybackState(buildPlaybackState(PlaybackState.STATE_PAUSED))
        session.isActive = true
        mediaSession = session
        updateMediaSessionMetadata(currentSettings)
        return session
    }

    private fun buildPlaybackState(state: Int): PlaybackState {
        // Advertise only Skip Next (Double-Tap / 2x2 Combo), Skip Previous (Triple-Tap), and Stop.
        // Play and Play/Pause are deliberately omitted so Single-Tap stays unconsumed for media apps.
        val actions = PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_STOP
        return PlaybackState.Builder()
            .setActions(actions)
            .setState(state, 0L, if (state == PlaybackState.STATE_PLAYING) 1f else 0f)
            .build()
    }

    private fun updateMediaSessionMetadata(settings: MuseBridgeSettings) {
        val title = if (MeetingSessionController.isRecording) {
            "Recording Meeting Notes"
        } else {
            "AI Glasses Toolkit Ready"
        }
        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, settings.gestureSummaryBadge)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, 60_000L)
            .build()
        mediaSession?.setMetadata(metadata)
    }

    private fun resolveActiveCallTarget(): TargetAssistant {
        if (MeetingSessionController.isRecording) {
            return TargetAssistant.MEETING_NOTES
        }
        val a11yTarget = MuseCallAccessibilityService.getInstance()?.detectActiveLiveCallTarget()
        if (a11yTarget != null) return a11yTarget
        if (MuseMediaListenerService.isGeminiLiveNotificationActive()) {
            return TargetAssistant.GEMINI_LIVE
        }
        if (MuseMediaListenerService.isGoogleMeetNotificationActive()) {
            return TargetAssistant.GOOGLE_MEET
        }
        return BridgeRuntimeState.activeCallTarget.value ?: currentSettings.defaultTargetAssistant
    }

    private fun isActiveMuseCall(): Boolean {
        if (MeetingSessionController.isRecording) {
            if (!BridgeRuntimeState.isCallSessionActive.value ||
                BridgeRuntimeState.activeCallTarget.value != TargetAssistant.MEETING_NOTES
            ) {
                BridgeRuntimeState.setCallSessionActive(true, TargetAssistant.MEETING_NOTES)
            }
            return true
        }
        val a11y = MuseCallAccessibilityService.getInstance()
        val detectedTarget = a11y?.detectActiveLiveCallTarget()
        if (detectedTarget != null) {
            if (!BridgeRuntimeState.isCallSessionActive.value ||
                BridgeRuntimeState.activeCallTarget.value != detectedTarget
            ) {
                BridgeRuntimeState.setCallSessionActive(true, detectedTarget)
            }
            return true
        }
        if (MuseMediaListenerService.isGeminiLiveNotificationActive()) {
            val currentTarget = BridgeRuntimeState.activeCallTarget.value
            if (!BridgeRuntimeState.isCallSessionActive.value ||
                currentTarget?.isGeminiLiveFamily != true
            ) {
                BridgeRuntimeState.setCallSessionActive(
                    true,
                    if (currentTarget == TargetAssistant.GEMINI_LIVE_CAMERA) {
                        TargetAssistant.GEMINI_LIVE_CAMERA
                    } else {
                        TargetAssistant.GEMINI_LIVE
                    }
                )
            }
            return true
        }
        if (MuseMediaListenerService.isGoogleMeetNotificationActive()) {
            if (!BridgeRuntimeState.isCallSessionActive.value ||
                BridgeRuntimeState.activeCallTarget.value != TargetAssistant.GOOGLE_MEET
            ) {
                BridgeRuntimeState.setCallSessionActive(true, TargetAssistant.GOOGLE_MEET)
            }
            return true
        }
        if (!BridgeRuntimeState.isCallSessionActive.value) {
            return false
        }

        val activeTarget = BridgeRuntimeState.activeCallTarget.value ?: TargetAssistant.MUSE
        if (activeTarget == TargetAssistant.MEETING_NOTES) {
            // Recording already stopped above; clear stale state
            clearStaleCallSessionAndReclaimIfIdle()
            return false
        }

        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val isLocked = keyguardManager.isKeyguardLocked
        val now = SystemClock.elapsedRealtime()
        val callAgeMs = if (BridgeRuntimeState.callSessionStartedAtMs > 0L) {
            now - BridgeRuntimeState.callSessionStartedAtMs
        } else {
            Long.MAX_VALUE
        }

        // If unlocked and the active assistant is clearly back on its idle chat/home screen,
        // self-heal stale call state so gesture triggers and music focus reclaim work cleanly.
        if (!isLocked) {
            val isBackOnIdleChat = when (activeTarget) {
                TargetAssistant.MUSE -> a11y?.isChatScreenStartCallVisible() == true
                TargetAssistant.GEMINI_LIVE,
                TargetAssistant.GEMINI_LIVE_CAMERA -> a11y?.isGeminiChatScreenIdleVisible() == true
                TargetAssistant.GOOGLE_MEET -> a11y?.isGoogleMeetHomeScreenIdleVisible() == true
                TargetAssistant.MEETING_NOTES -> false
            }
            if (isBackOnIdleChat) {
                if (callAgeMs >= STALE_CALL_CHAT_SCREEN_GRACE_MS) {
                    clearStaleCallSessionAndReclaimIfIdle()
                }
                return false
            }
        }

        val voipAudioActive = BluetoothGlassesMonitor.isVoiceAudioMode(audioManager) ||
            BluetoothGlassesMonitor.isScoAudioActive(audioManager)

        if (activeTarget.isGeminiLiveFamily) {
            // Gemini Live frequently uses assistant/media playback or mic capture with MODE_NORMAL
            // rather than VoIP MODE_IN_COMMUNICATION/SCO, so check recording & Gemini window too.
            val recordingActive = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                runCatching { audioManager.activeRecordingConfigurations.isNotEmpty() }.getOrDefault(false)
            val geminiSignalActive = voipAudioActive ||
                recordingActive ||
                audioManager.isMusicActive ||
                a11y?.isInGeminiWindow() == true
            val geminiNoSignalGraceMs = if (isLocked) {
                STALE_GEMINI_LOCKED_NO_AUDIO_GRACE_MS
            } else {
                STALE_GEMINI_NO_AUDIO_GRACE_MS
            }
            if (!geminiSignalActive && callAgeMs >= geminiNoSignalGraceMs) {
                clearStaleCallSessionAndReclaimIfIdle()
                return false
            }
            return true
        }

        if (activeTarget == TargetAssistant.GOOGLE_MEET) {
            val recordingActive = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                runCatching { audioManager.activeRecordingConfigurations.isNotEmpty() }.getOrDefault(false)
            val meetSignalActive = voipAudioActive ||
                recordingActive ||
                a11y?.isInGoogleMeetWindow() == true
            val meetNoSignalGraceMs = if (isLocked) {
                STALE_CALL_LOCKED_NO_AUDIO_GRACE_MS
            } else {
                STALE_CALL_NO_AUDIO_GRACE_MS
            }
            if (!meetSignalActive && callAgeMs >= meetNoSignalGraceMs) {
                clearStaleCallSessionAndReclaimIfIdle()
                return false
            }
            return true
        }

        // During a real Meta Muse call (even locked or backgrounded), VoIP audio (MODE_IN_COMMUNICATION / SCO)
        // is normally active. On lock screen, allow a longer grace window (15s) or active media stream so we don't
        // prematurely clear a live call before the user double-swipes to hang up.
        val noAudioGraceMs = if (isLocked) {
            STALE_CALL_LOCKED_NO_AUDIO_GRACE_MS
        } else {
            STALE_CALL_NO_AUDIO_GRACE_MS
        }
        val anyCallOrMediaAudioActive = voipAudioActive || (isLocked && audioManager.isMusicActive)
        if (!anyCallOrMediaAudioActive && callAgeMs >= noAudioGraceMs) {
            clearStaleCallSessionAndReclaimIfIdle()
            return false
        }

        return true
    }

    private fun clearStaleCallSessionAndReclaimIfIdle() {
        BridgeRuntimeState.setCallSessionActive(false)
        handleCallEndedForMediaFocus(yieldToMusicFirst = false)
    }

    private fun handleCallEndedForMediaFocus(yieldToMusicFirst: Boolean = true) {
        if (!BridgeRuntimeState.isServiceRunning.value) return

        if (!yieldToMusicFirst) {
            if (audioManager.isMusicActive) {
                postCallYieldUntilMs = 0L
                isYieldedToMusic = false
                onExternalMediaStartedPlaying()
            } else if (!hasHeldMediaFocus) {
                scheduleMediaFocusReclaim()
            }
            return
        }

        // After hanging up a Meta Muse call, immediately yield MediaSession priority back to the user's
        // music player so a single tap on the glasses starts music directly without interference.
        val callEndedNow = SystemClock.elapsedRealtime()
        lastCallEndedAtMs = callEndedNow
        externalMediaWasPlaying = false
        externalMusicWatcherJob?.cancel()
        externalMusicWatcherJob = null
        reclaimFocusJob?.cancel()
        reclaimFocusJob = null
        postCallMusicWatcherJob?.cancel()

        val directMediaControlReady = MuseMediaListenerService.isEnabled(applicationContext)
        val keepFocusedIndefinitely = !directMediaControlReady && currentSettings.keepMusicFocusedAfterHangUp
        val yieldUntil = when {
            directMediaControlReady -> callEndedNow + POST_CALL_AUDIO_SETTLE_MS
            keepFocusedIndefinitely -> Long.MAX_VALUE
            else -> callEndedNow + POST_CALL_MUSIC_YIELD_MS
        }
        postCallYieldUntilMs = yieldUntil
        yieldMediaSessionToMusic()

        BridgeRuntimeState.addLog(
            title = "Music Focus Restored",
            detail = when {
                directMediaControlReady ->
                    "Direct Music Control active — 1× tap resumes music, 2× tap calls Muse"
                keepFocusedIndefinitely ->
                    "Keeping music app in focus (enable Music Control Access in System Readiness for guaranteed 1× tap resume)"
                else ->
                    "Yielded to music player for 12s — enable Music Control Access for direct 1× tap resume"
            },
            severity = LogSeverity.INFO
        )

        postCallMusicWatcherJob = serviceScope.launch {
            var consecutiveMusicPolls = 0
            while ((keepFocusedIndefinitely || SystemClock.elapsedRealtime() < yieldUntil) &&
                BridgeRuntimeState.isServiceRunning.value
            ) {
                delay(350L)
                val now = SystemClock.elapsedRealtime()

                // Only end yield for a genuine NEW call started after this hang-up (ignore dying End Call UI)
                val newCallStarted = BridgeRuntimeState.isCallSessionActive.value &&
                    BridgeRuntimeState.callSessionStartedAtMs > callEndedNow
                if (newCallStarted) {
                    postCallYieldUntilMs = 0L
                    restorePassiveMediaSession()
                    return@launch
                }

                // Wait for Meta Muse hang-up chime & audio buffer to settle before checking isMusicActive
                if (now - callEndedNow < POST_CALL_AUDIO_SETTLE_MS) {
                    continue
                }

                // Require 2 consecutive active polls (~700ms) so brief chimes/beeps don't look like resumed music
                if (!ToolkitSoundEffects.isChimeAudioActive() && audioManager.isMusicActive) {
                    consecutiveMusicPolls++
                    if (consecutiveMusicPolls >= 2) {
                        postCallYieldUntilMs = 0L
                        BridgeRuntimeState.addLog(
                            title = "Music Playback Resumed",
                            detail = "Tracking active music — will reclaim 2× tap when music pauses",
                            severity = LogSeverity.INFO
                        )
                        onExternalMediaStartedPlaying()
                        return@launch
                    }
                } else {
                    consecutiveMusicPolls = 0
                }
            }

            postCallYieldUntilMs = 0L
            if (!BridgeRuntimeState.isServiceRunning.value) return@launch

            if (!ToolkitSoundEffects.isChimeAudioActive() && audioManager.isMusicActive) {
                onExternalMediaStartedPlaying()
            } else if (!isActiveMuseCall() && (directMediaControlReady || !currentSettings.keepMusicFocusedAfterHangUp)) {
                isYieldedToMusic = false
                primeSilentAudioSession(
                    logDetail = if (directMediaControlReady) {
                        "Armed post-call listener (1× resumes music directly, 2× calls Muse)"
                    } else {
                        "Reclaimed double-tap focus after 12s post-call window"
                    }
                )
            } else if (isActiveMuseCall()) {
                restorePassiveMediaSession()
            }
        }
    }

    /**
     * Completely releases our MediaSessionRecord so Android's MediaSessionService removes Muse Bridge
     * from mMediaButtonSession and routes Bluetooth Play/Pause buttons straight to the music player.
     */
    private fun yieldMediaSessionToMusic() {
        isYieldedToMusic = true
        abandonHeldMediaFocus()
        releaseMediaSession()
        if (BridgeRuntimeState.isServiceRunning.value) {
            updateNotification(currentSettings)
        }
    }

    private fun restorePassiveMediaSession(keepButtonPriority: Boolean = false) {
        isYieldedToMusic = false
        val session = ensureMediaSession()
        val playbackState = if (keepButtonPriority) {
            PlaybackState.STATE_PLAYING
        } else {
            PlaybackState.STATE_PAUSED
        }
        session.setPlaybackState(buildPlaybackState(playbackState))
        session.isActive = true
        if (BridgeRuntimeState.isServiceRunning.value) {
            updateNotification(currentSettings)
        }
    }

    private fun prepareForActiveCall() {
        serviceScope.launch {
            postCallYieldUntilMs = 0L
            externalMediaWasPlaying = false
            externalMusicWatcherJob?.cancel()
            externalMusicWatcherJob = null
            postCallMusicWatcherJob?.cancel()
            postCallMusicWatcherJob = null
            reclaimFocusJob?.cancel()
            reclaimFocusJob = null
            pendingDoubleTapJob?.cancel()
            pendingDoubleTapJob = null
            resetPendingVolumeSwipe()
            seedBaselineStreamVolumes()
            abandonHeldMediaFocus()
            // Keep MediaSession active in STATE_PLAYING (with zero audio/focus held) so Android
            // continues routing 1x/2x/3x temple tap gestures to us to end Gemini Live or Meta Muse.
            restorePassiveMediaSession(keepButtonPriority = currentSettings.requiresMediaSession)
        }
    }

    private fun registerInCallAudioMonitors() {
        if (!audioStateReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED)
                addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                addAction(ACTION_VOLUME_CHANGED)
                addAction(ACTION_STREAM_MUTE_CHANGED)
            }
            ContextCompat.registerReceiver(
                this,
                inCallBluetoothAudioReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            audioStateReceiverRegistered = true
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val executor = ContextCompat.getMainExecutor(this)
            val deviceListener = AudioManager.OnCommunicationDeviceChangedListener { device ->
                if (!isActiveMuseCall()) return@OnCommunicationDeviceChangedListener
                val name = device?.productName?.toString()?.takeIf { it.isNotBlank() } ?: "None"
                val typeName = when (device?.type) {
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT_SCO"
                    AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE_HEADSET"
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "SPEAKER"
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "EARPIECE"
                    null -> "NONE"
                    else -> "TYPE_${device.type}"
                }
                BridgeRuntimeState.addLog(
                    title = "In-Call Comm Device",
                    detail = "$name ($typeName)",
                    severity = LogSeverity.INFO
                )
            }
            val modeListener = AudioManager.OnModeChangedListener { mode ->
                if (mode == AudioManager.MODE_NORMAL &&
                    !isActiveMuseCall() &&
                    !audioManager.isMusicActive &&
                    !hasHeldMediaFocus &&
                    SystemClock.elapsedRealtime() >= postCallYieldUntilMs
                ) {
                    scheduleMediaFocusReclaim()
                }
                if (!isActiveMuseCall()) return@OnModeChangedListener
                val modeName = when (mode) {
                    AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
                    AudioManager.MODE_IN_CALL -> "IN_CALL"
                    AudioManager.MODE_NORMAL -> "NORMAL"
                    AudioManager.MODE_RINGTONE -> "RINGTONE"
                    else -> "MODE_$mode"
                }
                BridgeRuntimeState.addLog(
                    title = "In-Call Audio Mode",
                    detail = "Audio mode changed to $modeName",
                    severity = LogSeverity.INFO
                )
            }
            runCatching {
                audioManager.addOnCommunicationDeviceChangedListener(executor, deviceListener)
                commDeviceListener = deviceListener
            }
            runCatching {
                audioManager.addOnModeChangedListener(executor, modeListener)
                modeChangedListener = modeListener
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val cb = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                    handleExternalPlaybackChanged(configs.orEmpty())
                }
            }
            runCatching {
                audioManager.registerAudioPlaybackCallback(cb, Handler(Looper.getMainLooper()))
                playbackCallback = cb
            }
        }

        // Seed baseline volumes and register a backup Settings.System ContentObserver so screen-off /
        // lock-screen volume changes still fire even if Android defers VOLUME_CHANGED_ACTION broadcasts.
        seedBaselineStreamVolumes()
        if (volumeSettingsObserver == null) {
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    checkObservedVolumeChanges()
                }
            }
            runCatching {
                contentResolver.registerContentObserver(
                    Settings.System.CONTENT_URI,
                    true,
                    observer
                )
                volumeSettingsObserver = observer
            }
        }
    }

    private fun unregisterInCallAudioMonitors() {
        releaseSwipeWindowWakeLock()
        reclaimFocusJob?.cancel()
        reclaimFocusJob = null
        externalMusicWatcherJob?.cancel()
        externalMusicWatcherJob = null
        postCallMusicWatcherJob?.cancel()
        postCallMusicWatcherJob = null
        volumeSettingsObserver?.let { obs ->
            runCatching { contentResolver.unregisterContentObserver(obs) }
        }
        volumeSettingsObserver = null
        if (audioStateReceiverRegistered) {
            runCatching { unregisterReceiver(inCallBluetoothAudioReceiver) }
            audioStateReceiverRegistered = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            playbackCallback?.let { cb ->
                runCatching { audioManager.unregisterAudioPlaybackCallback(cb) }
            }
            playbackCallback = null
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            commDeviceListener?.let { listener ->
                runCatching { audioManager.removeOnCommunicationDeviceChangedListener(listener) }
            }
            modeChangedListener?.let { listener ->
                runCatching { audioManager.removeOnModeChangedListener(listener) }
            }
            commDeviceListener = null
            modeChangedListener = null
        }
    }

    private fun onExternalMediaStartedPlaying() {
        MuseMediaListenerService.refreshTrackedMusicPackage(applicationContext)
        externalMediaWasPlaying = true
        postCallYieldUntilMs = 0L
        postCallMusicWatcherJob?.cancel()
        postCallMusicWatcherJob = null
        reclaimFocusJob?.cancel()
        reclaimFocusJob = null
        // Release MediaSession completely while external music is playing so the music app owns all buttons
        yieldMediaSessionToMusic()
        startExternalMusicPauseWatcher()
    }

    /**
     * Watches AudioManager.isMusicActive every 400ms while an external player (Spotify, YouTube Music, etc.)
     * is active so we catch the pause rapidly even on phones where AudioPlaybackCallback keeps paused
     * players in the config list indefinitely.
     */
    private fun startExternalMusicPauseWatcher() {
        if (externalMusicWatcherJob?.isActive == true) return
        externalMusicWatcherJob = serviceScope.launch {
            while (externalMediaWasPlaying && BridgeRuntimeState.isServiceRunning.value) {
                delay(400L)
                if (!isSelfPrimingAudio && !ToolkitSoundEffects.isChimeAudioActive() && !audioManager.isMusicActive) {
                    externalMediaWasPlaying = false
                    scheduleMediaFocusReclaim()
                    break
                }
            }
        }
    }

    private fun handleExternalPlaybackChanged(configs: List<AudioPlaybackConfiguration>) {
        if (isSelfPrimingAudio ||
            ToolkitSoundEffects.isChimeAudioActive() ||
            isActiveMuseCall() ||
            BridgeRuntimeState.getActivePendingAction() != PendingAccessibilityAction.NONE
        ) {
            return
        }

        val now = SystemClock.elapsedRealtime()
        // During the post-call yield settle window, ignore hang-up chimes & let postCallMusicWatcherJob
        // verify sustained music playback so we never cancel the post-call music focus yield prematurely.
        if (now < postCallYieldUntilMs) {
            return
        }

        // Trust AudioManager.isMusicActive rather than configs.any { USAGE_MEDIA },
        // because paused players (Spotify, YouTube Music) remain in configs on Android 12–16.
        if (audioManager.isMusicActive) {
            onExternalMediaStartedPlaying()
            return
        }

        val hadExternalPlayer = externalMediaWasPlaying
        val hasPausedMediaSession = configs.any { config ->
            val usage = config.audioAttributes.usage
            usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME
        }

        if ((hadExternalPlayer || (!hasHeldMediaFocus && hasPausedMediaSession)) &&
            SystemClock.elapsedRealtime() >= postCallYieldUntilMs
        ) {
            externalMediaWasPlaying = false
            externalMusicWatcherJob?.cancel()
            externalMusicWatcherJob = null
            scheduleMediaFocusReclaim()
        }
    }

    private fun scheduleMediaFocusReclaim() {
        if (!currentSettings.autoReclaimMediaFocus ||
            !currentSettings.requiresMediaSession ||
            !BridgeRuntimeState.isServiceRunning.value ||
            SystemClock.elapsedRealtime() < postCallYieldUntilMs
        ) {
            return
        }

        reclaimFocusJob?.cancel()
        reclaimFocusJob = serviceScope.launch {
            delay(AUTO_RECLAIM_DELAY_MS)
            val now = SystemClock.elapsedRealtime()
            if (now < postCallYieldUntilMs ||
                externalMediaWasPlaying ||
                ToolkitSoundEffects.isChimeAudioActive() ||
                audioManager.isMusicActive ||
                isActiveMuseCall() ||
                audioManager.mode != AudioManager.MODE_NORMAL ||
                BridgeRuntimeState.getActivePendingAction() != PendingAccessibilityAction.NONE ||
                now - lastAutoReclaimAtMs < MIN_RECLAIM_INTERVAL_MS
            ) {
                return@launch
            }

            lastAutoReclaimAtMs = now
            primeSilentAudioSession(
                logDetail = "Auto-reclaimed media focus after music paused"
            )
        }
    }

    private fun handlePossibleGlassesHfpHangUp(
        sourceDetail: String,
        connectedDurationMs: Long,
        now: Long
    ) {
        if (!isActiveMuseCall()) return
        if (BridgeRuntimeState.getActivePendingAction() == PendingAccessibilityAction.END_CALL) return

        val callAgeMs = if (BridgeRuntimeState.callSessionStartedAtMs > 0L) {
            now - BridgeRuntimeState.callSessionStartedAtMs
        } else {
            Long.MAX_VALUE
        }
        BridgeRuntimeState.addLog(
            title = "In-Call HFP Audio Drop",
            detail = "$sourceDetail (call age ${callAgeMs / 1000}s · double-swipe back to end)",
            severity = LogSeverity.INFO
        )
    }

    private fun seedBaselineStreamVolumes() {
        WATCHED_VOLUME_STREAMS.forEach { stream ->
            runCatching {
                lastKnownStreamVolumes[stream] = audioManager.getStreamVolume(stream)
            }
        }
    }

    private fun checkObservedVolumeChanges() {
        val now = SystemClock.elapsedRealtime()
        WATCHED_VOLUME_STREAMS.forEach { stream ->
            val currentVol = runCatching { audioManager.getStreamVolume(stream) }.getOrNull() ?: return@forEach
            val prevVol = lastKnownStreamVolumes[stream]
            if (prevVol == null) {
                lastKnownStreamVolumes[stream] = currentVol
                return@forEach
            }
            if (currentVol != prevVol) {
                processVolumeStep(
                    streamType = stream,
                    prevVol = prevVol,
                    newVol = currentVol,
                    now = now,
                    fromObserver = true
                )
            }
        }
    }

    private fun acquireSwipeWindowWakeLock() {
        runCatching {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val lock = swipeWindowWakeLock ?: powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "$packageName:MuseSwipeWindowWakeLock"
            ).apply {
                setReferenceCounted(false)
                swipeWindowWakeLock = this
            }
            lock.acquire(DOUBLE_SWIPE_DOWN_WINDOW_MS + 500L)
        }
    }

    private fun releaseSwipeWindowWakeLock() {
        runCatching {
            swipeWindowWakeLock?.let { lock ->
                if (lock.isHeld) lock.release()
            }
        }
    }

    private fun resetPendingVolumeSwipe() {
        firstVolumeSwipeDownAtMs = 0L
        firstVolumeSwipeStream = -1
        firstVolumeSwipeNewVol = -1
        lastSameVolEventAtMs = 0L
        lastSameVolStream = -1
        lastSameVolValue = -1
        selfNudgeStream = -1
        selfNudgeTargetVol = -1
        selfNudgeExpiresAtMs = 0L
        floorRestoreJob?.cancel()
        floorRestoreJob = null
        preSwipeVolumes.clear()
        releaseSwipeWindowWakeLock()
    }

    private fun handleInCallVolumeChanged(intent: Intent, now: Long) {
        val streamType = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
        val isSupportedStream = streamType in WATCHED_VOLUME_STREAMS || streamType == STREAM_ASSISTANT
        if (!isSupportedStream) return

        val newVol = intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, -1)
        val rawPrevVol = intent.getIntExtra(EXTRA_VOLUME_PREV_STREAM_VALUE, -1)
        if (newVol < 0) return
        val prevVol = if (rawPrevVol >= 0) rawPrevVol else (lastKnownStreamVolumes[streamType] ?: newVol)

        processVolumeStep(
            streamType = streamType,
            prevVol = prevVol,
            newVol = newVol,
            now = now,
            fromObserver = false
        )
    }

    private fun processVolumeStep(
        streamType: Int,
        prevVol: Int,
        newVol: Int,
        now: Long,
        fromObserver: Boolean
    ) {
        // Deduplicate broadcast + Settings.System ContentObserver reporting the exact same step
        if (streamType == lastProcessedVolStream &&
            newVol == lastProcessedVolValue &&
            now - lastProcessedVolAtMs < OBSERVER_DEDUP_MS
        ) {
            return
        }
        lastKnownStreamVolumes[streamType] = newVol

        // 2x Volume Swipe Down ends whichever voice session is active (Meta Muse OR Gemini Live)
        val callActive = isActiveMuseCall()
        if (!callActive || !currentSettings.volumeSwipeToEndCall) {
            resetPendingVolumeSwipe()
            return
        }
        if (BridgeRuntimeState.getActivePendingAction() != PendingAccessibilityAction.NONE) return
        if (now < ignoreVolumeEventsUntilMs) return

        val callAgeMs = if (BridgeRuntimeState.callSessionStartedAtMs > 0L) {
            now - BridgeRuntimeState.callSessionStartedAtMs
        } else {
            Long.MAX_VALUE
        }
        if (callAgeMs < MIN_CALL_AGE_FOR_VOLUME_SWIPE_MS) return

        val elapsedSinceFirst = if (firstVolumeSwipeDownAtMs > 0L) {
            now - firstVolumeSwipeDownAtMs
        } else {
            Long.MAX_VALUE
        }
        val hasOpenSwipeWindow = firstVolumeSwipeDownAtMs > 0L &&
            elapsedSinceFirst <= DOUBLE_SWIPE_DOWN_WINDOW_MS

        // Ignore our own silent floor-headroom nudge (0 -> 1) so it never cancels Swipe #1
        if (newVol > prevVol &&
            streamType == selfNudgeStream &&
            newVol == selfNudgeTargetVol &&
            now <= selfNudgeExpiresAtMs
        ) {
            return
        }

        // Only an upward volume swipe on the SAME stream cancels a pending first swipe-down;
        // ignore background drift on unrelated streams (e.g. Ring/Media syncing during mode switches).
        if (newVol > prevVol) {
            if (hasOpenSwipeWindow && streamType == firstVolumeSwipeStream) {
                BridgeRuntimeState.addLog(
                    title = "Swipe #1 Canceled",
                    detail = "${streamLabel(streamType)} rose $prevVol → $newVol before 2nd swipe",
                    severity = LogSeverity.INFO
                )
                resetPendingVolumeSwipe()
            }
            return
        }

        val minVol = getStreamMinVolumeSafely(streamType)
        val maxVol = runCatching { audioManager.getStreamMaxVolume(streamType) }.getOrDefault(15)
        val isAtFloor = newVol <= minVol || newVol == 0

        // Bluetooth AVRCP / HFP often maps multiple glasses steps onto one Android stream integer.
        // Order A: Swipe #1 drops (e.g. 9->8) and Swipe #2 reports same integer (8->8).
        // Order B: Swipe #1 reports same integer (9->9, cached silently) and Swipe #2 drops (9->8).
        if (!hasOpenSwipeWindow && newVol == prevVol && !isAtFloor && newVol < maxVol) {
            if (!fromObserver) {
                lastSameVolEventAtMs = now
                lastSameVolStream = streamType
                lastSameVolValue = newVol
                acquireSwipeWindowWakeLock()
            }
            return
        }

        val isDownSwipe = newVol < prevVol ||
            (newVol == prevVol && isAtFloor) ||
            (hasOpenSwipeWindow && streamType == firstVolumeSwipeStream && newVol == prevVol && newVol < maxVol)
        if (!isDownSwipe) return

        lastProcessedVolAtMs = now
        lastProcessedVolStream = streamType
        lastProcessedVolValue = newVol

        // If Swipe #1 was quantized to same integer (9->9) and Swipe #2 now drops (9->8), promote it directly to 2/2
        val confirmedPrecedingQuantizedSwipe = !hasOpenSwipeWindow &&
            newVol < prevVol &&
            lastSameVolStream == streamType &&
            lastSameVolValue == prevVol &&
            lastSameVolEventAtMs > 0L &&
            (now - lastSameVolEventAtMs) in MIN_AT_FLOOR_REPEAT_MS..DOUBLE_SWIPE_DOWN_WINDOW_MS

        if (confirmedPrecedingQuantizedSwipe) {
            preSwipeVolumes[streamType] = prevVol.coerceAtLeast(newVol)
        }

        // Cross-stream echo (e.g. SCO + VOICE_CALL firing together for swipe #1) vs genuine same-stream 2nd swipe
        val isCrossStreamEcho = hasOpenSwipeWindow &&
            streamType != firstVolumeSwipeStream &&
            elapsedSinceFirst < CROSS_STREAM_MERGE_MS
        val isSameStreamBounce = hasOpenSwipeWindow &&
            streamType == firstVolumeSwipeStream &&
            if (newVol < prevVol) {
                elapsedSinceFirst < SAME_STREAM_BOUNCE_MS
            } else {
                elapsedSinceFirst < MIN_AT_FLOOR_REPEAT_MS
            }

        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val lockedSuffix = if (keyguardManager.isKeyguardLocked) " · locked" else ""
        val activeTarget = resolveActiveCallTarget()

        when {
            !confirmedPrecedingQuantizedSwipe && (!hasOpenSwipeWindow) -> {
                // First swipe down: keep CPU awake for the 3s double-swipe window so screen-off Swipe #2 isn't delayed
                acquireSwipeWindowWakeLock()
                firstVolumeSwipeDownAtMs = now
                firstVolumeSwipeStream = streamType
                firstVolumeSwipeNewVol = newVol
                lastSameVolEventAtMs = 0L
                preSwipeVolumes.clear()
                preSwipeVolumes[streamType] = prevVol.coerceAtLeast(newVol)
                if (callActive && streamType != AudioManager.STREAM_VOICE_CALL) {
                    runCatching {
                        preSwipeVolumes.putIfAbsent(
                            AudioManager.STREAM_VOICE_CALL,
                            audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
                        )
                    }
                }
                if (callActive && activeTarget.isGeminiLiveFamily && streamType != AudioManager.STREAM_MUSIC) {
                    runCatching {
                        preSwipeVolumes.putIfAbsent(
                            AudioManager.STREAM_MUSIC,
                            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                        )
                    }
                }
                // If Swipe #1 landed on 0 / minVol (e.g. 2->0, 1->0, or 0->0), silently provide 1 step of
                // downward headroom so Ray-Ban Meta glasses & Android always transmit Swipe #2 cleanly.
                if (isAtFloor && maxVol > newVol) {
                    nudgeFloorHeadroomForSecondSwipe(
                        streamType = streamType,
                        originalFloorVol = newVol,
                        targetHeadroom = (newVol + 1).coerceAtMost(maxVol),
                        now = now
                    )
                }
                BridgeRuntimeState.addLog(
                    title = "Volume Swipe Down (1/2)",
                    detail = "${streamLabel(streamType)} $prevVol → $newVol$lockedSuffix · swipe down again to end ${activeTarget.shortLabel}",
                    severity = LogSeverity.INFO
                )
            }

            isCrossStreamEcho || isSameStreamBounce -> {
                // Same physical swipe echoing across multiple streams or ultra-fast bounce
                preSwipeVolumes.putIfAbsent(streamType, prevVol.coerceAtLeast(newVol))
            }

            else -> {
                // Second quick swipe down within window -> End active session & restore original volume!
                val volumesToRestore = preSwipeVolumes.toMap()
                resetPendingVolumeSwipe()
                ignoreVolumeEventsUntilMs = now + RESTORE_VOLUME_IGNORE_MS

                restoreCallVolumes(volumesToRestore)

                BridgeRuntimeState.addLog(
                    title = "2× Volume Swipe Down",
                    detail = "Ending ${activeTarget.displayName}$lockedSuffix & restoring ${streamLabel(streamType)} volume",
                    severity = LogSeverity.TRIGGER
                )
                MuseTriggerController.handleTrigger(
                    context = applicationContext,
                    source = TriggerSource.VOLUME_DOUBLE_SWIPE_DOWN,
                    settings = currentSettings,
                    targetAssistant = activeTarget,
                    bypassCooldown = true
                )
            }
        }
    }

    /**
     * When Swipe #1 lands on volume 0 (or the stream floor), Android & Bluetooth glasses often
     * suppress a repeated 0->0 volume-down step. Silently stepping up by +1 during the 3s double-swipe
     * window gives Swipe #2 a real downward step (1->0); if no Swipe #2 arrives, volume returns to 0.
     */
    private fun nudgeFloorHeadroomForSecondSwipe(
        streamType: Int,
        originalFloorVol: Int,
        targetHeadroom: Int,
        now: Long
    ) {
        selfNudgeStream = streamType
        selfNudgeTargetVol = targetHeadroom
        selfNudgeExpiresAtMs = now + FLOOR_NUDGE_ECHO_GUARD_MS
        lastKnownStreamVolumes[streamType] = targetHeadroom
        runCatching {
            audioManager.setStreamVolume(streamType, targetHeadroom, 0)
        }
        floorRestoreJob?.cancel()
        floorRestoreJob = serviceScope.launch {
            delay(DOUBLE_SWIPE_DOWN_WINDOW_MS + 150L)
            if (firstVolumeSwipeDownAtMs == now && firstVolumeSwipeStream == streamType) {
                resetPendingVolumeSwipe()
                ignoreVolumeEventsUntilMs = SystemClock.elapsedRealtime() + 450L
                runCatching {
                    audioManager.setStreamVolume(streamType, originalFloorVol, 0)
                    lastKnownStreamVolumes[streamType] = originalFloorVol
                }
            }
        }
    }

    private fun handleVolumeDownKeyAtFloor() {
        val now = SystemClock.elapsedRealtime()
        if (!isActiveMuseCall() || !currentSettings.volumeSwipeToEndCall) return
        if (now - lastProcessedVolAtMs < OBSERVER_DEDUP_MS) return

        val candidateStream = when {
            BluetoothGlassesMonitor.isScoAudioActive(audioManager) -> STREAM_BLUETOOTH_SCO
            BluetoothGlassesMonitor.isVoiceAudioMode(audioManager) -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
        val currentVol = runCatching { audioManager.getStreamVolume(candidateStream) }.getOrNull() ?: return
        val minVol = getStreamMinVolumeSafely(candidateStream)
        // Only synthesize from KeyEvent when already at floor (0/minVol), where Android suppresses VOLUME_CHANGED_ACTION
        if (currentVol <= minVol || currentVol == 0) {
            processVolumeStep(
                streamType = candidateStream,
                prevVol = currentVol,
                newVol = currentVol,
                now = now,
                fromObserver = false
            )
        }
    }

    private fun restoreCallVolumes(volumesToRestore: Map<Int, Int>) {
        if (volumesToRestore.isEmpty()) return
        val applyRestore: () -> Unit = {
            volumesToRestore.forEach { (stream, targetVol) ->
                runCatching {
                    val maxVol = audioManager.getStreamMaxVolume(stream)
                    val minVol = getStreamMinVolumeSafely(stream)
                    val clamped = targetVol.coerceIn(minVol, maxVol)
                    audioManager.setStreamVolume(stream, clamped, 0)
                }
            }
        }
        applyRestore()
        serviceScope.launch {
            delay(450L)
            ignoreVolumeEventsUntilMs = SystemClock.elapsedRealtime() + 600L
            applyRestore()
        }
    }

    private fun getStreamMinVolumeSafely(streamType: Int): Int {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                audioManager.getStreamMinVolume(streamType)
            } else if (streamType == AudioManager.STREAM_VOICE_CALL) {
                1
            } else {
                0
            }
        }.getOrDefault(if (streamType == AudioManager.STREAM_VOICE_CALL) 1 else 0)
    }

    private fun streamLabel(streamType: Int): String {
        return when (streamType) {
            AudioManager.STREAM_VOICE_CALL -> "Call"
            STREAM_BLUETOOTH_SCO -> "BT Voice"
            AudioManager.STREAM_MUSIC -> "Media"
            AudioManager.STREAM_RING -> "Ring"
            STREAM_ASSISTANT -> "Assistant"
            else -> "Stream $streamType"
        }
    }

    /**
     * Slot 1 (Double-Tap) & Slot 3 (Double-Double-Tap Combo) handler for KEYCODE_MEDIA_NEXT.
     * - First KEYCODE_MEDIA_NEXT schedules the Double-Tap action after the configured debounce window
     *   (600ms–2000ms, default 1350ms to fit Ray-Ban Meta's AVRCP double-tap recognition gap).
     * - If a second KEYCODE_MEDIA_NEXT arrives before the debounce timer expires, the pending Double-Tap
     *   job is cancelled and the Double-Double-Tap combo action fires immediately.
     */
    private fun handleMediaNextWithComboDebounce(): Boolean {
        val doubleTarget = currentSettings.doubleTapAction.toTargetAssistant()
        val comboTarget = currentSettings.doubleDoubleTapAction.toTargetAssistant()
        if (doubleTarget == null && comboTarget == null) {
            return false
        }

        val now = SystemClock.elapsedRealtime()
        val deltaSincePrevMs = if (lastMediaNextPressAtMs > 0L) now - lastMediaNextPressAtMs else Long.MAX_VALUE
        if (deltaSincePrevMs < MEDIA_NEXT_DUPLICATE_GUARD_MS) {
            return true
        }
        lastMediaNextPressAtMs = now
        lastRawKeyHandledMs = now

        // If no combo is mapped, execute Double-Tap with zero extra delay.
        if (comboTarget == null) {
            pendingDoubleTapJob?.cancel()
            pendingDoubleTapJob = null
            if (doubleTarget != null) {
                MuseTriggerController.handleTrigger(
                    context = applicationContext,
                    source = TriggerSource.DOUBLE_TAP_NEXT,
                    settings = currentSettings,
                    targetAssistant = doubleTarget
                )
            }
            return true
        }

        // Second KEYCODE_MEDIA_NEXT within debounce window -> cancel Double-Tap & fire Combo immediately!
        val activePendingJob = pendingDoubleTapJob
        if (activePendingJob != null && activePendingJob.isActive) {
            activePendingJob.cancel()
            pendingDoubleTapJob = null
            BridgeRuntimeState.addLog(
                title = "2×2 Tap Combo Fired (+${deltaSincePrevMs}ms)",
                detail = "Cancelled Double-Tap → launching ${comboTarget.displayName}",
                severity = LogSeverity.SUCCESS
            )
            MuseTriggerController.handleTrigger(
                context = applicationContext,
                source = TriggerSource.DOUBLE_DOUBLE_TAP_NEXT,
                settings = currentSettings,
                targetAssistant = comboTarget
            )
            return true
        }

        val debounceMs = currentSettings.doubleDoubleTapDebounceMs.coerceIn(
            MuseBridgeSettings.MIN_COMBO_DEBOUNCE_MS,
            MuseBridgeSettings.MAX_COMBO_DEBOUNCE_MS
        ).toLong()

        val gapHint = if (deltaSincePrevMs in 200L..4_500L) {
            " (+${deltaSincePrevMs}ms after last 2× tap — raise Combo Window if aiming for 2×2)"
        } else {
            ""
        }
        BridgeRuntimeState.addLog(
            title = "Double-Tap Armed (${debounceMs}ms)",
            detail = "Waiting for optional 2nd 2× tap (${comboTarget.displayName})$gapHint",
            severity = LogSeverity.INFO
        )

        pendingDoubleTapJob = serviceScope.launch {
            delay(debounceMs)
            pendingDoubleTapJob = null
            val targetAfterDelay = currentSettings.doubleTapAction.toTargetAssistant()
            if (targetAfterDelay != null) {
                MuseTriggerController.handleTrigger(
                    context = applicationContext,
                    source = TriggerSource.DOUBLE_TAP_NEXT,
                    settings = currentSettings,
                    targetAssistant = targetAfterDelay
                )
            }
        }
        return true
    }

    /**
     * Slot 2 (Triple-Tap) handler for KEYCODE_MEDIA_PREVIOUS — fires immediately with zero delay.
     */
    private fun handleMediaPreviousImmediate(): Boolean {
        val tripleTarget = currentSettings.tripleTapAction.toTargetAssistant() ?: return false
        pendingDoubleTapJob?.cancel()
        pendingDoubleTapJob = null

        val now = SystemClock.elapsedRealtime()
        if (now - lastRawKeyHandledMs < 220L) {
            return true
        }
        lastRawKeyHandledMs = now
        MuseTriggerController.handleTrigger(
            context = applicationContext,
            source = TriggerSource.TRIPLE_TAP_PREV,
            settings = currentSettings,
            targetAssistant = tripleTarget
        )
        return true
    }

    /**
     * Slot 4 (Tap & Hold) hardware assist key handler (KEYCODE_ASSIST / KEYCODE_VOICE_ASSIST).
     */
    private fun handleHoldAssistKeyImmediate(): Boolean {
        val holdTarget = currentSettings.keywordRelayAction.toTargetAssistant() ?: return false
        pendingDoubleTapJob?.cancel()
        pendingDoubleTapJob = null

        val now = SystemClock.elapsedRealtime()
        if (now - lastRawKeyHandledMs < 300L) {
            return true
        }
        lastRawKeyHandledMs = now
        MuseTriggerController.handleTrigger(
            context = applicationContext,
            source = TriggerSource.VOICE_ASSIST_INTENT,
            settings = currentSettings,
            targetAssistant = holdTarget
        )
        return true
    }

    private fun dispatchKeyCode(keyCode: Int): Boolean {
        val isCallActive = isActiveMuseCall()

        return when (keyCode) {
            KeyEvent.KEYCODE_ENDCALL,
            KeyEvent.KEYCODE_MEDIA_STOP,
            KeyEvent.KEYCODE_CALL -> {
                if (isCallActive) {
                    BridgeRuntimeState.addLog(
                        title = "In-Call Key Ignored",
                        detail = "${KeyEvent.keyCodeToString(keyCode)} · double-swipe back to end session",
                        severity = LogSeverity.INFO
                    )
                }
                false
            }

            // Leave Single-Tap Play/Pause unconsumed so general phone media playback keeps working.
            KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE -> false

            KeyEvent.KEYCODE_MEDIA_NEXT -> handleMediaNextWithComboDebounce()

            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> handleMediaPreviousImmediate()

            KeyEvent.KEYCODE_ASSIST,
            KeyEvent.KEYCODE_VOICE_ASSIST,
            KeyEvent.KEYCODE_SEARCH -> handleHoldAssistKeyImmediate()

            else -> {
                if (isCallActive) {
                    BridgeRuntimeState.addLog(
                        title = "Unmatched BT Key (In Call)",
                        detail = KeyEvent.keyCodeToString(keyCode),
                        severity = LogSeverity.INFO
                    )
                }
                false
            }
        }
    }

    /**
     * Single-tap is always reserved for play/pause of the user's music app.
     * Whenever Muse Bridge receives a Play/Pause button while idle, immediately yield our
     * MediaSession and forward PLAY (with PLAY_PAUSE fallback) to the music player.
     */
    private fun passThroughPlayToExternalMusic() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSingleTapPassThroughMs < 1_000L) return
        lastSingleTapPassThroughMs = now

        reclaimFocusJob?.cancel()
        reclaimFocusJob = null

        serviceScope.launch {
            // Snapshot the active/paused external music controller before yielding our MediaSession
            MuseMediaListenerService.refreshTrackedMusicPackage(applicationContext)

            // Destroy MediaSession & abandon focus first so the music player gets clean audio focus
            yieldMediaSessionToMusic()
            delay(150L)

            val directResumedApp = MuseMediaListenerService.resumeExternalMusicPlayer(applicationContext)
            if (directResumedApp != null) {
                BridgeRuntimeState.addLog(
                    title = "Resumed $directResumedApp",
                    detail = "Sent direct Play via Music Player Control Access",
                    severity = LogSeverity.INFO
                )
            } else {
                val explicitTarget = sendExplicitMediaButtonBroadcast(
                    preferredPackage = MuseMediaListenerService.lastTrackedMusicPackage(),
                    keyCode = KeyEvent.KEYCODE_MEDIA_PLAY
                )
                dispatchMediaButtonKey(KeyEvent.KEYCODE_MEDIA_PLAY)
                BridgeRuntimeState.addLog(
                    title = "Passed Single-Tap to Music",
                    detail = if (explicitTarget != null) {
                        "Forwarded Play to $explicitTarget"
                    } else if (!MuseMediaListenerService.isEnabled(applicationContext)) {
                        "Forwarded Play (enable Music Control Access in System Readiness for direct resume)"
                    } else {
                        "Released session & forwarded Play to your music player"
                    },
                    severity = LogSeverity.INFO
                )
            }

            // Wait up to 3.5s for streaming players to start audio; send fallback at 850ms if still silent
            var sentFallbackToggle = false
            val startedAt = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - startedAt < 3_500L && BridgeRuntimeState.isServiceRunning.value) {
                delay(250L)
                if (audioManager.isMusicActive) {
                    onExternalMediaStartedPlaying()
                    return@launch
                }
                if (!sentFallbackToggle && SystemClock.elapsedRealtime() - startedAt >= 850L) {
                    sentFallbackToggle = true
                    sendExplicitMediaButtonBroadcast(
                        preferredPackage = MuseMediaListenerService.lastTrackedMusicPackage(),
                        keyCode = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                    )
                    dispatchMediaButtonKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                }
            }

            if (!BridgeRuntimeState.isServiceRunning.value) return@launch

            if (audioManager.isMusicActive) {
                onExternalMediaStartedPlaying()
            } else if (!isActiveMuseCall() && SystemClock.elapsedRealtime() >= postCallYieldUntilMs) {
                // No music player resumed; reclaim double-tap focus again
                scheduleMediaFocusReclaim()
            }
        }
    }

    private fun dispatchMediaButtonKey(keyCode: Int) {
        val eventTime = SystemClock.uptimeMillis()
        runCatching {
            audioManager.dispatchMediaKeyEvent(
                KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0)
            )
            audioManager.dispatchMediaKeyEvent(
                KeyEvent(eventTime, eventTime + 25L, KeyEvent.ACTION_UP, keyCode, 0)
            )
        }
    }

    private fun sendExplicitMediaButtonBroadcast(preferredPackage: String?, keyCode: Int): String? {
        return runCatching {
            val queryIntent = Intent(Intent.ACTION_MEDIA_BUTTON)
            val receivers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryBroadcastReceivers(
                    queryIntent,
                    PackageManager.ResolveInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryBroadcastReceivers(queryIntent, 0)
            }.filter { info ->
                val pkg = info.activityInfo?.packageName
                !pkg.isNullOrBlank() &&
                    pkg != packageName &&
                    pkg != BridgeRuntimeState.MUSE_PACKAGE_NAME &&
                    !BridgeRuntimeState.isGeminiPackage(pkg) &&
                    !BridgeRuntimeState.isGoogleMeetPackage(pkg)
            }

            if (receivers.isEmpty()) return@runCatching null

            val chosen = if (!preferredPackage.isNullOrBlank()) {
                receivers.firstOrNull { it.activityInfo.packageName == preferredPackage }
            } else {
                null
            } ?: receivers.firstOrNull { info ->
                val pkg = info.activityInfo.packageName
                pkg.contains("spotify", ignoreCase = true) ||
                    pkg.contains("youtube.music", ignoreCase = true) ||
                    pkg.contains("apple.android.music", ignoreCase = true) ||
                    pkg.contains("amazon.mp3", ignoreCase = true) ||
                    pkg.contains("pandora", ignoreCase = true) ||
                    pkg.contains("soundcloud", ignoreCase = true) ||
                    pkg.contains("tidal", ignoreCase = true) ||
                    pkg.contains("audible", ignoreCase = true) ||
                    pkg.contains("pocketcasts", ignoreCase = true)
            } ?: receivers.first()

            val targetComponent = ComponentName(
                chosen.activityInfo.packageName,
                chosen.activityInfo.name
            )
            val eventTime = SystemClock.uptimeMillis()
            val downIntent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                component = targetComponent
                putExtra(
                    Intent.EXTRA_KEY_EVENT,
                    KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0)
                )
            }
            val upIntent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                component = targetComponent
                putExtra(
                    Intent.EXTRA_KEY_EVENT,
                    KeyEvent(eventTime, eventTime + 25L, KeyEvent.ACTION_UP, keyCode, 0)
                )
            }
            sendBroadcast(downIntent)
            sendBroadcast(upIntent)
            runCatching {
                val appInfo = packageManager.getApplicationInfo(chosen.activityInfo.packageName, 0)
                packageManager.getApplicationLabel(appInfo).toString()
            }.getOrDefault(chosen.activityInfo.packageName)
        }.getOrNull()
    }

    private fun dispatchDedupedTransportTrigger(
        source: TriggerSource,
        targetAssistant: TargetAssistant
    ) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRawKeyHandledMs < 300L) {
            return
        }
        lastRawKeyHandledMs = now
        MuseTriggerController.handleTrigger(
            context = applicationContext,
            source = source,
            settings = currentSettings,
            targetAssistant = targetAssistant
        )
    }

    @Suppress("DEPRECATION")
    fun abandonHeldMediaFocus() {
        hasHeldMediaFocus = false
        mediaSession?.setPlaybackState(buildPlaybackState(PlaybackState.STATE_PAUSED))
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                heldMediaFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                heldMediaFocusRequest = null
            } else {
                audioManager.abandonAudioFocus(mediaAudioFocusListener)
            }
        }
    }

    /**
     * Promotes Muse Bridge to the top of Android's MediaSessionStack by requesting permanent
     * AUDIOFOCUS_GAIN (only when external music is paused/idle), setting MediaSession to
     * STATE_PLAYING with MediaStyle notification, and streaming a brief 400ms all-zero stereo
     * PCM pulse (releasing the AudioTrack immediately afterwards for zero battery drain).
     * Keeping MediaSession in STATE_PLAYING guarantees Android 13–16 routes double/triple-tap
     * buttons to Muse Bridge instead of any paused music app; focus & STATE_PLAYING are yielded
     * automatically the instant music resumes (AUDIOFOCUS_LOSS) or a Meta Muse call starts.
     */
    @Suppress("DEPRECATION")
    private fun primeSilentAudioSession(
        logDetail: String = "Claimed Bluetooth media button focus"
    ) {
        serviceScope.launch(Dispatchers.IO) {
            if (isActiveMuseCall() ||
                audioManager.mode != AudioManager.MODE_NORMAL ||
                ToolkitSoundEffects.isChimeAudioActive() ||
                audioManager.isMusicActive
            ) {
                return@launch
            }
            MuseMediaListenerService.refreshTrackedMusicPackage(applicationContext)
            isSelfPrimingAudio = true
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()

            try {
                runCatching {
                    // 1. Request AUDIOFOCUS_GAIN_TRANSIENT (NOT permanent AUDIOFOCUS_GAIN) so Android promotes
                    //    Muse Bridge above paused music apps without sending permanent AUDIOFOCUS_LOSS that
                    //    kills Spotify/YouTube Music's MediaSession — allowing instant single-tap resume after hang-up!
                    val focusResult = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                            .setAudioAttributes(audioAttrs)
                            .setAcceptsDelayedFocusGain(false)
                            .setWillPauseWhenDucked(false)
                            .setOnAudioFocusChangeListener(mediaAudioFocusListener, Handler(Looper.getMainLooper()))
                            .build()
                        heldMediaFocusRequest = req
                        audioManager.requestAudioFocus(req)
                    } else {
                        audioManager.requestAudioFocus(
                            mediaAudioFocusListener,
                            AudioManager.STREAM_MUSIC,
                            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                        )
                    }
                    hasHeldMediaFocus = focusResult == AudioManager.AUDIOFOCUS_REQUEST_GRANTED

                    // 2. Create/promote MediaSession to active STATE_PLAYING (beats all STATE_PAUSED music apps)
                    withContext(Dispatchers.Main.immediate) {
                        isYieldedToMusic = false
                        val session = ensureMediaSession()
                        updateMediaSessionMetadata(currentSettings)
                        session.isActive = true
                        session.setPlaybackState(buildPlaybackState(PlaybackState.STATE_PLAYING))
                        if (BridgeRuntimeState.isServiceRunning.value) {
                            updateNotification(currentSettings)
                        }
                    }

                    // 3. Stream a brief 400ms 44.1kHz stereo silent PCM pulse via MODE_STREAM (same AudioFlinger
                    //    path as music players) so Android & Bluetooth AVRCP lock onto Muse Bridge, then release.
                    val sampleRate = 44_100
                    val chunkFrames = sampleRate / 10 // 100ms per write
                    val silentChunk = ShortArray(chunkFrames * 2) // 16-bit stereo silence
                    val minBufferBytes = AudioTrack.getMinBufferSize(
                        sampleRate,
                        AudioFormat.CHANNEL_OUT_STEREO,
                        AudioFormat.ENCODING_PCM_16BIT
                    ).coerceAtLeast(silentChunk.size * 2)

                    val track = AudioTrack.Builder()
                        .setAudioAttributes(audioAttrs)
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                .build()
                        )
                        .setBufferSizeInBytes(minBufferBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()

                    if (track.state == AudioTrack.STATE_INITIALIZED) {
                        track.setVolume(0.01f)
                        track.play()
                        repeat(4) {
                            track.write(silentChunk, 0, silentChunk.size)
                        }
                        track.stop()
                    }
                    track.release()

                    // 4. Keep MediaSession in STATE_PLAYING (with zero ongoing audio) while idle if Auto-Reclaim
                    //    is enabled so double/triple-tap always beats paused Spotify/YouTube Music.
                    if (!currentSettings.autoReclaimMediaFocus) {
                        mediaSession?.setPlaybackState(buildPlaybackState(PlaybackState.STATE_PAUSED))
                    }

                    BridgeRuntimeState.addLog(
                        title = "AVRCP Session Primed",
                        detail = if (hasHeldMediaFocus) {
                            "$logDetail (active priority)"
                        } else {
                            "$logDetail (focus deferred)"
                        },
                        severity = LogSeverity.INFO
                    )
                }
                delay(300L)
            } finally {
                isSelfPrimingAudio = false
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(
        settings: MuseBridgeSettings,
        isRecordingMeeting: Boolean = MeetingSessionController.isRecording
    ) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(settings, isRecordingMeeting))
    }

    private fun handleMeetingRecordingChanged(
        recording: Boolean,
        includeMediaProjection: Boolean = false
    ) {
        serviceScope.launch {
            updateMediaSessionMetadata(currentSettings)
            if (BridgeRuntimeState.isServiceRunning.value) {
                startForegroundSafely(
                    settings = currentSettings,
                    includeMicrophone = recording,
                    includeMediaProjection = recording && includeMediaProjection
                )
            }
        }
    }

    private fun buildNotification(
        settings: MuseBridgeSettings,
        isRecordingMeeting: Boolean = MeetingSessionController.isRecording
    ): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            100,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val triggerIntent = PendingIntent.getService(
            this,
            101,
            Intent(this, MuseTriggerService::class.java).apply {
                action = ACTION_TRIGGER_NOW
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            102,
            Intent(this, MuseTriggerService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val modeDesc = if (isRecordingMeeting) {
            "Recording Meeting Notes · Tap gesture or 2× swipe down to stop"
        } else {
            "Listening · ${settings.gestureSummaryBadge}"
        }

        val sessionToken = mediaSession?.sessionToken
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            sessionToken != null &&
            settings.requiresMediaSession &&
            !isYieldedToMusic
        ) {
            val triggerAction = Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_btn_speak_now),
                getString(R.string.notification_action_trigger),
                triggerIntent
            ).build()
            val stopAction = Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                getString(R.string.notification_action_stop),
                stopIntent
            ).build()

            return Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_headset)
                .setContentTitle(getString(R.string.notification_title_listening))
                .setContentText(modeDesc)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setContentIntent(openAppIntent)
                .addAction(triggerAction)
                .addAction(stopAction)
                .setStyle(
                    Notification.MediaStyle()
                        .setMediaSession(sessionToken)
                        .setShowActionsInCompactView(0, 1)
                )
                .build()
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentTitle(getString(R.string.notification_title_listening))
            .setContentText(modeDesc)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openAppIntent)
            .addAction(
                android.R.drawable.ic_btn_speak_now,
                getString(R.string.notification_action_trigger),
                triggerIntent
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.notification_action_stop),
                stopIntent
            )
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "muse_bridge_listener_channel"
        private const val NOTIFICATION_ID = 4102
        private const val MIN_IN_CALL_HFP_CONNECTED_MS = 2_500L
        private const val MIN_CALL_AGE_FOR_HFP_HANGUP_MS = 3_500L
        private const val MIN_CALL_AGE_FOR_VOLUME_SWIPE_MS = 2_500L
        private const val CROSS_STREAM_MERGE_MS = 250L
        private const val SAME_STREAM_BOUNCE_MS = 80L
        private const val MIN_AT_FLOOR_REPEAT_MS = 150L
        private const val OBSERVER_DEDUP_MS = 120L
        private const val DOUBLE_SWIPE_DOWN_WINDOW_MS = 3_000L
        private const val RESTORE_VOLUME_IGNORE_MS = 1_200L
        private const val AUTO_RECLAIM_DELAY_MS = 800L
        private const val POST_CALL_MUSIC_YIELD_MS = 12_000L
        private const val POST_CALL_AUDIO_SETTLE_MS = 1_800L
        private const val MIN_RECLAIM_INTERVAL_MS = 3_000L
        private const val STALE_CALL_CHAT_SCREEN_GRACE_MS = 3_500L
        private const val STALE_CALL_NO_AUDIO_GRACE_MS = 6_000L
        private const val STALE_CALL_LOCKED_NO_AUDIO_GRACE_MS = 15_000L
        private const val STALE_GEMINI_NO_AUDIO_GRACE_MS = 25_000L
        private const val STALE_GEMINI_LOCKED_NO_AUDIO_GRACE_MS = 45_000L
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val ACTION_STREAM_MUTE_CHANGED = "android.media.STREAM_MUTE_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        private const val EXTRA_VOLUME_PREV_STREAM_VALUE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"
        private const val EXTRA_STREAM_VOLUME_MUTED = "android.media.EXTRA_STREAM_VOLUME_MUTED"
        private const val FLOOR_NUDGE_ECHO_GUARD_MS = 550L
        private const val MEDIA_NEXT_DUPLICATE_GUARD_MS = 110L
        private const val STREAM_BLUETOOTH_SCO = 6
        private const val STREAM_ASSISTANT = 11
        private val WATCHED_VOLUME_STREAMS = intArrayOf(
            AudioManager.STREAM_VOICE_CALL,
            STREAM_BLUETOOTH_SCO,
            AudioManager.STREAM_MUSIC,
            STREAM_ASSISTANT
        )

        const val ACTION_START = "com.example.bridge.action.START"
        const val ACTION_STOP = "com.example.bridge.action.STOP"
        const val ACTION_TRIGGER_NOW = "com.example.bridge.action.TRIGGER_NOW"
        const val ACTION_PRIME_SESSION = "com.example.bridge.action.PRIME_SESSION"
        const val ACTION_START_MEETING_PROJECTION = "com.example.bridge.action.START_MEETING_PROJECTION"

        private const val EXTRA_PROJECTION_RESULT_CODE = "extra_projection_result_code"
        private const val EXTRA_PROJECTION_DATA = "extra_projection_data"
        private const val EXTRA_RECORDING_MODE = "extra_recording_mode"
        private const val EXTRA_TRIGGER_ORIGIN = "extra_trigger_origin"

        @Volatile
        private var instance: MuseTriggerService? = null

        fun releaseMediaFocusForCall() {
            instance?.prepareForActiveCall()
        }

        fun onMeetingRecordingStateChanged(
            recording: Boolean,
            includeMediaProjection: Boolean = false
        ) {
            instance?.handleMeetingRecordingChanged(
                recording = recording,
                includeMediaProjection = includeMediaProjection
            )
        }

        fun startWithMediaProjection(
            context: Context,
            mode: MeetingRecordingMode,
            resultCode: Int,
            projectionData: Intent,
            origin: MeetingTriggerOrigin
        ) {
            val intent = Intent(context, MuseTriggerService::class.java).apply {
                action = ACTION_START_MEETING_PROJECTION
                putExtra(EXTRA_PROJECTION_RESULT_CODE, resultCode)
                putExtra(EXTRA_PROJECTION_DATA, projectionData)
                putExtra(EXTRA_RECORDING_MODE, mode.wireValue)
                putExtra(EXTRA_TRIGGER_ORIGIN, origin.wireValue)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun onHardwareKeyFromAccessibility(keyCode: Int): Boolean {
            val svc = instance ?: return false
            // Never intercept Play/Pause via accessibility fallback; keep Single-Tap unconsumed.
            if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                keyCode == KeyEvent.KEYCODE_MEDIA_PLAY ||
                keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE
            ) {
                return false
            }
            // Allow rapid 2nd KEYCODE_MEDIA_NEXT into the combo debounce handler.
            if (keyCode != KeyEvent.KEYCODE_MEDIA_NEXT) {
                val now = SystemClock.elapsedRealtime()
                if (now - svc.lastRawKeyHandledMs < 350L) {
                    return true
                }
            }
            return svc.dispatchKeyCode(keyCode)
        }

        fun onVolumeDownKeyObserved() {
            instance?.handleVolumeDownKeyAtFloor()
        }

        fun onHoldAssistKeyObserved(): Boolean {
            val svc = instance ?: return false
            return svc.handleHoldAssistKeyImmediate()
        }

        fun onMuseCallEnded(yieldToMusicFirst: Boolean = true) {
            instance?.handleCallEndedForMediaFocus(yieldToMusicFirst = yieldToMusicFirst)
        }

        fun start(context: Context) {
            val intent = Intent(context, MuseTriggerService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, MuseTriggerService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
