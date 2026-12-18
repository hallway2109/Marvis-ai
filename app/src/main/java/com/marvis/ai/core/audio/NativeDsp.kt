package com.marvis.ai.core.audio

/** JNI bridge to the C++ audio DSP: RMS for TTS lip-sync, and the far-field gain / noise-floor stage. */
object NativeDsp {
    @Volatile private var loaded = false
    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try { System.loadLibrary("marvis_native"); loaded = true; true } catch (e: UnsatisfiedLinkError) { false }
    }

    /** Matches `Java_com_marvis_ai_core_audio_NativeDsp_rmsPcm16`. */
    private external fun rmsPcm16(pcm: ByteArray, bytes: Int): Float
    /** Matches `Java_com_marvis_ai_core_audio_NativeDsp_processFrame`. state = [gain, noiseFloor, speechFrames]. */
    private external fun processFrame(frame: ShortArray, n: Int, out: ByteArray, state: FloatArray): Float

    val available: Boolean get() = ensureLoaded()

    /** RMS of 16-bit little-endian PCM, 0..32768. Pure-Kotlin fallback if the library can't load. */
    fun rms(pcm: ByteArray, bytes: Int = pcm.size): Float {
        if (ensureLoaded()) return try { rmsPcm16(pcm, bytes) } catch (e: Throwable) { kotlinRms(pcm, bytes) }
        return kotlinRms(pcm, bytes)
    }

    /** One 20 ms mic frame in, boosted PCM out. Returns the frame's input RMS, or -1 if native is unavailable. */
    fun process(frame: ShortArray, n: Int, out: ByteArray, state: FloatArray): Float =
        if (ensureLoaded()) try { processFrame(frame, n, out, state) } catch (e: Throwable) { -1f } else -1f

    private fun kotlinRms(pcm: ByteArray, bytes: Int): Float {
        val n = minOf(bytes, pcm.size) / 2
        if (n <= 0) return 0f
        var sum = 0.0
        for (i in 0 until n) {
            val s = (pcm[2 * i].toInt() and 0xFF) or (pcm[2 * i + 1].toInt() shl 8)
            sum += s.toDouble() * s
        }
        return Math.sqrt(sum / n).toFloat()
    }
}
