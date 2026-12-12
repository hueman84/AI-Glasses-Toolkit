package com.example.bridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.data.SecurePinStorage
import com.example.data.TargetAssistant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import kotlin.math.abs

class MuseCallAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var unlockJob: Job? = null
    private var cameraToggleJob: Job? = null

    private var lastAutoClickElapsedMs: Long = 0L
    private var lastAutoClickAction: PendingAccessibilityAction = PendingAccessibilityAction.NONE
    private var lastDiagnosticLogElapsedMs: Long = 0L
    private var pollAttemptsRemaining: Int = 0
    private var settleScheduled: Boolean = false
    private var postTapTraceUntilMs: Long = 0L
    private var lastPostTapSummary: String = ""
    private var startCallRetryPending: Boolean = false
    private var startCallRetryTarget: TargetAssistant = TargetAssistant.MUSE
    private var startCallRetriesRemaining: Int = 0
    private var missingMuseWindowChecks: Int = 0
    private var endCallRetryPending: Boolean = false
    private var endCallRetryTarget: TargetAssistant = TargetAssistant.MUSE
    private var pendingRelockAfterVerifiedStart: Boolean = false
    private var pendingRelockAfterVerifiedEnd: Boolean = false
    @Volatile
    private var armedCallConnectedChimeTarget: TargetAssistant? = null
    private var lastCallConnectedChimeAtMs: Long = 0L
    private var museChatRecoveryAttempts: Int = 0
    private var lastMuseChatRecoveryAtMs: Long = 0L

    private val retryScanRunnable = object : Runnable {
        override fun run() {
            val pending = BridgeRuntimeState.getActivePendingAction()
            val target = BridgeRuntimeState.getArmedTarget() ?: TargetAssistant.MUSE
            if (pending == PendingAccessibilityAction.NONE || pollAttemptsRemaining <= 0) {
                if (pending == PendingAccessibilityAction.START_CALL && pollAttemptsRemaining <= 0) {
                    val activePkg = rootInActiveWindow?.packageName?.toString() ?: "none"
                    BridgeRuntimeState.addLog(
                        title = "${target.shortLabel} Scan Timed Out",
                        detail = "Launch button not detected before scan limit (active window: $activePkg)",
                        severity = LogSeverity.WARNING
                    )
                }
                pollAttemptsRemaining = 0
                return
            }
            pollAttemptsRemaining--

            val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (!keyguardManager.isKeyguardLocked) {
                val root = findTargetWindowRoot(target)
                if (root != null) {
                    if (processPendingAction(root, pending, target, allowSettleDelay = false)) {
                        pollAttemptsRemaining = 0
                        return
                    }
                }
            }

            if (pollAttemptsRemaining > 0) {
                mainHandler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
    }

    private val settledTapRunnable = Runnable {
        settleScheduled = false
        val pending = BridgeRuntimeState.getActivePendingAction()
        if (pending != PendingAccessibilityAction.START_CALL) return@Runnable
        val target = BridgeRuntimeState.getArmedTarget() ?: TargetAssistant.MUSE
        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (keyguardManager.isKeyguardLocked) return@Runnable
        val root = findTargetWindowRoot(target)
        if (root == null) {
            scheduleRetryPolling()
            return@Runnable
        }
        if (!processPendingAction(root, pending, target, allowSettleDelay = false)) {
            scheduleRetryPolling()
        }
    }

    private val verifyStartCallRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!startCallRetryPending) return
            val target = startCallRetryTarget

            val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (keyguardManager.isKeyguardLocked) {
                startCallRetryPending = false
                startCallRetriesRemaining = 0
                missingMuseWindowChecks = 0
                pendingRelockAfterVerifiedStart = false
                return
            }

            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val root = findTargetWindowRoot(target)
            if (root == null) {
                val activePkg = rootInActiveWindow?.packageName?.toString()
                val isTransient = activePkg == null || activePkg == SYSTEM_UI_PACKAGE
                missingMuseWindowChecks++
                // Don't abort on a single null/SystemUI frame (e.g. splash transition or volume HUD)
                if ((isTransient && missingMuseWindowChecks <= 6) || missingMuseWindowChecks < 2) {
                    mainHandler.removeCallbacks(this)
                    mainHandler.postDelayed(this, 300L)
                    return
                }
                startCallRetryPending = false
                startCallRetriesRemaining = 0
                missingMuseWindowChecks = 0
                if (pendingRelockAfterVerifiedStart) {
                    pendingRelockAfterVerifiedStart = false
                    scheduleRelock(RE_LOCK_DELAY_MS)
                }
                return
            }
            missingMuseWindowChecks = 0

            // Check if the voice/video session is already live!
            val museRedPhoneVisible = target == TargetAssistant.MUSE && findEndCallNode(root) != null
            if (museRedPhoneVisible) {
                maybePlayCallConnectedChime(TargetAssistant.MUSE, "Top-right phone icon turned red")
            }
            val callConnected = when (target) {
                TargetAssistant.MUSE -> museRedPhoneVisible ||
                    BluetoothGlassesMonitor.isVoiceAudioMode(audioManager) ||
                    BluetoothGlassesMonitor.isScoAudioActive(audioManager)
                TargetAssistant.GEMINI_LIVE,
                TargetAssistant.GEMINI_LIVE_CAMERA -> findGeminiEndLiveNode(root) != null ||
                    MuseMediaListenerService.isGeminiLiveNotificationActive() ||
                    BluetoothGlassesMonitor.isVoiceAudioMode(audioManager) ||
                    BluetoothGlassesMonitor.isScoAudioActive(audioManager)
                TargetAssistant.GOOGLE_MEET -> findGoogleMeetEndCallNode(root) != null ||
                    MuseMediaListenerService.isGoogleMeetNotificationActive() ||
                    BluetoothGlassesMonitor.isVoiceAudioMode(audioManager) ||
                    BluetoothGlassesMonitor.isScoAudioActive(audioManager)
                TargetAssistant.MEETING_NOTES -> true
            }
            if (callConnected) {
                completeVerifiedCallStart(target)
                return
            }

            // Cold-launched Meta Muse / Gemini / Google Meet can swallow early taps while hydrating.
            // Retry rapidly with alternating gesture tap & ACTION_CLICK until the call connects.
            val retryMatch = when (target) {
                TargetAssistant.MUSE -> if (isMuseNavigationDrawerOpen(root)) null else findTopRightTelephoneCandidate(root)
                TargetAssistant.GEMINI_LIVE,
                TargetAssistant.GEMINI_LIVE_CAMERA -> findGeminiLiveButtonCandidate(root)
                TargetAssistant.GOOGLE_MEET -> findGoogleMeetJoinButtonCandidate(root)
                TargetAssistant.MEETING_NOTES -> null
            }
            if (retryMatch != null && startCallRetriesRemaining > 0) {
                val attemptNum = MAX_START_CALL_RETRIES - startCallRetriesRemaining + 1
                startCallRetriesRemaining--
                val method = if (attemptNum % 2 == 1) {
                    if (dispatchTapGesture(retryMatch.bounds.exactCenterX(), retryMatch.bounds.exactCenterY())) {
                        "gesture tap"
                    } else {
                        performDirectTap(retryMatch.targetNode, retryMatch.bounds)
                    }
                } else {
                    performDirectTap(retryMatch.targetNode, retryMatch.bounds)
                }

                if (method != null) {
                    lastAutoClickElapsedMs = SystemClock.elapsedRealtime()
                    lastAutoClickAction = PendingAccessibilityAction.START_CALL
                    BridgeRuntimeState.setCallSessionActive(true, target)
                    BridgeRuntimeState.addLog(
                        title = "Retried ${target.shortLabel} Tap (#$attemptNum)",
                        detail = "Session had not started yet; dispatched $method at @(${retryMatch.bounds.centerX()},${retryMatch.bounds.centerY()})",
                        severity = LogSeverity.SUCCESS
                    )
                    if (startCallRetriesRemaining > 0) {
                        mainHandler.removeCallbacks(this)
                        mainHandler.postDelayed(this, nextVerifyStartDelayMs(attemptNum))
                        return
                    }
                    if (target == TargetAssistant.MUSE) {
                        mainHandler.removeCallbacks(confirmStartCallRunnable)
                        mainHandler.postDelayed(confirmStartCallRunnable, 2_000L)
                    }
                } else {
                    BridgeRuntimeState.setCallSessionActive(false)
                    MuseTriggerService.onMuseCallEnded(yieldToMusicFirst = false)
                }
            } else if (retryMatch == null && startCallRetriesRemaining > 0) {
                val attemptNum = MAX_START_CALL_RETRIES - startCallRetriesRemaining + 1
                startCallRetriesRemaining--
                mainHandler.removeCallbacks(this)
                mainHandler.postDelayed(this, nextVerifyStartDelayMs(attemptNum))
                return
            }

            startCallRetryPending = false
            startCallRetriesRemaining = 0
            missingMuseWindowChecks = 0
            if (pendingRelockAfterVerifiedStart) {
                pendingRelockAfterVerifiedStart = false
                scheduleRelock(RE_LOCK_DELAY_MS)
            }
        }
    }

    private fun completeVerifiedCallStart(target: TargetAssistant = startCallRetryTarget) {
        startCallRetryPending = false
        startCallRetriesRemaining = 0
        missingMuseWindowChecks = 0
        mainHandler.removeCallbacks(verifyStartCallRunnable)
        mainHandler.removeCallbacks(confirmStartCallRunnable)
        BridgeRuntimeState.setCallSessionActive(true, target)
        if (target == TargetAssistant.GEMINI_LIVE) {
            maybePlayCallConnectedChime(TargetAssistant.GEMINI_LIVE, "Gemini Live session active")
        } else if (target == TargetAssistant.GEMINI_LIVE_CAMERA) {
            // Keep screen awake for live camera streaming and click Gemini Live's camera toggle button
            pendingRelockAfterVerifiedStart = false
            startGeminiLiveCameraToggleLoop()
        }
        if (pendingRelockAfterVerifiedStart) {
            pendingRelockAfterVerifiedStart = false
            scheduleRelock(RE_LOCK_AFTER_VERIFIED_START_MS)
        }
    }

    private fun nextVerifyStartDelayMs(completedAttempts: Int): Long {
        val index = completedAttempts.coerceIn(0, VERIFY_START_CALL_INTERVALS_MS.lastIndex)
        return VERIFY_START_CALL_INTERVALS_MS[index]
    }

    private val confirmStartCallRunnable = Runnable {
        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (keyguardManager.isKeyguardLocked) return@Runnable
        val root = rootInActiveWindow ?: return@Runnable
        if (root.packageName?.toString() != BridgeRuntimeState.MUSE_PACKAGE_NAME) return@Runnable
        if (findEndCallNode(root) == null && findTopRightTelephoneCandidate(root) != null) {
            BridgeRuntimeState.setCallSessionActive(false)
            MuseTriggerService.onMuseCallEnded(yieldToMusicFirst = false)
        }
    }

    private val verifyEndCallRunnable = Runnable {
        if (!endCallRetryPending) return@Runnable
        endCallRetryPending = false
        val target = endCallRetryTarget

        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (keyguardManager.isKeyguardLocked) {
            pendingRelockAfterVerifiedEnd = false
            return@Runnable
        }

        val root = findTargetWindowRoot(target)
        if (root != null) {
            val stillLiveEndCall = when (target) {
                TargetAssistant.MUSE -> findEndCallNode(root)
                TargetAssistant.GEMINI_LIVE,
                TargetAssistant.GEMINI_LIVE_CAMERA -> findGeminiEndLiveNode(
                    root = root,
                    logDiagnostics = true,
                    allowUnlabeledBottomRowFallback = true
                )
                TargetAssistant.GOOGLE_MEET -> findGoogleMeetEndCallNode(root)
                TargetAssistant.MEETING_NOTES -> null
            }
            if (stillLiveEndCall != null) {
                val clickable = findClickableSelfOrAncestor(stillLiveEndCall) ?: stillLiveEndCall
                val bounds = Rect().also { clickable.getBoundsInScreen(it) }
                val retried = dispatchTapGesture(bounds.exactCenterX(), bounds.exactCenterY()) ||
                    performDirectTap(clickable, bounds) != null
                if (retried) {
                    lastAutoClickElapsedMs = SystemClock.elapsedRealtime()
                    lastAutoClickAction = PendingAccessibilityAction.END_CALL
                    BridgeRuntimeState.setCallSessionActive(false)
                    BridgeRuntimeState.addLog(
                        title = "Retried ${target.shortLabel} Hang-Up Tap",
                        detail = "End button stayed visible; dispatched gesture tap at @(${bounds.centerX()},${bounds.centerY()})",
                        severity = LogSeverity.SUCCESS
                    )
                }
            }
        } else if (target.isGeminiLiveFamily && MuseMediaListenerService.isGeminiLiveNotificationActive()) {
            val notifAction = MuseMediaListenerService.endGeminiLiveViaNotification()
            if (notifAction != null) {
                BridgeRuntimeState.setCallSessionActive(false)
                BridgeRuntimeState.addLog(
                    title = "Retried Gemini End (Notification)",
                    detail = "Invoked \"$notifAction\" notification action",
                    severity = LogSeverity.SUCCESS
                )
            }
        } else if (target == TargetAssistant.GOOGLE_MEET && MuseMediaListenerService.isGoogleMeetNotificationActive()) {
            val notifAction = MuseMediaListenerService.endGoogleMeetViaNotification()
            if (notifAction != null) {
                BridgeRuntimeState.setCallSessionActive(false)
                BridgeRuntimeState.addLog(
                    title = "Retried Meet Leave (Notification)",
                    detail = "Invoked \"$notifAction\" notification action",
                    severity = LogSeverity.SUCCESS
                )
            }
        }

        if (pendingRelockAfterVerifiedEnd) {
            pendingRelockAfterVerifiedEnd = false
            scheduleRelock(RE_LOCK_AFTER_END_CALL_MS)
        }
    }

    private val relockScreenRunnable = Runnable {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val locked = performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            BridgeRuntimeState.addLog(
                title = if (locked) "Re-Locked Screen" else "Re-Lock Skipped",
                detail = if (locked) {
                    "Locked phone after assistant action; Bluetooth voice stays active"
                } else {
                    "System declined GLOBAL_ACTION_LOCK_SCREEN"
                },
                severity = if (locked) LogSeverity.SUCCESS else LogSeverity.WARNING
            )
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        BridgeRuntimeState.setAccessibilityConnected(true)
        BridgeRuntimeState.addLog(
            title = "Accessibility Connected",
            detail = "Monitoring Meta Muse, Gemini Live, Google Meet & lock-screen unlock flow",
            severity = LogSeverity.SUCCESS
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        val isMusePkg = pkg == BridgeRuntimeState.MUSE_PACKAGE_NAME
        val isGeminiPkg = BridgeRuntimeState.isGeminiPackage(pkg)
        val isMeetPkg = BridgeRuntimeState.isGoogleMeetPackage(pkg)
        if (!isMusePkg && !isGeminiPkg && !isMeetPkg) return

        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (keyguardManager.isKeyguardLocked) return

        val now = SystemClock.elapsedRealtime()

        if (isMusePkg) {
            val root = findMuseWindowRoot() ?: event.source ?: return
            if (root.packageName?.toString() != BridgeRuntimeState.MUSE_PACKAGE_NAME) return

            if (now < postTapTraceUntilMs) {
                logPostTapScreenState(root, now)
            }

            val liveCallDetected = findEndCallNode(root) != null
            val isBackOnChatScreen = findTopRightTelephoneCandidate(root) != null
            val justTappedEndCall = lastAutoClickAction == PendingAccessibilityAction.END_CALL &&
                now - lastAutoClickElapsedMs < 4_000L
            if (liveCallDetected && !justTappedEndCall) {
                // Play the call chime strictly once the top-right phone icon turns red!
                maybePlayCallConnectedChime(TargetAssistant.MUSE, "Top-right phone icon turned red")
                if (startCallRetryPending && startCallRetryTarget == TargetAssistant.MUSE) {
                    completeVerifiedCallStart(TargetAssistant.MUSE)
                } else if (!BridgeRuntimeState.isCallSessionActive.value) {
                    BridgeRuntimeState.setCallSessionActive(true, TargetAssistant.MUSE)
                }
            } else if (isBackOnChatScreen &&
                BridgeRuntimeState.isCallSessionActive.value &&
                BridgeRuntimeState.activeCallTarget.value == TargetAssistant.MUSE &&
                !startCallRetryPending &&
                now - lastAutoClickElapsedMs > 4_000L
            ) {
                // Only clear active call state when Meta Muse positively returns to the chat screen (Telephone icon visible)
                if (armedCallConnectedChimeTarget == TargetAssistant.MUSE) {
                    armedCallConnectedChimeTarget = null
                }
                BridgeRuntimeState.setCallSessionActive(false)
                MuseTriggerService.onMuseCallEnded()
                ToolkitSoundEffects.playSessionEndedUhOh(applicationContext, delayMs = 320L)
            }

            val pending = BridgeRuntimeState.getActivePendingAction()
            val armedTarget = BridgeRuntimeState.getArmedTarget()
            if (pending == PendingAccessibilityAction.NONE || armedTarget != TargetAssistant.MUSE) return

            if (!processPendingAction(root, pending, TargetAssistant.MUSE, allowSettleDelay = false)) {
                scheduleRetryPolling()
            }
            return
        }

        if (isMeetPkg) {
            val root = findGoogleMeetWindowRoot() ?: event.source ?: return
            if (!BridgeRuntimeState.isGoogleMeetPackage(root.packageName?.toString())) return

            val meetCallDetected = findGoogleMeetEndCallNode(root) != null
            val isBackOnMeetHome = !meetCallDetected && isGoogleMeetHomeScreen(root)
            val justTappedEndCall = lastAutoClickAction == PendingAccessibilityAction.END_CALL &&
                now - lastAutoClickElapsedMs < 4_000L

            if (meetCallDetected && !justTappedEndCall) {
                if (startCallRetryPending && startCallRetryTarget == TargetAssistant.GOOGLE_MEET) {
                    completeVerifiedCallStart(TargetAssistant.GOOGLE_MEET)
                }
                if (!BridgeRuntimeState.isCallSessionActive.value ||
                    BridgeRuntimeState.activeCallTarget.value != TargetAssistant.GOOGLE_MEET
                ) {
                    BridgeRuntimeState.setCallSessionActive(true, TargetAssistant.GOOGLE_MEET)
                    MuseTriggerService.releaseMediaFocusForCall()
                }
            } else if (isBackOnMeetHome &&
                BridgeRuntimeState.isCallSessionActive.value &&
                BridgeRuntimeState.activeCallTarget.value == TargetAssistant.GOOGLE_MEET &&
                !startCallRetryPending &&
                now - lastAutoClickElapsedMs > 4_000L &&
                !MuseMediaListenerService.isGoogleMeetNotificationActive()
            ) {
                BridgeRuntimeState.setCallSessionActive(false)
                MuseTriggerService.onMuseCallEnded()
                ToolkitSoundEffects.playSessionEndedUhOh(applicationContext, delayMs = 320L)
            }

            val pending = BridgeRuntimeState.getActivePendingAction()
            val armedTarget = BridgeRuntimeState.getArmedTarget()
            if (pending == PendingAccessibilityAction.NONE || armedTarget != TargetAssistant.GOOGLE_MEET) return

            if (!processPendingAction(root, pending, TargetAssistant.GOOGLE_MEET, allowSettleDelay = false)) {
                scheduleRetryPolling()
            }
            return
        }

        // Gemini Live package event (com.google.android.apps.bard or com.google.android.googlequicksearchbox)
        val root = findGeminiWindowRoot() ?: event.source ?: return
        if (!BridgeRuntimeState.isGeminiPackage(root.packageName?.toString())) return

        val geminiLiveDetected = findGeminiEndLiveNode(root) != null
        val isBackOnGeminiChat = !geminiLiveDetected && isGeminiIdleChatScreen(root)
        val justTappedEndCall = lastAutoClickAction == PendingAccessibilityAction.END_CALL &&
            now - lastAutoClickElapsedMs < 4_000L

        if (geminiLiveDetected && !justTappedEndCall) {
            maybePlayCallConnectedChime(TargetAssistant.GEMINI_LIVE, "Gemini Live UI connected")
            if (startCallRetryPending && startCallRetryTarget.isGeminiLiveFamily) {
                completeVerifiedCallStart(startCallRetryTarget)
            }
            val currentTarget = BridgeRuntimeState.activeCallTarget.value
            if (!BridgeRuntimeState.isCallSessionActive.value ||
                currentTarget?.isGeminiLiveFamily != true
            ) {
                val resolvedTarget = if (currentTarget == TargetAssistant.GEMINI_LIVE_CAMERA ||
                    BridgeRuntimeState.getArmedTarget() == TargetAssistant.GEMINI_LIVE_CAMERA
                ) {
                    TargetAssistant.GEMINI_LIVE_CAMERA
                } else {
                    TargetAssistant.GEMINI_LIVE
                }
                BridgeRuntimeState.setCallSessionActive(true, resolvedTarget)
                MuseTriggerService.releaseMediaFocusForCall()
            }
        } else if (isBackOnGeminiChat &&
            BridgeRuntimeState.isCallSessionActive.value &&
            BridgeRuntimeState.activeCallTarget.value?.isGeminiLiveFamily == true &&
            !startCallRetryPending &&
            now - lastAutoClickElapsedMs > 4_000L &&
            !MuseMediaListenerService.isGeminiLiveNotificationActive()
        ) {
            if (armedCallConnectedChimeTarget?.isGeminiLiveFamily == true) {
                armedCallConnectedChimeTarget = null
            }
            cancelGeminiCameraToggleLoop()
            BridgeRuntimeState.setCallSessionActive(false)
            MuseTriggerService.onMuseCallEnded()
            ToolkitSoundEffects.playSessionEndedUhOh(applicationContext, delayMs = 320L)
        }

        val pending = BridgeRuntimeState.getActivePendingAction()
        val armedTarget = BridgeRuntimeState.getArmedTarget()
        if (pending == PendingAccessibilityAction.NONE || armedTarget?.isGeminiLiveFamily != true) return

        if (!processPendingAction(root, pending, armedTarget, allowSettleDelay = false)) {
            scheduleRetryPolling()
        }
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null || event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) {
            return false
        }
        when (event.keyCode) {
            // Observe hardware/BT volume-down presses during active sessions so 2x swipe back still works
            // even when Android suppresses VOLUME_CHANGED_ACTION at volume 0 (always return false so OS handling is untouched).
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                MuseTriggerService.onVolumeDownKeyObserved()
                return false
            }
            // Observe Bluetooth Tap & Hold assist keys and route to unified Slot 4 action.
            KeyEvent.KEYCODE_ASSIST,
            KeyEvent.KEYCODE_VOICE_ASSIST -> {
                return MuseTriggerService.onHoldAssistKeyObserved()
            }
        }
        return false
    }

    override fun onInterrupt() {
        stopAllTimers()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        stopAllTimers()
        cancelHandsFreeUnlock()
        cancelGeminiCameraToggleLoop()
        BridgeRuntimeState.setAccessibilityConnected(false)
        instanceRef = WeakReference(null)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopAllTimers()
        cancelHandsFreeUnlock()
        cancelGeminiCameraToggleLoop()
        serviceScope.cancel()
        BridgeRuntimeState.setAccessibilityConnected(false)
        instanceRef = WeakReference(null)
        super.onDestroy()
    }

    fun cancelHandsFreeUnlock() {
        unlockJob?.cancel()
        unlockJob = null
    }

    fun cancelGeminiCameraToggleLoop() {
        cameraToggleJob?.cancel()
        cameraToggleJob = null
    }

    /**
     * Polls rootInActiveWindow every 250ms for up to 3 seconds after entering Gemini Live
     * to find and click the camera/video feed toggle button (excluding camera flip/switch buttons).
     * If not found within 3 seconds, logs a clear debug message and leaves the user safely inside
     * standard Gemini Live.
     */
    fun startGeminiLiveCameraToggleLoop() {
        cancelGeminiCameraToggleLoop()
        cameraToggleJob = serviceScope.launch {
            val startedAtMs = SystemClock.elapsedRealtime()
            val deadlineMs = startedAtMs + GEMINI_CAMERA_POLL_TIMEOUT_MS
            var attempts = 0

            while (SystemClock.elapsedRealtime() < deadlineMs) {
                attempts++
                val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                if (!keyguardManager.isKeyguardLocked) {
                    val activeRoot = rootInActiveWindow?.takeIf {
                        BridgeRuntimeState.isGeminiPackage(it.packageName?.toString())
                    } ?: findGeminiWindowRoot()

                    if (activeRoot != null && !isGeminiIdleChatScreen(activeRoot)) {
                        if (isGeminiLiveCameraAlreadyActive(activeRoot)) {
                            val elapsedMs = (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(0L)
                            Log.d(A11Y_TAG, "Gemini Live camera feed already active (+${elapsedMs}ms, attempt #$attempts)")
                            BridgeRuntimeState.addLog(
                                title = "Gemini Camera Already On",
                                detail = "Live camera stream is already active (+${elapsedMs}ms)",
                                severity = LogSeverity.SUCCESS
                            )
                            cameraToggleJob = null
                            return@launch
                        }

                        val cameraCandidate = findGeminiLiveCameraButtonNode(activeRoot)
                        if (cameraCandidate != null) {
                            val clicked = cameraCandidate.targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            val method = if (clicked) {
                                "ACTION_CLICK"
                            } else if (dispatchTapGesture(
                                    cameraCandidate.bounds.exactCenterX(),
                                    cameraCandidate.bounds.exactCenterY()
                                )
                            ) {
                                "gesture tap"
                            } else {
                                null
                            }

                            if (method != null) {
                                val elapsedMs = (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(0L)
                                val nodeDesc = describeNodeWithBounds(cameraCandidate.targetNode, cameraCandidate.bounds)
                                Log.d(
                                    A11Y_TAG,
                                    "Enabled Gemini Live camera ($method) in +${elapsedMs}ms (attempt #$attempts): $nodeDesc"
                                )
                                BridgeRuntimeState.addLog(
                                    title = "Enabled Gemini Live Camera",
                                    detail = "${cameraCandidate.reason} ($method, +${elapsedMs}ms): $nodeDesc",
                                    severity = LogSeverity.SUCCESS
                                )
                                cameraToggleJob = null
                                return@launch
                            }
                        }
                    }
                }

                val remainingMs = deadlineMs - SystemClock.elapsedRealtime()
                if (remainingMs <= 0L) break
                delay(minOf(GEMINI_CAMERA_POLL_INTERVAL_MS, remainingMs))
            }

            Log.w(
                A11Y_TAG,
                "Gemini Live camera toggle button not found within ${GEMINI_CAMERA_POLL_TIMEOUT_MS}ms ($attempts checks); staying in standard Gemini Live."
            )
            BridgeRuntimeState.addLog(
                title = "Gemini Camera Button Not Found",
                detail = "Camera toggle not detected within 3s ($attempts checks); staying safely in standard Gemini Live",
                severity = LogSeverity.WARNING
            )
            cameraToggleJob = null
        }
    }

    /**
     * Executes the hands-free lock screen swipe + PIN keypad entry sequence using the encrypted PIN.
     * - Starts swipes from the bottom edge off-center (25% X, 92% Y) to avoid hitting the
     *   under-display fingerprint sensor and retries up to 3 times to bypass biometric overlays.
     * - Enters each digit strictly inside com.android.systemui windows (never touching other apps).
     * - Presses the Enter/Confirm key (found by label/ID or bottom-row position next to '0')
     *   when Auto-confirm is off, OR as an automatic fallback if still locked 400ms after the last digit.
     * - Immediately zeroes temporary PIN characters in memory in a finally block.
     */
    fun performHandsFreeUnlock(autoConfirmPin: Boolean) {
        unlockJob?.cancel()
        unlockJob = serviceScope.launch {
            val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            val pinChars: CharArray = SecurePinStorage(applicationContext).readPinChars() ?: run {
                BridgeRuntimeState.addLog(
                    title = "Auto-Unlock Aborted",
                    detail = "No encrypted PIN saved in AI Assistant Bridge",
                    severity = LogSeverity.WARNING
                )
                return@launch
            }

            try {
                // Smart wake wait: skip blind 350ms sleep if screen is already interactive or keypad is already up
                val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
                if (!powerManager.isInteractive) {
                    var wakeWaited = 0L
                    while (!powerManager.isInteractive && wakeWaited < LOCK_SCREEN_WAKE_MAX_WAIT_MS) {
                        delay(30L)
                        wakeWaited += 30L
                    }
                    delay(LOCK_SCREEN_WAKE_SETTLE_MS)
                } else if (!isKeyguardKeypadVisible()) {
                    delay(40L)
                }
                if (!keyguardManager.isKeyguardLocked) return@launch

                // Reveal the PIN keypad: try clicking "Use PIN" if a biometric dialog is up,
                // otherwise swipe up from the bottom off-center edge (avoiding center fingerprint sensor)
                var keypadVisible = isKeyguardKeypadVisible()
                var swipeAttempts = 0
                while (!keypadVisible && keyguardManager.isKeyguardLocked && swipeAttempts < MAX_SWIPE_ATTEMPTS) {
                    swipeAttempts++

                    val usePinButton = findBiometricUsePinNode()
                    if (usePinButton != null) {
                        val bounds = Rect().also { usePinButton.getBoundsInScreen(it) }
                        performDirectTap(usePinButton, bounds)
                        BridgeRuntimeState.addLog(
                            title = "Bypassed Biometric Prompt",
                            detail = "Tapped Use PIN button (attempt $swipeAttempts)",
                            severity = LogSeverity.INFO
                        )
                    } else {
                        val metrics = resources.displayMetrics
                        // Off-center X (25%) & near-bottom Y (92%) avoids center fingerprint sensor
                        val swipeX = if (swipeAttempts % 2 == 1) {
                            metrics.widthPixels * 0.25f
                        } else {
                            metrics.widthPixels * 0.75f
                        }
                        val startY = metrics.heightPixels * 0.92f
                        val endY = metrics.heightPixels * 0.20f
                        dispatchSwipeGesture(swipeX, startY, swipeX, endY, SWIPE_DURATION_MS)
                        BridgeRuntimeState.addLog(
                            title = "Lock Screen Swiped",
                            detail = "Upward swipe #$swipeAttempts from bottom edge to open PIN pad",
                            severity = LogSeverity.INFO
                        )
                    }

                    // Poll rapidly for the PIN keypad via fast ViewId lookup
                    var waitedMs = 0L
                    while (waitedMs < KEYPAD_RENDER_DELAY_MS) {
                        delay(KEYPAD_POLL_STEP_MS)
                        waitedMs += KEYPAD_POLL_STEP_MS
                        keypadVisible = isKeyguardKeypadVisible()
                        if (keypadVisible || !keyguardManager.isKeyguardLocked) break
                    }
                }

                if (!keyguardManager.isKeyguardLocked) return@launch

                if (!keypadVisible) {
                    BridgeRuntimeState.addLog(
                        title = "PIN Keypad Not Detected",
                        detail = "SystemUI keypad did not appear after $swipeAttempts swipes",
                        severity = LogSeverity.WARNING
                    )
                    return@launch
                }

                // Cache all digit nodes once (via fast ViewId lookup) instead of re-crawling 600 nodes per digit
                val cachedDigits = collectKeyguardDigitMap()
                val cachedEnterNode = if (!autoConfirmPin) findKeyguardEnterNode() else null

                // Tap each PIN digit sequentially (never log any digit)
                var digitsTapped = 0
                for (i in pinChars.indices) {
                    if (!keyguardManager.isKeyguardLocked) break
                    val digit = pinChars[i]
                    val cachedNode = cachedDigits[digit]
                    var tapped = false
                    if (cachedNode != null && cachedNode.isClickable && cachedNode.isEnabled) {
                        tapped = cachedNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                    if (!tapped) {
                        val freshNode = findKeyguardDigitNode(digit)
                        if (freshNode != null) {
                            val bounds = Rect().also { freshNode.getBoundsInScreen(it) }
                            tapped = performDirectTap(freshNode, bounds) != null
                        }
                    }
                    if (tapped) {
                        digitsTapped++
                    }
                    if (i < pinChars.lastIndex) {
                        delay(PIN_DIGIT_DELAY_MS)
                    }
                }

                // Press Enter if Auto-confirm is OFF, OR as a safety fallback if still locked after auto-confirm check
                if (keyguardManager.isKeyguardLocked) {
                    if (autoConfirmPin) {
                        delay(AUTO_CONFIRM_CHECK_DELAY_MS)
                    } else {
                        delay(PIN_ENTER_DELAY_MS)
                    }

                    if (keyguardManager.isKeyguardLocked) {
                        val enterNode = cachedEnterNode ?: findKeyguardEnterNode()
                        if (enterNode != null) {
                            val bounds = Rect().also { enterNode.getBoundsInScreen(it) }
                            var method = if (enterNode.isClickable && enterNode.isEnabled &&
                                enterNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            ) {
                                "ACTION_CLICK"
                            } else {
                                null
                            }
                            if (method == null) {
                                val freshEnter = findKeyguardEnterNode()
                                if (freshEnter != null) {
                                    val freshBounds = Rect().also { freshEnter.getBoundsInScreen(it) }
                                    method = performDirectTap(freshEnter, freshBounds)
                                }
                            }
                            BridgeRuntimeState.addLog(
                                title = "Tapped PIN Enter",
                                detail = "Confirmed PIN ($method) via ${describeNodeWithBounds(enterNode, bounds)}",
                                severity = LogSeverity.INFO
                            )
                        } else {
                            BridgeRuntimeState.addLog(
                                title = "PIN Enter Button Missing",
                                detail = "Could not locate Enter/OK button on SystemUI keypad",
                                severity = LogSeverity.WARNING
                            )
                        }
                    }
                }

                BridgeRuntimeState.addLog(
                    title = "PIN Entry Complete",
                    detail = if (digitsTapped == pinChars.size) {
                        "Entered saved PIN on lock screen keypad"
                    } else {
                        "Tapped $digitsTapped/${pinChars.size} keypad digits"
                    },
                    severity = if (digitsTapped == pinChars.size) LogSeverity.INFO else LogSeverity.WARNING
                )
            } finally {
                // Immediately scrub temporary PIN digits from memory
                pinChars.fill('\u0000')
            }
        }
    }

    fun armCallConnectedChime(target: TargetAssistant) {
        armedCallConnectedChimeTarget = target
        lastCallConnectedChimeAtMs = 0L
    }

    fun clearArmedCallConnectedChime() {
        armedCallConnectedChimeTarget = null
    }

    fun notifyGeminiLiveConnectedFromNotification() {
        maybePlayCallConnectedChime(TargetAssistant.GEMINI_LIVE, "Gemini Live notification active")
    }

    private fun maybePlayCallConnectedChime(target: TargetAssistant, reason: String) {
        if (armedCallConnectedChimeTarget != target) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastCallConnectedChimeAtMs < 4_000L) return
        armedCallConnectedChimeTarget = null
        lastCallConnectedChimeAtMs = now
        when (target) {
            TargetAssistant.GEMINI_LIVE -> ToolkitSoundEffects.playGeminiCallChime(
                context = applicationContext,
                waitForVoiceRoute = true
            )
            else -> ToolkitSoundEffects.playMuseCallChime(
                context = applicationContext,
                waitForVoiceRoute = true
            )
        }
        BridgeRuntimeState.addLog(
            title = "${target.shortLabel} Connected",
            detail = "$reason · played ${target.shortLabel} chorus",
            severity = LogSeverity.SUCCESS
        )
    }

    fun resetDebounceForNewTrigger() {
        lastAutoClickElapsedMs = 0L
        lastAutoClickAction = PendingAccessibilityAction.NONE
        museChatRecoveryAttempts = 0
        lastMuseChatRecoveryAtMs = 0L
        cancelGeminiCameraToggleLoop()
        stopScanTimers()
    }

    fun startFastPollingForArmedAction() {
        if (BridgeRuntimeState.getActivePendingAction() == PendingAccessibilityAction.NONE) return
        settleScheduled = false
        mainHandler.removeCallbacks(settledTapRunnable)
        mainHandler.removeCallbacks(retryScanRunnable)
        pollAttemptsRemaining = MAX_POLL_ATTEMPTS
        mainHandler.postDelayed(retryScanRunnable, POLL_INTERVAL_MS)
    }

    fun triggerImmediateScanIfInTarget(
        action: PendingAccessibilityAction,
        target: TargetAssistant = TargetAssistant.MUSE,
        allowSettleDelay: Boolean = false
    ): Boolean {
        scheduleRetryPolling()
        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (keyguardManager.isKeyguardLocked) return false

        val root = findTargetWindowRoot(target) ?: return false
        return processPendingAction(root, action, target, allowSettleDelay = allowSettleDelay)
    }

    fun detectActiveLiveCallTarget(): TargetAssistant? {
        val active = rootInActiveWindow
        val activePkg = active?.packageName?.toString()
        if (active != null && activePkg == BridgeRuntimeState.MUSE_PACKAGE_NAME && findEndCallNode(active) != null) {
            return TargetAssistant.MUSE
        }
        if (active != null && BridgeRuntimeState.isGeminiPackage(activePkg) && findGeminiEndLiveNode(active) != null) {
            return TargetAssistant.GEMINI_LIVE
        }
        if (active != null && BridgeRuntimeState.isGoogleMeetPackage(activePkg) && findGoogleMeetEndCallNode(active) != null) {
            return TargetAssistant.GOOGLE_MEET
        }

        findMuseWindowRoot()?.let { museRoot ->
            if (findEndCallNode(museRoot) != null) {
                return TargetAssistant.MUSE
            }
        }
        findGeminiWindowRoot()?.let { geminiRoot ->
            if (findGeminiEndLiveNode(geminiRoot) != null) {
                return TargetAssistant.GEMINI_LIVE
            }
        }
        findGoogleMeetWindowRoot()?.let { meetRoot ->
            if (findGoogleMeetEndCallNode(meetRoot) != null) {
                return TargetAssistant.GOOGLE_MEET
            }
        }
        return null
    }

    fun isLiveCallCurrentlyDetected(): Boolean {
        return detectActiveLiveCallTarget() != null
    }

    fun isChatScreenStartCallVisible(): Boolean {
        val root = rootInActiveWindow ?: return false
        if (root.packageName?.toString() != BridgeRuntimeState.MUSE_PACKAGE_NAME) return false
        return findEndCallNode(root) == null && findTopRightTelephoneCandidate(root) != null
    }

    fun isGeminiChatScreenIdleVisible(): Boolean {
        val root = rootInActiveWindow ?: return false
        if (!BridgeRuntimeState.isGeminiPackage(root.packageName?.toString())) return false
        return findGeminiEndLiveNode(root) == null && isGeminiIdleChatScreen(root)
    }

    fun isInGeminiWindow(): Boolean {
        return findGeminiWindowRoot() != null
    }

    fun isGoogleMeetHomeScreenIdleVisible(): Boolean {
        val root = rootInActiveWindow ?: return false
        if (!BridgeRuntimeState.isGoogleMeetPackage(root.packageName?.toString())) return false
        return findGoogleMeetEndCallNode(root) == null && isGoogleMeetHomeScreen(root)
    }

    fun isInGoogleMeetWindow(): Boolean {
        return findGoogleMeetWindowRoot() != null
    }

    private fun scheduleRetryPolling() {
        if (settleScheduled) return
        mainHandler.removeCallbacks(retryScanRunnable)
        pollAttemptsRemaining = MAX_POLL_ATTEMPTS
        mainHandler.postDelayed(retryScanRunnable, POLL_INTERVAL_MS)
    }

    private fun scheduleRelock(delayMs: Long) {
        mainHandler.removeCallbacks(relockScreenRunnable)
        mainHandler.postDelayed(relockScreenRunnable, delayMs)
    }

    private fun stopScanTimers() {
        pollAttemptsRemaining = 0
        settleScheduled = false
        mainHandler.removeCallbacks(retryScanRunnable)
        mainHandler.removeCallbacks(settledTapRunnable)
    }

    private fun stopAllTimers() {
        stopScanTimers()
        cancelGeminiCameraToggleLoop()
        startCallRetryPending = false
        startCallRetriesRemaining = 0
        missingMuseWindowChecks = 0
        endCallRetryPending = false
        pendingRelockAfterVerifiedStart = false
        pendingRelockAfterVerifiedEnd = false
        mainHandler.removeCallbacks(verifyStartCallRunnable)
        mainHandler.removeCallbacks(confirmStartCallRunnable)
        mainHandler.removeCallbacks(verifyEndCallRunnable)
        mainHandler.removeCallbacks(relockScreenRunnable)
    }

    private fun processPendingAction(
        root: AccessibilityNodeInfo,
        action: PendingAccessibilityAction,
        target: TargetAssistant,
        allowSettleDelay: Boolean
    ): Boolean {
        val now = SystemClock.elapsedRealtime()
        val requiredDebounceMs = if (action == lastAutoClickAction) {
            AUTO_TAP_DEBOUNCE_MS
        } else {
            CROSS_ACTION_TAP_DEBOUNCE_MS
        }
        if (now - lastAutoClickElapsedMs < requiredDebounceMs) {
            return false
        }

        if (target.isGeminiLiveFamily) {
            return processGeminiPendingAction(root, action, target, allowSettleDelay, now)
        }
        if (target == TargetAssistant.GOOGLE_MEET) {
            return processGoogleMeetPendingAction(root, action, now)
        }

        return when (action) {
            PendingAccessibilityAction.START_CALL -> {
                if (findEndCallNode(root) != null) {
                    maybePlayCallConnectedChime(TargetAssistant.MUSE, "Top-right phone icon already red")
                    BridgeRuntimeState.clearPendingAction()
                    stopScanTimers()
                    BridgeRuntimeState.setCallSessionActive(true, TargetAssistant.MUSE)
                    BridgeRuntimeState.addLog(
                        title = "Call Already Live",
                        detail = "Detected active End Call button in Meta Muse; skipped auto-tap",
                        severity = LogSeverity.INFO
                    )
                    if (BridgeRuntimeState.consumeRelockAfterCall()) {
                        scheduleRelock(RE_LOCK_DELAY_MS)
                    }
                    return true
                }

                // Ensure the left hamburger menu drawer is closed before trying to tap the top-right phone icon
                if (isMuseNavigationDrawerOpen(root)) {
                    tryFocusMuseChatScreen(root, now, drawerOpen = true)
                    return false
                }

                val match = findTopRightTelephoneCandidate(root)
                if (match == null) {
                    // Muse may have opened on another bottom tab (Notes/Lightbulb/Tasks/Apps) or a sub-screen;
                    // navigate back to the Chat screen so the top-right phone icon becomes available.
                    tryFocusMuseChatScreen(root, now, drawerOpen = false)
                    return false
                }

                if (allowSettleDelay) {
                    if (!settleScheduled) {
                        settleScheduled = true
                        mainHandler.removeCallbacks(retryScanRunnable)
                        mainHandler.postDelayed(settledTapRunnable, SETTLE_DELAY_MS)
                    }
                    return true
                }

                val tappedMethod = performDirectTap(match.targetNode, match.bounds)
                if (tappedMethod != null) {
                    lastAutoClickElapsedMs = now
                    lastAutoClickAction = PendingAccessibilityAction.START_CALL
                    postTapTraceUntilMs = now + 4_500L
                    lastPostTapSummary = ""
                    BridgeRuntimeState.clearPendingAction()
                    stopScanTimers()
                    BridgeRuntimeState.setCallSessionActive(true, TargetAssistant.MUSE)
                    BridgeRuntimeState.addLog(
                        title = "Tapped Telephone Icon",
                        detail = "${match.reason} ($tappedMethod): ${describeNodeWithBounds(match.targetNode, match.bounds)}",
                        severity = LogSeverity.SUCCESS
                    )
                    val shouldRelock = BridgeRuntimeState.consumeRelockAfterCall()
                    pendingRelockAfterVerifiedStart = shouldRelock
                    startCallRetryPending = true
                    startCallRetryTarget = TargetAssistant.MUSE
                    startCallRetriesRemaining = MAX_START_CALL_RETRIES
                    missingMuseWindowChecks = 0
                    mainHandler.removeCallbacks(verifyStartCallRunnable)
                    mainHandler.postDelayed(verifyStartCallRunnable, nextVerifyStartDelayMs(0))
                    return true
                }
                false
            }

            PendingAccessibilityAction.END_CALL -> {
                armedCallConnectedChimeTarget = null
                // Always look for the live End Call button FIRST before checking if we're back on the chat screen
                val targetNode = findEndCallNode(root)
                if (targetNode != null) {
                    val clickable = findClickableSelfOrAncestor(targetNode) ?: targetNode
                    val bounds = Rect().also { clickable.getBoundsInScreen(it) }
                    val tappedMethod = performDirectTap(clickable, bounds)
                    if (tappedMethod != null) {
                        lastAutoClickElapsedMs = now
                        lastAutoClickAction = PendingAccessibilityAction.END_CALL
                        BridgeRuntimeState.clearPendingAction()
                        stopScanTimers()
                        BridgeRuntimeState.setCallSessionActive(false)
                        MuseTriggerController.endAudioSession(applicationContext, reason = "Auto-tapped Hang Up")
                        BridgeRuntimeState.addLog(
                            title = "Auto-Tapped Hang Up",
                            detail = "Clicked ($tappedMethod) ${describeNodeWithBounds(clickable, bounds)}",
                            severity = LogSeverity.SUCCESS
                        )
                        val shouldRelock = BridgeRuntimeState.consumeRelockAfterCall()
                        pendingRelockAfterVerifiedEnd = shouldRelock
                        endCallRetryPending = true
                        endCallRetryTarget = TargetAssistant.MUSE
                        mainHandler.removeCallbacks(verifyEndCallRunnable)
                        mainHandler.postDelayed(verifyEndCallRunnable, VERIFY_END_CALL_DELAY_MS)
                        return true
                    }
                    return false
                }

                // Only if NO End Call button exists AND the normal chat Start Call icon is visible, treat call as already ended
                if (!isMuseNavigationDrawerOpen(root) && findTopRightTelephoneCandidate(root) != null) {
                    BridgeRuntimeState.clearPendingAction()
                    stopScanTimers()
                    BridgeRuntimeState.setCallSessionActive(false)
                    MuseTriggerController.endAudioSession(applicationContext, reason = "Call already ended")
                    if (BridgeRuntimeState.consumeRelockAfterCall()) {
                        scheduleRelock(RE_LOCK_AFTER_END_CALL_MS)
                    }
                    return true
                }

                false
            }

            PendingAccessibilityAction.NONE -> false
        }
    }

    private fun processGeminiPendingAction(
        root: AccessibilityNodeInfo,
        action: PendingAccessibilityAction,
        target: TargetAssistant,
        allowSettleDelay: Boolean,
        now: Long
    ): Boolean {
        val isCameraMode = target == TargetAssistant.GEMINI_LIVE_CAMERA
        return when (action) {
            PendingAccessibilityAction.START_CALL -> {
                if (findGeminiEndLiveNode(root) != null) {
                    if (!isCameraMode) {
                        maybePlayCallConnectedChime(TargetAssistant.GEMINI_LIVE, "Gemini Live already active")
                    }
                    BridgeRuntimeState.clearPendingAction()
                    stopScanTimers()
                    BridgeRuntimeState.setCallSessionActive(true, target)
                    if (isCameraMode) {
                        BridgeRuntimeState.consumeRelockAfterCall()
                        BridgeRuntimeState.addLog(
                            title = "Gemini Live Active → Camera",
                            detail = "Already in Gemini Live; enabling live camera feed",
                            severity = LogSeverity.INFO
                        )
                        startGeminiLiveCameraToggleLoop()
                    } else {
                        BridgeRuntimeState.addLog(
                            title = "Gemini Live Already Active",
                            detail = "Detected active End Live button in Gemini; skipped auto-tap",
                            severity = LogSeverity.INFO
                        )
                        if (BridgeRuntimeState.consumeRelockAfterCall()) {
                            scheduleRelock(RE_LOCK_DELAY_MS)
                        }
                    }
                    return true
                }

                val match = findGeminiLiveButtonCandidate(root) ?: return false

                if (allowSettleDelay) {
                    if (!settleScheduled) {
                        settleScheduled = true
                        mainHandler.removeCallbacks(retryScanRunnable)
                        mainHandler.postDelayed(settledTapRunnable, GEMINI_SETTLE_DELAY_MS)
                    }
                    return true
                }

                val tappedMethod = performDirectTap(match.targetNode, match.bounds)
                if (tappedMethod != null) {
                    lastAutoClickElapsedMs = now
                    lastAutoClickAction = PendingAccessibilityAction.START_CALL
                    BridgeRuntimeState.clearPendingAction()
                    stopScanTimers()
                    BridgeRuntimeState.setCallSessionActive(true, target)
                    BridgeRuntimeState.addLog(
                        title = if (isCameraMode) "Tapped Gemini Live (Camera)" else "Tapped Gemini Live",
                        detail = "${match.reason} ($tappedMethod): ${describeNodeWithBounds(match.targetNode, match.bounds)}",
                        severity = LogSeverity.SUCCESS
                    )
                    val shouldRelock = BridgeRuntimeState.consumeRelockAfterCall()
                    pendingRelockAfterVerifiedStart = !isCameraMode && shouldRelock
                    startCallRetryPending = true
                    startCallRetryTarget = target
                    startCallRetriesRemaining = MAX_START_CALL_RETRIES
                    missingMuseWindowChecks = 0
                    mainHandler.removeCallbacks(verifyStartCallRunnable)
                    mainHandler.postDelayed(verifyStartCallRunnable, nextVerifyStartDelayMs(0))
                    return true
                }
                false
            }

            PendingAccessibilityAction.END_CALL -> {
                val endNode = findGeminiEndLiveNode(
                    root = root,
                    logDiagnostics = true,
                    allowUnlabeledBottomRowFallback = true
                )
                if (endNode != null) {
                    val clickable = findClickableSelfOrAncestor(endNode) ?: endNode
                    val bounds = Rect().also { clickable.getBoundsInScreen(it) }
                    val tappedMethod = performDirectTap(clickable, bounds)
                    if (tappedMethod != null) {
                        lastAutoClickElapsedMs = now
                        lastAutoClickAction = PendingAccessibilityAction.END_CALL
                        BridgeRuntimeState.clearPendingAction()
                        stopScanTimers()
                        BridgeRuntimeState.setCallSessionActive(false)
                        MuseTriggerController.endAudioSession(applicationContext, reason = "Ended Gemini Live")
                        BridgeRuntimeState.addLog(
                            title = "Auto-Ended Gemini Live",
                            detail = "Clicked ($tappedMethod) ${describeNodeWithBounds(clickable, bounds)}",
                            severity = LogSeverity.SUCCESS
                        )
                        val shouldRelock = BridgeRuntimeState.consumeRelockAfterCall()
                        pendingRelockAfterVerifiedEnd = shouldRelock
                        endCallRetryPending = true
                        endCallRetryTarget = TargetAssistant.GEMINI_LIVE
                        mainHandler.removeCallbacks(verifyEndCallRunnable)
                        mainHandler.postDelayed(verifyEndCallRunnable, VERIFY_END_CALL_DELAY_MS)
                        return true
                    }
                    return false
                }

                // Fallback: if Gemini is minimized/on chat screen while Live runs in background,
                // try invoking the ongoing Gemini Live notification's End action.
                val notifEndAction = MuseMediaListenerService.endGeminiLiveViaNotification()
                if (notifEndAction != null) {
                    lastAutoClickElapsedMs = now
                    lastAutoClickAction = PendingAccessibilityAction.END_CALL
                    BridgeRuntimeState.clearPendingAction()
                    stopScanTimers()
                    BridgeRuntimeState.setCallSessionActive(false)
                    MuseTriggerController.endAudioSession(applicationContext, reason = "Ended Gemini Live ($notifEndAction)")
                    BridgeRuntimeState.addLog(
                        title = "Ended Gemini Live (Notification)",
                        detail = "Invoked \"$notifEndAction\" on ongoing Gemini Live notification",
                        severity = LogSeverity.SUCCESS
                    )
                    if (BridgeRuntimeState.consumeRelockAfterCall()) {
                        scheduleRelock(RE_LOCK_AFTER_END_CALL_MS)
                    }
                    return true
                }

                // If Gemini is positively back on the normal chat screen and no Live notification is active,
                // treat the session as already ended.
                if (isGeminiIdleChatScreen(root) && !MuseMediaListenerService.isGeminiLiveNotificationActive()) {
                    BridgeRuntimeState.clearPendingAction()
                    stopScanTimers()
                    BridgeRuntimeState.setCallSessionActive(false)
                    MuseTriggerController.endAudioSession(applicationContext, reason = "Gemini Live already ended")
                    if (BridgeRuntimeState.consumeRelockAfterCall()) {
                        scheduleRelock(RE_LOCK_AFTER_END_CALL_MS)
                    }
                    return true
                }

                false
            }

            PendingAccessibilityAction.NONE -> false
        }
    }

    private fun processGoogleMeetPendingAction(
        root: AccessibilityNodeInfo,
        action: PendingAccessibilityAction,
        now: Long
    ): Boolean {
        return when (action) {
            PendingAccessibilityAction.START_CALL -> {
                if (findGoogleMeetEndCallNode(root) != null || MuseMediaListenerService.isGoogleMeetNotificationActive()) {
                    BridgeRuntimeState.clearPendingAction()
                    stopScanTimers()
                    BridgeRuntimeState.setCallSessionActive(true, TargetAssistant.GOOGLE_MEET)
                    BridgeRuntimeState.addLog(
                        title = "Google Meet Already Live",
                        detail = "Detected active Google Meet call; skipped auto-join",
                        severity = LogSeverity.INFO
                    )
                    if (BridgeRuntimeState.consumeRelockAfterCall()) {
                        scheduleRelock(RE_LOCK_DELAY_MS)
                    }
                    return true
                }

                val match = findGoogleMeetJoinButtonCandidate(root) ?: return false
                val tappedMethod = performDirectTap(match.targetNode, match.bounds)
                if (tappedMethod != null) {
                    lastAutoClickElapsedMs = now
                    lastAutoClickAction = PendingAccessibilityAction.START_CALL
                    BridgeRuntimeState.clearPendingAction()
                    stopScanTimers()
                    BridgeRuntimeState.setCallSessionActive(true, TargetAssistant.GOOGLE_MEET)
                    BridgeRuntimeState.addLog(
                        title = "Tapped Google Meet Join",
                        detail = "${match.reason} ($tappedMethod): ${describeNodeWithBounds(match.targetNode, match.bounds)}",
                        severity = LogSeverity.SUCCESS
                    )
                    val shouldRelock = BridgeRuntimeState.consumeRelockAfterCall()
                    pendingRelockAfterVerifiedStart = shouldRelock
                    startCallRetryPending = true
                    startCallRetryTarget = TargetAssistant.GOOGLE_MEET
                    startCallRetriesRemaining = MAX_START_CALL_RETRIES
                    missingMuseWindowChecks = 0
                    mainHandler.removeCallbacks(verifyStartCallRunnable)
                    mainHandler.postDelayed(verifyStartCallRunnable, nextVerifyStartDelayMs(0))
                    return true
                }
                false
            }

            PendingAccessibilityAction.END_CALL -> {
                val endNode = findGoogleMeetEndCallNode(root)
                if (endNode != null) {
                    val clickable = findClickableSelfOrAncestor(endNode) ?: endNode
                    val bounds = Rect().also { clickable.getBoundsInScreen(it) }
                    val tappedMethod = performDirectTap(clickable, bounds)
                    if (tappedMethod != null) {
                        lastAutoClickElapsedMs = now
                        lastAutoClickAction = PendingAccessibilityAction.END_CALL
                        BridgeRuntimeState.clearPendingAction()
                        stopScanTimers()
                        BridgeRuntimeState.setCallSessionActive(false)
                        MuseTriggerController.endAudioSession(applicationContext, reason = "Left Google Meet call")
                        BridgeRuntimeState.addLog(
                            title = "Auto-Left Google Meet",
                            detail = "Clicked ($tappedMethod) ${describeNodeWithBounds(clickable, bounds)}",
                            severity = LogSeverity.SUCCESS
                        )
                        val shouldRelock = BridgeRuntimeState.consumeRelockAfterCall()
                        pendingRelockAfterVerifiedEnd = shouldRelock
                        endCallRetryPending = true
                        endCallRetryTarget = TargetAssistant.GOOGLE_MEET
                        mainHandler.removeCallbacks(verifyEndCallRunnable)
                        mainHandler.postDelayed(verifyEndCallRunnable, VERIFY_END_CALL_DELAY_MS)
                        return true
                    }
                    return false
                }

                // Notification fast-path if controls are auto-hidden or Meet is minimized
                val notifEndAction = MuseMediaListenerService.endGoogleMeetViaNotification()
                if (notifEndAction != null) {
                    lastAutoClickElapsedMs = now
                    lastAutoClickAction = PendingAccessibilityAction.END_CALL
                    BridgeRuntimeState.clearPendingAction()
                    stopScanTimers()
                    BridgeRuntimeState.setCallSessionActive(false)
                    MuseTriggerController.endAudioSession(applicationContext, reason = "Left Google Meet ($notifEndAction)")
                    BridgeRuntimeState.addLog(
                        title = "Left Google Meet (Notification)",
                        detail = "Invoked \"$notifEndAction\" on ongoing Meet call notification",
                        severity = LogSeverity.SUCCESS
                    )
                    if (BridgeRuntimeState.consumeRelockAfterCall()) {
                        scheduleRelock(RE_LOCK_AFTER_END_CALL_MS)
                    }
                    return true
                }

                // If Meet is positively back on its home screen with no ongoing call notification, mark ended
                if (isGoogleMeetHomeScreen(root) && !MuseMediaListenerService.isGoogleMeetNotificationActive()) {
                    BridgeRuntimeState.clearPendingAction()
                    stopScanTimers()
                    BridgeRuntimeState.setCallSessionActive(false)
                    MuseTriggerController.endAudioSession(applicationContext, reason = "Google Meet already ended")
                    if (BridgeRuntimeState.consumeRelockAfterCall()) {
                        scheduleRelock(RE_LOCK_AFTER_END_CALL_MS)
                    }
                    return true
                }

                // Google Meet auto-hides the bottom Leave Call overlay after ~4s in a call.
                // Tap the center of the video stage once to reveal controls so the next poll taps Leave Call.
                if (now - lastDiagnosticLogElapsedMs > 1_200L) {
                    lastDiagnosticLogElapsedMs = now
                    val metrics = resources.displayMetrics
                    dispatchTapGesture(metrics.widthPixels * 0.5f, metrics.heightPixels * 0.42f)
                    BridgeRuntimeState.addLog(
                        title = "Revealing Meet Controls",
                        detail = "Tapped Meet stage to show Leave Call button",
                        severity = LogSeverity.INFO
                    )
                }
                false
            }

            PendingAccessibilityAction.NONE -> false
        }
    }

    private fun findTargetWindowRoot(target: TargetAssistant): AccessibilityNodeInfo? {
        return when (target) {
            TargetAssistant.MUSE -> findMuseWindowRoot()
            TargetAssistant.GEMINI_LIVE,
            TargetAssistant.GEMINI_LIVE_CAMERA -> findGeminiWindowRoot()
            TargetAssistant.GOOGLE_MEET -> findGoogleMeetWindowRoot()
            TargetAssistant.MEETING_NOTES -> null
        }
    }

    private fun findMuseWindowRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active != null && active.packageName?.toString() == BridgeRuntimeState.MUSE_PACKAGE_NAME) {
            return active
        }
        runCatching {
            windows?.forEach { window ->
                val root = window.root ?: return@forEach
                if (root.packageName?.toString() == BridgeRuntimeState.MUSE_PACKAGE_NAME) {
                    return root
                }
            }
        }
        return null
    }

    private fun findGeminiWindowRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active != null && BridgeRuntimeState.isGeminiPackage(active.packageName?.toString())) {
            return active
        }
        runCatching {
            windows?.forEach { window ->
                val root = window.root ?: return@forEach
                if (BridgeRuntimeState.isGeminiPackage(root.packageName?.toString())) {
                    return root
                }
            }
        }
        return null
    }

    private fun findGoogleMeetWindowRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active != null && BridgeRuntimeState.isGoogleMeetPackage(active.packageName?.toString())) {
            return active
        }
        runCatching {
            windows?.forEach { window ->
                val root = window.root ?: return@forEach
                if (BridgeRuntimeState.isGoogleMeetPackage(root.packageName?.toString())) {
                    return root
                }
            }
        }
        return null
    }

    /**
     * Strictly returns ONLY com.android.systemui windows so lock-screen keypad actions
     * can NEVER accidentally touch Meta Muse or any other app after unlock.
     */
    private fun getSystemUiOnlyRoots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>(4)
        runCatching {
            windows?.forEach { window ->
                val root = window.root ?: return@forEach
                if (root.packageName?.toString() == SYSTEM_UI_PACKAGE) {
                    roots.add(root)
                }
            }
        }
        rootInActiveWindow?.let { active ->
            if (active.packageName?.toString() == SYSTEM_UI_PACKAGE && roots.none { it == active }) {
                roots.add(active)
            }
        }
        return roots
    }

    private fun isKeyguardKeypadVisible(): Boolean {
        val systemRoots = getSystemUiOnlyRoots()
        if (systemRoots.isEmpty()) return false
        val hasZero = findKeyguardDigitByViewId(systemRoots, '0') != null
        val hasOne = findKeyguardDigitByViewId(systemRoots, '1') != null
        if (hasZero && hasOne) return true
        return findKeyguardDigitNode('0') != null && findKeyguardDigitNode('1') != null
    }

    private fun collectKeyguardDigitMap(): Map<Char, AccessibilityNodeInfo> {
        val map = HashMap<Char, AccessibilityNodeInfo>(10)
        val systemRoots = getSystemUiOnlyRoots()
        for (digit in '0'..'9') {
            findKeyguardDigitByViewId(systemRoots, digit)?.let { map[digit] = it }
        }
        if (map.size == 10) return map

        // Single-pass fallback scan for OEM keypads without standard key0..key9 IDs
        for (root in systemRoots) {
            for (node in collectAllNodes(root)) {
                if (!node.isVisibleToUser || !node.isEnabled) continue
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val viewId = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
                val digitChar = when {
                    text.length == 1 && text[0].isDigit() -> text[0]
                    desc.length == 1 && desc[0].isDigit() -> desc[0]
                    viewId.length == 4 && viewId.startsWith("key") && viewId[3].isDigit() -> viewId[3]
                    desc.length >= 2 && desc[0].isDigit() && (desc[1] == ',' || desc[1] == ' ') -> desc[0]
                    else -> null
                } ?: continue
                if (digitChar !in map) {
                    val clickable = findClickableSelfOrAncestor(node) ?: if (node.isClickable) node else null
                    if (clickable != null) {
                        map[digitChar] = clickable
                    }
                }
            }
        }
        return map
    }

    private fun findKeyguardDigitByViewId(
        systemRoots: List<AccessibilityNodeInfo>,
        digit: Char
    ): AccessibilityNodeInfo? {
        val fullId = "$SYSTEM_UI_PACKAGE:id/key$digit"
        for (root in systemRoots) {
            val matches = runCatching { root.findAccessibilityNodeInfosByViewId(fullId) }.getOrNull()
            val match = matches?.firstOrNull { it.isVisibleToUser && it.isEnabled }
            if (match != null) {
                return findClickableSelfOrAncestor(match) ?: if (match.isClickable) match else null
            }
        }
        return null
    }

    private fun findBiometricUsePinNode(): AccessibilityNodeInfo? {
        for (root in getSystemUiOnlyRoots()) {
            val nodes = collectAllNodes(root)
            val match = nodes.firstOrNull { node ->
                if (!node.isVisibleToUser || !node.isEnabled) return@firstOrNull false
                val label = collectSubtreeLabels(node)
                val isUsePin = label.contains("use pin") ||
                    label.contains("enter pin") ||
                    label.contains("use password") ||
                    label == "pin"
                isUsePin && (node.isClickable || findClickableSelfOrAncestor(node) != null)
            }
            if (match != null) {
                return findClickableSelfOrAncestor(match) ?: match
            }
        }
        return null
    }

    private fun findKeyguardDigitNode(digit: Char): AccessibilityNodeInfo? {
        val systemRoots = getSystemUiOnlyRoots()
        findKeyguardDigitByViewId(systemRoots, digit)?.let { return it }

        val digitStr = digit.toString()
        val expectedViewId = "key$digitStr"

        for (root in systemRoots) {
            val nodes = collectAllNodes(root)

            val exactMatch = nodes.firstOrNull { node ->
                if (!node.isVisibleToUser || !node.isEnabled) return@firstOrNull false
                val text = node.text?.toString()?.trim()
                val desc = node.contentDescription?.toString()?.trim()
                val viewId = node.viewIdResourceName?.substringAfterLast('/')?.lowercase()
                val matches = text == digitStr ||
                    desc == digitStr ||
                    viewId == expectedViewId
                matches && (node.isClickable || findClickableSelfOrAncestor(node) != null)
            }
            if (exactMatch != null) {
                return findClickableSelfOrAncestor(exactMatch) ?: exactMatch
            }

            val oemMatch = nodes.firstOrNull { node ->
                if (!node.isVisibleToUser || !node.isEnabled) return@firstOrNull false
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val matchesPrefix = desc.startsWith("$digitStr,") || desc.startsWith("$digitStr ")
                matchesPrefix && (node.isClickable || findClickableSelfOrAncestor(node) != null)
            }
            if (oemMatch != null) {
                return findClickableSelfOrAncestor(oemMatch) ?: oemMatch
            }
        }
        return null
    }

    /**
     * Locates the PIN keypad Enter / OK / Confirm button in com.android.systemui:
     * 1) Semantic or viewId match (key_enter, enter, ok, confirm, done, next, submit, check)
     * 2) Geometric fallback on the same bottom row as '0' (handles both bottom-left and bottom-right
     *    layouts by excluding '0' and Delete/Backspace/Emergency buttons).
     */
    private fun findKeyguardEnterNode(): AccessibilityNodeInfo? {
        val systemRoots = getSystemUiOnlyRoots()

        // Tier 0: Instant ViewId lookup for standard AOSP / Pixel key_enter
        val enterId = "$SYSTEM_UI_PACKAGE:id/key_enter"
        for (root in systemRoots) {
            val matches = runCatching { root.findAccessibilityNodeInfosByViewId(enterId) }.getOrNull()
            val match = matches?.firstOrNull { it.isVisibleToUser && it.isEnabled }
            if (match != null) {
                return findClickableSelfOrAncestor(match) ?: match
            }
        }

        // Tier 1: Direct Enter/OK/Confirm semantic or resource ID match
        for (root in systemRoots) {
            val nodes = collectAllNodes(root)
            val match = nodes.firstOrNull { node ->
                if (!node.isVisibleToUser || !node.isEnabled) return@firstOrNull false
                val text = node.text?.toString()?.trim()?.lowercase().orEmpty()
                val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                val viewId = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()

                if (isDeleteOrEmergencyKey(text, desc, viewId)) return@firstOrNull false

                val isEnter = viewId == "key_enter" ||
                    viewId.contains("key_enter") ||
                    viewId.contains("enter") ||
                    viewId == "confirm" ||
                    viewId.contains("ok_button") ||
                    desc == "enter" ||
                    desc == "ok" ||
                    desc == "done" ||
                    desc == "confirm" ||
                    desc == "next" ||
                    desc == "submit" ||
                    desc.contains("confirm") ||
                    desc.contains("enter") ||
                    text == "ok" ||
                    text == "enter" ||
                    text == "done" ||
                    text == "next"

                isEnter && (node.isClickable || findClickableSelfOrAncestor(node) != null)
            }
            if (match != null) {
                return findClickableSelfOrAncestor(match) ?: match
            }
        }

        // Tier 2: Geometric bottom-row fallback anchored to the '0' key
        val zeroNode = findKeyguardDigitNode('0') ?: return null
        val zeroBounds = Rect().also { zeroNode.getBoundsInScreen(it) }
        val rowToleranceY = (zeroBounds.height() * 0.75f).toInt().coerceAtLeast(90)

        data class BottomRowControl(
            val node: AccessibilityNodeInfo,
            val bounds: Rect,
            val isDeleteOrEmergency: Boolean
        )

        val bottomRowCandidates = ArrayList<BottomRowControl>()
        val seenBounds = HashSet<String>()

        for (root in systemRoots) {
            for (node in collectAllNodes(root)) {
                if (!node.isVisibleToUser || !node.isEnabled || !node.isClickable) continue
                val rect = Rect().also { node.getBoundsInScreen(it) }
                if (rect.width() < 24 || rect.height() < 24) continue
                if (abs(rect.centerY() - zeroBounds.centerY()) > rowToleranceY) continue
                if (abs(rect.centerX() - zeroBounds.centerX()) < (zeroBounds.width() * 0.5f).toInt()) continue

                val key = "${rect.left},${rect.top},${rect.right},${rect.bottom}"
                if (!seenBounds.add(key)) continue

                val text = node.text?.toString()?.trim()?.lowercase().orEmpty()
                val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                val viewId = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
                // Skip any digit key
                if (text.length == 1 && text[0].isDigit()) continue

                bottomRowCandidates.add(
                    BottomRowControl(
                        node = node,
                        bounds = rect,
                        isDeleteOrEmergency = isDeleteOrEmergencyKey(text, desc, viewId)
                    )
                )
            }
        }

        if (bottomRowCandidates.isNotEmpty()) {
            val summary = bottomRowCandidates.joinToString(", ") {
                describeNodeWithBounds(it.node, it.bounds)
            }
            BridgeRuntimeState.addLog(
                title = "Keypad Bottom Row",
                detail = summary,
                severity = LogSeverity.INFO
            )
        }

        // Prefer the non-delete button on the bottom row (works for both bottom-left and bottom-right!).
        // If multiple unlabeled non-delete candidates exist, pick the bottom-leftmost one.
        val nonDelete = bottomRowCandidates.filter { !it.isDeleteOrEmergency }
        return nonDelete.minByOrNull { it.bounds.centerX() }?.node
    }

    private fun isDeleteOrEmergencyKey(text: String, desc: String, viewId: String): Boolean {
        val combined = "$text $desc $viewId"
        return combined.contains("delete") ||
            combined.contains("backspace") ||
            combined.contains("clear") ||
            combined.contains("emergency") ||
            combined.contains("cancel")
    }

    private fun logPostTapScreenState(root: AccessibilityNodeInfo, now: Long) {
        val nodes = collectAllNodes(root)
        val labels = LinkedHashSet<String>()
        for (node in nodes) {
            if (!node.isVisibleToUser) continue
            val desc = node.contentDescription?.toString()?.trim()?.takeIf { it.length in 2..40 }
            val text = node.text?.toString()?.trim()?.takeIf { it.length in 2..40 }
            val id = node.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.length in 2..36 }
            if (desc != null) labels.add("\"$desc\"")
            else if (text != null && !text.contains('\n')) labels.add("\"$text\"")
            else if (id != null && (id.contains("call", true) || id.contains("end", true) || id.contains("voice", true) || id.contains("audio", true) || id.contains("error", true))) {
                labels.add("#$id")
            }
            if (labels.size >= 6) break
        }
        val summary = labels.joinToString(", ")
        if (summary.isNotBlank() && summary != lastPostTapSummary) {
            lastPostTapSummary = summary
            val deltaMs = (now - lastAutoClickElapsedMs).coerceAtLeast(0L)
            BridgeRuntimeState.addLog(
                title = "Post-Tap UI (+${deltaMs}ms)",
                detail = summary,
                severity = LogSeverity.INFO
            )
        }
    }

    private fun performDirectTap(node: AccessibilityNodeInfo, bounds: Rect): String? {
        if (node.isClickable && node.isEnabled) {
            if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return "ACTION_CLICK"
            }
        }
        if (bounds.width() > 0 && bounds.height() > 0) {
            if (dispatchTapGesture(bounds.exactCenterX(), bounds.exactCenterY())) {
                return "gesture tap"
            }
        }
        return null
    }

    private fun dispatchTapGesture(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 65L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    private fun dispatchSwipeGesture(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean {
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    private data class CallCandidate(
        val targetNode: AccessibilityNodeInfo,
        val bounds: Rect,
        val reason: String
    )

    private data class TopRightItem(
        val node: AccessibilityNodeInfo,
        val bounds: Rect,
        val label: String
    )

    private fun findTopRightTelephoneCandidate(root: AccessibilityNodeInfo): CallCandidate? {
        if (root.packageName?.toString() != BridgeRuntimeState.MUSE_PACKAGE_NAME) return null

        val displayMetrics = resources.displayMetrics
        val screenWidth = displayMetrics.widthPixels.coerceAtLeast(1)
        val screenHeight = displayMetrics.heightPixels.coerceAtLeast(1)
        val topBarMaxY = (screenHeight * 0.16f).toInt()
        val topRightMinCenterX = (screenWidth * 0.72f).toInt()

        // Fast-path (<2ms): direct native ViewId lookup for Meta Muse's exact Start Call button
        val directMatches = runCatching {
            root.findAccessibilityNodeInfosByViewId(MUSE_START_CALL_VIEW_ID)
        }.getOrNull()
        val directNode = directMatches?.firstOrNull { node ->
            if (!node.isVisibleToUser || !node.isEnabled) return@firstOrNull false
            val rect = Rect().also { node.getBoundsInScreen(it) }
            rect.width() >= 24 && rect.height() >= 24 &&
                rect.centerY() <= topBarMaxY &&
                rect.centerX() >= topRightMinCenterX
        }
        if (directNode != null) {
            val clickable = findClickableSelfOrAncestor(directNode) ?: directNode
            val bounds = Rect().also { clickable.getBoundsInScreen(it) }
            return CallCandidate(
                targetNode = clickable,
                bounds = bounds,
                reason = "Meta Muse voice call button"
            )
        }

        val nodes = collectAllNodes(root)
        val maxIconWidth = (screenWidth * 0.24f).toInt()
        val maxIconHeight = (screenHeight * 0.12f).toInt()

        val seenBounds = HashSet<String>()
        val topRightControls = ArrayList<TopRightItem>()

        for (node in nodes) {
            if (!node.isVisibleToUser || !node.isEnabled) continue

            val rect = Rect()
            node.getBoundsInScreen(rect)

            if (rect.left < 0 || rect.right > screenWidth) continue
            if (rect.top < 0 || rect.bottom > screenHeight) continue

            if (rect.width() < 24 || rect.height() < 24) continue
            if (rect.width() > maxIconWidth || rect.height() > maxIconHeight) continue
            if (rect.centerY() > topBarMaxY) continue
            if (rect.centerX() < topRightMinCenterX) continue

            val cls = node.className?.toString().orEmpty()
            val isControl = node.isClickable ||
                cls.contains("Button", ignoreCase = true) ||
                cls.contains("ImageView", ignoreCase = true) ||
                cls.contains("ImageButton", ignoreCase = true)
            if (!isControl) continue

            val key = "${rect.left},${rect.top},${rect.right},${rect.bottom}"
            if (seenBounds.add(key)) {
                val combined = collectSubtreeLabels(node)
                topRightControls.add(TopRightItem(node, rect, combined))
            }
        }

        val now = SystemClock.elapsedRealtime()
        if (topRightControls.isNotEmpty() && now - lastDiagnosticLogElapsedMs > 2_000L) {
            lastDiagnosticLogElapsedMs = now
            val summary = topRightControls.joinToString(", ") {
                describeNodeWithBounds(it.node, it.bounds)
            }
            BridgeRuntimeState.addLog(
                title = "Top-Right On-Screen Icons",
                detail = summary,
                severity = LogSeverity.INFO
            )
        }

        if (topRightControls.isEmpty()) {
            return null
        }

        // Tier 0: Exact Meta Muse Start Call resource ID (#hatch-voice-call-button)
        val exactVoiceCallMatch = topRightControls.firstOrNull { item ->
            item.label.contains("hatch-voice-call") &&
                !isExcludedLabel(item.label) &&
                !isEndCallLabel(item.label)
        }
        if (exactVoiceCallMatch != null) {
            return CallCandidate(
                targetNode = exactVoiceCallMatch.node,
                bounds = exactVoiceCallMatch.bounds,
                reason = "Meta Muse voice call button"
            )
        }

        // Tier 1: Explicit Telephone / Call label in the top-right corner
        val semanticMatch = topRightControls.firstOrNull { item ->
            item.label.isNotBlank() &&
                !isExcludedLabel(item.label) &&
                !isEndCallLabel(item.label) &&
                TELEPHONE_CALL_KEYWORDS.any { item.label.contains(it) }
        }
        if (semanticMatch != null) {
            return CallCandidate(
                targetNode = semanticMatch.node,
                bounds = semanticMatch.bounds,
                reason = "Top-right Call label match"
            )
        }

        // Tier 2: Anchor off Meta Muse's on-screen Gift / Invite Friends button (#hatch-invite-friends-button)
        val inviteButton = topRightControls.firstOrNull { item ->
            INVITE_GIFT_KEYWORDS.any { item.label.contains(it) } &&
                item.bounds.centerX() >= (screenWidth * 0.82f).toInt()
        }
        if (inviteButton != null) {
            val inviteCenterX = inviteButton.bounds.centerX()
            val inviteCenterY = inviteButton.bounds.centerY()
            val maxHorizontalGap = (screenWidth * 0.22f).toInt()
            val maxVerticalDelta = (screenHeight * 0.04f).toInt().coerceAtLeast(60)

            val leftSiblingPhone = topRightControls
                .filter { item ->
                    item != inviteButton &&
                        !isExcludedLabel(item.label) &&
                        !isEndCallLabel(item.label) &&
                        item.bounds.centerX() < inviteCenterX - 20 &&
                        (inviteCenterX - item.bounds.centerX()) <= maxHorizontalGap &&
                        abs(item.bounds.centerY() - inviteCenterY) <= maxVerticalDelta
                }
                .maxByOrNull { it.bounds.centerX() }

            if (leftSiblingPhone != null) {
                return CallCandidate(
                    targetNode = leftSiblingPhone.node,
                    bounds = leftSiblingPhone.bounds,
                    reason = "Telephone icon left of Gift button"
                )
            }
        }

        return null
    }

    /**
     * Detects whether Meta Muse's left navigation drawer / hamburger menu is currently expanded
     * over (or shifting) the chat screen so we dismiss it before trying to tap the call icon.
     */
    private fun isMuseNavigationDrawerOpen(root: AccessibilityNodeInfo): Boolean {
        if (root.packageName?.toString() != BridgeRuntimeState.MUSE_PACKAGE_NAME) return false
        val displayMetrics = resources.displayMetrics
        val screenWidth = displayMetrics.widthPixels.coerceAtLeast(1)
        val screenHeight = displayMetrics.heightPixels.coerceAtLeast(1)
        val bounds = Rect()
        val nodes = collectAllNodes(root)

        var hasFullWidthComposer = false
        var hasShiftedComposer = false
        val matchedDrawerItems = HashSet<String>()

        for (node in nodes) {
            if (!node.isVisibleToUser) continue
            val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val text = node.text?.toString()?.trim()?.lowercase().orEmpty()
            val viewId = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
            val cls = node.className?.toString().orEmpty()
            val combined = "$desc $text $viewId".trim()

            node.getBoundsInScreen(bounds)
            if (bounds.width() <= 0 || bounds.height() <= 0) continue

            // Signal 1: Explicit close-drawer / scrim / drawer-container markers
            if (MUSE_DRAWER_EXPLICIT_MARKERS.any { combined.contains(it) }) {
                return true
            }

            // Track whether the chat "+ Message" composer is full-width or shifted right by a slide-over drawer
            val isComposer = (node.isEditable || cls.contains("EditText", ignoreCase = true)) &&
                bounds.top >= (screenHeight * 0.65f).toInt()
            if (isComposer) {
                if (bounds.left >= (screenWidth * 0.35f).toInt()) {
                    hasShiftedComposer = true
                } else if (bounds.width() >= (screenWidth * 0.45f).toInt()) {
                    hasFullWidthComposer = true
                }
            }

            // Signal 2: Clickable/row sidebar menu items positioned on the left panel
            val isClickableRow = node.isClickable || findClickableSelfOrAncestor(node) != null
            if (isClickableRow &&
                bounds.left <= (screenWidth * 0.25f).toInt() &&
                bounds.right <= (screenWidth * 0.90f).toInt() &&
                bounds.top >= (screenHeight * 0.06f).toInt() &&
                bounds.bottom <= (screenHeight * 0.94f).toInt() &&
                text.length <= 36
            ) {
                for (keyword in MUSE_DRAWER_ITEM_KEYWORDS) {
                    if (text == keyword || desc == keyword || combined.contains(keyword)) {
                        matchedDrawerItems.add(keyword)
                    }
                }
            }
        }

        if (hasShiftedComposer) return true
        if (matchedDrawerItems.size >= 2) return true
        return matchedDrawerItems.isNotEmpty() && !hasFullWidthComposer
    }

    /**
     * Brings Meta Muse's main Chat screen back into focus when an expanded left hamburger menu,
     * alternate bottom tab (Notes/Lightbulb/Tasks/Apps), or sub-screen blocks the top-right phone icon.
     */
    private fun tryFocusMuseChatScreen(
        root: AccessibilityNodeInfo,
        now: Long,
        drawerOpen: Boolean
    ) {
        if (museChatRecoveryAttempts >= MAX_MUSE_CHAT_RECOVERY_ATTEMPTS) return
        if (now - lastMuseChatRecoveryAtMs < MUSE_CHAT_RECOVERY_INTERVAL_MS) return

        val metrics = resources.displayMetrics
        val screenWidth = metrics.widthPixels.coerceAtLeast(1)
        val screenHeight = metrics.heightPixels.coerceAtLeast(1)

        if (drawerOpen) {
            museChatRecoveryAttempts++
            lastMuseChatRecoveryAtMs = now

            // 1. Tap explicit Close Menu / Scrim button if exposed in the view tree
            val closeNode = findMuseDrawerCloseOrScrimNode(root, screenWidth, screenHeight)
            if (closeNode != null) {
                val rect = Rect().also { closeNode.getBoundsInScreen(it) }
                val method = performDirectTap(closeNode, rect)
                if (method != null) {
                    BridgeRuntimeState.addLog(
                        title = "Closing Muse Menu Drawer",
                        detail = "Tapped close/scrim ($method) before calling agent",
                        severity = LogSeverity.INFO
                    )
                    return
                }
            }

            // 2. Alternate between a left-swipe across the drawer and tapping the right-edge scrim
            if (museChatRecoveryAttempts % 2 == 1) {
                dispatchSwipeGesture(
                    startX = screenWidth * 0.82f,
                    startY = screenHeight * 0.50f,
                    endX = screenWidth * 0.08f,
                    endY = screenHeight * 0.50f,
                    durationMs = 130L
                )
                BridgeRuntimeState.addLog(
                    title = "Closing Muse Menu Drawer",
                    detail = "Swiped left (attempt #$museChatRecoveryAttempts) to focus chat",
                    severity = LogSeverity.INFO
                )
            } else {
                dispatchTapGesture(screenWidth * 0.93f, screenHeight * 0.45f)
                BridgeRuntimeState.addLog(
                    title = "Closing Muse Menu Drawer",
                    detail = "Tapped right edge (attempt #$museChatRecoveryAttempts) to dismiss menu",
                    severity = LogSeverity.INFO
                )
            }
            return
        }

        // Not a drawer: check if we're on another bottom tab (Notes / Lightbulb / Tasks / Apps)
        val chatTab = findMuseChatTabNode(root, screenWidth, screenHeight)
        if (chatTab != null) {
            museChatRecoveryAttempts++
            lastMuseChatRecoveryAtMs = now
            val rect = Rect().also { chatTab.getBoundsInScreen(it) }
            val method = performDirectTap(chatTab, rect)
            if (method != null) {
                BridgeRuntimeState.addLog(
                    title = "Focusing Muse Chat Tab",
                    detail = "Tapped Chat tab ($method) @(${rect.centerX()},${rect.centerY()}) before calling",
                    severity = LogSeverity.INFO
                )
            }
            return
        }

        // Otherwise check if Muse is inside a sub-screen (e.g., Settings/Profile) with a top-left Back/Close button
        val backNode = findMuseSubscreenBackOrCloseNode(root, screenWidth, screenHeight)
        if (backNode != null) {
            museChatRecoveryAttempts++
            lastMuseChatRecoveryAtMs = now
            val rect = Rect().also { backNode.getBoundsInScreen(it) }
            val method = performDirectTap(backNode, rect)
            if (method != null) {
                BridgeRuntimeState.addLog(
                    title = "Returning to Muse Chat",
                    detail = "Tapped Back/Close ($method) ${describeNodeWithBounds(backNode, rect)}",
                    severity = LogSeverity.INFO
                )
            }
        }
    }

    private fun findMuseDrawerCloseOrScrimNode(
        root: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int
    ): AccessibilityNodeInfo? {
        val bounds = Rect()
        for (node in collectAllNodes(root)) {
            if (!node.isVisibleToUser || !node.isEnabled) continue
            val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val text = node.text?.toString()?.trim()?.lowercase().orEmpty()
            val viewId = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
            val combined = "$desc $text $viewId"
            val isExplicitClose = combined.contains("close menu") ||
                combined.contains("close drawer") ||
                combined.contains("close sidebar") ||
                combined.contains("close navigation") ||
                combined.contains("drawer_scrim") ||
                combined.contains("drawer_backdrop") ||
                combined.contains("drawer_overlay")
            if (!isExplicitClose) continue
            val clickable = findClickableSelfOrAncestor(node) ?: if (node.isClickable) node else null
            if (clickable != null) {
                clickable.getBoundsInScreen(bounds)
                if (bounds.left >= 0 && bounds.right <= screenWidth &&
                    bounds.top >= 0 && bounds.bottom <= screenHeight &&
                    bounds.width() >= 24 && bounds.height() >= 24
                ) {
                    return clickable
                }
            }
        }
        return null
    }

    private fun findMuseChatTabNode(
        root: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int
    ): AccessibilityNodeInfo? {
        val bottomBarMinY = (screenHeight * 0.85f).toInt()
        val maxTabWidth = (screenWidth * 0.34f).toInt()
        val maxTabHeight = (screenHeight * 0.14f).toInt()
        val bounds = Rect()
        val seenBounds = HashSet<String>()
        val bottomTabs = ArrayList<TopRightItem>()

        for (node in collectAllNodes(root)) {
            if (!node.isVisibleToUser || !node.isEnabled) continue
            val clickable = findClickableSelfOrAncestor(node) ?: if (node.isClickable) node else null
            if (clickable == null) continue
            clickable.getBoundsInScreen(bounds)
            if (bounds.left < 0 || bounds.right > screenWidth ||
                bounds.top < bottomBarMinY || bounds.bottom > screenHeight ||
                bounds.width() !in 28..maxTabWidth ||
                bounds.height() !in 28..maxTabHeight
            ) {
                continue
            }
            val key = "${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}"
            if (seenBounds.add(key)) {
                bottomTabs.add(TopRightItem(clickable, Rect(bounds), collectSubtreeLabels(clickable)))
            }
        }

        if (bottomTabs.size < 3) return null

        // Explicit Chat / Home tab label match
        val labeledChat = bottomTabs.firstOrNull { item ->
            item.label.contains("chat") ||
                item.label.contains("conversation") ||
                item.label.contains("home") ||
                item.label.contains("edison")
        }
        if (labeledChat != null) {
            return if (labeledChat.node.isSelected) null else labeledChat.node
        }

        // Geometric fallback: in Meta Muse's 5-icon bottom bar, Chat is always the leftmost icon
        val bottomMostY = bottomTabs.maxOf { it.bounds.centerY() }
        val sameRow = bottomTabs.filter { abs(it.bounds.centerY() - bottomMostY) <= 80 }
        if (sameRow.size in 3..6) {
            val leftmost = sameRow.minByOrNull { it.bounds.centerX() }
            if (leftmost != null && leftmost.bounds.centerX() <= (screenWidth * 0.25f).toInt() && !leftmost.node.isSelected) {
                return leftmost.node
            }
        }
        return null
    }

    private fun findMuseSubscreenBackOrCloseNode(
        root: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int
    ): AccessibilityNodeInfo? {
        val topBarMaxY = (screenHeight * 0.16f).toInt()
        val topLeftMaxX = (screenWidth * 0.30f).toInt()
        val bounds = Rect()

        for (node in collectAllNodes(root)) {
            if (!node.isVisibleToUser || !node.isEnabled) continue
            val clickable = findClickableSelfOrAncestor(node) ?: if (node.isClickable) node else null
            if (clickable == null) continue
            clickable.getBoundsInScreen(bounds)
            if (bounds.left < 0 || bounds.right > screenWidth ||
                bounds.top < 0 || bounds.centerY() > topBarMaxY ||
                bounds.centerX() > topLeftMaxX ||
                bounds.width() !in 24..(screenWidth * 0.28f).toInt() ||
                bounds.height() !in 24..(screenHeight * 0.12f).toInt()
            ) {
                continue
            }

            val label = collectSubtreeLabels(clickable)
            if (label.isBlank()) continue
            // Never tap the hamburger menu button!
            if (label.contains("menu") || label.contains("drawer") || label.contains("sidebar")) continue

            val isBackOrClose = label.contains("navigate up") ||
                label.contains("go back") ||
                label == "back" ||
                label.contains("back button") ||
                label == "close" ||
                label.contains("dismiss")
            if (isBackOrClose) {
                return clickable
            }
        }
        return null
    }

    private fun collectSubtreeLabels(root: AccessibilityNodeInfo): String {
        val parts = ArrayList<String>(6)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 12) {
            val current = queue.removeFirst()
            visited++
            current.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
            current.text?.toString()?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
            current.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
            for (i in 0 until current.childCount) {
                current.getChild(i)?.let { queue.add(it) }
            }
        }
        return parts.joinToString(" ").trim().lowercase()
    }

    private fun isExcludedLabel(lowerLabel: String): Boolean {
        if (lowerLabel.isBlank()) return false
        return INVITE_GIFT_KEYWORDS.any { lowerLabel.contains(it) } ||
            EXCLUDED_KEYWORDS.any { lowerLabel.contains(it) }
    }

    private fun isEndCallLabel(lowerLabel: String): Boolean {
        return END_CALL_KEYWORDS.any { lowerLabel.contains(it) }
    }

    private fun findEndCallNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val displayMetrics = resources.displayMetrics
        val screenWidth = displayMetrics.widthPixels.coerceAtLeast(1)
        val screenHeight = displayMetrics.heightPixels.coerceAtLeast(1)
        val maxBtnWidth = (screenWidth * 0.35f).toInt()
        val maxBtnHeight = (screenHeight * 0.14f).toInt()
        val topToolbarMaxY = (screenHeight * 0.18f).toInt()
        val bottomBarMinY = (screenHeight * 0.72f).toInt()
        val boundsCheck = Rect()

        // Fast-path (<2ms): direct native ViewId lookup for Meta Muse's exact End Call button
        val directEndMatches = runCatching {
            root.findAccessibilityNodeInfosByViewId(MUSE_END_CALL_VIEW_ID)
        }.getOrNull()
        val directEnd = directEndMatches?.firstOrNull { node ->
            if (!node.isVisibleToUser || !node.isEnabled) return@firstOrNull false
            node.getBoundsInScreen(boundsCheck)
            boundsCheck.left >= 0 && boundsCheck.right <= screenWidth &&
                boundsCheck.top >= 0 && boundsCheck.bottom <= screenHeight &&
                boundsCheck.width() in 24..maxBtnWidth &&
                boundsCheck.height() in 24..maxBtnHeight
        }
        if (directEnd != null) {
            return findClickableSelfOrAncestor(directEnd) ?: directEnd
        }

        val nodes = collectAllNodes(root)

        // Pass 0: Exact Meta Muse End Call button resource ID (#hatch-voice-end-call-button)
        val exactEndCallMatch = nodes.firstOrNull { node ->
            if (!node.isVisibleToUser || !node.isEnabled) return@firstOrNull false
            val viewId = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
            if (viewId.isBlank() || viewId.contains("mute") || viewId.contains("message")) {
                return@firstOrNull false
            }
            val isEndCallId = viewId.contains("hatch-voice-end-call") ||
                viewId.contains("end-call") ||
                viewId.contains("end_call") ||
                viewId.contains("hang-up") ||
                viewId.contains("hang_up")
            if (!isEndCallId) return@firstOrNull false

            node.getBoundsInScreen(boundsCheck)
            boundsCheck.left >= 0 && boundsCheck.right <= screenWidth &&
                boundsCheck.top >= 0 && boundsCheck.bottom <= screenHeight &&
                boundsCheck.width() in 24..maxBtnWidth &&
                boundsCheck.height() in 24..maxBtnHeight
        }
        if (exactEndCallMatch != null) {
            return findClickableSelfOrAncestor(exactEndCallMatch) ?: exactEndCallMatch
        }

        // Pass 1: Strict button-only match in top toolbar or bottom call bar (NEVER chat message bubbles!)
        val semanticMatch = nodes.firstOrNull { node ->
            if (!node.isVisibleToUser || !node.isEnabled) return@firstOrNull false
            val cls = node.className?.toString().orEmpty()
            val isControl = node.isClickable ||
                cls.contains("Button", ignoreCase = true) ||
                cls.contains("ImageButton", ignoreCase = true)
            if (!isControl) return@firstOrNull false

            val viewId = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
            if (viewId.contains("message") || viewId.contains("chat") || viewId.contains("mute")) {
                return@firstOrNull false
            }

            node.getBoundsInScreen(boundsCheck)
            if (boundsCheck.left < 0 || boundsCheck.right > screenWidth ||
                boundsCheck.top < 0 || boundsCheck.bottom > screenHeight
            ) {
                return@firstOrNull false
            }
            if (boundsCheck.width() !in 24..maxBtnWidth || boundsCheck.height() !in 24..maxBtnHeight) {
                return@firstOrNull false
            }
            val inToolbarOrCallBar = boundsCheck.centerY() <= topToolbarMaxY ||
                boundsCheck.centerY() >= bottomBarMinY
            if (!inToolbarOrCallBar) return@firstOrNull false

            // Inspect only the control's own short accessibility labels (never chat paragraph subtrees)
            val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val text = node.text?.toString()?.trim()?.lowercase()?.takeIf { it.length <= 24 }.orEmpty()
            val ownLabel = "$desc $text $viewId".trim()
            if (ownLabel.isBlank() || ownLabel.contains("mute")) return@firstOrNull false

            END_CALL_KEYWORDS.any { ownLabel.contains(it) } ||
                desc == "end" || text == "end" ||
                desc == "leave" || text == "leave"
        }
        if (semanticMatch != null) {
            return findClickableSelfOrAncestor(semanticMatch) ?: semanticMatch
        }

        return null
    }

    private fun findGeminiLiveButtonCandidate(root: AccessibilityNodeInfo): CallCandidate? {
        if (!BridgeRuntimeState.isGeminiPackage(root.packageName?.toString())) return null

        val displayMetrics = resources.displayMetrics
        val screenWidth = displayMetrics.widthPixels.coerceAtLeast(1)
        val screenHeight = displayMetrics.heightPixels.coerceAtLeast(1)
        val bottomBarMinTopY = (screenHeight * 0.65f).toInt()
        val bottomRightMinTopY = (screenHeight * 0.70f).toInt()
        val bottomRightMinRightX = (screenWidth * 0.75f).toInt()
        val maxSemanticWidth = (screenWidth * 0.45f).toInt()
        val maxSemanticHeight = (screenHeight * 0.16f).toInt()
        val maxIconWidth = (screenWidth * 0.30f).toInt()
        val maxIconHeight = (screenHeight * 0.14f).toInt()

        val nodes = collectAllNodes(root)
        val seenBounds = HashSet<String>()
        val bottomRightControls = ArrayList<TopRightItem>()
        val semanticMatches = ArrayList<TopRightItem>()

        for (node in nodes) {
            if (!node.isVisibleToUser || !node.isEnabled) continue

            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.left < 0 || rect.right > screenWidth) continue
            if (rect.top < 0 || rect.bottom > screenHeight) continue
            if (rect.width() < 24 || rect.height() < 24) continue

            val cls = node.className?.toString().orEmpty()
            val isControl = node.isClickable ||
                cls.contains("Button", ignoreCase = true) ||
                cls.contains("ImageButton", ignoreCase = true) ||
                cls.contains("ImageView", ignoreCase = true)

            val ownDesc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val ownText = node.text?.toString()?.trim()?.lowercase()?.takeIf { it.length <= 28 }.orEmpty()
            val ownId = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
            val ownLabel = "$ownDesc $ownText $ownId".trim()
            val combinedLabel = if (isControl) {
                val subtree = collectSubtreeLabels(node)
                if (subtree.isNotBlank()) subtree else ownLabel
            } else {
                ownLabel
            }

            if (isControl &&
                rect.top > bottomRightMinTopY &&
                rect.right > bottomRightMinRightX &&
                rect.width() <= maxIconWidth &&
                rect.height() <= maxIconHeight
            ) {
                val clickable = findClickableSelfOrAncestor(node) ?: node
                val clickBounds = Rect().also { clickable.getBoundsInScreen(it) }
                val key = "${clickBounds.left},${clickBounds.top},${clickBounds.right},${clickBounds.bottom}"
                if (seenBounds.add(key)) {
                    bottomRightControls.add(TopRightItem(clickable, clickBounds, combinedLabel))
                }
            }

            if (rect.width() <= maxSemanticWidth &&
                rect.height() <= maxSemanticHeight &&
                matchesGeminiLiveKeyword(combinedLabel) &&
                !isGeminiExcludedLabel(combinedLabel)
            ) {
                val clickable = findClickableSelfOrAncestor(node) ?: if (isControl) node else null
                if (clickable != null) {
                    val clickBounds = Rect().also { clickable.getBoundsInScreen(it) }
                    if (clickBounds.width() in 24..maxSemanticWidth &&
                        clickBounds.height() in 24..maxSemanticHeight
                    ) {
                        semanticMatches.add(TopRightItem(clickable, clickBounds, combinedLabel))
                    }
                }
            }
        }

        val now = SystemClock.elapsedRealtime()
        if (bottomRightControls.isNotEmpty() && now - lastDiagnosticLogElapsedMs > 2_000L) {
            lastDiagnosticLogElapsedMs = now
            val summary = bottomRightControls.joinToString(", ") {
                describeNodeWithBounds(it.node, it.bounds)
            }
            BridgeRuntimeState.addLog(
                title = "Gemini Bottom-Right Icons",
                detail = summary,
                severity = LogSeverity.INFO
            )
        }

        // Tier 1: Semantic / ViewId match ("Gemini Live", "Start Live", "Live", etc.)
        if (semanticMatches.isNotEmpty()) {
            val bestSemantic = semanticMatches
                .filter { it.bounds.top >= bottomBarMinTopY }
                .maxByOrNull { it.bounds.right }
                ?: semanticMatches.maxByOrNull { it.bounds.top }
            if (bestSemantic != null) {
                return CallCandidate(
                    targetNode = bestSemantic.node,
                    bounds = bestSemantic.bounds,
                    reason = "Gemini Live label match"
                )
            }
        }

        // Tier 2: Bottom-right quadrant clickable icon fallback (bounds.top > 70% H, bounds.right > 75% W)
        val filteredQuadrant = bottomRightControls.filter { item ->
            !isGeminiExcludedLabel(item.label) &&
                !GEMINI_QUADRANT_EXCLUDED_KEYWORDS.any { item.label.contains(it) }
        }
        if (filteredQuadrant.isNotEmpty()) {
            // Gemini Live waveform button sits to the right of the Microphone dictation icon
            val nonMic = filteredQuadrant.filter { item ->
                !GEMINI_MIC_KEYWORDS.any { item.label.contains(it) }
            }
            val chosen = (nonMic.ifEmpty { filteredQuadrant }).maxByOrNull { it.bounds.right }
            if (chosen != null) {
                return CallCandidate(
                    targetNode = chosen.node,
                    bounds = chosen.bounds,
                    reason = "Gemini Live bottom-right icon fallback"
                )
            }
        }

        return null
    }

    private fun isGeminiIdleChatScreen(root: AccessibilityNodeInfo): Boolean {
        if (!BridgeRuntimeState.isGeminiPackage(root.packageName?.toString())) return false
        val displayMetrics = resources.displayMetrics
        val screenHeight = displayMetrics.heightPixels.coerceAtLeast(1)
        val bottomAreaMinY = (screenHeight * 0.55f).toInt()
        val bounds = Rect()

        val nodes = collectAllNodes(root)
        val hasBottomTextComposer = nodes.any { node ->
            if (!node.isVisibleToUser || !node.isEnabled) return@any false
            val cls = node.className?.toString().orEmpty()
            val isEditable = node.isEditable || cls.contains("EditText", ignoreCase = true)
            if (!isEditable) return@any false
            node.getBoundsInScreen(bounds)
            bounds.top >= bottomAreaMinY && bounds.height() >= 24
        }
        return hasBottomTextComposer
    }

    private fun findGeminiEndLiveNode(
        root: AccessibilityNodeInfo,
        logDiagnostics: Boolean = false,
        allowUnlabeledBottomRowFallback: Boolean = false
    ): AccessibilityNodeInfo? {
        if (!BridgeRuntimeState.isGeminiPackage(root.packageName?.toString())) return null

        val displayMetrics = resources.displayMetrics
        val screenWidth = displayMetrics.widthPixels.coerceAtLeast(1)
        val screenHeight = displayMetrics.heightPixels.coerceAtLeast(1)
        val bottomHalfMinY = (screenHeight * 0.55f).toInt()
        val bottomBarMinY = (screenHeight * 0.65f).toInt()
        val maxBtnWidth = (screenWidth * 0.45f).toInt()
        val maxBtnHeight = (screenHeight * 0.16f).toInt()
        val boundsCheck = Rect()

        val nodes = collectAllNodes(root)
        val seenBounds = HashSet<String>()
        val bottomControls = ArrayList<TopRightItem>()
        val semanticCandidates = ArrayList<TopRightItem>()
        var hasBottomTextComposer = false

        for (node in nodes) {
            if (!node.isVisibleToUser || !node.isEnabled) continue

            val cls = node.className?.toString().orEmpty()
            node.getBoundsInScreen(boundsCheck)
            if (boundsCheck.left < 0 || boundsCheck.right > screenWidth ||
                boundsCheck.top < 0 || boundsCheck.bottom > screenHeight
            ) {
                continue
            }

            if ((node.isEditable || cls.contains("EditText", ignoreCase = true)) &&
                boundsCheck.top >= bottomHalfMinY &&
                boundsCheck.height() >= 24
            ) {
                hasBottomTextComposer = true
            }

            if (boundsCheck.top < bottomHalfMinY) continue
            if (boundsCheck.width() !in 24..maxBtnWidth || boundsCheck.height() !in 24..maxBtnHeight) {
                continue
            }

            val isControl = node.isClickable ||
                cls.contains("Button", ignoreCase = true) ||
                cls.contains("ImageButton", ignoreCase = true) ||
                cls.contains("ImageView", ignoreCase = true)
            val clickable = findClickableSelfOrAncestor(node) ?: if (isControl) node else null
            if (clickable == null) continue

            val clickBounds = Rect().also { clickable.getBoundsInScreen(it) }
            if (clickBounds.left < 0 || clickBounds.right > screenWidth ||
                clickBounds.top < bottomHalfMinY || clickBounds.bottom > screenHeight ||
                clickBounds.width() !in 24..maxBtnWidth ||
                clickBounds.height() !in 24..maxBtnHeight
            ) {
                continue
            }

            val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val text = node.text?.toString()?.trim()?.lowercase()?.takeIf { it.length <= 28 }.orEmpty()
            val viewId = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
            val ownLabel = "$desc $text $viewId".trim()
            val subtreeLabel = collectSubtreeLabels(clickable)
            val combinedLabel = when {
                ownLabel.isNotBlank() && subtreeLabel.isNotBlank() && !subtreeLabel.contains(ownLabel) ->
                    "$ownLabel $subtreeLabel"
                subtreeLabel.isNotBlank() -> subtreeLabel
                else -> ownLabel
            }

            val key = "${clickBounds.left},${clickBounds.top},${clickBounds.right},${clickBounds.bottom}"
            if (seenBounds.add(key)) {
                bottomControls.add(TopRightItem(clickable, clickBounds, combinedLabel))
            }

            if (matchesGeminiEndLiveLabel(desc, text, viewId, combinedLabel)) {
                semanticCandidates.add(TopRightItem(clickable, clickBounds, combinedLabel))
            }
        }

        if (logDiagnostics && bottomControls.isNotEmpty()) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastDiagnosticLogElapsedMs > 2_000L) {
                lastDiagnosticLogElapsedMs = now
                val summary = bottomControls.joinToString(", ") { item ->
                    val labelTag = item.label.takeIf { it.isNotBlank() }?.take(24)
                    if (labelTag != null) {
                        "\"$labelTag\"@(${item.bounds.centerX()},${item.bounds.centerY()})"
                    } else {
                        describeNodeWithBounds(item.node, item.bounds)
                    }
                }
                BridgeRuntimeState.addLog(
                    title = "Gemini Bottom Bar",
                    detail = summary,
                    severity = LogSeverity.INFO
                )
            }
        }

        // Tier 1: Explicit semantic / ViewId / word-boundary match ("End", "End Live", "Close", etc.)
        if (semanticCandidates.isNotEmpty()) {
            val chosen = semanticCandidates
                .filter { it.bounds.top >= bottomBarMinY }
                .maxByOrNull { it.bounds.right }
                ?: semanticCandidates.maxByOrNull { it.bounds.right }
            if (chosen != null) {
                return chosen.node
            }
        }

        // Tier 2: Safe geometric fallback on Gemini Live's bottom control bar.
        // Only fires when there is NO text composer (not on chat screen) AND at least one sibling
        // Live-session control (Hold / Pause / Mute / Camera / Share Screen / Captions) is present.
        if (!hasBottomTextComposer && bottomControls.size >= 2) {
            val rowControls = bottomControls.filter { it.bounds.top >= bottomBarMinY }
            val liveSessionAnchor = rowControls.firstOrNull { item ->
                GEMINI_ACTIVE_SESSION_SIBLING_KEYWORDS.any { item.label.contains(it) }
            }
            if (liveSessionAnchor != null) {
                val anchorY = liveSessionAnchor.bounds.centerY()
                val maxRowDeltaY = (screenHeight * 0.08f).toInt().coerceAtLeast(80)
                val sameRowRightCandidates = rowControls.filter { item ->
                    item != liveSessionAnchor &&
                        abs(item.bounds.centerY() - anchorY) <= maxRowDeltaY &&
                        !isGeminiEndExcludedLabel(item.label) &&
                        !matchesGeminiLiveKeyword(item.label)
                }
                val rightmost = sameRowRightCandidates.maxByOrNull { it.bounds.centerX() }
                if (rightmost != null) {
                    return rightmost.node
                }
            }

            // Tier 3 (explicit END_CALL only): If Gemini Live's bottom buttons are completely unlabeled
            // Compose Views on the live session screen (no EditText composer), pick the rightmost button
            // in the lowest horizontal control row (where Gemini Live's red X End button always sits).
            if (allowUnlabeledBottomRowFallback) {
                val lowestRowMinY = (screenHeight * 0.72f).toInt()
                val lowestControls = rowControls.filter { item ->
                    item.bounds.top >= lowestRowMinY &&
                        !isGeminiEndExcludedLabel(item.label) &&
                        !matchesGeminiLiveKeyword(item.label)
                }
                if (lowestControls.size in 1..5) {
                    val bottomMostY = lowestControls.maxOf { it.bounds.centerY() }
                    val maxRowDeltaY = (screenHeight * 0.08f).toInt().coerceAtLeast(80)
                    val bottomRow = lowestControls.filter {
                        abs(it.bounds.centerY() - bottomMostY) <= maxRowDeltaY
                    }
                    val rightmost = bottomRow.maxByOrNull { it.bounds.centerX() }
                    if (rightmost != null) {
                        return rightmost.node
                    }
                }
            }
        }

        return null
    }

    private fun matchesGeminiEndLiveLabel(
        desc: String,
        text: String,
        viewId: String,
        combinedLabel: String
    ): Boolean {
        if (combinedLabel.isBlank()) return false
        if (isGeminiEndExcludedLabel(combinedLabel)) return false
        // Never mistake the "Start Live" / "Gemini Live" launcher button for an End button
        if (matchesGeminiLiveKeyword(combinedLabel) &&
            !GEMINI_END_LIVE_KEYWORDS.any { combinedLabel.contains(it) } &&
            !GEMINI_END_WORD_REGEX.containsMatchIn(combinedLabel)
        ) {
            return false
        }

        if (GEMINI_END_LIVE_KEYWORDS.any { combinedLabel.contains(it) }) return true
        if (GEMINI_END_WORD_REGEX.containsMatchIn(combinedLabel)) return true
        if (GEMINI_END_EXACT_TOKENS.any { token ->
                desc == token || text == token || combinedLabel == token
            }
        ) {
            return true
        }
        return viewId.contains("end") && !viewId.contains("send") && !viewId.contains("friend")
    }

    private fun isGeminiEndExcludedLabel(lowerLabel: String): Boolean {
        if (lowerLabel.isBlank()) return false
        return GEMINI_END_EXCLUDED_KEYWORDS.any { lowerLabel.contains(it) }
    }

    private fun matchesGeminiLiveKeyword(lowerLabel: String): Boolean {
        if (lowerLabel.isBlank()) return false
        if (GEMINI_LIVE_KEYWORDS.any { lowerLabel.contains(it) }) return true
        return GEMINI_STANDALONE_LIVE_REGEX.containsMatchIn(lowerLabel)
    }

    private fun isGeminiExcludedLabel(lowerLabel: String): Boolean {
        if (lowerLabel.isBlank()) return false
        return GEMINI_LIVE_EXCLUDED_KEYWORDS.any { lowerLabel.contains(it) }
    }

    /**
     * Searches the active Gemini Live screen hierarchy for the camera/video toggle button.
     * Matches clickable nodes (or nodes with a clickable ancestor) whose contentDescription or text
     * contains "Turn on video", "Turn on camera", "Camera", or "Video" (case-insensitive), while
     * strictly excluding camera-flip ("Switch") and already-active ("Turn off") controls.
     */
    private fun findGeminiLiveCameraButtonNode(root: AccessibilityNodeInfo): CallCandidate? {
        if (!BridgeRuntimeState.isGeminiPackage(root.packageName?.toString())) return null

        val displayMetrics = resources.displayMetrics
        val screenWidth = displayMetrics.widthPixels.coerceAtLeast(1)
        val screenHeight = displayMetrics.heightPixels.coerceAtLeast(1)
        val bounds = Rect()

        var bestCandidate: CallCandidate? = null
        var bestPriority = Int.MAX_VALUE

        for (node in collectAllNodes(root)) {
            if (!node.isVisibleToUser || !node.isEnabled) continue
            val clickable = findClickableSelfOrAncestor(node) ?: continue

            val ownDesc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val ownText = node.text?.toString()?.trim()?.lowercase().orEmpty()
            val parentDesc = clickable.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val parentText = clickable.text?.toString()?.trim()?.lowercase().orEmpty()
            val combined = "$ownDesc $ownText $parentDesc $parentText".trim()
            if (combined.isBlank()) continue

            // Exclude camera flip ("Switch"), turn-off toggles, and non-live-camera controls
            if (GEMINI_CAMERA_EXCLUDED_KEYWORDS.any { combined.contains(it) }) {
                continue
            }

            val priority = when {
                combined.contains("turn on video") ||
                    combined.contains("turn on camera") ||
                    combined.contains("start video") ||
                    combined.contains("start camera") -> 1
                combined.contains("video") -> 2
                combined.contains("camera") -> 3
                else -> Int.MAX_VALUE
            }
            if (priority == Int.MAX_VALUE) continue

            clickable.getBoundsInScreen(bounds)
            if (bounds.left < 0 || bounds.right > screenWidth ||
                bounds.top < 0 || bounds.bottom > screenHeight ||
                bounds.width() < 24 || bounds.height() < 24
            ) {
                continue
            }

            if (priority < bestPriority) {
                bestPriority = priority
                bestCandidate = CallCandidate(
                    targetNode = clickable,
                    bounds = Rect(bounds),
                    reason = when (priority) {
                        1 -> "Gemini Live turn-on video/camera match"
                        2 -> "Gemini Live video button match"
                        else -> "Gemini Live camera button match"
                    }
                )
            }
        }
        return bestCandidate
    }

    /**
     * Detects when Gemini Live's camera feed is already streaming (e.g., "Turn off video",
     * "Turn off camera", or "Switch camera" is already present) so we never accidentally toggle it off.
     */
    private fun isGeminiLiveCameraAlreadyActive(root: AccessibilityNodeInfo): Boolean {
        if (!BridgeRuntimeState.isGeminiPackage(root.packageName?.toString())) return false
        for (node in collectAllNodes(root)) {
            if (!node.isVisibleToUser || !node.isEnabled) continue
            val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val text = node.text?.toString()?.trim()?.lowercase().orEmpty()
            val combined = "$desc $text".trim()
            if (combined.isBlank()) continue
            if (GEMINI_CAMERA_ALREADY_ON_KEYWORDS.any { combined.contains(it) }) {
                return true
            }
        }
        return false
    }

    private fun findGoogleMeetJoinButtonCandidate(root: AccessibilityNodeInfo): CallCandidate? {
        if (!BridgeRuntimeState.isGoogleMeetPackage(root.packageName?.toString())) return null
        val displayMetrics = resources.displayMetrics
        val screenWidth = displayMetrics.widthPixels.coerceAtLeast(1)
        val screenHeight = displayMetrics.heightPixels.coerceAtLeast(1)
        val bounds = Rect()

        val nodes = collectAllNodes(root)
        var bestCandidate: CallCandidate? = null
        var bestPriority = Int.MAX_VALUE

        for (node in nodes) {
            if (!node.isVisibleToUser || !node.isEnabled) continue
            val clickable = findClickableSelfOrAncestor(node) ?: if (node.isClickable) node else null
            if (clickable == null) continue

            clickable.getBoundsInScreen(bounds)
            if (bounds.left < 0 || bounds.right > screenWidth ||
                bounds.top < 0 || bounds.bottom > screenHeight ||
                bounds.width() < 36 || bounds.height() < 36
            ) {
                continue
            }

            val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val text = node.text?.toString()?.trim()?.lowercase().orEmpty()
            val viewId = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
            val subtreeLabel = collectSubtreeLabels(clickable)
            val combined = "$desc $text $viewId $subtreeLabel".trim()
            if (combined.isBlank()) continue
            if (MEET_JOIN_EXCLUDED_KEYWORDS.any { combined.contains(it) }) continue

            val priority = when {
                text == "join" || text == "join now" || desc == "join" || desc == "join now" -> 1
                text == "ask to join" || desc == "ask to join" -> 2
                text == "rejoin" || desc == "rejoin" || text == "switch here" -> 3
                text == "answer" || text == "accept" || desc == "answer" || desc == "accept" -> 4
                MEET_JOIN_KEYWORDS.any { combined.contains(it) } -> 5
                else -> Int.MAX_VALUE
            }

            if (priority < bestPriority) {
                bestPriority = priority
                bestCandidate = CallCandidate(
                    targetNode = clickable,
                    bounds = Rect(bounds),
                    reason = "Google Meet join match"
                )
            }
        }
        return bestCandidate
    }

    private fun findGoogleMeetEndCallNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (!BridgeRuntimeState.isGoogleMeetPackage(root.packageName?.toString())) return null
        val displayMetrics = resources.displayMetrics
        val screenWidth = displayMetrics.widthPixels.coerceAtLeast(1)
        val screenHeight = displayMetrics.heightPixels.coerceAtLeast(1)
        val bounds = Rect()

        val nodes = collectAllNodes(root)
        for (node in nodes) {
            if (!node.isVisibleToUser || !node.isEnabled) continue
            val clickable = findClickableSelfOrAncestor(node) ?: if (node.isClickable) node else null
            if (clickable == null) continue

            clickable.getBoundsInScreen(bounds)
            if (bounds.left < 0 || bounds.right > screenWidth ||
                bounds.top < 0 || bounds.bottom > screenHeight ||
                bounds.width() < 28 || bounds.height() < 28
            ) {
                continue
            }

            val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val text = node.text?.toString()?.trim()?.lowercase().orEmpty()
            val viewId = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
            val subtreeLabel = collectSubtreeLabels(clickable)
            val combined = "$desc $text $viewId $subtreeLabel".trim()
            if (combined.isBlank()) continue
            if (MEET_END_EXCLUDED_KEYWORDS.any { combined.contains(it) }) continue

            if (MEET_END_CALL_KEYWORDS.any { combined.contains(it) }) {
                return clickable
            }
        }
        return null
    }

    private fun isGoogleMeetHomeScreen(root: AccessibilityNodeInfo): Boolean {
        if (!BridgeRuntimeState.isGoogleMeetPackage(root.packageName?.toString())) return false
        val nodes = collectAllNodes(root)
        return nodes.any { node ->
            if (!node.isVisibleToUser) return@any false
            val text = node.text?.toString()?.trim()?.lowercase().orEmpty()
            val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val combined = "$text $desc"
            combined.contains("search contacts") ||
                combined.contains("search or enter code") ||
                combined.contains("new meeting") ||
                combined == "new"
        }
    }

    private fun collectAllNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>(64)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty() && result.size < 600) {
            val current = queue.removeFirst()
            result.add(current)
            val count = current.childCount
            for (i in 0 until count) {
                current.getChild(i)?.let { queue.add(it) }
            }
        }
        return result
    }

    private fun findClickableSelfOrAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 5) {
            if (current.isClickable && current.isEnabled) {
                return current
            }
            current = current.parent
            depth++
        }
        return null
    }

    private fun describeNodeWithBounds(node: AccessibilityNodeInfo, rect: Rect): String {
        val desc = node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
        val text = node.text?.toString()?.takeIf { it.isNotBlank() }
        val id = node.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        val label = when {
            desc != null -> "\"$desc\""
            text != null -> "\"$text\""
            id != null -> "#$id"
            else -> node.className?.toString()?.substringAfterLast('.') ?: "icon"
        }
        val clickableFlag = if (node.isClickable) "btn" else "view"
        return "$label[$clickableFlag] @(${rect.centerX()},${rect.centerY()})"
    }

    companion object {
        private const val A11Y_TAG = "MuseCallAccessibility"
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val MUSE_START_CALL_VIEW_ID = "com.facebook.aura:id/hatch-voice-call-button"
        private const val MUSE_END_CALL_VIEW_ID = "com.facebook.aura:id/hatch-voice-end-call-button"
        private const val AUTO_TAP_DEBOUNCE_MS = 1_200L
        private const val CROSS_ACTION_TAP_DEBOUNCE_MS = 350L
        private const val POLL_INTERVAL_MS = 35L
        private const val MAX_POLL_ATTEMPTS = 450
        private const val SETTLE_DELAY_MS = 20L
        private const val GEMINI_SETTLE_DELAY_MS = 40L
        private const val GEMINI_CAMERA_POLL_TIMEOUT_MS = 3_000L
        private const val GEMINI_CAMERA_POLL_INTERVAL_MS = 250L
        private const val MAX_START_CALL_RETRIES = 6
        private val VERIFY_START_CALL_INTERVALS_MS = longArrayOf(
            280L,
            380L,
            480L,
            620L,
            780L,
            950L
        )

        private const val LOCK_SCREEN_WAKE_MAX_WAIT_MS = 250L
        private const val LOCK_SCREEN_WAKE_SETTLE_MS = 100L
        private const val MAX_SWIPE_ATTEMPTS = 3
        private const val SWIPE_DURATION_MS = 160L
        private const val KEYPAD_RENDER_DELAY_MS = 400L
        private const val KEYPAD_POLL_STEP_MS = 40L
        private const val PIN_DIGIT_DELAY_MS = 25L
        private const val PIN_ENTER_DELAY_MS = 35L
        private const val AUTO_CONFIRM_CHECK_DELAY_MS = 160L
        private const val VERIFY_END_CALL_DELAY_MS = 900L
        private const val RE_LOCK_DELAY_MS = 1_500L
        private const val RE_LOCK_AFTER_VERIFIED_START_MS = 400L
        private const val RE_LOCK_AFTER_END_CALL_MS = 1_000L
        private const val MAX_MUSE_CHAT_RECOVERY_ATTEMPTS = 5
        private const val MUSE_CHAT_RECOVERY_INTERVAL_MS = 380L

        private val MUSE_DRAWER_EXPLICIT_MARKERS = listOf(
            "close menu",
            "close drawer",
            "close navigation",
            "close sidebar",
            "drawer_scrim",
            "drawer_backdrop",
            "drawer_overlay",
            "drawer_container",
            "navigation_drawer",
            "side_menu",
            "sidebar_container"
        )

        private val MUSE_DRAWER_ITEM_KEYWORDS = listOf(
            "new chat",
            "new conversation",
            "settings",
            "preferences",
            "log out",
            "sign out",
            "help",
            "privacy",
            "feedback",
            "notifications",
            "account",
            "memories",
            "recent chats",
            "all chats",
            "chat history",
            "conversations",
            "integrations",
            "connected apps",
            "appearance",
            "manage account"
        )

        private val TELEPHONE_CALL_KEYWORDS = listOf(
            "hatch-voice-call",
            "start call",
            "voice call",
            "audio call",
            "phone call",
            "telephone",
            "phone",
            "call",
            "dial"
        )

        private val INVITE_GIFT_KEYWORDS = listOf(
            "invite",
            "hatch-invite",
            "friends",
            "gift",
            "referral"
        )

        private val EXCLUDED_KEYWORDS = listOf(
            "hatch-voice-mute",
            "mute",
            "profile",
            "avatar",
            "account",
            "about",
            "details",
            "info",
            "microphone",
            "mic",
            "dictat",
            "transcrib",
            "voice input",
            "voice message",
            "voice note",
            "record",
            "more options",
            "overflow",
            "menu",
            "settings",
            "new chat",
            "new thread",
            "compose",
            "navigate up",
            "go back",
            "back",
            "close",
            "dismiss",
            "search",
            "share",
            "drawer",
            "sidebar",
            "history",
            "camera",
            "video"
        )

        private val END_CALL_KEYWORDS = listOf(
            "hatch-voice-end-call",
            "end-call",
            "end call",
            "end_call",
            "endcall",
            "hang-up",
            "hang up",
            "hangup",
            "hang_up",
            "leave-call",
            "leave call",
            "end-voice",
            "end voice",
            "end live",
            "close call",
            "stop call",
            "disconnect"
        )

        private val GEMINI_STANDALONE_LIVE_REGEX = Regex("\\blive\\b")

        private val GEMINI_LIVE_KEYWORDS = listOf(
            "gemini live",
            "start live",
            "talk live",
            "go live",
            "live_button",
            "gemini_live",
            "live_icon",
            "live_entry",
            "live_fab",
            "live_voice",
            "live_mode"
        )

        private val GEMINI_LIVE_EXCLUDED_KEYWORDS = listOf(
            "live caption",
            "live transcribe",
            "end live",
            "stop live",
            "exit live",
            "leave live",
            "close live",
            "end_live",
            "stop_live",
            "pause",
            "mute",
            "hold"
        )

        private val GEMINI_QUADRANT_EXCLUDED_KEYWORDS = listOf(
            "send",
            "submit",
            "attach",
            "camera",
            "gallery",
            "photo",
            "image",
            "add",
            "plus",
            "close",
            "end",
            "stop",
            "exit",
            "keyboard",
            "collapse",
            "expand",
            "scroll"
        )

        private val GEMINI_MIC_KEYWORDS = listOf(
            "microphone",
            "mic",
            "dictat",
            "voice input",
            "speak"
        )

        private val GEMINI_END_LIVE_KEYWORDS = listOf(
            "end live",
            "end gemini live",
            "end conversation",
            "end session",
            "end chat",
            "end call",
            "end voice",
            "stop live",
            "exit live",
            "leave live",
            "close live",
            "close conversation",
            "close session",
            "finish live",
            "end_live",
            "live_end",
            "stop_live",
            "end-live",
            "end_button",
            "close_button",
            "end_call",
            "end-call",
            "hang up",
            "hang_up",
            "hangup",
            "disconnect"
        )

        private val GEMINI_END_WORD_REGEX = Regex("\\b(end|close|exit|stop|leave|finish|dismiss)\\b")

        private val GEMINI_END_EXACT_TOKENS = listOf(
            "end",
            "close",
            "exit",
            "stop",
            "leave",
            "finish",
            "dismiss",
            "x"
        )

        private val GEMINI_END_EXCLUDED_KEYWORDS = listOf(
            "mute",
            "unmute",
            "hold",
            "pause",
            "resume",
            "camera",
            "video",
            "share",
            "screen",
            "caption",
            "transcript",
            "flashlight",
            "switch camera",
            "send",
            "attach",
            "microphone",
            "mic",
            "keyboard"
        )

        private val GEMINI_ACTIVE_SESSION_SIBLING_KEYWORDS = listOf(
            "hold",
            "pause",
            "resume",
            "mute",
            "unmute",
            "share screen",
            "screen share",
            "turn on camera",
            "turn off camera",
            "camera",
            "video",
            "captions",
            "transcript",
            "flashlight",
            "switch camera"
        )

        private val GEMINI_CAMERA_EXCLUDED_KEYWORDS = listOf(
            "switch",
            "flip",
            "front camera",
            "rear camera",
            "back camera",
            "turn off",
            "stop video",
            "stop camera",
            "disable",
            "share screen",
            "screen share",
            "photo",
            "gallery",
            "attach",
            "upload",
            "image"
        )

        private val GEMINI_CAMERA_ALREADY_ON_KEYWORDS = listOf(
            "turn off video",
            "turn off camera",
            "stop video",
            "stop camera",
            "switch camera",
            "flip camera"
        )

        private val MEET_JOIN_KEYWORDS = listOf(
            "join now",
            "ask to join",
            "join meeting",
            "join call",
            "rejoin",
            "switch here",
            "join_button",
            "join_call",
            "join_meeting",
            "knock_button",
            "rejoin_button",
            "answer_button"
        )

        private val MEET_JOIN_EXCLUDED_KEYWORDS = listOf(
            "join with a code",
            "enter a code",
            "join a meeting",
            "new meeting",
            "schedule",
            "cancel",
            "decline",
            "dismiss",
            "leave",
            "end call",
            "hang up",
            "mute",
            "unmute",
            "camera",
            "companion",
            "present",
            "share screen"
        )

        private val MEET_END_CALL_KEYWORDS = listOf(
            "leave call",
            "end call",
            "hang up",
            "hangup",
            "hang_up",
            "leave_call",
            "end_call",
            "call_end",
            "leave meeting",
            "disconnect"
        )

        private val MEET_END_EXCLUDED_KEYWORDS = listOf(
            "mute",
            "unmute",
            "camera",
            "video",
            "caption",
            "raise hand",
            "more options",
            "audio",
            "bluetooth",
            "speaker",
            "effects",
            "filter",
            "share"
        )

        @Volatile
        private var instanceRef: WeakReference<MuseCallAccessibilityService?> = WeakReference(null)

        fun getInstance(): MuseCallAccessibilityService? = instanceRef.get()

        fun isEnabledInSystemSettings(context: Context): Boolean {
            if (BridgeRuntimeState.isAccessibilityConnected.value) return true

            val expectedComponent = ComponentName(context, MuseCallAccessibilityService::class.java)
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false

            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabledServices)
            while (splitter.hasNext()) {
                val componentString = splitter.next()
                val enabledComponent = ComponentName.unflattenFromString(componentString)
                if (enabledComponent == expectedComponent) {
                    return true
                }
            }
            return false
        }
    }
}
