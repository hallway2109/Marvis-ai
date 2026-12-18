package com.marvis.ai.core.audio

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

/**
 * Far-field microphone pipeline (Android 13+). Android gives apps no control over the microphone inside the speech
 * recognizer, so Marvis captures the audio ITSELF and feeds it to the recognizer through a pipe
 * (RecognizerIntent.EXTRA_AUDIO_SOURCE):
 *   - VOICE_RECOGNITION source and the phone's hardware AutomaticGainControl, NoiseSuppressor and AcousticEchoCanceler
 *   - the noise-floor tracker and adaptive gain run in C++ ([NativeDsp]): about +10 dB at rest, up to +21 dB for quiet or
 *     distant speech, 50 frames a second.
 * AudioRecord never asks for audio focus, so capturing does not pause your video. If a phone's speech service ignores the
 * pipe, the voice service notices (we heard speech, it heard nothing) and switches this off by itself.
 */
class FarFieldMic(private val onLevel: (Float) -> Unit) {
    companion object { private const val RATE = 16_000 }

    @Volatile private var running = false
    @Volatile private var speechFrames = 0
    private var readEnd: ParcelFileDescriptor? = null
    private var writeStream: OutputStream? = null

    /** Milliseconds of real speech our own capture heard in this session. */
    fun speechMs(): Int = speechFrames * 20

    @SuppressLint("MissingPermission")
    fun start(): ParcelFileDescriptor? {
        stop()
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return null
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, min * 4)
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
        val state = floatArrayOf(3f, 120f, 0f)     // gain, noise floor, speech frames: owned by the C++ stage
        var lastLevel = 0L
        try {
            rec.startRecording()
            while (running) {
                val n = rec.read(frame, 0, frame.size)
                if (n < 0) break
                if (n == 0) continue
                var rms = NativeDsp.process(frame, n, bytes, state)
                if (rms < 0f) {                                           // native library missing: fixed +9.5 dB boost
                    var sum = 0.0
                    for (i in 0 until n) {
                        sum += frame[i] * frame[i].toDouble()
                        val v = (frame[i] * 3f).toInt().coerceIn(-32768, 32767)
                        bytes[i * 2] = (v and 0xFF).toByte(); bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                    }
                    rms = Math.sqrt(sum / n).toFloat()
                    if (rms > 150f) state[2] += 1f
                }
                speechFrames = state[2].toInt()
                out.write(bytes, 0, n * 2)

                val now = SystemClock.elapsedRealtime()
                if (now - lastLevel > 80) { lastLevel = now; onLevel((rms * state[0] / 9000f).coerceIn(0f, 1f)) }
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
