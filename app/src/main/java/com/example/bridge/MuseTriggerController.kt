package com.example.bridge

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.example.R
import com.example.data.MuseBridgeSettings
import com.example.data.SecurePinStorage
import com.example.data.TargetAssistant
import com.example.meetings.MeetingSessionController
import com.example.meetings.MeetingTriggerOrigin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

enum class TriggerSource(val label: String) {
    SINGLE_TAP_PLAY_PAUSE("1× Tap · Play/Pause"),
    DOUBLE_TAP_NEXT("2× Tap · Next Track"),
    DOUBLE_DOUBLE_TAP_NEXT("2×2 Tap · Next Combo"),
    TRIPLE_TAP_PREV("3× Tap · Prev Track"),
    NOTIFICATION_KEYWORD_RELAY("Press & Hold · Keyword Relay"),
    VOICE_ASSIST_INTENT("Hold Action / Voice Assist"),
    HEADSET_HANGUP_SIGNAL("Glasses Hang-Up Key"),
    GLASSES_HFP_END("Glasses HFP Call-End"),
    VOLUME_DOUBLE_SWIPE_DOWN("2× Volume Swipe Down (Hang Up)"),
    NOTIFICATION_ACTION("Notification Quick Trigger"),
    IN_APP_TEST("Test Muse Call"),
    IN_APP_TEST_GEMINI("Test Gemini Live"),
    IN_APP_TEST_MEET("Test Google Meet"),
    IN_APP_TEST_MEETING("Meeting Notes Control")
}

object MuseTriggerController {

    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lastTriggerElapsedMs: Long = 0L
    private var cooldownJob: Job? = null
    private var unlockWaitJob: Job? = null

    fun handleTrigger(
        context: Context,
        source: TriggerSource,
        settings: MuseBridgeSettings,
        targetAssistant: TargetAssistant = settings.defaultTargetAssistant,
        bypassCooldown: Boolean = false
    ) {
        val now = SystemClock.elapsedRealtime()
        val cooldownMs = settings.cooldownSeconds * 1000L
        val elapsedSinceLast = now - lastTriggerElapsedMs

        if (!bypassCooldown && lastTriggerElapsedMs > 0L && elapsedSinceLast < cooldownMs) {
            val remaining = ((cooldownMs - elapsedSinceLast) / 1000L).toInt().coerceAtLeast(1)
            BridgeRuntimeState.addLog(
                title = "Debounced (${remaining}s left)",
                detail = "Ignored duplicate ${source.label} during cooldown",
                severity = LogSeverity.WARNING
            )
            return
        }

        lastTriggerElapsedMs = now
        startCooldownTicker(settings.cooldownSeconds)
        BridgeRuntimeState.incrementTriggerCount()

        val a11yService = MuseCallAccessibilityService.getInstance()
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val isKeyguardLocked = keyguardManager.isKeyguardLocked
        val isScreenOff = !powerManager.isInteractive

        val meetingRecordingActive = MeetingSessionController.isRecording
        val detectedLiveTarget = if (meetingRecordingActive) {
            TargetAssistant.MEETING_NOTES
        } else {
            a11yService?.detectActiveLiveCallTarget()
        }
        val geminiNotifActive = MuseMediaListenerService.isGeminiLiveNotificationActive()
        val meetNotifActive = MuseMediaListenerService.isGoogleMeetNotificationActive()
        val trackedTarget = BridgeRuntimeState.activeCallTarget.value
        val candidateActiveTarget = detectedLiveTarget
            ?: (if (geminiNotifActive) TargetAssistant.GEMINI_LIVE else null)
            ?: (if (meetNotifActive) TargetAssistant.GOOGLE_MEET else null)
            ?: trackedTarget

        val startCallVisibleOnScreen = !isKeyguardLocked && when (candidateActiveTarget) {
            TargetAssistant.MUSE -> a11yService?.isChatScreenStartCallVisible() == true
            TargetAssistant.GEMINI_LIVE,
            TargetAssistant.GEMINI_LIVE_CAMERA -> !geminiNotifActive && a11yService?.isGeminiChatScreenIdleVisible() == true
            TargetAssistant.GOOGLE_MEET -> !meetNotifActive && a11yService?.isGoogleMeetHomeScreenIdleVisible() == true
            TargetAssistant.MEETING_NOTES -> false
            null -> a11yService?.isChatScreenStartCallVisible() == true
        }
        val voipAudioActive = BluetoothGlassesMonitor.isVoiceAudioMode(audioManager) ||
            BluetoothGlassesMonitor.isScoAudioActive(audioManager)
        val recordingActive = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            runCatching { audioManager.activeRecordingConfigurations.isNotEmpty() }.getOrDefault(false)

        val isDoubleSwipeEnd = source == TriggerSource.VOLUME_DOUBLE_SWIPE_DOWN
        val isHangUpOnlySignal = source == TriggerSource.HEADSET_HANGUP_SIGNAL ||
            source == TriggerSource.GLASSES_HFP_END ||
            source == TriggerSource.VOLUME_DOUBLE_SWIPE_DOWN

        val geminiTrackedActive = candidateActiveTarget?.isGeminiLiveFamily == true &&
            BridgeRuntimeState.isCallSessionActive.value &&
            !startCallVisibleOnScreen &&
            (isKeyguardLocked || voipAudioActive || recordingActive || audioManager.isMusicActive || a11yService?.isInGeminiWindow() == true || isHangUpOnlySignal)
        val meetTrackedActive = candidateActiveTarget == TargetAssistant.GOOGLE_MEET &&
            BridgeRuntimeState.isCallSessionActive.value &&
            !startCallVisibleOnScreen &&
            (isKeyguardLocked || voipAudioActive || recordingActive || a11yService?.isInGoogleMeetWindow() == true || isHangUpOnlySignal)
        val museTrackedActive = candidateActiveTarget == TargetAssistant.MUSE &&
            BridgeRuntimeState.isCallSessionActive.value &&
            !startCallVisibleOnScreen &&
            (isKeyguardLocked || voipAudioActive || isHangUpOnlySignal)

        val callIsActive = meetingRecordingActive ||
            detectedLiveTarget != null ||
            geminiNotifActive ||
            meetNotifActive ||
            geminiTrackedActive ||
            meetTrackedActive ||
            museTrackedActive

        if (!callIsActive && BridgeRuntimeState.isCallSessionActive.value) {
            BridgeRuntimeState.setCallSessionActive(false)
        }
        val activeTarget = candidateActiveTarget ?: targetAssistant
        // Only 2x Volume Swipe Back ends active Muse, Gemini Live, or Meeting Notes sessions.
        // Single/double/triple/hold taps are strictly for initiating actions.
        val shouldHangUp = isDoubleSwipeEnd && callIsActive

        if (shouldHangUp) {
            if (activeTarget == TargetAssistant.MEETING_NOTES) {
                BridgeRuntimeState.addLog(
                    title = "Stopping Meeting Notes",
                    detail = source.label,
                    severity = LogSeverity.TRIGGER
                )
                MeetingSessionController.stopAndAnalyze(
                    context = context.applicationContext,
                    reason = source.label
                )
                return
            }

            BridgeRuntimeState.addLog(
                title = "Hang-Up Triggered (${activeTarget.shortLabel})",
                detail = source.label,
                severity = LogSeverity.TRIGGER
            )

            // Fast-path for Gemini Live (audio or camera) when locked or backgrounded: invoke notification End action first.
            if (activeTarget.isGeminiLiveFamily &&
                (isKeyguardLocked || detectedLiveTarget?.isGeminiLiveFamily != true)
            ) {
                val notifAction = MuseMediaListenerService.endGeminiLiveViaNotification()
                if (notifAction != null) {
                    BridgeRuntimeState.addLog(
                        title = "Ending Gemini Live (Notification)",
                        detail = "Sent \"$notifAction\" action; verifying session closure",
                        severity = LogSeverity.SUCCESS
                    )
                    val appContext = context.applicationContext
                    controllerScope.launch {
                        delay(850L)
                        val stillRunning = MuseMediaListenerService.isGeminiLiveNotificationActive() ||
                            MuseCallAccessibilityService.getInstance()?.detectActiveLiveCallTarget()?.isGeminiLiveFamily == true
                        if (!stillRunning) {
                            endAudioSession(appContext, reason = "Ended Gemini Live ($notifAction)")
                        } else {
                            executeUiHangUpFlow(
                                context = appContext,
                                source = source,
                                settings = settings,
                                activeTarget = activeTarget,
                                isKeyguardLocked = keyguardManager.isKeyguardLocked,
                                powerManager = powerManager,
                                a11yService = MuseCallAccessibilityService.getInstance()
                            )
                        }
                    }
                    return
                }
            }

            // Fast-path for Google Meet: invoke the ongoing call notification's Leave/Hang up action first.
            // Works immediately even when Meet controls are auto-hidden, backgrounded, or behind lock screen.
            if (activeTarget == TargetAssistant.GOOGLE_MEET &&
                (isKeyguardLocked || detectedLiveTarget != TargetAssistant.GOOGLE_MEET || MuseMediaListenerService.isGoogleMeetNotificationActive())
            ) {
                val notifAction = MuseMediaListenerService.endGoogleMeetViaNotification()
                if (notifAction != null) {
                    BridgeRuntimeState.addLog(
                        title = "Ending Google Meet (Notification)",
                        detail = "Sent \"$notifAction\" action; verifying call closure",
                        severity = LogSeverity.SUCCESS
                    )
                    val appContext = context.applicationContext
                    controllerScope.launch {
                        delay(850L)
                        val stillRunning = MuseMediaListenerService.isGoogleMeetNotificationActive() ||
                            MuseCallAccessibilityService.getInstance()?.detectActiveLiveCallTarget() == TargetAssistant.GOOGLE_MEET
                        if (!stillRunning) {
                            endAudioSession(appContext, reason = "Ended Google Meet ($notifAction)")
                        } else {
                            executeUiHangUpFlow(
                                context = appContext,
                                source = source,
                                settings = settings,
                                activeTarget = activeTarget,
                                isKeyguardLocked = keyguardManager.isKeyguardLocked,
                                powerManager = powerManager,
                                a11yService = MuseCallAccessibilityService.getInstance()
                            )
                        }
                    }
                    return
                }
            }

            executeUiHangUpFlow(
                context = context,
                source = source,
                settings = settings,
                activeTarget = activeTarget,
                isKeyguardLocked = isKeyguardLocked,
                powerManager = powerManager,
                a11yService = a11yService
            )
            return
        }

        // Hang-up-only Bluetooth signals must never accidentally start a new call
        if (isHangUpOnlySignal) {
            BridgeRuntimeState.addLog(
                title = "Hang-Up Skipped (${activeTarget.shortLabel})",
                detail = "${source.label} · no active session detected (mode=${audioManager.mode})",
                severity = LogSeverity.INFO
            )
            return
        }

        // Meeting Notes supports hands-free Start / Stop toggle from any assigned gesture or keyword relay
        if (targetAssistant == TargetAssistant.MEETING_NOTES) {
            if (MeetingSessionController.isRecording) {
                MeetingSessionController.stopAndAnalyze(
                    context = context.applicationContext,
                    reason = source.label
                )
            } else {
                val origin = if (source == TriggerSource.IN_APP_TEST_MEETING) {
                    MeetingTriggerOrigin.IN_APP
                } else {
                    MeetingTriggerOrigin.GLASSES_GESTURE
                }
                MeetingSessionController.startRecording(context.applicationContext, origin)
            }
            return
        }

        // Single/double/triple/combo/hold triggers never end an already-running Muse or Gemini call;
        // double-swipe back on the glasses temple ends active calls cleanly.
        // Exception: if audio-only Gemini Live is already active and the user triggers Gemini Live (Camera)
        // while unlocked, enable the live camera button directly.
        if (callIsActive) {
            if (!isKeyguardLocked &&
                activeTarget == TargetAssistant.GEMINI_LIVE &&
                targetAssistant == TargetAssistant.GEMINI_LIVE_CAMERA &&
                a11yService != null
            ) {
                ToolkitSoundEffects.playGeminiLiveCameraTone(context.applicationContext)
                BridgeRuntimeState.setCallSessionActive(true, TargetAssistant.GEMINI_LIVE_CAMERA)
                BridgeRuntimeState.addLog(
                    title = "Enabling Gemini Live Camera",
                    detail = "Gemini Live already active; scanning for camera toggle",
                    severity = LogSeverity.TRIGGER
                )
                if (!a11yService.isInGeminiWindow()) {
                    launchGeminiLiveApp(context)
                }
                a11yService.startGeminiLiveCameraToggleLoop()
                return
            }
            BridgeRuntimeState.addLog(
                title = "${activeTarget.shortLabel} Already Active",
                detail = "Ignored ${source.label} · double-swipe back to end active session",
                severity = LogSeverity.INFO
            )
            return
        }

        BridgeRuntimeState.addLog(
            title = "Trigger Fired → ${targetAssistant.shortLabel}",
            detail = source.label,
            severity = LogSeverity.TRIGGER
        )

        // Distinct confirmation cues per action:
        // - GEMINI_LIVE_CAMERA: crisp ToneGenerator dual-chirp immediately so it is audibly distinct from audio-only Gemini Live.
        // - MUSE / GEMINI_LIVE: angelic choir played once the live voice session is verified active.
        if (targetAssistant == TargetAssistant.GEMINI_LIVE_CAMERA) {
            a11yService?.clearArmedCallConnectedChime()
            ToolkitSoundEffects.playGeminiLiveCameraTone(context.applicationContext)
        } else if (targetAssistant == TargetAssistant.MUSE || targetAssistant == TargetAssistant.GEMINI_LIVE) {
            if (a11yService != null) {
                a11yService.armCallConnectedChime(targetAssistant)
            } else if (targetAssistant == TargetAssistant.GEMINI_LIVE) {
                ToolkitSoundEffects.playGeminiCallChime(
                    context = context.applicationContext,
                    waitForVoiceRoute = true,
                    initialDelayMs = 450L
                )
            }
        } else {
            ToolkitSoundEffects.playMuseCallChime(context.applicationContext)
        }

        // Reset any stale auto-tap debounce from an earlier call so this brand-new trigger taps immediately
        a11yService?.resetDebounceForNewTrigger()

        // Ensure MuseBridge is not holding a competing communication audio lock before the assistant starts
        releaseOwnCommunicationLock(context)

        // Hands-Free Lock Screen Unlock & Re-Lock flow
        if (isKeyguardLocked && settings.autoUnlockAndRelock) {
            val hasPin = SecurePinStorage(context).hasSavedPin()
            if (hasPin && a11yService != null) {
                // Keep the display unlocked for Gemini Live (Camera) so Android does not kill the live camera feed.
                val shouldRelockAfterStart = targetAssistant != TargetAssistant.GEMINI_LIVE_CAMERA
                BridgeRuntimeState.markStartedFromLockedScreen(shouldRelockAfterStart, windowMs = 40_000L)
                BridgeRuntimeState.armAccessibilityAction(
                    action = PendingAccessibilityAction.START_CALL,
                    target = targetAssistant,
                    windowMs = 35_000L
                )
                wakeDeviceFull(context, powerManager)
                BridgeRuntimeState.addLog(
                    title = "Lock Screen Detected",
                    detail = if (shouldRelockAfterStart) {
                        "Unlocking for ${targetAssistant.displayName} & post-launch re-lock"
                    } else {
                        "Unlocking for ${targetAssistant.displayName} (keeping screen awake for camera)"
                    },
                    severity = LogSeverity.INFO
                )
                waitForDeviceUnlockThenExecute(
                    appContext = context.applicationContext,
                    settings = settings,
                    action = PendingAccessibilityAction.START_CALL,
                    targetAssistant = targetAssistant
                )
                a11yService.performHandsFreeUnlock(autoConfirmPin = settings.autoConfirmPin)
                return
            } else {
                BridgeRuntimeState.addLog(
                    title = "Auto-Unlock Unavailable",
                    detail = if (!hasPin) {
                        "Save a PIN under Auto-Unlock & Re-Lock first"
                    } else {
                        "Enable Accessibility Auto-Tapper for hands-free unlock"
                    },
                    severity = LogSeverity.WARNING
                )
            }
        }

        // Standard unlocked (or Trusted Device) launch flow — never re-lock screen afterwards
        val startWindowMs = if (targetAssistant == TargetAssistant.MUSE) 25_000L else 15_000L
        BridgeRuntimeState.markStartedFromLockedScreen(false)
        BridgeRuntimeState.armAccessibilityAction(
            action = PendingAccessibilityAction.START_CALL,
            target = targetAssistant,
            windowMs = startWindowMs
        )

        if (settings.wakeScreenOnTrigger && (isScreenOff || isKeyguardLocked)) {
            wakeDeviceFull(context, powerManager)
        }

        scheduleOptionalDelayedScoFallback(context, settings)

        if (a11yService?.triggerImmediateScanIfInTarget(
                action = PendingAccessibilityAction.START_CALL,
                target = targetAssistant
            ) == true
        ) {
            return
        }

        if (settings.wakeScreenOnTrigger && (isScreenOff || isKeyguardLocked)) {
            val wakeIntent = Intent(context, AssistTriggerActivity::class.java).apply {
                action = AssistTriggerActivity.ACTION_WAKE_AND_LAUNCH_MUSE
                putExtra(AssistTriggerActivity.EXTRA_AUTO_UNLOCK_AND_RELOCK, settings.autoUnlockAndRelock)
                putExtra(AssistTriggerActivity.EXTRA_TARGET_ASSISTANT, targetAssistant.id)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val started = runCatching {
                (MuseCallAccessibilityService.getInstance() ?: context).startActivity(wakeIntent)
            }.isSuccess
            if (!started) {
                launchTargetAssistantApp(context, targetAssistant)
            }
        } else {
            launchTargetAssistantApp(context, targetAssistant)
        }
    }

    private fun executeUiHangUpFlow(
        context: Context,
        source: TriggerSource,
        settings: MuseBridgeSettings,
        activeTarget: TargetAssistant,
        isKeyguardLocked: Boolean,
        powerManager: PowerManager,
        a11yService: MuseCallAccessibilityService?
    ) {
        // If screen was re-locked during the session, unlock -> tap End -> re-lock
        if (isKeyguardLocked && settings.autoUnlockAndRelock) {
            val hasPin = SecurePinStorage(context).hasSavedPin()
            if (hasPin && a11yService != null) {
                BridgeRuntimeState.markStartedFromLockedScreen(true, windowMs = 40_000L)
                BridgeRuntimeState.armAccessibilityAction(
                    action = PendingAccessibilityAction.END_CALL,
                    target = activeTarget,
                    windowMs = 35_000L
                )
                wakeDeviceFull(context, powerManager)
                waitForDeviceUnlockThenExecute(
                    appContext = context.applicationContext,
                    settings = settings,
                    action = PendingAccessibilityAction.END_CALL,
                    targetAssistant = activeTarget
                )
                a11yService.performHandsFreeUnlock(autoConfirmPin = settings.autoConfirmPin)
                return
            }
        }

        BridgeRuntimeState.markStartedFromLockedScreen(false)
        BridgeRuntimeState.armAccessibilityAction(
            action = PendingAccessibilityAction.END_CALL,
            target = activeTarget,
            windowMs = 12_000L
        )
        val hungUpImmediately = a11yService?.triggerImmediateScanIfInTarget(
            action = PendingAccessibilityAction.END_CALL,
            target = activeTarget
        ) == true
        if (!hungUpImmediately && a11yService != null) {
            launchTargetAssistantApp(context, activeTarget)
        } else if (a11yService == null) {
            endAudioSession(context, reason = "Second trigger (${source.label})")
        }
    }

    private fun waitForDeviceUnlockThenExecute(
        appContext: Context,
        settings: MuseBridgeSettings,
        action: PendingAccessibilityAction,
        targetAssistant: TargetAssistant
    ) {
        unlockWaitJob?.cancel()
        val completed = AtomicBoolean(false)
        val keyguardManager = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

        var receiver: BroadcastReceiver? = null
        val finishAndLaunch: () -> Unit = {
            if (completed.compareAndSet(false, true)) {
                receiver?.let { runCatching { appContext.unregisterReceiver(it) } }
                unlockWaitJob?.cancel()
                // Immediately cancel any remaining lock-screen keypad taps so nothing touches unlocked apps
                MuseCallAccessibilityService.getInstance()?.cancelHandsFreeUnlock()
                controllerScope.launch {
                    val isEndCall = action == PendingAccessibilityAction.END_CALL
                    val elapsedMs = (SystemClock.elapsedRealtime() - lastTriggerElapsedMs).coerceAtLeast(0L)
                    BridgeRuntimeState.addLog(
                        title = "Device Unlocked (+${elapsedMs}ms)",
                        detail = if (isEndCall) {
                            "Opening ${targetAssistant.shortLabel} to end active session"
                        } else {
                            "Launching ${targetAssistant.displayName} immediately"
                        },
                        severity = LogSeverity.SUCCESS
                    )
                    val actionWindowMs = when {
                        isEndCall -> 12_000L
                        targetAssistant == TargetAssistant.MUSE -> 25_000L
                        else -> 15_000L
                    }
                    BridgeRuntimeState.armAccessibilityAction(
                        action = action,
                        target = targetAssistant,
                        windowMs = actionWindowMs
                    )
                    if (!isEndCall) {
                        releaseOwnCommunicationLock(appContext)
                        scheduleOptionalDelayedScoFallback(appContext, settings)
                    }
                    // Launch target assistant immediately upon unlock (0ms artificial delay)
                    MuseCallAccessibilityService.getInstance()?.resetDebounceForNewTrigger()
                    launchTargetAssistantApp(appContext, targetAssistant)
                    delay(45L)
                    if (BridgeRuntimeState.getActivePendingAction() == action) {
                        MuseCallAccessibilityService.getInstance()
                            ?.triggerImmediateScanIfInTarget(
                                action = action,
                                target = targetAssistant,
                                allowSettleDelay = false
                            )
                    }
                }
            }
        }

        receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_USER_PRESENT) {
                    finishAndLaunch()
                }
            }
        }

        ContextCompat.registerReceiver(
            appContext,
            receiver,
            IntentFilter(Intent.ACTION_USER_PRESENT),
            ContextCompat.RECEIVER_EXPORTED
        )

        unlockWaitJob = controllerScope.launch {
            // Poll KeyguardManager rapidly alongside ACTION_USER_PRESENT for up to 25 seconds
            repeat(700) {
                delay(35L)
                if (!keyguardManager.isKeyguardLocked) {
                    finishAndLaunch()
                    return@launch
                }
            }
            if (completed.compareAndSet(false, true)) {
                receiver?.let { runCatching { appContext.unregisterReceiver(it) } }
                BridgeRuntimeState.markStartedFromLockedScreen(false)
                BridgeRuntimeState.addLog(
                    title = "Unlock Timed Out",
                    detail = "Device remained locked; check saved PIN or Auto-confirm setting",
                    severity = LogSeverity.WARNING
                )
            }
        }
    }

    private fun scheduleOptionalDelayedScoFallback(
        context: Context,
        settings: MuseBridgeSettings
    ) {
        if (settings.routeBluetoothSco) {
            controllerScope.launch {
                delay(2_500L)
                val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                if (!BluetoothGlassesMonitor.isScoAudioActive(audioManager)) {
                    routeBluetoothScoAudio(context)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseOwnCommunicationLock(context: Context) {
        MuseTriggerService.releaseMediaFocusForCall()
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else if (audioManager.isBluetoothScoOn) {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
            if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_NORMAL
            }
        }
    }

    fun launchTargetAssistantApp(context: Context, target: TargetAssistant): Boolean {
        return when (target) {
            TargetAssistant.MUSE -> launchMuseApp(context)
            TargetAssistant.GEMINI_LIVE,
            TargetAssistant.GEMINI_LIVE_CAMERA -> launchGeminiLiveApp(context)
            TargetAssistant.GOOGLE_MEET -> launchGoogleMeetApp(context)
            TargetAssistant.MEETING_NOTES -> MeetingSessionController.startRecording(
                context.applicationContext,
                MeetingTriggerOrigin.GLASSES_GESTURE
            )
        }
    }

    fun launchMuseApp(context: Context): Boolean {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(
            BridgeRuntimeState.MUSE_PACKAGE_NAME
        )

        if (launchIntent == null) {
            val msg = context.getString(R.string.muse_not_installed_toast)
            BridgeRuntimeState.addLog(
                title = "Muse App Not Found",
                detail = "Package ${BridgeRuntimeState.MUSE_PACKAGE_NAME} is not installed; audio route & trigger ready.",
                severity = LogSeverity.WARNING
            )
            BridgeRuntimeState.emitNotice(msg)
            return false
        }

        launchIntent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        )

        return runCatching {
            // Prefer launching from AccessibilityService context to bypass Android Background Activity Launch throttling
            val a11y = MuseCallAccessibilityService.getInstance()
            val launcherContext = a11y ?: context
            launcherContext.startActivity(launchIntent)
            // Kick rapid 35ms polling immediately after startActivity so warm-resumed Meta Muse taps right away
            a11y?.startFastPollingForArmedAction()
            val elapsedMs = if (lastTriggerElapsedMs > 0L) {
                (SystemClock.elapsedRealtime() - lastTriggerElapsedMs).coerceAtLeast(0L)
            } else {
                0L
            }
            BridgeRuntimeState.addLog(
                title = "Launched Meta Muse (+${elapsedMs}ms)",
                detail = "Opened ${BridgeRuntimeState.MUSE_PACKAGE_NAME} for voice call",
                severity = LogSeverity.SUCCESS
            )
            true
        }.getOrElse { error ->
            BridgeRuntimeState.addLog(
                title = "Launch Blocked",
                detail = error.message ?: "Unable to start ${BridgeRuntimeState.MUSE_PACKAGE_NAME}",
                severity = LogSeverity.WARNING
            )
            false
        }
    }

    fun launchGeminiLiveApp(context: Context): Boolean {
        val directIntent = context.packageManager.getLaunchIntentForPackage(
            BridgeRuntimeState.GEMINI_PACKAGE_NAME
        )?.apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            )
        }

        val resolvedIntent: Intent
        val launchMethod: String
        if (directIntent != null) {
            resolvedIntent = directIntent
            launchMethod = BridgeRuntimeState.GEMINI_PACKAGE_NAME
        } else {
            // Fallback to ACTION_VOICE_COMMAND (targeted to Google App if present so we don't loop back into Muse Bridge)
            val googleVoiceIntent = Intent(Intent.ACTION_VOICE_COMMAND).apply {
                setPackage(BridgeRuntimeState.GOOGLE_APP_PACKAGE_NAME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val canResolveGoogle = context.packageManager.resolveActivity(googleVoiceIntent, 0) != null
            resolvedIntent = if (canResolveGoogle) {
                googleVoiceIntent
            } else {
                Intent(Intent.ACTION_VOICE_COMMAND).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            launchMethod = "ACTION_VOICE_COMMAND fallback"
        }

        return runCatching {
            val a11y = MuseCallAccessibilityService.getInstance()
            val launcherContext = a11y ?: context
            launcherContext.startActivity(resolvedIntent)
            a11y?.startFastPollingForArmedAction()
            val elapsedMs = if (lastTriggerElapsedMs > 0L) {
                (SystemClock.elapsedRealtime() - lastTriggerElapsedMs).coerceAtLeast(0L)
            } else {
                0L
            }
            val isEnding = BridgeRuntimeState.getActivePendingAction() == PendingAccessibilityAction.END_CALL
            val isCameraMode = BridgeRuntimeState.getArmedTarget() == TargetAssistant.GEMINI_LIVE_CAMERA
            BridgeRuntimeState.addLog(
                title = if (isCameraMode && !isEnding) {
                    "Launched Gemini Camera (+${elapsedMs}ms)"
                } else {
                    "Launched Gemini (+${elapsedMs}ms)"
                },
                detail = when {
                    isEnding -> "Opened $launchMethod; scanning for End Live button"
                    isCameraMode -> "Opened $launchMethod; scanning for Gemini Live & Camera toggle"
                    else -> "Opened $launchMethod; scanning for Gemini Live button"
                },
                severity = LogSeverity.SUCCESS
            )
            true
        }.getOrElse { error ->
            val msg = context.getString(R.string.gemini_not_installed_toast)
            BridgeRuntimeState.addLog(
                title = "Gemini Launch Failed",
                detail = error.message ?: "Unable to launch Google Gemini",
                severity = LogSeverity.WARNING
            )
            BridgeRuntimeState.emitNotice(msg)
            false
        }
    }

    fun launchGoogleMeetApp(context: Context): Boolean {
        val pm = context.packageManager
        val chosenPackage = when {
            pm.getLaunchIntentForPackage(BridgeRuntimeState.GOOGLE_MEET_PACKAGE_NAME) != null ->
                BridgeRuntimeState.GOOGLE_MEET_PACKAGE_NAME
            pm.getLaunchIntentForPackage(BridgeRuntimeState.GOOGLE_MEET_LEGACY_PACKAGE_NAME) != null ->
                BridgeRuntimeState.GOOGLE_MEET_LEGACY_PACKAGE_NAME
            else -> null
        }

        val launchIntent = chosenPackage?.let { pm.getLaunchIntentForPackage(it) }
        if (launchIntent == null) {
            val msg = context.getString(R.string.meet_not_installed_toast)
            BridgeRuntimeState.addLog(
                title = "Google Meet Not Found",
                detail = "Install Google Meet (${BridgeRuntimeState.GOOGLE_MEET_PACKAGE_NAME}) to use hands-free Meet triggers.",
                severity = LogSeverity.WARNING
            )
            BridgeRuntimeState.emitNotice(msg)
            return false
        }

        launchIntent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        )

        return runCatching {
            val a11y = MuseCallAccessibilityService.getInstance()
            val launcherContext = a11y ?: context
            launcherContext.startActivity(launchIntent)
            a11y?.startFastPollingForArmedAction()
            val elapsedMs = if (lastTriggerElapsedMs > 0L) {
                (SystemClock.elapsedRealtime() - lastTriggerElapsedMs).coerceAtLeast(0L)
            } else {
                0L
            }
            val isEnding = BridgeRuntimeState.getActivePendingAction() == PendingAccessibilityAction.END_CALL
            BridgeRuntimeState.addLog(
                title = "Launched Google Meet (+${elapsedMs}ms)",
                detail = if (isEnding) {
                    "Opened $chosenPackage; scanning for Leave Call button"
                } else {
                    "Opened $chosenPackage; scanning for Join button"
                },
                severity = LogSeverity.SUCCESS
            )
            true
        }.getOrElse { error ->
            BridgeRuntimeState.addLog(
                title = "Google Meet Launch Failed",
                detail = error.message ?: "Unable to launch $chosenPackage",
                severity = LogSeverity.WARNING
            )
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun wakeDeviceFull(context: Context, powerManager: PowerManager) {
        runCatching {
            val wakeLock = powerManager.newWakeLock(
                PowerManager.FULL_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "${context.packageName}:MuseTriggerWakeLock"
            )
            wakeLock.acquire(5_000L)
            BridgeRuntimeState.addLog(
                title = "Display Woken",
                detail = "Acquired 5s FULL_WAKE_LOCK for lock-screen unlock",
                severity = LogSeverity.INFO
            )
        }.onFailure {
            BridgeRuntimeState.addLog(
                title = "Wake Lock Skipped",
                detail = it.message ?: "System restricted wake lock",
                severity = LogSeverity.WARNING
            )
        }
    }

    @Suppress("DEPRECATION")
    fun routeBluetoothScoAudio(context: Context) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        BridgeRuntimeState.setScoAudioState(ScoAudioState.ROUTING)

        runCatching {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val availableDevices = audioManager.availableCommunicationDevices
                val targetDevice = availableDevices.firstOrNull { device ->
                    (device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        device.type == AudioDeviceInfo.TYPE_BLE_HEADSET) &&
                        BluetoothGlassesMonitor.isRayBanMetaDeviceName(device.productName?.toString())
                } ?: availableDevices.firstOrNull { device ->
                    device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }

                if (targetDevice != null) {
                    val routed = audioManager.setCommunicationDevice(targetDevice)
                    if (routed) {
                        BridgeRuntimeState.setScoAudioState(ScoAudioState.ACTIVE)
                        BridgeRuntimeState.addLog(
                            title = "SCO Voice Routed",
                            detail = "Bound communication audio to ${targetDevice.productName}",
                            severity = LogSeverity.SUCCESS
                        )
                    } else {
                        BridgeRuntimeState.setScoAudioState(ScoAudioState.IDLE)
                        BridgeRuntimeState.addLog(
                            title = "SCO Route Declined",
                            detail = "System did not bind ${targetDevice.productName}",
                            severity = LogSeverity.WARNING
                        )
                    }
                } else {
                    BridgeRuntimeState.setScoAudioState(ScoAudioState.IDLE)
                    BridgeRuntimeState.addLog(
                        title = "No SCO Device Ready",
                        detail = "No Bluetooth SCO/BLE headset available for voice routing",
                        severity = LogSeverity.INFO
                    )
                }
            } else {
                if (audioManager.isBluetoothScoAvailableOffCall) {
                    audioManager.startBluetoothSco()
                    audioManager.isBluetoothScoOn = true
                    BridgeRuntimeState.addLog(
                        title = "SCO Voice Requested",
                        detail = "Started legacy Bluetooth SCO link for glasses mic/speakers",
                        severity = LogSeverity.SUCCESS
                    )
                } else {
                    BridgeRuntimeState.setScoAudioState(ScoAudioState.IDLE)
                    BridgeRuntimeState.addLog(
                        title = "SCO Unavailable",
                        detail = "Off-call Bluetooth SCO unsupported on this device",
                        severity = LogSeverity.WARNING
                    )
                }
            }
        }.onFailure { error ->
            BridgeRuntimeState.setScoAudioState(ScoAudioState.IDLE)
            BridgeRuntimeState.addLog(
                title = "SCO Routing Error",
                detail = error.message ?: "Failed to route Bluetooth SCO audio",
                severity = LogSeverity.WARNING
            )
        }
    }

    @Suppress("DEPRECATION")
    fun endAudioSession(context: Context, reason: String = "Manual reset") {
        if (MeetingSessionController.isRecording) {
            MeetingSessionController.stopAndAnalyze(context.applicationContext, reason = reason)
            return
        }
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        }
        BridgeRuntimeState.setScoAudioState(ScoAudioState.IDLE)
        BridgeRuntimeState.setCallSessionActive(false)
        MuseTriggerService.onMuseCallEnded()
        ToolkitSoundEffects.playSessionEndedUhOh(context.applicationContext, delayMs = 320L)
        BridgeRuntimeState.addLog(
            title = "Voice Route Released",
            detail = "$reason · Bluetooth audio restored to idle",
            severity = LogSeverity.INFO
        )
    }

    private fun startCooldownTicker(durationSeconds: Int) {
        cooldownJob?.cancel()
        cooldownJob = controllerScope.launch {
            for (sec in durationSeconds downTo 1) {
                BridgeRuntimeState.setCooldownRemainingSec(sec)
                delay(1_000L)
            }
            BridgeRuntimeState.setCooldownRemainingSec(0)
        }
    }

    fun isMuseAppInstalled(context: Context): Boolean {
        return context.packageManager.getLaunchIntentForPackage(
            BridgeRuntimeState.MUSE_PACKAGE_NAME
        ) != null
    }

    fun isGeminiAppInstalled(context: Context): Boolean {
        return context.packageManager.getLaunchIntentForPackage(
            BridgeRuntimeState.GEMINI_PACKAGE_NAME
        ) != null || context.packageManager.getLaunchIntentForPackage(
            BridgeRuntimeState.GOOGLE_APP_PACKAGE_NAME
        ) != null
    }

    fun isGoogleMeetAppInstalled(context: Context): Boolean {
        return context.packageManager.getLaunchIntentForPackage(
            BridgeRuntimeState.GOOGLE_MEET_PACKAGE_NAME
        ) != null || context.packageManager.getLaunchIntentForPackage(
            BridgeRuntimeState.GOOGLE_MEET_LEGACY_PACKAGE_NAME
        ) != null
    }
}
