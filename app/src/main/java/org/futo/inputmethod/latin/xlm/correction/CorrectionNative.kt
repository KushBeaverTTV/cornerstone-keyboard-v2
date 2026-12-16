package org.futo.inputmethod.latin.xlm.correction

/**
 * JNI bridge to the prebuilt llama.cpp correction library (libcornerstone_correction.so).
 * Kept under its original package/class name so the JNI symbols in the .so resolve.
 * Never load at class init: load lazily on first use.
 */
internal object CorrectionNative {
    @Volatile
    var available: Boolean = false
        private set

    @Synchronized
    fun ensureLoaded(): Boolean {
        if (available) return true
        return try {
            System.loadLibrary("cornerstone_correction")
            available = true
            true
        } catch (_: Throwable) {
            available = false
            false
        }
    }

    external fun nativeLoad(path: String): Boolean
    external fun nativeGenerate(prompt: String, nPredict: Int, timeoutMs: Long): String
    external fun nativeCancel()
    external fun nativeUnload()
}
