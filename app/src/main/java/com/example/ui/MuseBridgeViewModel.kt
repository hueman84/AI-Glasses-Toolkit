package com.example.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.bridge.BluetoothGlassesMonitor
import com.example.bridge.BridgeLogEntry
import com.example.bridge.BridgeRuntimeState
import com.example.bridge.GlassesConnectionState
import com.example.bridge.MuseCallAccessibilityService
import com.example.bridge.MuseMediaListenerService
import com.example.bridge.MuseTriggerController
import com.example.bridge.MuseTriggerService
import com.example.bridge.ScoAudioState
import com.example.bridge.ToolkitSoundEffects
import com.example.bridge.ToolkitVoiceInteractionService
import com.example.bridge.TriggerSource
import com.example.bridge.VoipCallDetectionState
import com.example.data.GestureAction
import com.example.data.MuseBridgePreferences
import com.example.data.MuseBridgeSettings
import com.example.data.SecurePinStorage
import com.example.data.TargetAssistant
import com.example.meetings.MeetingRecordingMode
import com.example.meetings.MeetingSessionController
import com.example.meetings.MeetingTriggerOrigin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SystemReadinessState(
    val hasBluetoothPermission: Boolean = false,
    val hasMicrophonePermission: Boolean = false,
    val hasNotificationPermission: Boolean = true,
    val isBatteryOptimizationIgnored: Boolean = false,
    val isAccessibilityEnabled: Boolean = false,
    val isMediaListenerEnabled: Boolean = false,
    val isDefaultAssistantEnabled: Boolean = false,
    val isMuseInstalled: Boolean = false,
    val isGeminiInstalled: Boolean = false,
    val isGoogleMeetInstalled: Boolean = false,
    val isTeamsInstalled: Boolean = false
)

data class VoipAudioProbeState(
    val isVoiceModeActive: Boolean = false,
    val isScoRouteActive: Boolean = false,
    val hasVoicePlaybackStream: Boolean = false
)

data class VoipPreflightState(
    val isTeamsInstalled: Boolean = false,
    val isGoogleMeetInstalled: Boolean = false,
    val isNotificationAccessEnabled: Boolean = false,
    val isTeamsCallDetected: Boolean = false,
    val teamsCallDetail: String? = null,
    val isGoogleMeetCallDetected: Boolean = false,
    val googleMeetCallDetail: String? = null,
    val isVoiceCallAudioActive: Boolean = false,
    val isScoAudioActive: Boolean = false,
    val supportsPlaybackCapture: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
) {
    fun isAppInstalled(mode: MeetingRecordingMode): Boolean = when (mode) {
        MeetingRecordingMode.TEAMS_CALL -> isTeamsInstalled
        MeetingRecordingMode.GOOGLE_MEET -> isGoogleMeetInstalled
        MeetingRecordingMode.IN_PERSON -> true
    }

    fun isLiveCallConnected(mode: MeetingRecordingMode): Boolean = when (mode) {
        MeetingRecordingMode.TEAMS_CALL -> isTeamsCallDetected || (isVoiceCallAudioActive && !isGoogleMeetCallDetected)
        MeetingRecordingMode.GOOGLE_MEET -> isGoogleMeetCallDetected || (isVoiceCallAudioActive && !isTeamsCallDetected)
        MeetingRecordingMode.IN_PERSON -> false
    }

    fun isExactAppCallNotificationActive(mode: MeetingRecordingMode): Boolean = when (mode) {
        MeetingRecordingMode.TEAMS_CALL -> isTeamsCallDetected
        MeetingRecordingMode.GOOGLE_MEET -> isGoogleMeetCallDetected
        MeetingRecordingMode.IN_PERSON -> false
    }

    fun callDetailLabel(mode: MeetingRecordingMode): String? = when (mode) {
        MeetingRecordingMode.TEAMS_CALL -> teamsCallDetail
        MeetingRecordingMode.GOOGLE_MEET -> googleMeetCallDetail
        MeetingRecordingMode.IN_PERSON -> null
    }
}

data class MuseBridgeUiState(
    val settings: MuseBridgeSettings = MuseBridgeSettings(),
    val glasses: GlassesConnectionState = GlassesConnectionState(),
    val readiness: SystemReadinessState = SystemReadinessState(),
    val voipPreflight: VoipPreflightState = VoipPreflightState(),
    val savedPinLength: Int = 0,
    val isServiceRunning: Boolean = false,
    val isCallSessionActive: Boolean = false,
    val activeCallTarget: TargetAssistant? = null,
    val cooldownRemainingSec: Int = 0,
    val scoAudioState: ScoAudioState = ScoAudioState.IDLE,
    val triggerCount: Int = 0,
    val eventLogs: List<BridgeLogEntry> = emptyList()
)

class MuseBridgeViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val preferences = MuseBridgePreferences(appContext)
    private val securePinStorage = SecurePinStorage(appContext)
    private val bluetoothMonitor = BluetoothGlassesMonitor(appContext)
    private val readinessFlow = MutableStateFlow(readSystemReadiness())
    private val voipAudioProbeFlow = MutableStateFlow(readVoipAudioProbe())
    private val savedPinLengthFlow = MutableStateFlow(securePinStorage.savedPinLength())

    val notices: SharedFlow<String> = BridgeRuntimeState.userNotices

    private val runtimeCombined = combine(
        BridgeRuntimeState.isServiceRunning,
        BridgeRuntimeState.isCallSessionActive,
        BridgeRuntimeState.activeCallTarget,
        BridgeRuntimeState.cooldownRemainingSec,
        BridgeRuntimeState.scoAudioState,
        BridgeRuntimeState.triggerCount,
        BridgeRuntimeState.eventLogs
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        val logs = values[6] as List<BridgeLogEntry>
        RuntimeSnapshot(
            isServiceRunning = values[0] as Boolean,
            isCallSessionActive = values[1] as Boolean,
            activeCallTarget = values[2] as TargetAssistant?,
            cooldownRemainingSec = values[3] as Int,
            scoAudioState = values[4] as ScoAudioState,
            triggerCount = values[5] as Int,
            eventLogs = logs
        )
    }

    private val preflightSignals = combine(
        readinessFlow,
        BridgeRuntimeState.isAccessibilityConnected,
        BridgeRuntimeState.voipCallDetection,
        voipAudioProbeFlow
    ) { readiness, a11yLive, callDetection, audioProbe ->
        val syncedReadiness = readiness.copy(
            isAccessibilityEnabled = readiness.isAccessibilityEnabled || a11yLive
        )
        val preflight = VoipPreflightState(
            isTeamsInstalled = syncedReadiness.isTeamsInstalled,
            isGoogleMeetInstalled = syncedReadiness.isGoogleMeetInstalled,
            isNotificationAccessEnabled = syncedReadiness.isMediaListenerEnabled,
            isTeamsCallDetected = callDetection.isTeamsCallActive,
            teamsCallDetail = callDetection.teamsCallDetail,
            isGoogleMeetCallDetected = callDetection.isGoogleMeetCallActive,
            googleMeetCallDetail = callDetection.googleMeetCallDetail,
            isVoiceCallAudioActive = audioProbe.isVoiceModeActive || audioProbe.hasVoicePlaybackStream,
            isScoAudioActive = audioProbe.isScoRouteActive
        )
        syncedReadiness to preflight
    }

    val uiState: StateFlow<MuseBridgeUiState> = combine(
        preferences.settingsFlow,
        bluetoothMonitor.state,
        preflightSignals,
        savedPinLengthFlow,
        runtimeCombined
    ) { settings, glasses, readinessAndPreflight, pinLength, runtime ->
        val (readiness, preflight) = readinessAndPreflight
        val syncedGlasses = glasses.copy(
            hasBluetoothPermission = glasses.hasBluetoothPermission || readiness.hasBluetoothPermission
        )
        val enrichedPreflight = preflight.copy(
            isScoAudioActive = preflight.isScoAudioActive || syncedGlasses.scoConnected || runtime.scoAudioState == ScoAudioState.ACTIVE
        )
        MuseBridgeUiState(
            settings = settings,
            glasses = syncedGlasses,
            readiness = readiness,
            voipPreflight = enrichedPreflight,
            savedPinLength = pinLength,
            isServiceRunning = runtime.isServiceRunning,
            isCallSessionActive = runtime.isCallSessionActive,
            activeCallTarget = runtime.activeCallTarget,
            cooldownRemainingSec = runtime.cooldownRemainingSec,
            scoAudioState = runtime.scoAudioState,
            triggerCount = runtime.triggerCount,
            eventLogs = runtime.eventLogs
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = MuseBridgeUiState(
            glasses = bluetoothMonitor.state.value,
            readiness = readSystemReadiness(),
            savedPinLength = securePinStorage.savedPinLength()
        )
    )

    init {
        bluetoothMonitor.start()
        refreshSystemStatus()
        ensureBridgeServiceRunning()
    }

    override fun onCleared() {
        bluetoothMonitor.stop()
        super.onCleared()
    }

    fun refreshSystemStatus() {
        readinessFlow.value = readSystemReadiness()
        savedPinLengthFlow.value = securePinStorage.savedPinLength()
        bluetoothMonitor.refresh()
        refreshVoipPreflight()
    }

    fun refreshVoipPreflight() {
        MuseMediaListenerService.refreshVoipCallDetection()
        voipAudioProbeFlow.value = readVoipAudioProbe()
    }

    fun ensureBridgeServiceRunning() {
        if (!BridgeRuntimeState.isServiceRunning.value) {
            runCatching { MuseTriggerService.start(appContext) }
        }
    }

    fun setDefaultTargetAction(action: GestureAction) {
        viewModelScope.launch {
            preferences.setDefaultTargetAction(action)
        }
    }

    fun setDoubleTapAction(action: GestureAction) {
        viewModelScope.launch {
            preferences.setDoubleTapAction(action)
        }
    }

    fun setTripleTapAction(action: GestureAction) {
        viewModelScope.launch {
            preferences.setTripleTapAction(action)
        }
    }

    fun setDoubleDoubleTapAction(action: GestureAction) {
        viewModelScope.launch {
            preferences.setDoubleDoubleTapAction(action)
        }
    }

    fun setDoubleDoubleTapDebounceMs(debounceMs: Int) {
        viewModelScope.launch {
            preferences.setDoubleDoubleTapDebounceMs(debounceMs)
        }
    }

    fun setKeywordRelayAction(action: GestureAction) {
        viewModelScope.launch {
            preferences.setKeywordRelayAction(action)
        }
    }

    fun setKeywordRelayPhrase(phrase: String) {
        val cleaned = phrase.trim().ifEmpty { MuseBridgeSettings.DEFAULT_KEYWORD_RELAY_PHRASE }
        viewModelScope.launch {
            preferences.setKeywordRelayPhrase(cleaned)
            BridgeRuntimeState.emitNotice(
                appContext.getString(R.string.gesture_keyword_phrase_saved_notice, cleaned)
            )
        }
    }

    fun setRouteBluetoothSco(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setRouteBluetoothSco(enabled)
        }
    }

    fun setWakeScreenOnTrigger(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setWakeScreenOnTrigger(enabled)
        }
    }

    fun setVolumeSwipeToEndCall(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setVolumeSwipeToEndCall(enabled)
        }
    }

    fun setKeepMusicFocusedAfterHangUp(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setKeepMusicFocusedAfterHangUp(enabled)
        }
    }

    fun setMeetingRecordingMode(mode: MeetingRecordingMode) {
        viewModelScope.launch {
            preferences.setMeetingRecordingMode(mode)
        }
    }

    fun openVoipAppForMode(mode: MeetingRecordingMode) {
        val pkg = mode.targetPackageName ?: return
        val launchIntent = appContext.packageManager.getLaunchIntentForPackage(pkg)
            ?: if (mode == MeetingRecordingMode.GOOGLE_MEET) {
                appContext.packageManager.getLaunchIntentForPackage("com.google.android.apps.meetings")
            } else {
                null
            }
        if (launchIntent != null) {
            launchIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { appContext.startActivity(launchIntent) }
        } else {
            BridgeRuntimeState.emitNotice("${mode.shortLabel} is not installed on this device.")
        }
    }

    fun setAutoUnlockAndRelock(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setAutoUnlockAndRelock(enabled)
        }
    }

    fun setAutoConfirmPin(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setAutoConfirmPin(enabled)
        }
    }

    fun saveUnlockPin(pinChars: CharArray) {
        val saved = securePinStorage.savePin(pinChars)
        savedPinLengthFlow.value = securePinStorage.savedPinLength()
        if (saved && savedPinLengthFlow.value >= SecurePinStorage.MIN_PIN_LENGTH) {
            BridgeRuntimeState.emitNotice(appContext.getString(R.string.pin_saved_notice))
        } else {
            BridgeRuntimeState.emitNotice(appContext.getString(R.string.pin_save_failed_notice))
        }
    }

    fun clearUnlockPin() {
        securePinStorage.clearPin()
        savedPinLengthFlow.value = 0
        BridgeRuntimeState.emitNotice(appContext.getString(R.string.pin_cleared_notice))
    }

    fun fireTestMuseTrigger() {
        MuseTriggerController.handleTrigger(
            context = appContext,
            source = TriggerSource.IN_APP_TEST,
            settings = uiState.value.settings,
            targetAssistant = TargetAssistant.MUSE
        )
    }

    fun fireTestGeminiTrigger() {
        MuseTriggerController.handleTrigger(
            context = appContext,
            source = TriggerSource.IN_APP_TEST_GEMINI,
            settings = uiState.value.settings,
            targetAssistant = TargetAssistant.GEMINI_LIVE
        )
    }

    fun fireTestGoogleMeetTrigger() {
        MuseTriggerController.handleTrigger(
            context = appContext,
            source = TriggerSource.IN_APP_TEST_MEET,
            settings = uiState.value.settings,
            targetAssistant = TargetAssistant.GOOGLE_MEET
        )
    }

    fun testActionSound(action: GestureAction) {
        if (action == GestureAction.NONE) {
            BridgeRuntimeState.emitNotice("Assign an action to this slot to preview its confirmation cue.")
            return
        }
        ToolkitSoundEffects.playPreviewForAction(appContext, action)
    }

    fun testDirectorActionChime() {
        ToolkitSoundEffects.playMeetingStartAction(appContext)
    }

    fun testMuseChorusChime() {
        ToolkitSoundEffects.playMuseCallChime(
            context = appContext,
            waitForVoiceRoute = false,
            initialDelayMs = 0L
        )
    }

    fun testGeminiChorusChime() {
        ToolkitSoundEffects.playGeminiCallChime(
            context = appContext,
            waitForVoiceRoute = false,
            initialDelayMs = 0L
        )
    }

    fun testSessionEndedUhOhChime() {
        ToolkitSoundEffects.playSessionEndedUhOh(appContext, forcePlay = true)
    }

    fun toggleMeetingRecording() {
        MeetingSessionController.toggleRecording(
            context = appContext,
            origin = MeetingTriggerOrigin.IN_APP,
            stopReason = "In-app Meeting Control"
        )
    }

    fun endAudioSession() {
        MuseTriggerController.endAudioSession(appContext, reason = "Dashboard control")
    }

    fun clearLogs() {
        BridgeRuntimeState.clearLogs()
    }

    private fun readSystemReadiness(): SystemReadinessState {
        val btGranted = BluetoothGlassesMonitor.hasBluetoothConnectPermission(appContext)
        val micGranted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val powerManager = appContext.getSystemService(PowerManager::class.java)
        val batteryIgnored = powerManager?.isIgnoringBatteryOptimizations(appContext.packageName) ?: false
        val accessibilityEnabled = MuseCallAccessibilityService.isEnabledInSystemSettings(appContext)
        val mediaListenerEnabled = MuseMediaListenerService.isEnabled(appContext)
        val defaultAssistantEnabled = ToolkitVoiceInteractionService.isDefaultAssistant(appContext)
        val museInstalled = MuseTriggerController.isMuseAppInstalled(appContext)
        val geminiInstalled = MuseTriggerController.isGeminiAppInstalled(appContext)
        val meetInstalled = MuseTriggerController.isGoogleMeetAppInstalled(appContext)
        val teamsInstalled = appContext.packageManager
            .getLaunchIntentForPackage("com.microsoft.teams") != null

        return SystemReadinessState(
            hasBluetoothPermission = btGranted,
            hasMicrophonePermission = micGranted,
            hasNotificationPermission = notifGranted,
            isBatteryOptimizationIgnored = batteryIgnored,
            isAccessibilityEnabled = accessibilityEnabled,
            isMediaListenerEnabled = mediaListenerEnabled,
            isDefaultAssistantEnabled = defaultAssistantEnabled,
            isMuseInstalled = museInstalled,
            isGeminiInstalled = geminiInstalled,
            isGoogleMeetInstalled = meetInstalled,
            isTeamsInstalled = teamsInstalled
        )
    }

    private fun readVoipAudioProbe(): VoipAudioProbeState {
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return VoipAudioProbeState()
        val voiceMode = BluetoothGlassesMonitor.isVoiceAudioMode(audioManager)
        val scoActive = BluetoothGlassesMonitor.isScoAudioActive(audioManager)
        val hasVoicePlayback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                audioManager.activePlaybackConfigurations.any { cfg ->
                    val usage = cfg.audioAttributes.usage
                    usage == AudioAttributes.USAGE_VOICE_COMMUNICATION ||
                        usage == AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
                }
            }.getOrDefault(false)
        } else {
            false
        }
        return VoipAudioProbeState(
            isVoiceModeActive = voiceMode,
            isScoRouteActive = scoActive,
            hasVoicePlaybackStream = hasVoicePlayback
        )
    }

    private data class RuntimeSnapshot(
        val isServiceRunning: Boolean,
        val isCallSessionActive: Boolean,
        val activeCallTarget: TargetAssistant?,
        val cooldownRemainingSec: Int,
        val scoAudioState: ScoAudioState,
        val triggerCount: Int,
        val eventLogs: List<BridgeLogEntry>
    )
}
