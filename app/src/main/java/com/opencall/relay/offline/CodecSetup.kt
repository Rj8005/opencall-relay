package com.opencall.relay.offline

/**
 * A1.6: pure "create, set up, and never leak on failure" helper for hardware codecs (kept free of android.* so it is
 * unit-testable). A MediaCodec that was created but failed to configure/start must be released: Android devices only
 * allow a handful of concurrent decoder instances, and a leaked one is what made the SECOND video call fail.
 */
object CodecSetup {
    /**
     * Runs [create] then [setup]. If [setup] throws, the created object is passed to [release] (its own exceptions
     * swallowed) and the original exception is rethrown. If [create] throws nothing was created, so nothing is released.
     */
    inline fun <T : Any> createAndSetup(create: () -> T, setup: (T) -> Unit, release: (T) -> Unit): T {
        val obj = create()
        try {
            setup(obj)
        } catch (e: Throwable) {
            try { release(obj) } catch (_: Throwable) { /* best effort */ }
            throw e
        }
        return obj
    }
}
