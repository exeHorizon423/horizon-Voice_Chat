package dev.horizonvoice.app

/** JNI bridge to the Rust core (libhorizon_voice_jni.so). All methods are safe to call with handle 0. */
object NativeCore {
    @Volatile
    var loaded: Boolean = false
        private set

    init {
        loaded = try {
            System.loadLibrary("horizon_voice_jni")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    @JvmStatic external fun nativeCreate(): Long
    @JvmStatic external fun nativeStart(h: Long, host: String, udpPort: Int, session: Int, keyB64: String): Boolean
    @JvmStatic external fun nativePushCapture(h: Long, pcm: ShortArray, len: Int)
    @JvmStatic external fun nativePullPlayback(h: Long, out: ShortArray, len: Int): Boolean
    @JvmStatic external fun nativeSetMuted(h: Long, muted: Boolean)
    @JvmStatic external fun nativeSetInCall(h: Long, inCall: Boolean)
    @JvmStatic external fun nativeSetSpeaker(h: Long, slot: Int, muted: Boolean, gain: Float)
    @JvmStatic external fun nativeStats(h: Long): String
    @JvmStatic external fun nativeStop(h: Long)
    @JvmStatic external fun nativeDestroy(h: Long)

    const val FRAME = 960
    const val SAMPLE_RATE = 48000
}
