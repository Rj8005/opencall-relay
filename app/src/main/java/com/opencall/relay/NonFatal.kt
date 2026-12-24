package com.opencall.relay

import android.util.Log

/**
 * Q6: non-fatal error reports for caught critical failures. Sends ONLY a short fixed code and the exception CLASS name — never a
 * message, node id, key or user content. A no-op unless Firebase is configured and initialised.
 */
object NonFatal {
    /** Pure: the exact string recorded. Codes are [a-z_] only; anything else is dropped. */
    fun describe(code: String, cause: Throwable?): String {
        val c = code.filter { it.isLowerCase() || it == '_' }.take(40).ifEmpty { "unknown" }
        return if (cause == null) c else c + ":" + cause.javaClass.simpleName.take(60)
    }

    fun report(code: String, cause: Throwable? = null) {
        try {
            if (!com.opencall.relay.push.OcpFirebase.enabled) return
            com.google.firebase.crashlytics.FirebaseCrashlytics.getInstance().recordException(RuntimeException(describe(code, cause)))
        } catch (t: Throwable) { Log.w("NonFatal", "report failed: ${t.javaClass.simpleName}") }
    }
}
