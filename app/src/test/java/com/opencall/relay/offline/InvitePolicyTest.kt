package com.opencall.relay.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InvitePolicyTest {
    private val key = ByteArray(32) { 1 }
    private val current = MeshCrypto.GroupKeys("00000000000000aa", 0xaa, 1, key)

    @Test fun onlyVerifiedAndNonReplacingIsSilent() {
        assertFalse(InvitePolicy.needsConfirmation(hostVerifiedByQr = true, replacesExistingKey = false))
        assertTrue(InvitePolicy.needsConfirmation(hostVerifiedByQr = true, replacesExistingKey = true))
        assertTrue(InvitePolicy.needsConfirmation(hostVerifiedByQr = false, replacesExistingKey = false))
    }

    @Test fun keyReplacement() {
        assertFalse(InvitePolicy.replacesKey(null, "00000000000000bb", key))
        assertFalse(InvitePolicy.replacesKey(current, "00000000000000aa", key.copyOf()))
        assertTrue(InvitePolicy.replacesKey(current, "00000000000000bb", key))
        assertTrue(InvitePolicy.replacesKey(current, "00000000000000aa", ByteArray(32)))
    }

    @Test fun inviterNameAlwaysCarriesTheShortId() {
        assertEquals("Asha (0000ab)", InvitePolicy.inviterLabel("Asha\n", 0xab))
        assertEquals("Phone 0000ab", InvitePolicy.inviterLabel("  ", 0xab))
    }
}
