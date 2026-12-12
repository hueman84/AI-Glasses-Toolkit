package com.example.bridge

import android.os.SystemClock
import com.example.data.TargetAssistant
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class LogSeverity {
    INFO,
    TRIGGER,
    SUCCESS,
    WARNING
}

data class BridgeLogEntry(
    val id: Long,
    val timestamp: String,
    val title: String,
    val detail: String,
    val severity: LogSeverity
)

enum class ScoAudioState {
    IDLE,
    ROUTING,
    ACTIVE
}

enum class PendingAccessibilityAction {
    NONE,
    START_CALL,
    END_CALL
}

data class VoipCallDetectionState(
    val isTeamsCallActive: Boolean = false,
    val teamsCallDetail: String? = null,
    val isGoogleMeetCallActive: Boolean = false,
    val googleMeetCallDetail: String? = null
)

object BridgeRuntimeState {
    const val MUSE_PACKAGE_NAME = "com.facebook.aura"
    const val GEMINI_PACKAGE_NAME = "com.google.android.apps.bard"
    const val GOOGLE_APP_PACKAGE_NAME = "com.google.android.googlequicksearchbox"
    const val GOOGLE_MEET_PACKAGE_NAME = "com.google.android.apps.tachyon"
    const val GOOGLE_MEET_LEGACY_PACKAGE_NAME = "com.google.android.apps.meetings"
    const val TEAMS_PACKAGE_NAME = "com.microsoft.teams"

    fun isGeminiPackage(pkg: String?): Boolean {
        return pkg == GEMINI_PACKAGE_NAME || pkg == GOOGLE_APP_PACKAGE_NAME
    }

    fun isGoogleMeetPackage(pkg: String?): Boolean {
        return pkg == GOOGLE_MEET_PACKAGE_NAME || pkg == GOOGLE_MEET_LEGACY_PACKAGE_NAME
    }

    fun isTeamsPackage(pkg: String?): Boolean {
        return pkg == TEAMS_PACKAGE_NAME
    }

    private val idCounter = AtomicLong(1L)
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _isServiceRunning = MutableStateFlow(false)
    val isServiceRunning: StateFlow<Boolean> = _isServiceRunning.asStateFlow()

    private val _isAccessibilityConnected = MutableStateFlow(false)
    val isAccessibilityConnected: StateFlow<Boolean> = _isAccessibilityConnected.asStateFlow()

    private val _isCallSessionActive = MutableStateFlow(false)
    val isCallSessionActive: StateFlow<Boolean> = _isCallSessionActive.asStateFlow()

    private val _activeCallTarget = MutableStateFlow<TargetAssistant?>(null)
    val activeCallTarget: StateFlow<TargetAssistant?> = _activeCallTarget.asStateFlow()

    private val _cooldownRemainingSec = MutableStateFlow(0)
    val cooldownRemainingSec: StateFlow<Int> = _cooldownRemainingSec.asStateFlow()

    private val _scoAudioState = MutableStateFlow(ScoAudioState.IDLE)
    val scoAudioState: StateFlow<ScoAudioState> = _scoAudioState.asStateFlow()

    private val _triggerCount = MutableStateFlow(0)
    val triggerCount: StateFlow<Int> = _triggerCount.asStateFlow()

    private val _eventLogs = MutableStateFlow<List<BridgeLogEntry>>(emptyList())
    val eventLogs: StateFlow<List<BridgeLogEntry>> = _eventLogs.asStateFlow()

    private val _userNotices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val userNotices: SharedFlow<String> = _userNotices.asSharedFlow()

    private val _voipCallDetection = MutableStateFlow(VoipCallDetectionState())
    val voipCallDetection: StateFlow<VoipCallDetectionState> = _voipCallDetection.asStateFlow()

    @Volatile
    private var pendingAction: PendingAccessibilityAction = PendingAccessibilityAction.NONE

    @Volatile
    private var armedTarget: TargetAssistant? = null

    @Volatile
    private var pendingActionExpiresAtMs: Long = 0L

    @Volatile
    private var relockAfterCallExpiresAtMs: Long = 0L

    @Volatile
    var callSessionStartedAtMs: Long = 0L
        private set

    fun setServiceRunning(running: Boolean) {
        _isServiceRunning.value = running
    }

    fun setAccessibilityConnected(connected: Boolean) {
        _isAccessibilityConnected.value = connected
    }

    fun updateVoipCallDetection(state: VoipCallDetectionState) {
        _voipCallDetection.value = state
    }

    fun setCallSessionActive(active: Boolean, target: TargetAssistant? = _activeCallTarget.value) {
        val wasActive = _isCallSessionActive.value
        _isCallSessionActive.value = active
        if (active) {
            if (!wasActive) {
                callSessionStartedAtMs = SystemClock.elapsedRealtime()
            }
            if (target != null) {
                _activeCallTarget.value = target
            }
        } else {
            callSessionStartedAtMs = 0L
            _activeCallTarget.value = null
        }
    }

    fun setCooldownRemainingSec(seconds: Int) {
        _cooldownRemainingSec.value = seconds.coerceAtLeast(0)
    }

    fun setScoAudioState(state: ScoAudioState) {
        _scoAudioState.value = state
    }

    fun incrementTriggerCount() {
        _triggerCount.update { it + 1 }
    }

    fun markStartedFromLockedScreen(startedLocked: Boolean, windowMs: Long = 35_000L) {
        relockAfterCallExpiresAtMs = if (startedLocked) {
            SystemClock.elapsedRealtime() + windowMs
        } else {
            0L
        }
    }

    fun consumeRelockAfterCall(): Boolean {
        val expiresAt = relockAfterCallExpiresAtMs
        relockAfterCallExpiresAtMs = 0L
        return expiresAt > 0L && SystemClock.elapsedRealtime() <= expiresAt
    }

    fun armAccessibilityAction(
        action: PendingAccessibilityAction,
        target: TargetAssistant = TargetAssistant.MUSE,
        windowMs: Long = 12_000L
    ) {
        pendingAction = action
        if (action == PendingAccessibilityAction.NONE) {
            armedTarget = null
            pendingActionExpiresAtMs = 0L
        } else {
            armedTarget = target
            pendingActionExpiresAtMs = SystemClock.elapsedRealtime() + windowMs
        }
    }

    fun getActivePendingAction(): PendingAccessibilityAction {
        val current = pendingAction
        if (current == PendingAccessibilityAction.NONE) return PendingAccessibilityAction.NONE
        if (SystemClock.elapsedRealtime() > pendingActionExpiresAtMs) {
            pendingAction = PendingAccessibilityAction.NONE
            armedTarget = null
            return PendingAccessibilityAction.NONE
        }
        return current
    }

    fun getArmedTarget(): TargetAssistant? {
        if (getActivePendingAction() == PendingAccessibilityAction.NONE) {
            return null
        }
        return armedTarget
    }

    fun clearPendingAction() {
        pendingAction = PendingAccessibilityAction.NONE
        armedTarget = null
        pendingActionExpiresAtMs = 0L
    }

    fun emitNotice(message: String) {
        _userNotices.tryEmit(message)
    }

    fun addLog(
        title: String,
        detail: String,
        severity: LogSeverity = LogSeverity.INFO
    ) {
        val formattedTime = synchronized(timeFormat) {
            timeFormat.format(Date())
        }
        val entry = BridgeLogEntry(
            id = idCounter.getAndIncrement(),
            timestamp = formattedTime,
            title = title,
            detail = detail,
            severity = severity
        )
        _eventLogs.update { current ->
            (listOf(entry) + current).take(40)
        }
    }

    fun clearLogs() {
        _eventLogs.value = emptyList()
    }
}
