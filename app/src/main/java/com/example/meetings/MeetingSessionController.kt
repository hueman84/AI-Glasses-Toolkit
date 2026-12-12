package com.example.meetings

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.util.Log
import com.example.bridge.BridgeRuntimeState
import com.example.bridge.LogSeverity
import com.example.bridge.MuseTriggerService
import com.example.bridge.ToolkitSoundEffects
import com.example.data.TargetAssistant
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

private const val TAG = "MeetingSessionCtrl"

enum class MeetingCapturePhase {
    IDLE,
    RECORDING,
    PROCESSING,
    SAVING,
    ERROR
}

data class MeetingSessionUiState(
    val phase: MeetingCapturePhase = MeetingCapturePhase.IDLE,
    val elapsedSec: Long = 0L,
    val amplitude: Float = 0f,
    val recordingMode: MeetingRecordingMode = MeetingRecordingMode.IN_PERSON,
    val audioSource: MeetingAudioSource = MeetingAudioSource.PHONE_MIC,
    val triggerOrigin: MeetingTriggerOrigin = MeetingTriggerOrigin.IN_APP,
    val statusDetail: String = "",
    val errorMessage: String? = null,
    val canRetryLastAudio: Boolean = false,
    val lastSavedNoteId: String? = null
)

object MeetingSessionController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val aiService = MeetingAiService()

    private var recorder: MeetingAudioRecorder? = null
    private var startDelayJob: Job? = null
    private var meterJob: Job? = null
    private var processingJob: Job? = null

    private var lastPendingAudio: RecordedAudioResult? = null
    private var lastTriggerOrigin: MeetingTriggerOrigin = MeetingTriggerOrigin.IN_APP

    private val _state = MutableStateFlow(MeetingSessionUiState())
    val state: StateFlow<MeetingSessionUiState> = _state.asStateFlow()

    val isRecording: Boolean
        get() = _state.value.phase == MeetingCapturePhase.RECORDING &&
            (startDelayJob?.isActive == true || recorder?.isRecording == true)

    val isBusy: Boolean
        get() = _state.value.phase == MeetingCapturePhase.PROCESSING ||
            _state.value.phase == MeetingCapturePhase.SAVING

    fun supportsPlaybackCapture(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun createMediaProjectionIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            ?: return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
    }

    fun toggleRecording(
        context: Context,
        origin: MeetingTriggerOrigin,
        stopReason: String = origin.label
    ) {
        if (isRecording) {
            stopAndAnalyze(context, reason = stopReason)
        } else if (!isBusy) {
            startRecording(context, origin)
        }
    }

    /**
     * Starts In-Person recording (Ray-Ban Meta glasses SCO mic / phone mic fallback).
     * Also serves as the immediate hands-free fallback when triggered from glasses gestures.
     */
    fun startRecording(
        context: Context,
        origin: MeetingTriggerOrigin
    ): Boolean {
        if (isRecording) return true
        if (isBusy) {
            BridgeRuntimeState.emitNotice("Still summarizing previous meeting recording...")
            return false
        }

        val appContext = context.applicationContext
        val audioRecorder = recorder ?: MeetingAudioRecorder(appContext).also { recorder = it }
        if (!audioRecorder.hasRecordAudioPermission()) {
            val message = "Grant Microphone permission in Settings or Meeting Notes to record."
            _state.update {
                it.copy(
                    phase = MeetingCapturePhase.ERROR,
                    errorMessage = message,
                    canRetryLastAudio = lastPendingAudio?.file?.exists() == true
                )
            }
            BridgeRuntimeState.addLog(
                title = "Mic Permission Missing",
                detail = "Cannot start Meeting Notes recording without RECORD_AUDIO",
                severity = LogSeverity.WARNING
            )
            BridgeRuntimeState.emitNotice(message)
            return false
        }

        // Release any active AVRCP music focus & ring out the full bell chime on A2DP before BT SCO opens
        MuseTriggerService.releaseMediaFocusForCall()
        MuseTriggerService.onMeetingRecordingStateChanged(recording = true, includeMediaProjection = false)
        lastTriggerOrigin = origin
        BridgeRuntimeState.setCallSessionActive(true, TargetAssistant.MEETING_NOTES)
        _state.value = MeetingSessionUiState(
            phase = MeetingCapturePhase.RECORDING,
            elapsedSec = 0L,
            amplitude = 0.08f,
            recordingMode = MeetingRecordingMode.IN_PERSON,
            audioSource = MeetingAudioSource.PHONE_MIC,
            triggerOrigin = origin,
            statusDetail = "Starting In-Person recording...",
            errorMessage = null,
            canRetryLastAudio = false
        )

        startDelayJob?.cancel()
        startDelayJob = scope.launch {
            // Play the full Director "Action!" cue to completion on A2DP before switching Bluetooth to HFP SCO
            withTimeoutOrNull(3_200L) {
                ToolkitSoundEffects.playMeetingStartActionAndWait(appContext)
            }
            if (_state.value.phase != MeetingCapturePhase.RECORDING) return@launch

            val result = audioRecorder.startRecording()
            result.fold(
                onSuccess = { source ->
                    _state.update {
                        it.copy(
                            phase = MeetingCapturePhase.RECORDING,
                            recordingMode = MeetingRecordingMode.IN_PERSON,
                            audioSource = source,
                            statusDetail = "Capturing audio via ${source.label}"
                        )
                    }
                    BridgeRuntimeState.addLog(
                        title = "Meeting Recording Started",
                        detail = "${origin.label} · ${source.label}",
                        severity = LogSeverity.SUCCESS
                    )
                    startMeterLoop(audioRecorder)
                },
                onFailure = { error ->
                    MuseTriggerService.onMeetingRecordingStateChanged(recording = false, includeMediaProjection = false)
                    BridgeRuntimeState.setCallSessionActive(false)
                    val msg = error.localizedMessage ?: "Unable to start meeting audio capture."
                    _state.update {
                        it.copy(
                            phase = MeetingCapturePhase.ERROR,
                            errorMessage = msg,
                            canRetryLastAudio = lastPendingAudio?.file?.exists() == true
                        )
                    }
                    BridgeRuntimeState.addLog(
                        title = "Recording Failed",
                        detail = msg,
                        severity = LogSeverity.WARNING
                    )
                    BridgeRuntimeState.emitNotice(msg)
                }
            )
        }
        return true
    }

    /**
     * Starts dual-stream Microsoft Teams or Google Meet recording (AudioPlaybackCapture + glasses BT SCO mic).
     * Must be invoked AFTER MuseTriggerService has promoted to FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION.
     */
    fun startDualStreamRecordingAfterFgsReady(
        context: Context,
        mode: MeetingRecordingMode,
        resultCode: Int,
        projectionData: Intent,
        origin: MeetingTriggerOrigin
    ): Boolean {
        if (isRecording) return true
        if (isBusy) {
            BridgeRuntimeState.emitNotice("Still summarizing previous meeting recording...")
            MuseTriggerService.onMeetingRecordingStateChanged(recording = false, includeMediaProjection = false)
            return false
        }

        val appContext = context.applicationContext
        val audioRecorder = recorder ?: MeetingAudioRecorder(appContext).also { recorder = it }
        if (!audioRecorder.hasRecordAudioPermission()) {
            val message = "Grant Microphone permission in Settings or Meeting Notes to record."
            MuseTriggerService.onMeetingRecordingStateChanged(recording = false, includeMediaProjection = false)
            _state.update {
                it.copy(
                    phase = MeetingCapturePhase.ERROR,
                    errorMessage = message,
                    canRetryLastAudio = lastPendingAudio?.file?.exists() == true
                )
            }
            BridgeRuntimeState.emitNotice(message)
            return false
        }

        val projectionManager = appContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
            as? MediaProjectionManager
        val mediaProjection = runCatching {
            projectionManager?.getMediaProjection(resultCode, projectionData)
        }.onFailure { err ->
            Log.e(TAG, "Failed to obtain MediaProjection token", err)
        }.getOrNull()

        if (mediaProjection == null) {
            val msg = "Call audio capture permission was denied or expired. Tap Record to retry."
            MuseTriggerService.onMeetingRecordingStateChanged(recording = false, includeMediaProjection = false)
            _state.update {
                it.copy(
                    phase = MeetingCapturePhase.ERROR,
                    recordingMode = mode,
                    errorMessage = msg,
                    canRetryLastAudio = lastPendingAudio?.file?.exists() == true
                )
            }
            BridgeRuntimeState.addLog(
                title = "Call Audio Capture Unavailable",
                detail = msg,
                severity = LogSeverity.WARNING
            )
            BridgeRuntimeState.emitNotice(msg)
            return false
        }

        val expectedSource = when (mode) {
            MeetingRecordingMode.TEAMS_CALL -> MeetingAudioSource.TEAMS_DUAL_STREAM
            MeetingRecordingMode.GOOGLE_MEET -> MeetingAudioSource.GOOGLE_MEET_DUAL_STREAM
            MeetingRecordingMode.IN_PERSON -> MeetingAudioSource.GLASSES_MIC
        }

        MuseTriggerService.releaseMediaFocusForCall()
        lastTriggerOrigin = origin
        BridgeRuntimeState.setCallSessionActive(true, TargetAssistant.MEETING_NOTES)
        _state.value = MeetingSessionUiState(
            phase = MeetingCapturePhase.RECORDING,
            elapsedSec = 0L,
            amplitude = 0.08f,
            recordingMode = mode,
            audioSource = expectedSource,
            triggerOrigin = origin,
            statusDetail = "Starting ${mode.title}...",
            errorMessage = null,
            canRetryLastAudio = false
        )

        startDelayJob?.cancel()
        startDelayJob = scope.launch {
            withTimeoutOrNull(3_200L) {
                ToolkitSoundEffects.playMeetingStartActionAndWait(appContext)
            }
            if (_state.value.phase != MeetingCapturePhase.RECORDING) {
                runCatching { mediaProjection.stop() }
                return@launch
            }

            val result = audioRecorder.startDualStreamRecording(
                mediaProjection = mediaProjection,
                mode = mode,
                onProjectionRevoked = {
                    scope.launch {
                        if (isRecording) {
                            stopAndAnalyze(
                                context = appContext,
                                reason = "${mode.shortLabel} audio capture ended by system"
                            )
                        }
                    }
                }
            )

            result.fold(
                onSuccess = { source ->
                    _state.update {
                        it.copy(
                            phase = MeetingCapturePhase.RECORDING,
                            recordingMode = mode,
                            audioSource = source,
                            statusDetail = "Capturing ${mode.title} (Playback + Glasses Mic)"
                        )
                    }
                    BridgeRuntimeState.addLog(
                        title = "${mode.shortLabel} Dual-Stream Started",
                        detail = "${origin.label} · ${source.label}",
                        severity = LogSeverity.SUCCESS
                    )
                    startMeterLoop(audioRecorder)
                },
                onFailure = { error ->
                    MuseTriggerService.onMeetingRecordingStateChanged(recording = false, includeMediaProjection = false)
                    BridgeRuntimeState.setCallSessionActive(false)
                    val msg = error.localizedMessage ?: "Unable to start ${mode.shortLabel} dual-stream capture."
                    _state.update {
                        it.copy(
                            phase = MeetingCapturePhase.ERROR,
                            recordingMode = mode,
                            errorMessage = msg,
                            canRetryLastAudio = lastPendingAudio?.file?.exists() == true
                        )
                    }
                    BridgeRuntimeState.addLog(
                        title = "${mode.shortLabel} Capture Failed",
                        detail = msg,
                        severity = LogSeverity.WARNING
                    )
                    BridgeRuntimeState.emitNotice(msg)
                }
            )
        }
        return true
    }

    fun stopAndAnalyze(
        context: Context,
        reason: String = "Stopped by user"
    ) {
        val appContext = context.applicationContext
        val wasStarting = startDelayJob?.isActive == true
        startDelayJob?.cancel()
        startDelayJob = null

        val audioRecorder = recorder
        if (audioRecorder == null || !audioRecorder.isRecording) {
            if (wasStarting) {
                MuseTriggerService.onMeetingRecordingStateChanged(recording = false, includeMediaProjection = false)
                BridgeRuntimeState.setCallSessionActive(false)
                MuseTriggerService.onMuseCallEnded()
                ToolkitSoundEffects.playSessionEndedUhOh(appContext)
                _state.value = MeetingSessionUiState(phase = MeetingCapturePhase.IDLE)
            }
            return
        }

        meterJob?.cancel()
        meterJob = null

        val stopResult = audioRecorder.stopRecording()
        MuseTriggerService.onMeetingRecordingStateChanged(recording = false, includeMediaProjection = false)
        BridgeRuntimeState.setCallSessionActive(false)
        MuseTriggerService.onMuseCallEnded()
        // Allow Bluetooth glasses 320ms to transition cleanly from HFP SCO back to A2DP for the uh-oh chime
        ToolkitSoundEffects.playSessionEndedUhOh(appContext, delayMs = 320L)

        stopResult.fold(
            onSuccess = { recorded ->
                discardPendingAudioFile()
                lastPendingAudio = recorded
                BridgeRuntimeState.addLog(
                    title = "Meeting Recording Stopped (${recorded.durationSec}s)",
                    detail = "$reason · ${recorded.audioSource.label} · sending audio to Gemini",
                    severity = LogSeverity.INFO
                )
                analyzeAndSaveRecording(appContext, recorded, lastTriggerOrigin)
            },
            onFailure = { error ->
                val msg = error.localizedMessage ?: "Recording ended without usable audio."
                _state.update {
                    it.copy(
                        phase = MeetingCapturePhase.ERROR,
                        elapsedSec = 0L,
                        amplitude = 0f,
                        errorMessage = msg,
                        canRetryLastAudio = false
                    )
                }
                BridgeRuntimeState.addLog(
                    title = "Recording Discarded",
                    detail = msg,
                    severity = LogSeverity.WARNING
                )
                BridgeRuntimeState.emitNotice(msg)
            }
        )
    }

    fun cancelRecording(context: Context) {
        startDelayJob?.cancel()
        startDelayJob = null
        meterJob?.cancel()
        meterJob = null
        recorder?.cancelRecording()
        MuseTriggerService.onMeetingRecordingStateChanged(recording = false, includeMediaProjection = false)
        BridgeRuntimeState.setCallSessionActive(false)
        MuseTriggerService.onMuseCallEnded()
        ToolkitSoundEffects.playSessionEndedUhOh(context.applicationContext, delayMs = 320L)
        _state.update {
            MeetingSessionUiState(
                phase = MeetingCapturePhase.IDLE,
                recordingMode = it.recordingMode,
                canRetryLastAudio = lastPendingAudio?.file?.exists() == true
            )
        }
        BridgeRuntimeState.addLog(
            title = "Meeting Recording Canceled",
            detail = "Audio discarded without saving",
            severity = LogSeverity.INFO
        )
    }

    fun retryLastAnalysis(context: Context) {
        val pending = lastPendingAudio
        if (pending == null || !pending.file.exists()) {
            _state.update {
                it.copy(
                    phase = MeetingCapturePhase.IDLE,
                    errorMessage = null,
                    canRetryLastAudio = false
                )
            }
            return
        }
        analyzeAndSaveRecording(context.applicationContext, pending, lastTriggerOrigin)
    }

    fun summarizeQuickNote(context: Context, rawText: String) {
        if (isRecording || isBusy) return
        val appContext = context.applicationContext
        com.example.firebase.ensureAppCheckConfigured(appContext)
        processingJob?.cancel()
        processingJob = scope.launch {
            _state.update {
                it.copy(
                    phase = MeetingCapturePhase.PROCESSING,
                    statusDetail = "Summarizing notes with Gemini...",
                    errorMessage = null
                )
            }
            val aiResult = withContext(Dispatchers.IO) {
                aiService.summarizeQuickNoteText(
                    rawNotes = rawText,
                    onProgress = { stageTitle, detail ->
                        _state.update { it.copy(statusDetail = "$stageTitle · $detail") }
                        BridgeRuntimeState.addLog(
                            title = stageTitle,
                            detail = detail,
                            severity = LogSeverity.INFO
                        )
                    }
                )
            }
            aiResult.fold(
                onSuccess = { analysis ->
                    saveAnalysisToCloud(
                        appContext = appContext,
                        analysis = analysis,
                        durationSec = 0L,
                        audioSource = MeetingAudioSource.PHONE_MIC,
                        triggerOrigin = MeetingTriggerOrigin.IN_APP,
                        clearAudioFile = false
                    )
                },
                onFailure = { error ->
                    val msg = error.localizedMessage ?: "Failed to summarize meeting notes."
                    _state.update {
                        it.copy(
                            phase = MeetingCapturePhase.ERROR,
                            errorMessage = msg
                        )
                    }
                    BridgeRuntimeState.addLog(
                        title = "AI Summary Failed",
                        detail = msg,
                        severity = LogSeverity.WARNING
                    )
                }
            )
        }
    }

    fun dismissError() {
        _state.update {
            if (it.phase == MeetingCapturePhase.ERROR) {
                it.copy(phase = MeetingCapturePhase.IDLE, errorMessage = null)
            } else {
                it.copy(errorMessage = null)
            }
        }
    }

    private fun startMeterLoop(audioRecorder: MeetingAudioRecorder) {
        meterJob?.cancel()
        meterJob = scope.launch {
            while (isActive && audioRecorder.isRecording) {
                _state.update { current ->
                    current.copy(
                        elapsedSec = audioRecorder.elapsedSeconds(),
                        amplitude = audioRecorder.readNormalizedAmplitude()
                    )
                }
                delay(200L)
            }
        }
    }

    private fun analyzeAndSaveRecording(
        appContext: Context,
        recorded: RecordedAudioResult,
        origin: MeetingTriggerOrigin
    ) {
        com.example.firebase.ensureAppCheckConfigured(appContext)
        processingJob?.cancel()
        processingJob = scope.launch {
            _state.update {
                it.copy(
                    phase = MeetingCapturePhase.PROCESSING,
                    elapsedSec = recorded.durationSec,
                    amplitude = 0f,
                    audioSource = recorded.audioSource,
                    triggerOrigin = origin,
                    statusDetail = "Transcribing & summarizing ${recorded.durationSec}s meeting with Gemini...",
                    errorMessage = null,
                    canRetryLastAudio = true
                )
            }

            try {
                val aiResult = withContext(Dispatchers.IO) {
                    aiService.transcribeAndSummarizeAudio(
                        audioFile = recorded.file,
                        durationSec = recorded.durationSec,
                        audioSource = recorded.audioSource,
                        peakAmplitude = recorded.peakAmplitude,
                        onProgress = { stageTitle, detail ->
                            _state.update { it.copy(statusDetail = "$stageTitle · $detail") }
                            BridgeRuntimeState.addLog(
                                title = stageTitle,
                                detail = detail,
                                severity = LogSeverity.INFO
                            )
                        }
                    )
                }
                aiResult.fold(
                    onSuccess = { analysis ->
                        saveAnalysisToCloud(
                            appContext = appContext,
                            analysis = analysis,
                            durationSec = recorded.durationSec,
                            audioSource = recorded.audioSource,
                            triggerOrigin = origin,
                            clearAudioFile = true
                        )
                    },
                    onFailure = { error ->
                        val msg = error.localizedMessage ?: "AI meeting transcription failed."
                        Log.e(TAG, "AI transcription failed", error)
                        _state.update {
                            it.copy(
                                phase = MeetingCapturePhase.ERROR,
                                errorMessage = msg,
                                canRetryLastAudio = recorded.file.exists()
                            )
                        }
                        BridgeRuntimeState.addLog(
                            title = "AI Summary Failed",
                            detail = msg,
                            severity = LogSeverity.WARNING
                        )
                        BridgeRuntimeState.emitNotice(msg)
                    }
                )
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    private suspend fun saveAnalysisToCloud(
        appContext: Context,
        analysis: GeneratedMeetingAnalysis,
        durationSec: Long,
        audioSource: MeetingAudioSource,
        triggerOrigin: MeetingTriggerOrigin,
        clearAudioFile: Boolean
    ) {
        if (Firebase.auth.currentUser == null) {
            val msg = "Sign in with Google to save Meeting Notes to cloud sync."
            _state.update {
                it.copy(
                    phase = MeetingCapturePhase.ERROR,
                    errorMessage = msg,
                    canRetryLastAudio = lastPendingAudio?.file?.exists() == true
                )
            }
            BridgeRuntimeState.emitNotice(msg)
            return
        }

        _state.update {
            it.copy(
                phase = MeetingCapturePhase.SAVING,
                statusDetail = "Saving \"${analysis.title}\" to Meeting Notes..."
            )
        }

        val repository = MeetingNotesRepository(appContext)
        val saveResult = repository.createNote(
            analysis = analysis,
            durationSec = durationSec,
            audioSource = audioSource,
            triggerOrigin = triggerOrigin
        )

        saveResult.fold(
            onSuccess = { noteId ->
                if (clearAudioFile) {
                    discardPendingAudioFile()
                }
                _state.value = MeetingSessionUiState(
                    phase = MeetingCapturePhase.IDLE,
                    lastSavedNoteId = noteId
                )
                BridgeRuntimeState.addLog(
                    title = "Meeting Note Saved",
                    detail = "\"${analysis.title}\" (${analysis.actionItems.size} action items)",
                    severity = LogSeverity.SUCCESS
                )
                BridgeRuntimeState.emitNotice("Saved meeting note: ${analysis.title}")
            },
            onFailure = { error ->
                val msg = error.localizedMessage ?: "Failed to save meeting note."
                _state.update {
                    it.copy(
                        phase = MeetingCapturePhase.ERROR,
                        errorMessage = msg,
                        canRetryLastAudio = lastPendingAudio?.file?.exists() == true
                    )
                }
                BridgeRuntimeState.addLog(
                    title = "Cloud Save Failed",
                    detail = msg,
                    severity = LogSeverity.WARNING
                )
                BridgeRuntimeState.emitNotice(msg)
            }
        )
    }

    private fun discardPendingAudioFile() {
        val file: File? = lastPendingAudio?.file
        lastPendingAudio = null
        runCatching { file?.delete() }
    }
}
