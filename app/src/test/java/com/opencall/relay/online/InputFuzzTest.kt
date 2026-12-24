package com.opencall.relay.online

import com.opencall.relay.offline.GroupInvite
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

/** Q3: malformed and oversized input must be rejected, never crash. */
class InputFuzzTest {
    private val ocp = "ocp:" + "ab".repeat(32)

    @Test fun `valid links still parse`() {
        assertEquals(ocp, OcpContacts.parseContact(OcpContacts.contactLink(ocp, "alice")!!)?.ocp)
        assertEquals("alice", OcpContacts.parseContact("@alice")?.username)
    }

    @Test fun `malformed percent escapes do not crash`() {
        for (s in listOf("ocp://contact?o=%zz", "ocp://contact?o=%", "ocp://contact?u=%E0%A4%A", "https://x/?add=%%%", "ocp://contact?=&=&"))
            OcpContacts.parseContact(s)
        assertNull(OcpContacts.parseContact("ocp://contact?o=%zz"))
    }

    @Test fun `oversized input is rejected unread`() {
        assertNull(OcpContacts.parseContact("a".repeat(100_000)))
        assertNull(OcpContacts.parseContact("ocp://contact?o=" + "a".repeat(5_000)))
        assertNull(OcpContacts.parseTarget(ocp + " ".repeat(10_000) + "x"))
        assertNull(OcpContacts.parseContact("@" + "a".repeat(21)))
    }

    @Test fun `wrong charset or length of the address is rejected`() {
        assertNull(OcpContacts.parseContact("ocp:" + "g".repeat(64)))
        assertNull(OcpContacts.parseContact("ocp:" + "ab".repeat(31)))
        assertNull(OcpContacts.parseContact("ocp:" + "ab".repeat(33)))
        assertNull(OcpContacts.parseContact("ocp://contact?o=" + "ab".repeat(32)))
        assertNull(OcpContacts.parseContact("a b"))
        assertNull(OcpContacts.parseContact("\u0000\u0001"))
    }

    @Test fun `random garbage never throws`() {
        val r = Random(7)
        repeat(3_000) {
            val len = r.nextInt(900)
            val s = String(CharArray(len) { (r.nextInt(0x250) + (if (r.nextInt(8) == 0) 0x20 else 0)).toChar() })
            OcpContacts.parseContact(s); OcpContacts.parseTarget(s); GroupInvite.fromTxt(s)
            val mixed = "ocp://contact?o=" + s
            OcpContacts.parseContact(mixed)
        }
    }

    @Test fun `group invite blobs - oversized and random bytes are rejected without a crash`() {
        assertNull(GroupInvite.fromTxt("A".repeat(10_000)))
        assertNull(GroupInvite.fromTxt("not base64 !!!"))
        val r = Random(11)
        repeat(300) {
            val b = ByteArray(r.nextInt(600)).also { r.nextBytes(it) }
            val inv = try { GroupInvite.open(b, ByteArray(32), { ByteArray(32) }) } catch (e: Exception) { fail("threw " + e); null }
            assertNull(inv)
        }
    }
}
