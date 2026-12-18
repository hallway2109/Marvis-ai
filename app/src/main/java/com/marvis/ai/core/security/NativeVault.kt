package com.marvis.ai.core.security

/**
 * JNI bridge to the C++ vault (libmarvis_native.so). The AES-256 key is never in Kotlin, in a resource or on disk:
 * C++ rebuilds it from four shares, decrypts, and wipes it. Kotlin only ever sees the decrypted bytes it asked for.
 */
object NativeVault {
    @Volatile private var loaded = false

    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try { System.loadLibrary("marvis_native"); loaded = true; true } catch (e: UnsatisfiedLinkError) { false }
    }

    /** Matches `Java_com_marvis_ai_core_security_NativeVault_nativeDecrypt` in marvis_native.cpp. */
    private external fun nativeDecrypt(name: String, data: ByteArray): ByteArray?

    val available: Boolean get() = ensureLoaded()

    /** Decrypts one vault blob. [name] is authenticated: a file renamed or swapped fails. Null on any failure. */
    fun decrypt(name: String, blob: ByteArray): ByteArray? =
        if (ensureLoaded()) try { nativeDecrypt(name, blob) } catch (e: Throwable) { null } else null
}
