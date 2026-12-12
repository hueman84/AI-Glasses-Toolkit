package com.example.bridge

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.example.data.GestureAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

private const val TAG = "ToolkitSoundEffects"

/**
 * Synthesizes expressive stereo vocal & acoustic cues routed cleanly over
 * Ray-Ban Meta Bluetooth glasses (A2DP & HFP SCO) and phone speakers:
 * 1. Muse call connected: soaring high-pitch angelic falsetto choir singing "Muse"
 * 2. Gemini Live connected: soaring high-pitch angelic falsetto choir singing "Gemini"
 * 3. Meeting recording started: deep, natural burly male voice announcing "Recording Started"
 * 4. Session ended (meeting recording OR live call): retro two-syllable "uh-oh!" chime
 */
object ToolkitSoundEffects {

    private const val SAMPLE_RATE = 44_100
    private const val CHANNELS = 2
    private const val END_CHIME_DEBOUNCE_MS = 1_500L

    // Ray-Ban Meta glasses sleep their A2DP DAC after ~2s of silence and take ~180-220ms to wake.
    private const val A2DP_WAKE_LEAD_MS = 220
    private const val A2DP_FLUSH_TAIL_MS = 280
    private const val SCO_WAKE_LEAD_MS = 90
    private const val SCO_FLUSH_TAIL_MS = 240
    private const val VOICE_ROUTE_POLL_INTERVAL_MS = 40L
    private const val VOICE_ROUTE_MAX_WAIT_MS = 1_200L
    private const val VOICE_ROUTE_SETTLE_MS = 200L
    private const val POST_CHIME_MUSIC_GUARD_MS = 850L

    // Known local Google TTS / Android neural male & female voice code markers
    private val KNOWN_MALE_VOICE_TOKENS = listOf(
        "tpd", "iom", "iol", "rjs", "gbb", "gbd", "aub", "aud",
        "male", "baritone", "bass", "david", "mark", "james", "daniel", "guy"
    )
    private val KNOWN_FEMALE_VOICE_TOKENS = listOf(
        "sfg", "iog", "iob", "tpc", "tpf", "gba", "gbc", "fis", "aua", "auc",
        "female", "soprano", "alto", "aria", "jenny", "samantha"
    )

    private val soundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val playbackMutex = Mutex()
    private val ttsBuildMutex = Mutex()
    private val lastEndChimeAtMs = AtomicLong(0L)
    private val activeChimeCount = AtomicInteger(0)

    @Volatile
    private var ignoreExternalMusicUntilMs: Long = 0L

    @Volatile
    private var museChorusBaseStereo: ShortArray? = null

    @Volatile
    private var geminiChorusBaseStereo: ShortArray? = null

    @Volatile
    private var directorActionBaseStereo: ShortArray? = null

    @Volatile
    private var vocalCuesWarmed: Boolean = false

    // Pure-DSP warm acoustic fallbacks if Android TextToSpeech is unavailable
    private val fallbackMuseStereo: ShortArray by lazy { synthesizeFallbackChurchChoirStereo(isGemini = false) }
    private val fallbackGeminiStereo: ShortArray by lazy { synthesizeFallbackChurchChoirStereo(isGemini = true) }
    private val fallbackActionStereo: ShortArray by lazy { synthesizeFallbackDirectorActionStereo() }

    // Pre-synthesized ICQ-style "uh-oh!" session-ended chime
    private val sessionEndedUhOhMono: ShortArray by lazy { synthesizeUhOhChime() }
    private val sessionEndedUhOhA2dp: ShortArray by lazy {
        wrapMonoForBluetoothStereo(sessionEndedUhOhMono, A2DP_WAKE_LEAD_MS, A2DP_FLUSH_TAIL_MS)
    }
    private val sessionEndedUhOhSco: ShortArray by lazy {
        wrapMonoForBluetoothStereo(sessionEndedUhOhMono, SCO_WAKE_LEAD_MS, SCO_FLUSH_TAIL_MS)
    }

    fun warmUpVocalCues(context: Context) {
        val appContext = context.applicationContext
        soundScope.launch {
            ensureVocalCuesBuilt(appContext)
        }
    }

    fun isChimeAudioActive(): Boolean {
        return activeChimeCount.get() > 0 ||
            SystemClock.elapsedRealtime() < ignoreExternalMusicUntilMs
    }

    fun playPreviewForAction(context: Context, action: GestureAction) {
        when (action) {
            GestureAction.MUSE_CALL -> playMuseCallChime(context)
            GestureAction.GEMINI_LIVE -> playGeminiCallChime(context)
            GestureAction.LAUNCH_GEMINI_LIVE_CAMERA -> playGeminiLiveCameraTone(context)
            GestureAction.MEETING_NOTES -> playMeetingStartAction(context)
            GestureAction.GOOGLE_MEET -> playGeminiCallChime(context)
            GestureAction.NONE -> Unit
        }
    }

    fun playMeetingStartAction(context: Context) {
        val appContext = context.applicationContext
        soundScope.launch {
            playMeetingStartActionInternal(appContext)
        }
    }

    suspend fun playMeetingStartActionAndWait(context: Context) {
        val appContext = context.applicationContext
        withContext(Dispatchers.IO) {
            playMeetingStartActionInternal(appContext)
        }
    }

    fun playMeetingStartBell(context: Context) = playMeetingStartAction(context)

    suspend fun playMeetingStartBellAndWait(context: Context) = playMeetingStartActionAndWait(context)

    fun playMuseCallChime(
        context: Context,
        waitForVoiceRoute: Boolean = false,
        initialDelayMs: Long = 0L
    ) {
        val appContext = context.applicationContext
        soundScope.launch {
            if (initialDelayMs > 0L) delay(initialDelayMs)
            ensureVocalCuesBuilt(appContext)
            if (waitForVoiceRoute) {
                awaitVoiceAudioRouteStability(appContext)
            }
            val base = museChorusBaseStereo ?: fallbackMuseStereo
            playStereoCue(
                context = appContext,
                baseStereo = base,
                label = "Muse Church Choir"
            )
        }
    }

    fun playGeminiCallChime(
        context: Context,
        waitForVoiceRoute: Boolean = false,
        initialDelayMs: Long = 0L
    ) {
        val appContext = context.applicationContext
        soundScope.launch {
            if (initialDelayMs > 0L) delay(initialDelayMs)
            ensureVocalCuesBuilt(appContext)
            if (waitForVoiceRoute) {
                awaitVoiceAudioRouteStability(appContext)
            }
            val base = geminiChorusBaseStereo ?: fallbackGeminiStereo
            playStereoCue(
                context = appContext,
                baseStereo = base,
                label = "Gemini Church Choir"
            )
        }
    }

    /**
     * Plays a distinct ToneGenerator confirmation cue (crisp dual-chirp camera ready tone)
     * for Launch Gemini Live (Camera) so it is immediately distinguishable from audio-only
     * Gemini Live over both A2DP and Bluetooth HFP SCO.
     */
    fun playGeminiLiveCameraTone(
        context: Context,
        waitForVoiceRoute: Boolean = false,
        initialDelayMs: Long = 0L
    ) {
        val appContext = context.applicationContext
        soundScope.launch {
            if (initialDelayMs > 0L) delay(initialDelayMs)
            if (waitForVoiceRoute) {
                awaitVoiceAudioRouteStability(appContext)
            }
            playbackMutex.withLock {
                activeChimeCount.incrementAndGet()
                ignoreExternalMusicUntilMs = SystemClock.elapsedRealtime() + 2_200L
                val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val useVoiceStream = BluetoothGlassesMonitor.isVoiceAudioMode(audioManager) ||
                    BluetoothGlassesMonitor.isScoAudioActive(audioManager)
                val streamType = if (useVoiceStream) {
                    AudioManager.STREAM_VOICE_CALL
                } else {
                    AudioManager.STREAM_MUSIC
                }
                var toneGen: ToneGenerator? = null
                try {
                    toneGen = ToneGenerator(streamType, 92)
                    toneGen.startTone(ToneGenerator.TONE_PROP_BEEP2, 190)
                    delay(260L)
                    toneGen.startTone(ToneGenerator.TONE_PROP_ACK, 240)
                    delay(280L)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed playing Gemini Live Camera ToneGenerator cue: ${e.message}")
                } finally {
                    runCatching { toneGen?.stopTone() }
                    runCatching { toneGen?.release() }
                    ignoreExternalMusicUntilMs = SystemClock.elapsedRealtime() + POST_CHIME_MUSIC_GUARD_MS
                    activeChimeCount.decrementAndGet()
                }
            }
        }
    }

    fun playCallInitiatedChime(
        context: Context,
        waitForVoiceRoute: Boolean = false,
        initialDelayMs: Long = 0L
    ) {
        playMuseCallChime(
            context = context,
            waitForVoiceRoute = waitForVoiceRoute,
            initialDelayMs = initialDelayMs
        )
    }

    fun playSessionEndedUhOh(
        context: Context,
        delayMs: Long = 0L,
        forcePlay: Boolean = false
    ) {
        if (!forcePlay) {
            val now = SystemClock.elapsedRealtime()
            val prev = lastEndChimeAtMs.get()
            if (now - prev < END_CHIME_DEBOUNCE_MS) return
            if (!lastEndChimeAtMs.compareAndSet(prev, now)) return
        }

        val appContext = context.applicationContext
        soundScope.launch {
            if (delayMs > 0L) {
                delay(delayMs)
            }
            playStereoPcm(
                context = appContext,
                a2dpSamples = sessionEndedUhOhA2dp,
                scoSamples = sessionEndedUhOhSco,
                label = "Session Ended Uh-Oh"
            )
        }
    }

    private suspend fun playMeetingStartActionInternal(appContext: Context) {
        ensureVocalCuesBuilt(appContext)
        val base = directorActionBaseStereo ?: fallbackActionStereo
        playStereoCue(
            context = appContext,
            baseStereo = base,
            label = "Recording Started"
        )
    }

    private suspend fun playStereoCue(
        context: Context,
        baseStereo: ShortArray,
        label: String
    ) {
        val a2dpWrapped = wrapStereoForBluetooth(baseStereo, A2DP_WAKE_LEAD_MS, A2DP_FLUSH_TAIL_MS)
        val scoWrapped = wrapStereoForBluetooth(baseStereo, SCO_WAKE_LEAD_MS, SCO_FLUSH_TAIL_MS)
        playStereoPcm(
            context = context,
            a2dpSamples = a2dpWrapped,
            scoSamples = scoWrapped,
            label = label
        )
    }

    private suspend fun awaitVoiceAudioRouteStability(context: Context) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val deadline = SystemClock.elapsedRealtime() + VOICE_ROUTE_MAX_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val voiceReady = BluetoothGlassesMonitor.isVoiceAudioMode(audioManager) ||
                BluetoothGlassesMonitor.isScoAudioActive(audioManager)
            if (voiceReady) {
                delay(VOICE_ROUTE_SETTLE_MS)
                return
            }
            delay(VOICE_ROUTE_POLL_INTERVAL_MS)
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun playStereoPcm(
        context: Context,
        a2dpSamples: ShortArray,
        scoSamples: ShortArray,
        label: String
    ) {
        playbackMutex.withLock {
            activeChimeCount.incrementAndGet()
            ignoreExternalMusicUntilMs = SystemClock.elapsedRealtime() + 4_200L

            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            var focusRequest: AudioFocusRequest? = null
            var track: AudioTrack? = null

            try {
                val useVoiceStream = BluetoothGlassesMonitor.isVoiceAudioMode(audioManager) ||
                    BluetoothGlassesMonitor.isScoAudioActive(audioManager)
                val stereoSamples = if (useVoiceStream) scoSamples else a2dpSamples

                val attributes = AudioAttributes.Builder()
                    .setUsage(
                        if (useVoiceStream) {
                            AudioAttributes.USAGE_VOICE_COMMUNICATION
                        } else {
                            AudioAttributes.USAGE_MEDIA
                        }
                    )
                    .setContentType(
                        if (useVoiceStream) {
                            AudioAttributes.CONTENT_TYPE_SPEECH
                        } else {
                            AudioAttributes.CONTENT_TYPE_MUSIC
                        }
                    )
                    .build()

                if (!useVoiceStream) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                            .setAudioAttributes(attributes)
                            .setAcceptsDelayedFocusGain(false)
                            .setWillPauseWhenDucked(false)
                            .build()
                        focusRequest = req
                        audioManager.requestAudioFocus(req)
                    } else {
                        audioManager.requestAudioFocus(
                            null,
                            AudioManager.STREAM_MUSIC,
                            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                        )
                    }
                }

                val minBufBytes = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(16_384)
                val bufferBytes = minBufBytes.coerceAtLeast(SAMPLE_RATE / 5 * CHANNELS * 2)

                track = AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                if (track.state != AudioTrack.STATE_INITIALIZED) {
                    Log.w(TAG, "AudioTrack failed to initialize for $label")
                    return
                }

                track.setVolume(AudioTrack.getMaxVolume())
                track.play()

                val chunkShorts = (SAMPLE_RATE * 80 / 1000) * CHANNELS
                var offset = 0
                while (offset < stereoSamples.size) {
                    val count = minOf(chunkShorts, stereoSamples.size - offset)
                    val written = track.write(stereoSamples, offset, count, AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) break
                    offset += written
                }

                delay(if (useVoiceStream) 240L else 280L)
                runCatching { track.stop() }
            } catch (e: Exception) {
                Log.w(TAG, "Failed playing $label: ${e.message}")
            } finally {
                runCatching { track?.release() }
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                    } else if (focusRequest != null) {
                        audioManager.abandonAudioFocus(null)
                    }
                }
                ignoreExternalMusicUntilMs = SystemClock.elapsedRealtime() + POST_CHIME_MUSIC_GUARD_MS
                activeChimeCount.decrementAndGet()
            }
        }
    }

    private data class VoicePool(
        val maleVoices: List<Voice>,
        val femaleVoices: List<Voice>,
        val allLocalVoices: List<Voice>
    )

    private fun discoverEnglishVoices(tts: TextToSpeech): VoicePool {
        val rawVoices = runCatching { tts.voices?.toList().orEmpty() }.getOrDefault(emptyList())
        val englishLocal = rawVoices
            .filter { voice ->
                voice.locale?.language.equals("en", ignoreCase = true) &&
                    !voice.isNetworkConnectionRequired &&
                    !voice.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
            }
            .sortedWith(
                compareByDescending<Voice> { it.locale?.country.equals("US", ignoreCase = true) }
                    .thenByDescending { it.quality }
                    .thenBy { it.latency }
            )

        val maleVoices = englishLocal.filter { isLikelyMaleVoice(it) }
        val femaleVoices = englishLocal.filter { isLikelyFemaleVoice(it) && !isLikelyMaleVoice(it) }

        return VoicePool(
            maleVoices = maleVoices,
            femaleVoices = femaleVoices,
            allLocalVoices = englishLocal
        )
    }

    private fun isLikelyMaleVoice(voice: Voice): Boolean {
        val combined = "${voice.name} ${voice.features.joinToString(" ")}".lowercase(Locale.US)
        if (combined.contains("female")) return false
        return KNOWN_MALE_VOICE_TOKENS.any { token -> combined.contains(token) }
    }

    private fun isLikelyFemaleVoice(voice: Voice): Boolean {
        val combined = "${voice.name} ${voice.features.joinToString(" ")}".lowercase(Locale.US)
        return KNOWN_FEMALE_VOICE_TOKENS.any { token -> combined.contains(token) }
    }

    private data class ChoirSingerSpec(
        val voice: Voice?,
        val pitch: Float,
        val speechRate: Float,
        val delayMs: Int,
        val pan: Float, // -1f = left, 0f = center, +1f = right
        val gain: Float
    )

    /**
     * Renders natural, non-robotic multi-singer church choir cues ("Muse" & "Gemini") and a
     * deep, burly male director calling "Action!" using real local Android neural voices
     * (with zero granular pitch-shift vocoder artifacts) + cathedral reverb & warm acoustics.
     */
    private suspend fun ensureVocalCuesBuilt(context: Context) {
        if (vocalCuesWarmed &&
            museChorusBaseStereo != null &&
            geminiChorusBaseStereo != null &&
            directorActionBaseStereo != null
        ) {
            return
        }

        ttsBuildMutex.withLock {
            if (vocalCuesWarmed &&
                museChorusBaseStereo != null &&
                geminiChorusBaseStereo != null &&
                directorActionBaseStereo != null
            ) {
                return
            }

            val ttsReady = CompletableDeferred<Boolean>()
            var tts: TextToSpeech? = null
            try {
                tts = TextToSpeech(context.applicationContext) { status ->
                    if (!ttsReady.isCompleted) {
                        ttsReady.complete(status == TextToSpeech.SUCCESS)
                    }
                }
                val initialized = withTimeoutOrNull(3_500L) { ttsReady.await() } == true
                if (!initialized) {
                    Log.w(TAG, "TextToSpeech unavailable; using warm acoustic fallbacks")
                    return
                }

                runCatching { tts.language = Locale.US }
                val pool = discoverEnglishVoices(tts)
                val fallbackDefault = pool.allLocalVoices.firstOrNull()

                // Pick bright soprano/female voices for the soaring angelic falsetto choir
                val angelVoices = if (pool.femaleVoices.isNotEmpty()) {
                    pool.femaleVoices
                } else {
                    pool.allLocalVoices
                }
                val angel1 = angelVoices.getOrNull(0) ?: fallbackDefault
                val angel2 = angelVoices.getOrNull(1) ?: angel1
                val angel3 = angelVoices.getOrNull(2) ?: angel2
                val angel4 = angelVoices.getOrNull(3) ?: angel1
                val angel5 = angelVoices.getOrNull(4) ?: angel2

                // 1. Angelic Falsetto Choir singing "Muse" (high ethereal soprano voices + celestial cathedral shimmer)
                if (museChorusBaseStereo == null) {
                    val museSpecs = listOf(
                        ChoirSingerSpec(angel1, pitch = 1.38f, speechRate = 0.60f, delayMs = 0, pan = -0.74f, gain = 0.54f),
                        ChoirSingerSpec(angel2, pitch = 1.48f, speechRate = 0.62f, delayMs = 18, pan = -0.36f, gain = 0.60f),
                        ChoirSingerSpec(angel3, pitch = 1.56f, speechRate = 0.61f, delayMs = 30, pan = 0.0f, gain = 0.68f),
                        ChoirSingerSpec(angel4, pitch = 1.66f, speechRate = 0.63f, delayMs = 44, pan = 0.38f, gain = 0.58f),
                        ChoirSingerSpec(angel5, pitch = 1.78f, speechRate = 0.59f, delayMs = 58, pan = 0.76f, gain = 0.48f)
                    )
                    val renderedParts = renderChoirEnsemble(
                        tts = tts,
                        cacheDir = context.cacheDir,
                        prefix = "angel_muse",
                        phrase = "Muse...",
                        specs = museSpecs
                    )
                    if (renderedParts.isNotEmpty()) {
                        museChorusBaseStereo = mixAngelicChoirCathedral(
                            parts = renderedParts,
                            celestialChordHz = doubleArrayOf(523.25, 659.25, 783.99, 1046.50, 1318.51) // C5-E6 angelic C-major halo
                        )
                    }
                }

                // 2. Angelic Falsetto Choir singing "Gemini" (high ethereal soprano voices + F-major celestial halo)
                if (geminiChorusBaseStereo == null) {
                    val geminiSpecs = listOf(
                        ChoirSingerSpec(angel1, pitch = 1.40f, speechRate = 0.66f, delayMs = 0, pan = -0.74f, gain = 0.54f),
                        ChoirSingerSpec(angel2, pitch = 1.50f, speechRate = 0.68f, delayMs = 16, pan = -0.36f, gain = 0.60f),
                        ChoirSingerSpec(angel3, pitch = 1.58f, speechRate = 0.67f, delayMs = 28, pan = 0.0f, gain = 0.68f),
                        ChoirSingerSpec(angel4, pitch = 1.68f, speechRate = 0.69f, delayMs = 42, pan = 0.38f, gain = 0.58f),
                        ChoirSingerSpec(angel5, pitch = 1.80f, speechRate = 0.65f, delayMs = 54, pan = 0.76f, gain = 0.48f)
                    )
                    val renderedParts = renderChoirEnsemble(
                        tts = tts,
                        cacheDir = context.cacheDir,
                        prefix = "angel_gemini",
                        phrase = "Gemini...",
                        specs = geminiSpecs
                    )
                    if (renderedParts.isNotEmpty()) {
                        geminiChorusBaseStereo = mixAngelicChoirCathedral(
                            parts = renderedParts,
                            celestialChordHz = doubleArrayOf(587.33, 698.46, 880.00, 1046.50, 1396.91) // High celestial F/Dm9 angelic halo
                        )
                    }
                }

                // 3. Burly Man Announcer saying "Recording Started" (deep local male voice + warm chest resonance)
                if (directorActionBaseStereo == null) {
                    val burlyMaleVoice = pool.maleVoices.firstOrNull { voice ->
                        val n = voice.name.lowercase(Locale.US)
                        n.contains("tpd") || n.contains("iom") || n.contains("rjs") || n.contains("gbd")
                    } ?: pool.maleVoices.firstOrNull() ?: fallbackDefault

                    val hasConfirmedMaleVoice = pool.maleVoices.isNotEmpty()
                    val announcerPitch = if (hasConfirmedMaleVoice) 0.74f else 0.60f

                    val recordingMono = synthesizeTtsPhraseToMonoFloat(
                        tts = tts,
                        cacheDir = context.cacheDir,
                        fileName = "cue_recording_started.wav",
                        phrase = "Recording Started",
                        voice = burlyMaleVoice,
                        speechRate = 0.96f,
                        pitch = announcerPitch
                    )
                    if (recordingMono != null && recordingMono.size > SAMPLE_RATE / 12) {
                        directorActionBaseStereo = buildRecordingStartedVoiceStereo(recordingMono)
                    }
                }

                vocalCuesWarmed = museChorusBaseStereo != null &&
                    geminiChorusBaseStereo != null &&
                    directorActionBaseStereo != null
            } catch (e: Exception) {
                Log.w(TAG, "Error synthesizing vocal cues: ${e.message}")
            } finally {
                runCatching { tts?.stop() }
                runCatching { tts?.shutdown() }
            }
        }
    }

    private suspend fun renderChoirEnsemble(
        tts: TextToSpeech,
        cacheDir: File,
        prefix: String,
        phrase: String,
        specs: List<ChoirSingerSpec>
    ): List<Pair<ChoirSingerSpec, FloatArray>> {
        val results = ArrayList<Pair<ChoirSingerSpec, FloatArray>>(specs.size)
        specs.forEachIndexed { idx, spec ->
            val pcm = synthesizeTtsPhraseToMonoFloat(
                tts = tts,
                cacheDir = cacheDir,
                fileName = "${prefix}_$idx.wav",
                phrase = phrase,
                voice = spec.voice,
                speechRate = spec.speechRate,
                pitch = spec.pitch
            )
            if (pcm != null && pcm.size > SAMPLE_RATE / 12) {
                // Soften sibilant consonant edges so singers blend smoothly like a sanctuary choir
                val smoothed = applySoftAttackAndWarmthFilter(pcm, cutoffHz = 5_400.0, attackMs = 24)
                results.add(spec to smoothed)
            }
        }
        return results
    }

    private suspend fun synthesizeTtsPhraseToMonoFloat(
        tts: TextToSpeech,
        cacheDir: File,
        fileName: String,
        phrase: String,
        voice: Voice?,
        speechRate: Float,
        pitch: Float
    ): FloatArray? {
        val outFile = File(cacheDir, fileName)
        runCatching { if (outFile.exists()) outFile.delete() }

        if (voice != null) {
            runCatching { tts.voice = voice }
        }

        val utteranceId = "cue_${SystemClock.elapsedRealtimeNanos()}"
        val done = CompletableDeferred<Boolean>()
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) = Unit
            override fun onDone(id: String?) {
                if (id == utteranceId && !done.isCompleted) done.complete(true)
            }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) {
                if (id == utteranceId && !done.isCompleted) done.complete(false)
            }
            override fun onError(id: String?, errorCode: Int) {
                if (id == utteranceId && !done.isCompleted) done.complete(false)
            }
        })

        tts.setSpeechRate(speechRate)
        tts.setPitch(pitch)
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        val queued = tts.synthesizeToFile(phrase, params, outFile, utteranceId)
        if (queued != TextToSpeech.SUCCESS) return null

        val success = withTimeoutOrNull(3_500L) { done.await() } == true
        if (!success || !outFile.exists() || outFile.length() < 64L) return null

        val decoded = decodeWavTo44100MonoFloat(outFile)
        runCatching { outFile.delete() }
        return decoded?.let { trimSilenceAndNormalize(it) }
    }

    private fun decodeWavTo44100MonoFloat(file: File): FloatArray? {
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.size < 44) return null

        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (bytes[0].toInt().toChar() != 'R' || bytes[1].toInt().toChar() != 'I') return null

        var srcSampleRate = 22_050
        var srcChannels = 1
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0

        var pos = 12
        while (pos + 8 <= bytes.size) {
            val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = bb.getInt(pos + 4).coerceAtLeast(0)
            val chunkDataStart = pos + 8
            when (chunkId) {
                "fmt " -> {
                    if (chunkDataStart + 16 <= bytes.size) {
                        srcChannels = bb.getShort(chunkDataStart + 2).toInt().coerceAtLeast(1)
                        srcSampleRate = bb.getInt(chunkDataStart + 4).coerceAtLeast(8_000)
                        bitsPerSample = bb.getShort(chunkDataStart + 14).toInt()
                    }
                }
                "data" -> {
                    dataOffset = chunkDataStart
                    dataSize = chunkSize.coerceAtMost(bytes.size - chunkDataStart)
                    break
                }
            }
            pos = chunkDataStart + chunkSize + (chunkSize and 1)
        }

        if (dataOffset < 0 || dataSize <= 0 || bitsPerSample != 16) return null

        val frameBytes = srcChannels * 2
        val srcFrames = dataSize / frameBytes
        if (srcFrames <= 0) return null

        val srcMono = FloatArray(srcFrames)
        for (f in 0 until srcFrames) {
            var sum = 0f
            val base = dataOffset + f * frameBytes
            for (c in 0 until srcChannels) {
                sum += bb.getShort(base + c * 2).toFloat() / 32768f
            }
            srcMono[f] = sum / srcChannels
        }

        if (srcSampleRate == SAMPLE_RATE) return srcMono

        val ratio = srcSampleRate.toDouble() / SAMPLE_RATE.toDouble()
        val dstFrames = (srcFrames / ratio).toInt().coerceAtLeast(1)
        val resampled = FloatArray(dstFrames)
        for (i in 0 until dstFrames) {
            val srcPos = i * ratio
            val idx = srcPos.toInt().coerceIn(0, srcFrames - 1)
            val nextIdx = (idx + 1).coerceAtMost(srcFrames - 1)
            val frac = (srcPos - idx).toFloat()
            resampled[i] = srcMono[idx] * (1f - frac) + srcMono[nextIdx] * frac
        }
        return resampled
    }

    private fun trimSilenceAndNormalize(samples: FloatArray): FloatArray {
        val threshold = 0.014f
        var start = 0
        while (start < samples.size && abs(samples[start]) < threshold) start++
        var end = samples.size - 1
        while (end > start && abs(samples[end]) < threshold) end--

        val pad = (SAMPLE_RATE * 0.015).toInt()
        val s = (start - pad).coerceAtLeast(0)
        val e = (end + pad).coerceAtMost(samples.size - 1)
        if (e <= s) return samples

        val trimmed = samples.copyOfRange(s, e + 1)
        var peak = 0.001f
        for (v in trimmed) {
            val a = abs(v)
            if (a > peak) peak = a
        }
        val gain = 0.90f / peak
        for (i in trimmed.indices) {
            trimmed[i] = (trimmed[i] * gain).coerceIn(-1f, 1f)
        }
        return trimmed
    }

    private fun applySoftAttackAndWarmthFilter(
        input: FloatArray,
        cutoffHz: Double,
        attackMs: Int
    ): FloatArray {
        val out = FloatArray(input.size)
        val dt = 1.0 / SAMPLE_RATE
        val rc = 1.0 / (2.0 * PI * cutoffHz)
        val alpha = (dt / (rc + dt)).toFloat()
        val attackSamples = ((SAMPLE_RATE * attackMs) / 1000).coerceAtLeast(1)

        var y = 0f
        for (i in input.indices) {
            y += alpha * (input[i] - y)
            val env = if (i < attackSamples) {
                val p = i.toDouble() / attackSamples.toDouble()
                (0.5 * (1.0 - cos(PI * p))).toFloat()
            } else {
                1f
            }
            out[i] = y * env
        }
        return out
    }

    /**
     * Mixes the 5 high-pitch soprano/falsetto singers across an angelic stereo choir loft,
     * floats a delicate upper-register celestial halo chord underneath, and blooms everything
     * through a lush airy cathedral reverb so it sounds like angels singing.
     */
    private fun mixAngelicChoirCathedral(
        parts: List<Pair<ChoirSingerSpec, FloatArray>>,
        celestialChordHz: DoubleArray
    ): ShortArray {
        val longestVoiceEnd = parts.maxOf { (spec, pcm) ->
            ((SAMPLE_RATE * spec.delayMs) / 1000) + pcm.size
        }
        val cathedralTailFrames = (SAMPLE_RATE * 1.15).toInt()
        val totalFrames = longestVoiceEnd + cathedralTailFrames

        val dryL = FloatArray(totalFrames)
        val dryR = FloatArray(totalFrames)

        // 1. Place each angelic falsetto singer across the stereo cathedral loft
        for ((spec, pcm) in parts) {
            val offset = (SAMPLE_RATE * spec.delayMs) / 1000
            val angle = ((spec.pan.coerceIn(-1f, 1f) + 1f) * 0.25f) * PI
            val gainL = (cos(angle) * spec.gain).toFloat()
            val gainR = (sin(angle) * spec.gain).toFloat()
            for (i in pcm.indices) {
                val dst = offset + i
                if (dst < totalFrames) {
                    dryL[dst] += pcm[i] * gainL
                    dryR[dst] += pcm[i] * gainR
                }
            }
        }

        // 2. Delicate, shimmering celestial angel-choir halo chord (pure upper sine/flute overtones)
        val vocalDurSec = longestVoiceEnd.toDouble() / SAMPLE_RATE
        for (i in 0 until totalFrames) {
            val t = i.toDouble() / SAMPLE_RATE
            val swellIn = (t / 0.16).coerceIn(0.0, 1.0)
            val smoothIn = 0.5 * (1.0 - cos(PI * swellIn))
            val swellOut = if (t <= vocalDurSec * 0.90) {
                1.0
            } else {
                exp(-2.8 * (t - vocalDurSec * 0.90))
            }
            val env = smoothIn * swellOut
            var haloL = 0.0
            var haloR = 0.0
            celestialChordHz.forEachIndexed { idx, freq ->
                val angelVibrato = 1.0 + 0.0038 * sin(2.0 * PI * (5.1 + idx * 0.32) * t)
                val tone = sin(2.0 * PI * freq * angelVibrato * t) * 0.80 +
                    sin(2.0 * PI * freq * 2.0 * angelVibrato * t) * 0.20
                if (idx % 2 == 0) {
                    haloL += tone * 0.65
                    haloR += tone * 0.35
                } else {
                    haloL += tone * 0.35
                    haloR += tone * 0.65
                }
            }
            val haloGain = (0.13 * env / celestialChordHz.size).toFloat()
            dryL[i] += (haloL * haloGain).toFloat()
            dryR[i] += (haloR * haloGain).toFloat()
        }

        // 3. Airy Cathedral Reverb (lighter damping so high falsetto harmonics shimmer softly)
        val wetL = applyCathedralReverbMono(dryL, combDelaysMs = intArrayOf(41, 53, 69, 87), decay = 0.74f, damp = 0.36f)
        val wetR = applyCathedralReverbMono(dryR, combDelaysMs = intArrayOf(45, 59, 73, 93), decay = 0.74f, damp = 0.36f)

        val outL = FloatArray(totalFrames)
        val outR = FloatArray(totalFrames)
        for (i in 0 until totalFrames) {
            outL[i] = dryL[i] * 0.68f + wetL[i] * 0.48f + wetR[i] * 0.16f
            outR[i] = dryR[i] * 0.68f + wetR[i] * 0.48f + wetL[i] * 0.16f
        }

        return finalizeStereoBuffer(outL, outR, fadeTailMs = 280)
    }

    /**
     * Damped Schroeder/Moorer cathedral reverb: low-pass filter inside each comb feedback loop
     * creates realistic airy cathedral reverberation instead of metallic ringing.
     */
    private fun applyCathedralReverbMono(
        input: FloatArray,
        combDelaysMs: IntArray,
        decay: Float,
        damp: Float
    ): FloatArray {
        val n = input.size
        val combSum = FloatArray(n)

        for (delayMs in combDelaysMs) {
            val d = ((SAMPLE_RATE * delayMs) / 1000).coerceAtLeast(1)
            val buf = FloatArray(d)
            var idx = 0
            var filterStore = 0f
            val invDamp = 1f - damp
            for (i in 0 until n) {
                val delayed = buf[idx]
                filterStore = delayed * invDamp + filterStore * damp
                buf[idx] = input[i] + filterStore * decay
                combSum[i] += delayed * 0.28f
                idx++
                if (idx >= d) idx = 0
            }
        }

        val ap1 = applyAllpass(combSum, delayMs = 6, gain = 0.52f)
        return applyAllpass(ap1, delayMs = 13, gain = 0.48f)
    }

    private fun applyAllpass(input: FloatArray, delayMs: Int, gain: Float): FloatArray {
        val d = ((SAMPLE_RATE * delayMs) / 1000).coerceAtLeast(1)
        val buf = FloatArray(d)
        val out = FloatArray(input.size)
        var idx = 0
        for (i in input.indices) {
            val bufOut = buf[idx]
            val v = input[i] + bufOut * gain
            buf[idx] = v
            out[i] = bufOut - v * gain
            idx++
            if (idx >= d) idx = 0
        }
        return out
    }

    /**
     * Builds a warm, natural deep male voice announcing "Recording Started" with chest warmth
     * and clean studio room acoustics (zero robotic distortion).
     */
    private fun buildRecordingStartedVoiceStereo(voiceMono: FloatArray): ShortArray {
        val tailFrames = (SAMPLE_RATE * 0.28).toInt()
        val totalFrames = voiceMono.size + tailFrames

        val left = FloatArray(totalFrames)
        val right = FloatArray(totalFrames)

        val dt = 1.0 / SAMPLE_RATE
        val lowShelfAlpha = (dt / (1.0 / (2.0 * PI * 220.0) + dt)).toFloat()
        val warmTopAlpha = (dt / (1.0 / (2.0 * PI * 5_800.0) + dt)).toFloat()
        var lowState = 0f
        var topState = 0f

        for (i in voiceMono.indices) {
            val x = voiceMono[i]
            topState += warmTopAlpha * (x - topState)
            lowState += lowShelfAlpha * (topState - lowState)
            val burly = (topState + lowState * 0.65f) * 0.96f
            val leveled = (tanh((burly * 1.10).toDouble()) * 0.93).toFloat()
            left[i] = leveled
            right[i] = leveled
        }

        val stageL = applyCathedralReverbMono(left, combDelaysMs = intArrayOf(17, 25, 33, 41), decay = 0.28f, damp = 0.62f)
        val stageR = applyCathedralReverbMono(right, combDelaysMs = intArrayOf(19, 27, 35, 45), decay = 0.28f, damp = 0.62f)
        for (i in 0 until totalFrames) {
            left[i] = left[i] * 0.90f + stageL[i] * 0.18f
            right[i] = right[i] * 0.90f + stageR[i] * 0.18f
        }

        return finalizeStereoBuffer(left, right, fadeTailMs = 140)
    }

    private fun finalizeStereoBuffer(
        left: FloatArray,
        right: FloatArray,
        fadeTailMs: Int
    ): ShortArray {
        var peak = 0.001f
        for (i in left.indices) {
            val a = maxOf(abs(left[i]), abs(right[i]))
            if (a > peak) peak = a
        }
        val gain = (0.94f / peak).coerceAtMost(2.5f)
        val fadeSamples = ((SAMPLE_RATE * fadeTailMs) / 1000).coerceAtMost(left.size / 2)
        val stereo = ShortArray(left.size * CHANNELS)

        for (i in left.indices) {
            val tailFade = if (i > left.size - fadeSamples) {
                val p = (left.size - i).toDouble() / fadeSamples.toDouble()
                (0.5 * (1.0 - cos(PI * p.coerceIn(0.0, 1.0)))).toFloat()
            } else {
                1f
            }
            val lSample = (left[i] * gain * tailFade).coerceIn(-1f, 1f)
            val rSample = (right[i] * gain * tailFade).coerceIn(-1f, 1f)
            stereo[i * CHANNELS] = (lSample * Short.MAX_VALUE).toInt().toShort()
            stereo[i * CHANNELS + 1] = (rSample * Short.MAX_VALUE).toInt().toShort()
        }
        return stereo
    }

    private fun wrapStereoForBluetooth(
        baseStereo: ShortArray,
        leadMs: Int,
        tailMs: Int
    ): ShortArray {
        val leadFrames = (SAMPLE_RATE * leadMs) / 1000
        val tailFrames = (SAMPLE_RATE * tailMs) / 1000
        val baseFrames = baseStereo.size / CHANNELS
        val totalFrames = leadFrames + baseFrames + tailFrames
        val out = ShortArray(totalFrames * CHANNELS)

        for (f in 0 until leadFrames) {
            val dither = if ((f and 1) == 0) 3.toShort() else (-3).toShort()
            val idx = f * CHANNELS
            out[idx] = dither
            out[idx + 1] = dither
        }
        System.arraycopy(baseStereo, 0, out, leadFrames * CHANNELS, baseStereo.size)
        return out
    }

    private fun wrapMonoForBluetoothStereo(
        mono: ShortArray,
        leadMs: Int,
        tailMs: Int
    ): ShortArray {
        val leadFrames = (SAMPLE_RATE * leadMs) / 1000
        val tailFrames = (SAMPLE_RATE * tailMs) / 1000
        val totalFrames = leadFrames + mono.size + tailFrames
        val stereo = ShortArray(totalFrames * CHANNELS)

        for (f in 0 until leadFrames) {
            val dither = if ((f and 1) == 0) 3.toShort() else (-3).toShort()
            val idx = f * CHANNELS
            stereo[idx] = dither
            stereo[idx + 1] = dither
        }
        for (f in mono.indices) {
            val sample = mono[f]
            val idx = (leadFrames + f) * CHANNELS
            stereo[idx] = sample
            stereo[idx + 1] = sample
        }
        return stereo
    }

    /**
     * Warm church cathedral organ + choral vowel fallback if Android TTS is unavailable.
     */
    private fun synthesizeFallbackChurchChoirStereo(isGemini: Boolean): ShortArray {
        val durationSec = if (isGemini) 1.15 else 1.05
        val totalFrames = (SAMPLE_RATE * durationSec).toInt()
        val left = FloatArray(totalFrames)
        val right = FloatArray(totalFrames)
        val chord = if (isGemini) {
            doubleArrayOf(587.33, 698.46, 880.00, 1046.50, 1396.91)
        } else {
            doubleArrayOf(523.25, 659.25, 783.99, 1046.50, 1318.51)
        }
        for (i in 0 until totalFrames) {
            val t = i.toDouble() / SAMPLE_RATE
            val swellIn = (t / 0.14).coerceIn(0.0, 1.0)
            val env = 0.5 * (1.0 - cos(PI * swellIn)) * exp(-1.9 * t)
            var l = 0.0
            var r = 0.0
            chord.forEachIndexed { idx, f ->
                val vib = 1.0 + 0.003 * sin(2.0 * PI * (4.3 + idx * 0.3) * t)
                val v = sin(2.0 * PI * f * vib * t) * 0.72 +
                    sin(2.0 * PI * f * 2.0 * vib * t) * 0.22
                if (idx % 2 == 0) {
                    l += v * 0.65
                    r += v * 0.35
                } else {
                    l += v * 0.35
                    r += v * 0.65
                }
            }
            left[i] = (l * env * 0.28).toFloat()
            right[i] = (r * env * 0.28).toFloat()
        }
        val wetL = applyCathedralReverbMono(left, intArrayOf(39, 51, 67, 83), 0.68f, 0.5f)
        val wetR = applyCathedralReverbMono(right, intArrayOf(43, 57, 71, 89), 0.68f, 0.5f)
        for (i in 0 until totalFrames) {
            left[i] = left[i] * 0.7f + wetL[i] * 0.45f
            right[i] = right[i] * 0.7f + wetR[i] * 0.45f
        }
        return finalizeStereoBuffer(left, right, fadeTailMs = 240)
    }

    private fun synthesizeFallbackDirectorActionStereo(): ShortArray {
        val dummyVoice = FloatArray((SAMPLE_RATE * 0.40).toInt()) { i ->
            val t = i.toDouble() / SAMPLE_RATE
            val freq = 145.0 + 55.0 * exp(-7.5 * t)
            val env = (t / 0.018).coerceIn(0.0, 1.0) * exp(-4.8 * t)
            ((sin(2.0 * PI * freq * t) * 0.65 + sin(2.0 * PI * freq * 2.0 * t) * 0.28) * env).toFloat()
        }
        return buildRecordingStartedVoiceStereo(dummyVoice)
    }

    /**
     * Playful retro two-syllable "uh-oh!" chime (ICQ-inspired vocal inflection).
     */
    private fun synthesizeUhOhChime(): ShortArray {
        val durationSec = 0.48
        val totalSamples = (SAMPLE_RATE * durationSec).toInt()
        val fadeTailSamples = (SAMPLE_RATE * 0.08).toInt()
        val out = ShortArray(totalSamples)

        var phase1 = 0.0
        var phase2 = 0.0

        val syl1Start = 0.0
        val syl1Dur = 0.125
        val syl2Start = 0.165
        val syl2Dur = 0.285

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            var signal = 0.0

            if (t in syl1Start..(syl1Start + syl1Dur)) {
                val u = (t - syl1Start) / syl1Dur
                val freq = 420.0 + 100.0 * u.pow(0.8)
                phase1 += 2.0 * PI * freq / SAMPLE_RATE
                val env = sin(PI * u).pow(0.6)
                val tone = sin(phase1) * 0.54 +
                    sin(2.0 * phase1) * 0.32 +
                    sin(3.0 * phase1) * 0.16 +
                    sin(4.0 * phase1) * 0.06
                signal += tone * env
            }

            if (t in syl2Start..(syl2Start + syl2Dur)) {
                val u = (t - syl2Start) / syl2Dur
                val freq = if (u < 0.18) {
                    585.0 + 60.0 * (u / 0.18)
                } else {
                    val d = (u - 0.18) / 0.82
                    645.0 - 305.0 * d.pow(1.25)
                }
                phase2 += 2.0 * PI * freq / SAMPLE_RATE
                val attack = (u / 0.06).coerceIn(0.0, 1.0)
                val release = ((1.0 - u) / 0.28).coerceIn(0.0, 1.0).pow(0.85)
                val env = attack * release
                val tone = sin(phase2) * 0.54 +
                    sin(2.0 * phase2) * 0.30 +
                    sin(3.0 * phase2) * 0.14 +
                    sin(4.0 * phase2) * 0.06
                signal += tone * env
            }

            val tailFade = if (i > totalSamples - fadeTailSamples) {
                val p = (totalSamples - i).toDouble() / fadeTailSamples.toDouble()
                0.5 * (1.0 - cos(PI * p.coerceIn(0.0, 1.0)))
            } else {
                1.0
            }

            out[i] = (signal.coerceIn(-1.0, 1.0) * tailFade * Short.MAX_VALUE * 0.96).toInt().toShort()
        }
        return out
    }
}
