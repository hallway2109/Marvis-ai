package com.marvis.ai.core.audio

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Loudness of Marvis's OWN voice, used to make the golden orb breathe in time with the speech (lip-sync style),
 * without touching the microphone.
 *  - Android 14+ TTS engines that stream audio call onAudioAvailable: each chunk's RMS is queued on a timeline and
 *    read back at playback time (synthesis runs ahead of playback, so reading it immediately would look early).
 *  - Engines that don't stream audio fall back to a smooth speech-like envelope driven by word boundaries.
 */
object SpeechLevel {
    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level.asStateFlow()

    private class Seg(val startMs: Long, val endMs: Long, val rms: Float)
    private val timeline = ArrayDeque<Seg>()
    private var cursorMs = 0L
    @Volatile private var speaking = false
    @Volatile private var gotAudio = false
    @Volatile private var wordPulseAt = 0L
    private var smooth = 0f

    fun onSpeakStart() { synchronized(timeline) { timeline.clear(); cursorMs = 0 }; gotAudio = false; speaking = true }
    fun onSpeakEnd() { speaking = false; synchronized(timeline) { timeline.clear() }; smooth = 0f; _level.value = 0f }

    /** A chunk of synthesized 16-bit mono PCM. */
    fun onAudio(pcm: ByteArray, sampleRate: Int) {
        if (pcm.isEmpty() || sampleRate <= 0) return
        gotAudio = true
        val rms = (NativeDsp.rms(pcm) / 9000f).coerceIn(0f, 1f)
        val durMs = pcm.size / 2 * 1000L / sampleRate
        val now = SystemClock.elapsedRealtime()
        synchronized(timeline) {
            if (timeline.isEmpty() || cursorMs < now) cursorMs = now + 60      // first chunk: start just after "now"
            timeline.addLast(Seg(cursorMs, cursorMs + durMs, rms))
            cursorMs += durMs
        }
    }

    /** A word boundary: drives the envelope when the engine gives no audio. */
    fun onWord() { wordPulseAt = SystemClock.elapsedRealtime() }

    private var lastSampleAt = -1L

    /** Called every frame by the orb and the waveform. Returns a smoothed 0..1 level (same value if asked twice in one millisecond). */
    fun sample(): Float {
        val now = SystemClock.elapsedRealtime()
        if (now == lastSampleAt) return smooth
        lastSampleAt = now
        val target: Float = when {
            !speaking -> 0f
            gotAudio -> synchronized(timeline) {
                while (timeline.isNotEmpty() && timeline.first().endMs < now) timeline.removeFirst()
                timeline.firstOrNull { now in it.startMs..it.endMs }?.rms ?: 0f
            }
            else -> {                                                          // no audio from the engine: gentle speech-like motion
                val since = (now - wordPulseAt).coerceAtLeast(0)
                val pulse = if (since < 220) 1f - since / 220f else 0f
                (0.28f + 0.22f * abs(sin(now / 90.0 * PI / 3.0)).toFloat() + 0.35f * pulse).coerceIn(0f, 1f)
            }
        }
        smooth += (target - smooth) * (if (target > smooth) 0.55f else 0.22f)    // quick attack, slower release
        _level.value = smooth
        return smooth
    }
}
