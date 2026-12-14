package com.marvis.ai.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.io.IOException
import java.io.OutputStream
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Far-field microphone pipeline (Android 13+). Android gives apps no control over the microphone inside the speech
 * recognizer, so Marvis captures the audio ITSELF and feeds it to the recognizer through a pipe
 * (RecognizerIntent.EXTRA_AUDIO_SOURCE):
 *   - VOICE_RECOGNITION source (the phone's far-field tuned mic path)
 *   - hardware AutomaticGainControl, NoiseSuppressor and AcousticEchoCanceler when the phone has them
 *   - plus software gain: a slow noise-floor tracker and an adaptive amplifier (about +10 dB at rest, up to +21 dB
 *     when you are far away or speaking softly) so quiet, distant speech reaches the recognizer at a usable level.
 * Capturing with AudioRecord never asks for audio focus, so it does not pause your video either.
 * If a phone's speech service ignores the pipe, the service notices (we heard speech, it heard nothing) and switches
 * this feature off by itself.
 */
class FarFieldMic(private val onLevel: (Float) -> Unit) {
    companion object { private const val RATE = 16_000 }

    @Volatile private var running = false
    @Volatile private var speechFrames = 0
    private var readEnd: ParcelFileDescriptor? = null
    private var writeStream: OutputStream? = null

    /** Milliseconds of real speech our own capture heard in this session. */
    fun speechMs(): Int = speechFrames * 20

    /** Starts capturing; returns the read end to hand to the recognizer, or null if this phone can't do it. */
    @SuppressLint("MissingPermission")
    fun start(): ParcelFileDescriptor? {
        stop()
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return null
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, min * 4)
        } catch (e: Exception) { return null }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return null }
        val pipe = try { ParcelFileDescriptor.createPipe() } catch (e: IOException) { rec.release(); return null }

        val effects = ArrayList<AudioEffect>()
        val sid = rec.audioSessionId
        runCatching { if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(sid)?.let { it.enabled = true; effects += it } }
        runCatching { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sid)?.let { it.enabled = true; effects += it } }
        runCatching { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sid)?.let { it.enabled = true; effects += it } }

        val out = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
        readEnd = pipe[0]
        writeStream = out
        speechFrames = 0
        running = true
        Thread({ pump(rec, out, effects) }, "marvis-farfield").start()
        return pipe[0]
    }

    /** Call right after the recognizer has been started: it holds its own copy of the pipe now. */
    fun releaseReadEnd() {
        runCatching { readEnd?.close() }
        readEnd = null
    }

    fun stop() {
        running = false
        releaseReadEnd()
        runCatching { writeStream?.close() }       // also wakes a write that is blocked on a full pipe
        writeStream = null
    }

    private fun pump(rec: AudioRecord, out: OutputStream, effects: List<AudioEffect>) {
        val frame = ShortArray(RATE / 50)          // 20 ms
        val bytes = ByteArray(frame.size * 2)
        var gain = 3f
        var floor = 120f
        var lastLevel = 0L
        try {
            rec.startRecording()
            while (running) {
                val n = rec.read(frame, 0, frame.size)
                if (n < 0) break
                if (n == 0) continue
                var sum = 0.0
                for (i in 0 until n) sum += frame[i] * frame[i].toDouble()
                val rms = sqrt(sum / n).toFloat()

                if (rms < floor * 1.6f) floor = floor * 0.98f + rms * 0.02f      // slowly learn the room noise
                floor = floor.coerceIn(30f, 3000f)
                if (rms > max(floor * 2f, 120f)) {                                // speech: steer the gain toward a good level
                    speechFrames++
                    gain += ((3200f / rms).coerceIn(1f, 12f) - gain) * 0.08f
                } else {
                    gain += (3f - gain) * 0.01f                                   // silence: relax toward the resting boost
                }

                for (i in 0 until n) {
                    val v = (frame[i] * gain).toInt().coerceIn(-32768, 32767)
                    bytes[i * 2] = (v and 0xFF).toByte()
                    bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                }
                out.write(bytes, 0, n * 2)

                val now = SystemClock.elapsedRealtime()
                if (now - lastLevel > 80) { lastLevel = now; onLevel((rms * gain / 9000f).coerceIn(0f, 1f)) }
            }
        } catch (e: IOException) {
            // The recognizer closed its end: the normal end of a session.
        } catch (e: Exception) {
            // Never crash the service over audio.
        } finally {
            runCatching { rec.stop() }
            runCatching { rec.release() }
            effects.forEach { runCatching { it.release() } }
            runCatching { out.close() }
        }
    }
}
