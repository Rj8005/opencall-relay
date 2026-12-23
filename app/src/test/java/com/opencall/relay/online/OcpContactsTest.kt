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

    // ── S12 contact link / QR ────────────────────────────────────────────────
    private val bobOcp = "ocp:a09aa5f47a6759802ff955f8dc2d2a14a5c99d23be97f864127ff9383455a4f0"

    @Test fun `S12 writer emits exactly ocp-contact with an encoded ocp and the username`() {
        assertEquals("ocp://contact?o=ocp%3Aa09aa5f47a6759802ff955f8dc2d2a14a5c99d23be97f864127ff9383455a4f0&u=bob", OcpContacts.contactLink(bobOcp, "bob"))
        assertEquals("ocp://contact?o=ocp%3Aa09aa5f47a6759802ff955f8dc2d2a14a5c99d23be97f864127ff9383455a4f0&u=bob", OcpContacts.contactLink(bobOcp.uppercase().replace("OCP:", "ocp:"), "@Bob"))
        assertEquals("ocp://contact?o=ocp%3Aa09aa5f47a6759802ff955f8dc2d2a14a5c99d23be97f864127ff9383455a4f0", OcpContacts.contactLink(bobOcp, null))
        assertEquals("no username: u is left out", OcpContacts.contactLink(bobOcp, "x!"), OcpContacts.contactLink(bobOcp, ""))
        assertNull(OcpContacts.contactLink("ocp:short", "bob"))
        assertEquals(OcpContacts.contactLink(bobOcp, "bob"), OcpContacts.addressLink(bobOcp, "bob"))
    }

    @Test fun `S12 reader round trips the writer, with or without a username`() {
        assertEquals(OcpContacts.Parsed(bobOcp, "bob"), OcpContacts.parseContact(OcpContacts.contactLink(bobOcp, "bob")!!))
        assertEquals(OcpContacts.Parsed(bobOcp, null), OcpContacts.parseContact(OcpContacts.contactLink(bobOcp, null)!!))
        assertEquals(OcpContacts.Target.Address(bobOcp), OcpContacts.parseTarget(OcpContacts.contactLink(bobOcp, "bob")!!))
        assertEquals(OcpContacts.Target.Address(bobOcp), OcpContacts.parseTarget("OCP://CONTACT?o=" + bobOcp.replace(":", "%3A")))   // an unescaped ':' works too
        assertEquals(OcpContacts.Target.Address(bobOcp), OcpContacts.parseTarget("ocp://contact?o=$bobOcp&u=bob"))
    }

    @Test fun `S12 with a bad address falls back to the username, and junk is null`() {
        assertEquals(OcpContacts.Parsed(null, "bob"), OcpContacts.parseContact("ocp://contact?o=ocp:zz&u=bob"))
        assertNull(OcpContacts.parseContact("ocp://contact?o=ocp:zz&u=!"))
        assertNull(OcpContacts.parseContact("ocp://contact"))
        assertNull(OcpContacts.parseContact("ocp://contact?"))
    }

    @Test fun `older formats are still read`() {
        assertEquals(OcpContacts.Parsed(null, "bob"), OcpContacts.parseContact("https://opencall.space/?add=@bob"))
        assertEquals(OcpContacts.Parsed(bobOcp, null), OcpContacts.parseContact("https://opencall.space/?add=$bobOcp"))
        assertEquals(OcpContacts.Parsed(null, "bob"), OcpContacts.parseContact("https://example.org/u/bob"))
        assertEquals(OcpContacts.Parsed(null, "bob"), OcpContacts.parseContact("https://example.org/u/bob/"))
        assertEquals(OcpContacts.Parsed(bobOcp, null), OcpContacts.parseContact(bobOcp.uppercase().replace("OCP:", "ocp:")))
        assertEquals(OcpContacts.Parsed(null, "bob"), OcpContacts.parseContact(" @Bob "))
        assertEquals(OcpContacts.Parsed(null, "bob_1"), OcpContacts.parseContact("bob_1"))
        assertNull(OcpContacts.parseContact("https://example.org/nothing"))
        assertNull(OcpContacts.parseContact("+14155550100"))
        // the pre-S12 Android QR (a bare address) and an address buried in other text
        assertEquals(OcpContacts.Target.Address(bobOcp), OcpContacts.parseTarget(bobOcp))
        assertEquals(OcpContacts.Target.Address(bobOcp), OcpContacts.parseTarget("https://opencall.space/u?a=$bobOcp"))
    }
}
