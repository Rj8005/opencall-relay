package com.opencall.relay.online

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OcpContactsTest {
    private val phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val acct = AccountCrypto.accountKeyFromMnemonic(phrase)

    @Test fun `targets parse from usernames, addresses and links`() {
        assertEquals(OcpContacts.Target.Username("alice"), OcpContacts.parseTarget("@Alice "))
        assertEquals(OcpContacts.Target.Username("bob_1"), OcpContacts.parseTarget("bob_1"))
        assertEquals(OcpContacts.Target.Address(acct.ocp), OcpContacts.parseTarget(acct.ocp.uppercase().replace("OCP:", "ocp:")))
        assertEquals(OcpContacts.Target.Address(acct.ocp), OcpContacts.parseTarget("https://opencall.space/u?a=" + acct.ocp))
        assertNull(OcpContacts.parseTarget("+14155550100"))   // a phone number is not an OCP target
        assertNull(OcpContacts.parseTarget("no"))
    }

    @Test fun `directory record verifies the signed message key (object form)`() {
        val mk = AccountCrypto.msgKeyFor(acct)
        val sig = acct.signB64(AccountCrypto.msgKeySigText(mk.publicHex, acct.ocp, 1760000000))
        val rec = DirectoryClient.parse(JSONObject().put("username", "alice").put("ocp", acct.ocp)
            .put("msgKey", JSONObject().put("x25519", mk.publicHex).put("issued", 1760000000L)).put("msgKeySig", sig))
        assertNotNull(rec); assertTrue(rec!!.msgKeyVerified); assertEquals(mk.publicHex, rec.msgKeyHex)
    }

    @Test fun `string form with msgKeyIssued also verifies, and a swapped key does not`() {
        val mk = AccountCrypto.msgKeyFor(acct)
        val sig = acct.signB64(AccountCrypto.msgKeySigText(mk.publicHex, acct.ocp, 5))
        val ok = DirectoryClient.parse(JSONObject().put("ocp", acct.ocp).put("msgKey", mk.publicHex).put("msgKeyIssued", 5).put("msgKeySig", sig))!!
        assertTrue(ok.msgKeyVerified)
        val other = "11".repeat(32)
        val bad = DirectoryClient.parse(JSONObject().put("ocp", acct.ocp).put("msgKey", other).put("msgKeyIssued", 5).put("msgKeySig", sig))!!
        assertFalse(bad.msgKeyVerified)
    }

    @Test fun `a record signed by a different account is not verified`() {
        val mk = AccountCrypto.msgKeyFor(acct)
        val other = AccountCrypto.accountKeyFromMnemonic("zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong")
        val sig = other.signB64(AccountCrypto.msgKeySigText(mk.publicHex, acct.ocp, 9))
        assertFalse(DirectoryClient.parse(JSONObject().put("ocp", acct.ocp)
            .put("msgKey", JSONObject().put("x25519", mk.publicHex).put("issued", 9)).put("msgKeySig", sig))!!.msgKeyVerified)
    }

    @Test fun `junk ocp or missing key fields never throw`() {
        assertNull(DirectoryClient.parse(JSONObject().put("ocp", "ocp:xyz")))
        assertFalse(DirectoryClient.parse(JSONObject().put("ocp", acct.ocp))!!.msgKeyVerified)
    }
}
