package com.example.meetings

import android.os.SystemClock
import android.util.Log
import com.example.firebase.AppCheckProbeResult
import com.example.firebase.awaitAppCheckReadiness
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.File

private const val TAG = "MeetingAiService"
private const val APP_CHECK_PROBE_TIMEOUT_MS = 12_000L
private const val PRIMARY_FIRST_CHUNK_TIMEOUT_MS = 25_000L
private const val PRIMARY_STREAM_TOTAL_TIMEOUT_MS = 50_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L
private const val MAX_INLINE_AUDIO_BYTES = 18 * 1024 * 1024 // Stay safely under 20MB inline limit
private const val REPETITION_CHECK_MIN_CHARS = 320

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

private class StreamRepetitionLoopException(message: String) : IllegalStateException(message)

private data class StreamExecutionMetrics(
    val text: String,
    val chunkCount: Int,
    val elapsedMs: Long
)

class MeetingAiService {

    private val meetingAnalysisSchema = Schema.obj(
        properties = mapOf(
            "title" to Schema.string(description = "Short descriptive title for the meeting (3 to 8 words)"),
            "summary" to Schema.string(description = "Concise 2-4 sentence executive summary of the meeting"),
            "keyPoints" to Schema.array(
                items = Schema.string(),
                description = "Up to 8 bullet points capturing key topics and decisions"
            ),
            "actionItems" to Schema.array(
                items = Schema.string(),
                description = "Concrete follow-up tasks or next steps mentioned in the meeting"
            ),
            "transcript" to Schema.string(description = "Clean, punctuated transcript of spoken audio")
        )
    )

    private fun buildGenerationConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = meetingAnalysisSchema
        maxOutputTokens = 4096
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private val systemPrompt = content {
        text(
            "You are an expert meeting note-taker for smart glasses users. " +
                "Transcribe spoken audio accurately, distinguish speakers when clear, " +
                "and synthesize a crisp title, executive summary, key points, and concrete action items. " +
                "If the audio is silent, mostly background noise, or contains no intelligible speech, " +
                "NEVER repeat filler words or characters — concisely state that no clear speech was heard."
        )
    }

    private val primaryModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = buildGenerationConfig(ThinkingLevel.LOW),
            systemInstruction = systemPrompt
        )
    }

    private val fallbackModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = buildGenerationConfig(ThinkingLevel.MINIMAL),
            systemInstruction = systemPrompt
        )
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException || e is StreamRepetitionLoopException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    suspend fun transcribeAndSummarizeAudio(
        audioFile: File,
        durationSec: Long,
        audioSource: MeetingAudioSource,
        peakAmplitude: Int = 0,
        onProgress: (stageTitle: String, detail: String) -> Unit = { _, _ -> }
    ): Result<GeneratedMeetingAnalysis> {
        return try {
            require(audioFile.exists() && audioFile.length() > 0L) {
                "Recording file is empty or missing."
            }
            val fileLength = audioFile.length()
            require(fileLength <= MAX_INLINE_AUDIO_BYTES) {
                "Recording exceeds 18 MB inline analysis limit (${fileLength / (1024 * 1024)} MB)."
            }
            val sizeKb = ((fileLength + 1023L) / 1024L).coerceAtLeast(1L)
            val peakPercent = ((peakAmplitude.coerceIn(0, 32767) * 100) / 32767)
            onProgress(
                "Preparing Audio Payload",
                "${sizeKb} KB (${durationSec}s · ${audioSource.label} · peak ${peakPercent}%)"
            )

            val audioBytes = audioFile.readBytes()
            val mimeType = if (audioFile.extension.equals("wav", ignoreCase = true)) {
                "audio/wav"
            } else {
                "audio/mp4"
            }
            val callContextNote = when (audioSource) {
                MeetingAudioSource.TEAMS_DUAL_STREAM ->
                    "This is a two-sided Microsoft Teams call recording mixing incoming Teams participants and the user's Ray-Ban Meta glasses microphone. Distinguish local and remote speakers clearly."
                MeetingAudioSource.GOOGLE_MEET_DUAL_STREAM ->
                    "This is a two-sided Google Meet call recording mixing incoming Google Meet participants and the user's Ray-Ban Meta glasses microphone. Distinguish local and remote speakers clearly."
                else ->
                    "Captured in-person via ${audioSource.label}."
            }
            val prompt = content {
                inlineData(audioBytes, mimeType)
                text(
                    "Transcribe and summarize this ${durationSec}s meeting recording. $callContextNote " +
                        "Return structured JSON with title, summary, keyPoints, actionItems, and transcript. " +
                        "Keep the transcript concise and accurate without repeating filler text."
                )
            }
            executeStructuredAnalysis(
                prompt = prompt,
                payloadLabel = "${sizeKb} KB audio (${durationSec}s)",
                onProgress = onProgress
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Meeting transcription failed", e)
            Result.failure(e)
        }
    }

    suspend fun summarizeQuickNoteText(
        rawNotes: String,
        onProgress: (stageTitle: String, detail: String) -> Unit = { _, _ -> }
    ): Result<GeneratedMeetingAnalysis> {
        return try {
            val cleaned = rawNotes.trim()
            require(cleaned.isNotEmpty()) { "Enter meeting notes to summarize." }
            val prompt = content {
                text(
                    "Organize and summarize the following meeting notes into a crisp title, executive summary, " +
                        "keyPoints, actionItems, and cleaned transcript:\n\n$cleaned"
                )
            }
            executeStructuredAnalysis(
                prompt = prompt,
                payloadLabel = "${cleaned.length} chars text",
                onProgress = onProgress
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Note summarization failed", e)
            Result.failure(e)
        }
    }

    private suspend fun executeStructuredAnalysis(
        prompt: Content,
        payloadLabel: String,
        onProgress: (stageTitle: String, detail: String) -> Unit
    ): Result<GeneratedMeetingAnalysis> {
        // 1. Pre-warm / verify App Check token outside the Gemini inference timeout window
        val appCheckProbe = awaitAppCheckReadiness(APP_CHECK_PROBE_TIMEOUT_MS)
        val appCheckSummary = when (appCheckProbe) {
            is AppCheckProbeResult.Ready -> {
                if (appCheckProbe.elapsedMs >= 1_500L) {
                    onProgress("App Check Ready", "Verified in ${appCheckProbe.elapsedMs}ms")
                }
                "ok(${appCheckProbe.elapsedMs}ms)"
            }
            is AppCheckProbeResult.TimedOut -> {
                onProgress(
                    "App Check Slow",
                    "Token fetch exceeded ${appCheckProbe.elapsedMs / 1000}s; continuing to Gemini"
                )
                "timeout(${appCheckProbe.elapsedMs}ms)"
            }
            is AppCheckProbeResult.Failed -> {
                onProgress(
                    "App Check Warning",
                    "${appCheckProbe.message} (${appCheckProbe.elapsedMs}ms)"
                )
                "err(${appCheckProbe.message.take(48)})"
            }
        }

        // 2. Primary attempt: gemini-4-hydrogen (ThinkingLevel.LOW) streaming with TTFT & repetition guards
        var primaryChunksReceived = 0
        var primaryFailureNote = ""
        val primaryStartMs = SystemClock.elapsedRealtime()
        val jsonString: String = try {
            onProgress("Calling Gemini Primary", "gemini-4-hydrogen · $payloadLabel")
            val metrics = collectStreamWithGuards(
                model = primaryModel,
                prompt = prompt,
                firstChunkTimeoutMs = PRIMARY_FIRST_CHUNK_TIMEOUT_MS,
                totalTimeoutMs = PRIMARY_STREAM_TOTAL_TIMEOUT_MS,
                onChunkCount = { count -> primaryChunksReceived = count }
            )
            Log.d(TAG, "Primary model succeeded in ${metrics.elapsedMs}ms (${metrics.chunkCount} chunks)")
            metrics.text
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            val elapsedSec = ((SystemClock.elapsedRealtime() - primaryStartMs) / 1000L).coerceAtLeast(1L)
            primaryFailureNote = "timeout ${elapsedSec}s (${primaryChunksReceived} chunks)"
            Log.w(TAG, "Primary model timed out ($primaryFailureNote); falling back to gemini-3.5-flash-lite", e)
            onProgress(
                "Primary Timed Out (${elapsedSec}s)",
                "$primaryChunksReceived chunks received · switching to gemini-3.5-flash-lite"
            )
            runFallbackAttempt(
                prompt = prompt,
                useUnaryFallback = primaryChunksReceived == 0,
                appCheckSummary = appCheckSummary,
                primaryFailureNote = primaryFailureNote,
                payloadLabel = payloadLabel,
                onProgress = onProgress
            )
        } catch (e: StreamTimeoutSignal) {
            currentCoroutineContext().ensureActive()
            val elapsedSec = ((SystemClock.elapsedRealtime() - primaryStartMs) / 1000L).coerceAtLeast(1L)
            primaryFailureNote = "no first token in ${elapsedSec}s (0 chunks)"
            Log.w(TAG, "Primary model stalled before first token ($primaryFailureNote); falling back", e)
            onProgress(
                "Primary Stalled (${elapsedSec}s)",
                "0 chunks received · switching to gemini-3.5-flash-lite"
            )
            runFallbackAttempt(
                prompt = prompt,
                useUnaryFallback = true,
                appCheckSummary = appCheckSummary,
                primaryFailureNote = primaryFailureNote,
                payloadLabel = payloadLabel,
                onProgress = onProgress
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            val elapsedSec = ((SystemClock.elapsedRealtime() - primaryStartMs) / 1000L).coerceAtLeast(1L)
            val reason = e.localizedMessage?.take(80) ?: e.javaClass.simpleName
            primaryFailureNote = "$reason (${elapsedSec}s)"
            Log.w(TAG, "Primary model hit transient error ($primaryFailureNote); falling back", e)
            onProgress(
                "Primary Retryable Error",
                "$reason · switching to gemini-3.5-flash-lite"
            )
            runFallbackAttempt(
                prompt = prompt,
                useUnaryFallback = false,
                appCheckSummary = appCheckSummary,
                primaryFailureNote = primaryFailureNote,
                payloadLabel = payloadLabel,
                onProgress = onProgress
            )
        }

        if (jsonString.isBlank()) {
            return Result.failure(IllegalStateException("Gemini returned an empty response."))
        }

        val json = JSONObject(jsonString)
        val title = json.optString("title", "").trim().ifBlank { "Untitled Meeting" }
        val summary = json.optString("summary", "").trim()
        val transcript = json.optString("transcript", "").trim()

        val keyPointsJson = json.optJSONArray("keyPoints")
        val keyPoints = buildList {
            if (keyPointsJson != null) {
                for (i in 0 until keyPointsJson.length()) {
                    val item = keyPointsJson.optString(i, "").trim()
                    if (item.isNotEmpty()) add(item)
                }
            }
        }

        val actionItemsJson = json.optJSONArray("actionItems")
        val actionItems = buildList {
            if (actionItemsJson != null) {
                for (i in 0 until actionItemsJson.length()) {
                    val item = actionItemsJson.optString(i, "").trim()
                    if (item.isNotEmpty()) add(item)
                }
            }
        }

        return Result.success(
            GeneratedMeetingAnalysis(
                title = title,
                summary = summary,
                keyPoints = keyPoints,
                actionItems = actionItems,
                transcript = transcript
            )
        )
    }

    private suspend fun runFallbackAttempt(
        prompt: Content,
        useUnaryFallback: Boolean,
        appCheckSummary: String,
        primaryFailureNote: String,
        payloadLabel: String,
        onProgress: (stageTitle: String, detail: String) -> Unit
    ): String {
        val fallbackStartMs = SystemClock.elapsedRealtime()
        var fallbackChunks = 0
        val modeLabel = if (useUnaryFallback) "unary" else "stream"
        onProgress("Calling Gemini Fallback", "gemini-3.5-flash-lite ($modeLabel) · $payloadLabel")

        return try {
            if (useUnaryFallback) {
                withTimeout(FALLBACK_TIMEOUT_MS) {
                    val response = fallbackModel.generateContent(prompt)
                    response.text.orEmpty()
                }
            } else {
                val metrics = collectStreamWithGuards(
                    model = fallbackModel,
                    prompt = prompt,
                    firstChunkTimeoutMs = FALLBACK_TIMEOUT_MS,
                    totalTimeoutMs = FALLBACK_TIMEOUT_MS,
                    onChunkCount = { count -> fallbackChunks = count }
                )
                metrics.text
            }
        } catch (e: TimeoutCancellationException) {
            val fallbackSec = ((SystemClock.elapsedRealtime() - fallbackStartMs) / 1000L).coerceAtLeast(1L)
            val diagnostic = "AI timed out · AppCheck=$appCheckSummary · " +
                "Primary=$primaryFailureNote · Fallback=$modeLabel ${fallbackSec}s (${fallbackChunks} chunks)"
            Log.e(TAG, diagnostic, e)
            throw Exception(diagnostic, e)
        }
    }

    private suspend fun collectStreamWithGuards(
        model: GenerativeModel,
        prompt: Content,
        firstChunkTimeoutMs: Long,
        totalTimeoutMs: Long,
        onChunkCount: (Int) -> Unit
    ): StreamExecutionMetrics {
        val startMs = SystemClock.elapsedRealtime()
        val buffer = StringBuilder()
        var chunkCount = 0

        // Wait for first non-empty text chunk within firstChunkTimeoutMs, then allow healthy stream up to totalTimeoutMs
        withTimeout(totalTimeoutMs) {
            val stream = model.generateContentStream(prompt)
            var receivedFirstText = false
            val collectBlock: suspend () -> Unit = {
                stream.collect { chunk ->
                    val delta = chunk.text
                    if (!delta.isNullOrEmpty()) {
                        if (!receivedFirstText) {
                            receivedFirstText = true
                        }
                        chunkCount++
                        onChunkCount(chunkCount)
                        buffer.append(delta)
                        if (detectRepetitionLoop(buffer)) {
                            throw StreamRepetitionLoopException(
                                "Detected repetitive output loop at ${buffer.length} chars"
                            )
                        }
                    } else if (!receivedFirstText &&
                        SystemClock.elapsedRealtime() - startMs >= firstChunkTimeoutMs
                    ) {
                        throw StreamTimeoutSignal()
                    }
                }
            }

            if (firstChunkTimeoutMs < totalTimeoutMs) {
                withFirstChunkDeadline(
                    firstChunkTimeoutMs = firstChunkTimeoutMs,
                    hasFirstText = { receivedFirstText },
                    block = collectBlock
                )
            } else {
                collectBlock()
            }
        }

        return StreamExecutionMetrics(
            text = buffer.toString(),
            chunkCount = chunkCount,
            elapsedMs = SystemClock.elapsedRealtime() - startMs
        )
    }

    private class StreamTimeoutSignal : Exception()

    private suspend fun withFirstChunkDeadline(
        firstChunkTimeoutMs: Long,
        hasFirstText: () -> Boolean,
        block: suspend () -> Unit
    ) {
        coroutineScope {
            val watchdog = launch {
                delay(firstChunkTimeoutMs)
                if (!hasFirstText()) {
                    throw StreamTimeoutSignal()
                }
            }
            try {
                block()
            } finally {
                watchdog.cancel()
            }
        }
    }

    private fun detectRepetitionLoop(buffer: StringBuilder): Boolean {
        val len = buffer.length
        if (len < REPETITION_CHECK_MIN_CHARS) return false
        val tail = buffer.substring(len - 180, len)
        // Check short repeating units (1 to 18 chars) dominating the tail of the stream
        for (unitLen in 1..18) {
            val unit = tail.substring(tail.length - unitLen)
            if (unit.isBlank() && unitLen > 2) continue
            var matches = 0
            var pos = tail.length - unitLen
            while (pos >= 0 && tail.regionMatches(pos, unit, 0, unitLen)) {
                matches++
                pos -= unitLen
            }
            if (matches * unitLen >= 140) {
                return true
            }
        }
        return false
    }
}
