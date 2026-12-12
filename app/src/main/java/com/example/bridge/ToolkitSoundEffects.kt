package com.example.bridge

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

private const val TAG = "ToolkitSoundEffects"

/**
 * Synthesizes crisp, zero-asset stereo audio feedback chimes routed cleanly over
 * Ray-Ban Meta Bluetooth glasses (A2DP & HFP SCO) and phone speakers:
 * 1. Meeting recording started: warm, noticeable two-note resonant bell chime with smooth natural decay
 * 2. Call connected / initiated: sleek ascending two-tone chime (played when Muse phone icon turns red)
 * 3. Session ended (meeting recording OR live call): retro two-syllable "uh-oh!" chime
 */
object ToolkitSoundEffects {

    private const val SAMPLE_RATE = 44_100
    private const val CHANNELS = 2 // Stereo matches Bluetooth A2DP natively
    private const val END_CHIME_DEBOUNCE_MS = 1_500L

    // Ray-Ban Meta glasses sleep their A2DP DAC after ~2s of silence and take ~180-220ms to wake.
    // Prepending 220ms of inaudible ±3 LSB dither wakes the A2DP link before the first note,
    // and 260ms trailing silence ensures Bluetooth hardware buffers finish the full fade-out cleanly.
    private const val A2DP_WAKE_LEAD_MS = 220
    private const val A2DP_FLUSH_TAIL_MS = 260
    private const val SCO_WAKE_LEAD_MS = 90
    private const val SCO_FLUSH_TAIL_MS = 220
    private const val VOICE_ROUTE_POLL_INTERVAL_MS = 40L
    private const val VOICE_ROUTE_MAX_WAIT_MS = 1_200L
    private const val VOICE_ROUTE_SETTLE_MS = 200L
    private const val POST_CHIME_MUSIC_GUARD_MS = 850L

    private val soundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val playbackMutex = Mutex()
    private val lastEndChimeAtMs = AtomicLong(0L)
    private val activeChimeCount = AtomicInteger(0)

    @Volatile
    private var ignoreExternalMusicUntilMs: Long = 0L

    // Pre-synthesized mono chimes
    private val meetingStartBellMono: ShortArray by lazy { synthesizeBellChime() }
    private val callInitiatedMono: ShortArray by lazy { synthesizeCallInitiatedChime() }
    private val sessionEndedUhOhMono: ShortArray by lazy { synthesizeUhOhChime() }

    // Pre-wrapped stereo buffers for A2DP (idle) and SCO (in-call voice)
    private val meetingStartBellA2dp: ShortArray by lazy {
        wrapForBluetoothStereo(meetingStartBellMono, A2DP_WAKE_LEAD_MS, A2DP_FLUSH_TAIL_MS)
    }
    private val meetingStartBellSco: ShortArray by lazy {
        wrapForBluetoothStereo(meetingStartBellMono, SCO_WAKE_LEAD_MS, SCO_FLUSH_TAIL_MS)
    }
    private val callInitiatedA2dp: ShortArray by lazy {
        wrapForBluetoothStereo(callInitiatedMono, A2DP_WAKE_LEAD_MS, A2DP_FLUSH_TAIL_MS)
    }
    private val callInitiatedSco: ShortArray by lazy {
        wrapForBluetoothStereo(callInitiatedMono, SCO_WAKE_LEAD_MS, SCO_FLUSH_TAIL_MS)
    }
    private val sessionEndedUhOhA2dp: ShortArray by lazy {
        wrapForBluetoothStereo(sessionEndedUhOhMono, A2DP_WAKE_LEAD_MS, A2DP_FLUSH_TAIL_MS)
    }
    private val sessionEndedUhOhSco: ShortArray by lazy {
        wrapForBluetoothStereo(sessionEndedUhOhMono, SCO_WAKE_LEAD_MS, SCO_FLUSH_TAIL_MS)
    }

    /**
     * Returns true while a toolkit chime is playing or within its brief AudioFlinger drain tail
     * so MuseTriggerService never misidentifies our own USAGE_MEDIA chime as external music.
     */
    fun isChimeAudioActive(): Boolean {
        return activeChimeCount.get() > 0 ||
            SystemClock.elapsedRealtime() < ignoreExternalMusicUntilMs
    }

    fun playMeetingStartBell(context: Context) {
        val appContext = context.applicationContext
        soundScope.launch {
            playStereoPcm(
                context = appContext,
                a2dpSamples = meetingStartBellA2dp,
                scoSamples = meetingStartBellSco,
                label = "Meeting Start Bell"
            )
        }
    }

    /**
     * Plays the meeting-start bell chime and suspends until the full natural ring-out and
     * Bluetooth hardware buffer drain have finished, so opening HFP SCO never cuts it off mid-ring.
     */
    suspend fun playMeetingStartBellAndWait(context: Context) {
        val appContext = context.applicationContext
        withContext(Dispatchers.IO) {
            playStereoPcm(
                context = appContext,
                a2dpSamples = meetingStartBellA2dp,
                scoSamples = meetingStartBellSco,
                label = "Meeting Start Bell"
            )
        }
    }

    fun playCallInitiatedChime(
        context: Context,
        waitForVoiceRoute: Boolean = false,
        initialDelayMs: Long = 0L
    ) {
        val appContext = context.applicationContext
        soundScope.launch {
            if (initialDelayMs > 0L) {
                delay(initialDelayMs)
            }
            if (waitForVoiceRoute) {
                awaitVoiceAudioRouteStability(appContext)
            }
            playStereoPcm(
                context = appContext,
                a2dpSamples = callInitiatedA2dp,
                scoSamples = callInitiatedSco,
                label = "Call Connected Chime"
            )
        }
    }

    /**
     * Waits briefly for Gemini Live / Meta Muse to finish switching Bluetooth glasses from A2DP
     * to HFP SCO voice mode so the start chime never gets cut off mid-transition.
     */
    private suspend fun awaitVoiceAudioRouteStability(context: Context) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val deadline = SystemClock.elapsedRealtime() + VOICE_ROUTE_MAX_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val voiceReady = BluetoothGlassesMonitor.isVoiceAudioMode(audioManager) ||
                BluetoothGlassesMonitor.isScoAudioActive(audioManager)
            if (voiceReady) {
                // Give the Ray-Ban Meta HFP SCO DAC a brief settle window so note 1 never clips
                delay(VOICE_ROUTE_SETTLE_MS)
                return
            }
            delay(VOICE_ROUTE_POLL_INTERVAL_MS)
        }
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

    @Suppress("DEPRECATION")
    private suspend fun playStereoPcm(
        context: Context,
        a2dpSamples: ShortArray,
        scoSamples: ShortArray,
        label: String
    ) {
        playbackMutex.withLock {
            activeChimeCount.incrementAndGet()
            // Protect immediately before requesting focus or starting AudioTrack
            ignoreExternalMusicUntilMs = SystemClock.elapsedRealtime() + 3_000L

            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            var focusRequest: AudioFocusRequest? = null
            var track: AudioTrack? = null

            try {
                val useVoiceStream = BluetoothGlassesMonitor.isVoiceAudioMode(audioManager) ||
                    BluetoothGlassesMonitor.isScoAudioActive(audioManager)
                val stereoSamples = if (useVoiceStream) scoSamples else a2dpSamples

                // Use USAGE_MEDIA + CONTENT_TYPE_MUSIC when idle/A2DP so chimes play loudly over
                // Ray-Ban Meta glasses & phone speakers regardless of system touch-sound/vibrate state.
                // Use USAGE_VOICE_COMMUNICATION when SCO voice audio is already open.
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

                // Skip AudioFocus negotiation when mixing onto an already-active voice/SCO call
                // stream so Gemini Live / Meta Muse never receive an OnAudioFocusChange duck/loss
                // callback that interrupts the call or clips the chime.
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

                // Stream in 80ms chunks so MODE_STREAM wakes Bluetooth A2DP reliably without underruns
                val chunkShorts = (SAMPLE_RATE * 80 / 1000) * CHANNELS
                var offset = 0
                while (offset < stereoSamples.size) {
                    val count = minOf(chunkShorts, stereoSamples.size - offset)
                    val written = track.write(stereoSamples, offset, count, AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) break
                    offset += written
                }

                // Allow hardware Bluetooth pipeline to finish playing every last decay sample
                delay(if (useVoiceStream) 220L else 260L)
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
                // Keep guard active through Android's AudioManager.isMusicActive release latency
                ignoreExternalMusicUntilMs = SystemClock.elapsedRealtime() + POST_CHIME_MUSIC_GUARD_MS
                activeChimeCount.decrementAndGet()
            }
        }
    }

    /**
     * Converts mono chime PCM into 44.1kHz stereo with near-silent dither wake-up lead-in
     * and clean trailing silence so Bluetooth hardware buffers drain smoothly.
     */
    private fun wrapForBluetoothStereo(
        mono: ShortArray,
        leadMs: Int,
        tailMs: Int
    ): ShortArray {
        val leadFrames = (SAMPLE_RATE * leadMs) / 1000
        val tailFrames = (SAMPLE_RATE * tailMs) / 1000
        val totalFrames = leadFrames + mono.size + tailFrames
        val stereo = ShortArray(totalFrames * CHANNELS)

        // Tiny ±3 LSB alternating dither wakes Bluetooth A2DP DAC without any audible click or hiss
        for (f in 0 until leadFrames) {
            val dither = if ((f and 1) == 0) 3.toShort() else (-3).toShort()
            val idx = f * CHANNELS
            stereo[idx] = dither
            stereo[idx + 1] = dither
        }

        // Duplicate crisp mono chime cleanly to both left & right temple speakers
        for (f in mono.indices) {
            val sample = mono[f]
            val idx = (leadFrames + f) * CHANNELS
            stereo[idx] = sample
            stereo[idx + 1] = sample
        }

        return stereo
    }

    /**
     * Bright, unmistakable resonant bell chime (A5 880 Hz -> E6 1318.5 Hz shimmering desk-bell strike)
     * with a full 1.05s natural exponential decay and smooth raised-cosine tail down to true silence.
     */
    private fun synthesizeBellChime(): ShortArray {
        val durationSec = 1.05
        val totalSamples = (SAMPLE_RATE * durationSec).toInt()
        val fadeTailSamples = (SAMPLE_RATE * 0.24).toInt()
        val out = ShortArray(totalSamples)

        val f1 = 880.0 // A5 primary bell strike
        val f2 = 1318.51 // E6 radiant harmonic bloom (perfect fifth above)

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            var signal = 0.0

            // Primary bell strike at t = 0.00s
            val attack1 = (t / 0.004).coerceIn(0.0, 1.0)
            val bell1 = (
                sin(2.0 * PI * f1 * t) * exp(-3.2 * t) * 0.56 +
                    sin(2.0 * PI * (f1 * 2.0) * t) * exp(-5.0 * t) * 0.28 +
                    sin(2.0 * PI * (f1 * 2.756) * t) * exp(-7.5 * t) * 0.16 +
                    sin(2.0 * PI * (f1 * 4.07) * t) * exp(-11.0 * t) * 0.09 +
                    sin(2.0 * PI * (f1 * 5.4) * t) * exp(-28.0 * t) * 0.10
                ) * attack1
            signal += bell1

            // Warm second chime shimmer at t = 0.14s for unmistakable presence on open-ear glasses
            val t2 = t - 0.14
            if (t2 >= 0.0) {
                val attack2 = (t2 / 0.005).coerceIn(0.0, 1.0)
                val bell2 = (
                    sin(2.0 * PI * f2 * t2) * exp(-3.6 * t2) * 0.42 +
                        sin(2.0 * PI * (f2 * 2.0) * t2) * exp(-6.2 * t2) * 0.20 +
                        sin(2.0 * PI * (f2 * 2.756) * t2) * exp(-9.5 * t2) * 0.10
                    ) * attack2
                signal += bell2
            }

            // Smooth raised-cosine fade-out over the final 240ms so the bell NEVER ends abruptly
            val tailFade = if (i > totalSamples - fadeTailSamples) {
                val p = (totalSamples - i).toDouble() / fadeTailSamples.toDouble()
                0.5 * (1.0 - cos(PI * p.coerceIn(0.0, 1.0)))
            } else {
                1.0
            }

            out[i] = ((signal * 0.85).coerceIn(-1.0, 1.0) * tailFade * Short.MAX_VALUE * 0.96)
                .toInt()
                .toShort()
        }
        return out
    }

    /**
     * Sleek, bright ascending two-note chime (E5 -> B5 + E6 sparkle) with mid-band clarity
     * that cuts cleanly through both A2DP music and Bluetooth HFP SCO voice channels.
     */
    private fun synthesizeCallInitiatedChime(): ShortArray {
        val durationSec = 0.58
        val totalSamples = (SAMPLE_RATE * durationSec).toInt()
        val fadeTailSamples = (SAMPLE_RATE * 0.14).toInt()
        val out = ShortArray(totalSamples)

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            var signal = 0.0

            // Note 1: crisp E5 (659.25 Hz) + octave shimmer from 0.00s to 0.25s
            if (t < 0.25) {
                val env1 = (t / 0.006).coerceIn(0.0, 1.0) * exp(-8.5 * t)
                signal += (
                    sin(2.0 * PI * 659.25 * t) * 0.64 +
                        sin(2.0 * PI * 1318.5 * t) * 0.28 +
                        sin(2.0 * PI * 1977.75 * t) * 0.12
                    ) * env1
            }

            // Note 2: bright B5 (987.77 Hz) + E6 (1318.5 Hz) harmony starting at 0.12s
            val t2 = t - 0.12
            if (t2 >= 0.0) {
                val env2 = (t2 / 0.006).coerceIn(0.0, 1.0) * exp(-6.0 * t2)
                signal += (
                    sin(2.0 * PI * 987.77 * t2) * 0.56 +
                        sin(2.0 * PI * 1318.51 * t2) * 0.36 +
                        sin(2.0 * PI * 1975.53 * t2) * 0.12
                    ) * env2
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

    /**
     * Playful retro two-syllable "uh-oh!" chime (ICQ-inspired vocal inflection):
     * Syllable 1 ("uh"): quick upward warm formant tone (~420 Hz -> 520 Hz)
     * Short articulation gap
     * Syllable 2 ("oh!"): bright upbeat peak dropping playfully (~640 Hz -> 340 Hz)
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

            // Syllable 1: "uh" (bouncy upward pitch scoop)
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

            // Syllable 2: "oh!" (bright peak dropping playfully into rounded pitch)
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
