package com.example.meetings

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.bridge.BluetoothGlassesMonitor
import java.io.File

private const val TAG = "MeetingAudioRecorder"

data class RecordedAudioResult(
    val file: File,
    val durationSec: Long,
    val audioSource: MeetingAudioSource,
    val peakAmplitude: Int = 0,
    val fileSizeBytes: Long = file.length()
)

class MeetingAudioRecorder(private val context: Context) {

    private var mediaRecorder: MediaRecorder? = null
    private var dualStreamEngine: DualStreamAudioCaptureEngine? = null
    private var outputFile: File? = null
    private var startedAtMs: Long = 0L
    private var activeSource: MeetingAudioSource = MeetingAudioSource.PHONE_MIC
    private var boundBluetoothSco: Boolean = false
    private var peakAmplitude: Int = 0

    val isRecording: Boolean
        get() = mediaRecorder != null || dualStreamEngine?.isRecording == true

    val currentAudioSource: MeetingAudioSource
        get() = activeSource

    fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Starts In-Person recording (Ray-Ban Meta glasses SCO mic or phone mic fallback).
     */
    fun startRecording(): Result<MeetingAudioSource> {
        if (isRecording) {
            return Result.success(activeSource)
        }
        if (!hasRecordAudioPermission()) {
            return Result.failure(SecurityException("Microphone permission is required to record meetings."))
        }

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val preferredDevice = routeGlassesMicIfConnected(audioManager, preserveExistingVoipRoute = false)
        activeSource = if (preferredDevice != null || boundBluetoothSco) {
            MeetingAudioSource.GLASSES_MIC
        } else {
            MeetingAudioSource.PHONE_MIC
        }

        val recordingsDir = File(context.cacheDir, "meeting_recordings").apply { mkdirs() }
        val file = File(recordingsDir, "meeting_${System.currentTimeMillis()}.m4a")

        return try {
            val recorder = createMediaRecorder().apply {
                val inputSource = if (activeSource == MeetingAudioSource.GLASSES_MIC) {
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION
                } else {
                    MediaRecorder.AudioSource.MIC
                }
                setAudioSource(inputSource)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioChannels(1)
                setAudioSamplingRate(16_000)
                setAudioEncodingBitRate(32_000)
                setOutputFile(file.absolutePath)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && preferredDevice != null) {
                    runCatching { setPreferredDevice(preferredDevice) }
                }
                prepare()
                start()
            }
            mediaRecorder = recorder
            outputFile = file
            startedAtMs = SystemClock.elapsedRealtime()
            peakAmplitude = 0
            Result.success(activeSource)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start meeting recording", e)
            cleanupRecorderAndAudio(deleteFile = true)
            Result.failure(e)
        }
    }

    /**
     * Starts dual-stream VoIP recording for Microsoft Teams or Google Meet (Android 10+):
     * mixes incoming call playback audio (AudioPlaybackCapture) with the Ray-Ban Meta glasses SCO mic.
     */
    fun startDualStreamRecording(
        mediaProjection: MediaProjection,
        mode: MeetingRecordingMode,
        onProjectionRevoked: () -> Unit
    ): Result<MeetingAudioSource> {
        if (isRecording) {
            return Result.success(activeSource)
        }
        if (!hasRecordAudioPermission()) {
            runCatching { mediaProjection.stop() }
            return Result.failure(SecurityException("Microphone permission is required to record meetings."))
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            runCatching { mediaProjection.stop() }
            return Result.failure(
                UnsupportedOperationException("Dual-stream VoIP audio capture requires Android 10 or newer.")
            )
        }

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        // Preserve existing Teams / Google Meet VoIP communication routing if the call is already active
        val preferredDevice = routeGlassesMicIfConnected(audioManager, preserveExistingVoipRoute = true)
        val targetSource = when (mode) {
            MeetingRecordingMode.TEAMS_CALL -> MeetingAudioSource.TEAMS_DUAL_STREAM
            MeetingRecordingMode.GOOGLE_MEET -> MeetingAudioSource.GOOGLE_MEET_DUAL_STREAM
            MeetingRecordingMode.IN_PERSON -> MeetingAudioSource.GLASSES_MIC
        }

        val recordingsDir = File(context.cacheDir, "meeting_recordings").apply { mkdirs() }
        val engine = DualStreamAudioCaptureEngine(
            mediaProjection = mediaProjection,
            preferredMicDevice = preferredDevice,
            outputDir = recordingsDir,
            onProjectionRevoked = onProjectionRevoked
        )

        return engine.start().fold(
            onSuccess = { file ->
                dualStreamEngine = engine
                outputFile = file
                activeSource = targetSource
                startedAtMs = SystemClock.elapsedRealtime()
                peakAmplitude = 0
                Result.success(activeSource)
            },
            onFailure = { error ->
                Log.e(TAG, "Failed to start dual-stream VoIP recording", error)
                cleanupRecorderAndAudio(deleteFile = true)
                Result.failure(error)
            }
        )
    }

    fun stopRecording(): Result<RecordedAudioResult> {
        val activeEngine = dualStreamEngine
        if (activeEngine != null) {
            val sourceUsed = activeSource
            val stopResult = activeEngine.stop(deleteFile = false)
            val recordedPeak = activeEngine.peakAmplitude
            dualStreamEngine = null
            outputFile = null
            startedAtMs = 0L
            peakAmplitude = 0
            releaseBluetoothMicRoute()

            return stopResult.map { (file, elapsedSec) ->
                RecordedAudioResult(
                    file = file,
                    durationSec = elapsedSec,
                    audioSource = sourceUsed,
                    peakAmplitude = recordedPeak,
                    fileSizeBytes = file.length()
                )
            }
        }

        val recorder = mediaRecorder
            ?: return Result.failure(IllegalStateException("No active meeting recording."))
        val file = outputFile
        val elapsedSec = if (startedAtMs > 0L) {
            ((SystemClock.elapsedRealtime() - startedAtMs) / 1_000L).coerceAtLeast(1L)
        } else {
            1L
        }
        val sourceUsed = activeSource
        val recordedPeak = peakAmplitude

        return try {
            recorder.stop()
            recorder.reset()
            recorder.release()
            mediaRecorder = null
            outputFile = null
            startedAtMs = 0L
            peakAmplitude = 0
            releaseBluetoothMicRoute()

            if (file == null || !file.exists() || file.length() == 0L) {
                Result.failure(IllegalStateException("Recording was too short to save audio."))
            } else {
                Result.success(
                    RecordedAudioResult(
                        file = file,
                        durationSec = elapsedSec,
                        audioSource = sourceUsed,
                        peakAmplitude = recordedPeak,
                        fileSizeBytes = file.length()
                    )
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stop meeting recording cleanly", e)
            cleanupRecorderAndAudio(deleteFile = true)
            Result.failure(IllegalStateException("Recording ended too early or audio capture failed.", e))
        }
    }

    fun cancelRecording() {
        cleanupRecorderAndAudio(deleteFile = true)
    }

    fun readNormalizedAmplitude(): Float {
        dualStreamEngine?.let { engine ->
            return engine.readNormalizedAmplitude()
        }
        val recorder = mediaRecorder ?: return 0f
        return runCatching {
            val raw = recorder.maxAmplitude.coerceIn(0, 32767)
            if (raw > peakAmplitude) {
                peakAmplitude = raw
            }
            (raw / 14_000f).coerceIn(0.05f, 1f)
        }.getOrDefault(0f)
    }

    fun elapsedSeconds(): Long {
        dualStreamEngine?.let { engine ->
            return engine.elapsedSeconds()
        }
        if (startedAtMs == 0L || mediaRecorder == null) return 0L
        return ((SystemClock.elapsedRealtime() - startedAtMs) / 1_000L).coerceAtLeast(0L)
    }

    @Suppress("DEPRECATION")
    private fun createMediaRecorder(): MediaRecorder {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            MediaRecorder()
        }
    }

    @Suppress("DEPRECATION")
    private fun routeGlassesMicIfConnected(
        audioManager: AudioManager,
        preserveExistingVoipRoute: Boolean
    ): AudioDeviceInfo? {
        boundBluetoothSco = false
        return runCatching {
            val alreadyInVoipCall = audioManager.mode == AudioManager.MODE_IN_COMMUNICATION ||
                audioManager.mode == AudioManager.MODE_IN_CALL
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val inputDevices = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                val preferredInput = inputDevices.firstOrNull { device ->
                    (device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        device.type == AudioDeviceInfo.TYPE_BLE_HEADSET) &&
                        BluetoothGlassesMonitor.isRayBanMetaDeviceName(device.productName?.toString())
                } ?: inputDevices.firstOrNull { device ->
                    device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }

                // Only take ownership of setCommunicationDevice if Teams/Google Meet isn't already managing the call
                if (!(preserveExistingVoipRoute && alreadyInVoipCall)) {
                    val commDevices = audioManager.availableCommunicationDevices
                    val targetComm = commDevices.firstOrNull { device ->
                        (device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            device.type == AudioDeviceInfo.TYPE_BLE_HEADSET) &&
                            BluetoothGlassesMonitor.isRayBanMetaDeviceName(device.productName?.toString())
                    } ?: commDevices.firstOrNull { device ->
                        device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                    }
                    if (targetComm != null) {
                        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                        if (audioManager.setCommunicationDevice(targetComm)) {
                            boundBluetoothSco = true
                        }
                    }
                }
                preferredInput
            } else {
                val inputDevices = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                val btInput = inputDevices.firstOrNull { device ->
                    device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                }
                if (btInput != null &&
                    audioManager.isBluetoothScoAvailableOffCall &&
                    !(preserveExistingVoipRoute && alreadyInVoipCall)
                ) {
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    audioManager.startBluetoothSco()
                    audioManager.isBluetoothScoOn = true
                    boundBluetoothSco = true
                }
                btInput
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun releaseBluetoothMicRoute() {
        if (!boundBluetoothSco) return
        boundBluetoothSco = false
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
            if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_NORMAL
            }
        }
    }

    private fun cleanupRecorderAndAudio(deleteFile: Boolean) {
        dualStreamEngine?.let { engine ->
            runCatching { engine.stop(deleteFile = deleteFile) }
        }
        dualStreamEngine = null
        runCatching { mediaRecorder?.stop() }
        runCatching { mediaRecorder?.reset() }
        runCatching { mediaRecorder?.release() }
        mediaRecorder = null
        startedAtMs = 0L
        peakAmplitude = 0
        if (deleteFile) {
            runCatching { outputFile?.delete() }
        }
        outputFile = null
        releaseBluetoothMicRoute()
    }
}
