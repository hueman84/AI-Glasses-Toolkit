package com.example.meetings

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

private const val DUAL_TAG = "DualStreamAudioEngine"
private const val SAMPLE_RATE_HZ = 16_000
private const val CHANNEL_COUNT = 1
private const val AAC_BITRATE_BPS = 48_000
private const val FRAME_SAMPLES = 320 // 20ms at 16 kHz

/**
 * Real-time dual-stream PCM mixer for Microsoft Teams and Google Meet calls (Android 10+).
 *
 * Captures:
 *  1) Incoming call audio via [AudioPlaybackCaptureConfiguration] matching
 *     [AudioAttributes.USAGE_VOICE_COMMUNICATION] and [AudioAttributes.USAGE_MEDIA].
 *  2) Outgoing user speech via [AudioRecord] routed to the Ray-Ban Meta glasses Bluetooth SCO
 *     (or phone fallback) microphone.
 *
 * Mixes both 16 kHz mono PCM16 streams on-the-fly using a ring buffer so remote silence never
 * stalls microphone capture, and writes compact AAC (.m4a) with automatic WAV (.wav) fallback.
 */
@RequiresApi(Build.VERSION_CODES.Q)
internal class DualStreamAudioCaptureEngine(
    private val mediaProjection: MediaProjection,
    private val preferredMicDevice: AudioDeviceInfo?,
    private val outputDir: File,
    private val onProjectionRevoked: () -> Unit
) {
    private val running = AtomicBoolean(false)
    private val currentAmplitude = AtomicInteger(0)
    private val maxPeakAmplitude = AtomicInteger(0)

    private var playbackRecord: AudioRecord? = null
    private var micRecord: AudioRecord? = null
    private var playbackThread: Thread? = null
    private var mixerThread: Thread? = null
    private var outputFile: File? = null
    private var startedAtMs: Long = 0L

    private var projectionCallback: MediaProjection.Callback? = null

    val isRecording: Boolean
        get() = running.get()

    val peakAmplitude: Int
        get() = maxPeakAmplitude.get()

    fun elapsedSeconds(): Long {
        if (!running.get() || startedAtMs == 0L) return 0L
        return ((SystemClock.elapsedRealtime() - startedAtMs) / 1_000L).coerceAtLeast(0L)
    }

    fun readNormalizedAmplitude(): Float {
        val raw = currentAmplitude.get().coerceIn(0, 32767)
        return (raw / 14_000f).coerceIn(0.05f, 1f)
    }

    @SuppressLint("MissingPermission")
    fun start(): Result<File> {
        if (running.get()) {
            val existing = outputFile
            return if (existing != null) Result.success(existing)
            else Result.failure(IllegalStateException("Dual-stream capture already active."))
        }

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                if (running.get()) {
                    Log.w(DUAL_TAG, "MediaProjection stopped by system")
                    onProjectionRevoked()
                }
            }
        }
        projectionCallback = callback
        runCatching {
            mediaProjection.registerCallback(callback, Handler(Looper.getMainLooper()))
        }

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_SAMPLES * 2 * 4)
        val bufferBytes = (minBufBytes * 2).coerceAtLeast(FRAME_SAMPLES * 2 * 8)

        val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .addMatchingUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .build()

        val createdPlayback = runCatching {
            AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferBytes)
                .setAudioPlaybackCaptureConfig(playbackConfig)
                .build()
                .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        }.onFailure {
            Log.w(DUAL_TAG, "AudioPlaybackCapture AudioRecord init failed", it)
        }.getOrNull()

        val createdMic = createMicAudioRecord(audioFormat, bufferBytes)

        if (createdPlayback == null && createdMic == null) {
            releaseResources()
            return Result.failure(
                IllegalStateException("Unable to initialize call playback or microphone capture.")
            )
        }

        val timestamp = System.currentTimeMillis()
        val m4aFile = File(outputDir, "meeting_voip_$timestamp.m4a")
        val wavFile = File(outputDir, "meeting_voip_$timestamp.wav")

        val writer: PcmAudioWriter = runCatching {
            AacM4aPcmWriter(m4aFile, SAMPLE_RATE_HZ, CHANNEL_COUNT, AAC_BITRATE_BPS)
        }.onFailure { err ->
            Log.w(DUAL_TAG, "AAC encoder unavailable, falling back to WAV PCM writer", err)
            runCatching { m4aFile.delete() }
        }.getOrElse {
            WavPcmWriter(wavFile, SAMPLE_RATE_HZ, CHANNEL_COUNT)
        }

        outputFile = writer.file
        playbackRecord = createdPlayback
        micRecord = createdMic

        try {
            createdPlayback?.startRecording()
            createdMic?.startRecording()
        } catch (e: Exception) {
            Log.e(DUAL_TAG, "Failed to start dual-stream AudioRecord instances", e)
            runCatching { writer.close() }
            runCatching { writer.file.delete() }
            releaseResources()
            return Result.failure(e)
        }

        running.set(true)
        startedAtMs = SystemClock.elapsedRealtime()
        currentAmplitude.set(0)
        maxPeakAmplitude.set(0)

        val playbackRing = ShortRingBuffer(SAMPLE_RATE_HZ) // 1.0s jitter buffer

        if (createdPlayback != null && createdMic != null) {
            // Dual-stream mode: playback fills ring buffer asynchronously so remote silence never stalls mic
            playbackThread = Thread({
                val readBuf = ShortArray(FRAME_SAMPLES)
                while (running.get()) {
                    val read = runCatching {
                        createdPlayback.read(readBuf, 0, readBuf.size, AudioRecord.READ_BLOCKING)
                    }.getOrDefault(-1)
                    if (read > 0) {
                        playbackRing.write(readBuf, read)
                    } else if (read < 0) {
                        break
                    }
                }
            }, "VoipPlaybackReader").apply {
                priority = Thread.NORM_PRIORITY + 1
                start()
            }

            mixerThread = Thread({
                val micBuf = ShortArray(FRAME_SAMPLES)
                val remoteBuf = ShortArray(FRAME_SAMPLES)
                val mixedBuf = ShortArray(FRAME_SAMPLES)
                try {
                    while (running.get()) {
                        val micRead = runCatching {
                            createdMic.read(micBuf, 0, micBuf.size, AudioRecord.READ_BLOCKING)
                        }.getOrDefault(-1)
                        if (micRead <= 0) {
                            if (micRead < 0) break
                            continue
                        }
                        val remoteRead = playbackRing.read(remoteBuf, micRead)
                        var framePeak = 0
                        for (i in 0 until micRead) {
                            val micSample = micBuf[i].toFloat()
                            val remoteSample = if (i < remoteRead) remoteBuf[i].toFloat() else 0f
                            val sum = (micSample * 0.90f) + (remoteSample * 0.95f)
                            val clamped = softLimitPcm16(sum)
                            mixedBuf[i] = clamped
                            val mag = abs(clamped.toInt())
                            if (mag > framePeak) framePeak = mag
                        }
                        updateAmplitude(framePeak)
                        writer.writeSamples(mixedBuf, micRead)
                    }
                } catch (e: Exception) {
                    Log.e(DUAL_TAG, "Error in dual-stream mixer loop", e)
                } finally {
                    runCatching { writer.close() }
                }
            }, "VoipPcmMixer").apply {
                priority = Thread.NORM_PRIORITY + 1
                start()
            }
        } else {
            // Single available stream fallback (either playback-only or mic-only)
            val soloRecord = createdPlayback ?: createdMic!!
            mixerThread = Thread({
                val buf = ShortArray(FRAME_SAMPLES)
                try {
                    while (running.get()) {
                        val read = runCatching {
                            soloRecord.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                        }.getOrDefault(-1)
                        if (read > 0) {
                            var framePeak = 0
                            for (i in 0 until read) {
                                val mag = abs(buf[i].toInt())
                                if (mag > framePeak) framePeak = mag
                            }
                            updateAmplitude(framePeak)
                            writer.writeSamples(buf, read)
                        } else if (read < 0) {
                            break
                        }
                    }
                } catch (e: Exception) {
                    Log.e(DUAL_TAG, "Error in single-stream AudioRecord loop", e)
                } finally {
                    runCatching { writer.close() }
                }
            }, "VoipSoloCapture").apply {
                priority = Thread.NORM_PRIORITY + 1
                start()
            }
        }

        return Result.success(writer.file)
    }

    fun stop(deleteFile: Boolean = false): Result<Pair<File, Long>> {
        val elapsedSec = if (startedAtMs > 0L) {
            ((SystemClock.elapsedRealtime() - startedAtMs) / 1_000L).coerceAtLeast(1L)
        } else {
            1L
        }
        val file = outputFile
        running.set(false)

        // Stop AudioRecords first so blocking reads unblock immediately
        runCatching { playbackRecord?.stop() }
        runCatching { micRecord?.stop() }

        runCatching { playbackThread?.join(800L) }
        runCatching { mixerThread?.join(1_500L) }
        playbackThread = null
        mixerThread = null

        releaseResources()
        startedAtMs = 0L
        currentAmplitude.set(0)

        if (deleteFile) {
            runCatching { file?.delete() }
            outputFile = null
            return Result.failure(IllegalStateException("Recording canceled."))
        }

        outputFile = null
        return if (file == null || !file.exists() || file.length() == 0L) {
            Result.failure(IllegalStateException("Dual-stream recording was too short to save audio."))
        } else {
            Result.success(file to elapsedSec)
        }
    }

    @SuppressLint("MissingPermission")
    private fun createMicAudioRecord(audioFormat: AudioFormat, bufferBytes: Int): AudioRecord? {
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sources) {
            val candidate = runCatching {
                AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(bufferBytes)
                    .build()
                    .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            }.getOrNull()
            if (candidate != null) {
                if (preferredMicDevice != null) {
                    runCatching { candidate.setPreferredDevice(preferredMicDevice) }
                }
                return candidate
            }
        }
        return null
    }

    private fun updateAmplitude(framePeak: Int) {
        currentAmplitude.set(framePeak)
        while (true) {
            val prev = maxPeakAmplitude.get()
            if (framePeak <= prev || maxPeakAmplitude.compareAndSet(prev, framePeak)) break
        }
    }

    private fun releaseResources() {
        runCatching { playbackRecord?.release() }
        runCatching { micRecord?.release() }
        playbackRecord = null
        micRecord = null
        projectionCallback?.let { cb ->
            runCatching { mediaProjection.unregisterCallback(cb) }
        }
        projectionCallback = null
        runCatching { mediaProjection.stop() }
    }

    private fun softLimitPcm16(sample: Float): Short {
        return when {
            sample > 32_767f -> 32_767.toShort()
            sample < -32_768f -> (-32_768).toShort()
            else -> sample.toInt().toShort()
        }
    }
}

private class ShortRingBuffer(private val capacity: Int) {
    private val data = ShortArray(capacity)
    private var readIdx = 0
    private var writeIdx = 0
    private var size = 0

    @Synchronized
    fun write(src: ShortArray, count: Int) {
        val toWrite = count.coerceAtMost(src.size)
        for (i in 0 until toWrite) {
            data[writeIdx] = src[i]
            writeIdx = (writeIdx + 1) % capacity
            if (size == capacity) {
                // Overwrite oldest sample if consumer lagged
                readIdx = (readIdx + 1) % capacity
            } else {
                size++
            }
        }
    }

    @Synchronized
    fun read(dst: ShortArray, count: Int): Int {
        val available = size.coerceAtMost(count.coerceAtMost(dst.size))
        for (i in 0 until available) {
            dst[i] = data[readIdx]
            readIdx = (readIdx + 1) % capacity
        }
        size -= available
        return available
    }
}

private interface PcmAudioWriter {
    val file: File
    fun writeSamples(samples: ShortArray, count: Int)
    fun close()
}

private class AacM4aPcmWriter(
    override val file: File,
    private val sampleRateHz: Int,
    private val channelCount: Int,
    bitrateBps: Int
) : PcmAudioWriter {

    private val codec: MediaCodec
    private val muxer: MediaMuxer
    private val bufferInfo = MediaCodec.BufferInfo()
    private var trackIndex = -1
    private var muxerStarted = false
    private var totalSamplesQueued = 0L
    private var closed = false
    private val pcmScratch = ByteArray(FRAME_SAMPLES * 2)

    init {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            sampleRateHz,
            channelCount
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    }

    override fun writeSamples(samples: ShortArray, count: Int) {
        if (closed || count <= 0) return
        val byteCount = count * 2
        val byteBuf = if (byteCount <= pcmScratch.size) pcmScratch else ByteArray(byteCount)
        for (i in 0 until count) {
            val v = samples[i].toInt()
            byteBuf[i * 2] = (v and 0xFF).toByte()
            byteBuf[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }

        var offset = 0
        while (offset < byteCount) {
            val inputIndex = codec.dequeueInputBuffer(10_000L)
            if (inputIndex >= 0) {
                val inputBuffer = codec.getInputBuffer(inputIndex) ?: break
                inputBuffer.clear()
                val chunkLen = (byteCount - offset).coerceAtMost(inputBuffer.remaining())
                inputBuffer.put(byteBuf, offset, chunkLen)
                val ptsUs = (totalSamplesQueued * 1_000_000L) / sampleRateHz
                codec.queueInputBuffer(inputIndex, 0, chunkLen, ptsUs, 0)
                totalSamplesQueued += (chunkLen / 2)
                offset += chunkLen
            }
            drainEncoder(endOfStream = false)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching {
            val inputIndex = codec.dequeueInputBuffer(10_000L)
            if (inputIndex >= 0) {
                val ptsUs = (totalSamplesQueued * 1_000_000L) / sampleRateHz
                codec.queueInputBuffer(inputIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            drainEncoder(endOfStream = true)
        }
        runCatching { codec.stop() }
        runCatching { codec.release() }
        if (muxerStarted) {
            runCatching { muxer.stop() }
        }
        runCatching { muxer.release() }
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val timeoutUs = if (endOfStream) 10_000L else 0L
        while (true) {
            val outputIndex = codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                }
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                }
                outputIndex >= 0 -> {
                    val encodedData = codec.getOutputBuffer(outputIndex)
                    if (encodedData != null && bufferInfo.size > 0 &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                        muxerStarted
                    ) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        muxer.writeSampleData(trackIndex, encodedData, bufferInfo)
                    }
                    codec.releaseOutputBuffer(outputIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        return
                    }
                }
            }
        }
    }
}

private class WavPcmWriter(
    override val file: File,
    private val sampleRateHz: Int,
    private val channelCount: Int
) : PcmAudioWriter {

    private val stream = BufferedOutputStream(FileOutputStream(file))
    private var totalDataBytes = 0L
    private var closed = false

    init {
        stream.write(ByteArray(44))
    }

    override fun writeSamples(samples: ShortArray, count: Int) {
        if (closed || count <= 0) return
        val bytes = ByteArray(count * 2)
        for (i in 0 until count) {
            val v = samples[i].toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        stream.write(bytes)
        totalDataBytes += bytes.size
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { stream.flush() }
        runCatching { stream.close() }
        runCatching { writeWavHeader() }
    }

    private fun writeWavHeader() {
        val bitsPerSample = 16
        val byteRate = sampleRateHz * channelCount * (bitsPerSample / 8)
        val blockAlign = channelCount * (bitsPerSample / 8)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt((36L + totalDataBytes).toInt())
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(channelCount.toShort())
            putInt(sampleRateHz)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(totalDataBytes.toInt())
        }.array()

        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0)
            raf.write(header)
        }
    }
}
