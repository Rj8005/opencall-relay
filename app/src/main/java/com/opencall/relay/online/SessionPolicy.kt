package com.opencall.relay.online

/** A2.3: pure rules for [OnlineSession] — when the socket should exist, and how fast to retry. */
object SessionPolicy {
    /** Open iff signed in AND the network is VALIDATED AND (the app is in the foreground OR a call is active).
     *  Otherwise FCM covers wake-ups. */
    fun shouldBeOpen(signedIn: Boolean, validated: Boolean, foreground: Boolean, callActive: Boolean, pushWake: Boolean = false, gateway: Boolean = false): Boolean =
        signedIn && validated && (foreground || callActive || pushWake || gateway)

    /** Exponential backoff 1,2,4,8,16,32,60,60... seconds (+ up to [jitterMs] jitter, injected for tests). */
    fun backoffMs(attempt: Int, jitterMs: Long = 0L): Long {
        val base = 1_000L shl attempt.coerceIn(0, 6)
        return base.coerceAtMost(60_000L) + jitterMs
    }

    /** register message: {type, from, username?, proof}. proof = Ed25519(account key) over "register:<ocp>:<challenge>".
     *  No phone number anywhere. */
    fun registerJson(acct: AccountCrypto.AccountKey, username: String?, challenge: String): String {
        val fields = linkedMapOf<String, Any?>("type" to "register", "from" to acct.ocp)
        if (!username.isNullOrEmpty()) fields["username"] = username
        fields["proof"] = acct.signB64("register:${acct.ocp}:$challenge")
        return JsonOut.stringify(fields)
    }
}
