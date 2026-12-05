package com.opencall.relay.online

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionPolicyTest {
    @Test fun `open only when signed in, validated and foreground-or-call`() {
        assertTrue(SessionPolicy.shouldBeOpen(true, true, true, false))
        assertTrue(SessionPolicy.shouldBeOpen(true, true, false, true))
        assertFalse(SessionPolicy.shouldBeOpen(true, true, false, false))   // background, no call: FCM covers it
        assertFalse(SessionPolicy.shouldBeOpen(true, false, true, true))    // not VALIDATED
        assertFalse(SessionPolicy.shouldBeOpen(false, true, true, true))    // signed out
    }

    @Test fun `backoff doubles to a 60 s cap`() {
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16000L, 32000L, 60000L, 60000L), (0..7).map { SessionPolicy.backoffMs(it) })
        assertEquals(1500L, SessionPolicy.backoffMs(0, 500))
    }

    @Test fun `register message carries the proof and no phone number`() {
        val acct = AccountCrypto.accountKeyFromMnemonic("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about")
        val j = JSONObject(SessionPolicy.registerJson(acct, "alice", "deadbeef"))
        assertEquals("register", j.getString("type")); assertEquals(acct.ocp, j.getString("from")); assertEquals("alice", j.getString("username"))
        assertTrue(AccountCrypto.verifyEd25519(acct.publicKey, "register:${acct.ocp}:deadbeef", AccountCrypto.unb64(j.getString("proof"))))
        assertFalse(j.has("number")); assertFalse(j.has("phone"))
        assertFalse(JSONObject(SessionPolicy.registerJson(acct, null, "x")).has("username"))
    }

    @Test fun `an FCM wake keeps the session open while backgrounded`() {
        assertTrue(SessionPolicy.shouldBeOpen(true, true, false, false, pushWake = true))
        assertFalse(SessionPolicy.shouldBeOpen(true, false, false, false, pushWake = true)) // still needs VALIDATED
        assertFalse(SessionPolicy.shouldBeOpen(false, true, false, false, pushWake = true)) // and an account
    }
}
