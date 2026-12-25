package com.opencall.relay.offline

import com.opencall.relay.offline.AttachmentPolicy.Stored
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentPolicyTest {
    private val day = 24L * 3600 * 1000
    private val mb = 1024L * 1024

    @Test fun dataOnlyFromTheAskedPeer() {
        assertTrue(AttachmentPolicy.acceptData(5, 5))
        assertFalse(AttachmentPolicy.acceptData(5, 6))
        assertFalse(AttachmentPolicy.acceptData(null, 5))
    }

    @Test fun onlyRecipientsFetch() {
        assertTrue(AttachmentPolicy.mayServe(setOf(1L, 2L), 2))
        assertFalse(AttachmentPolicy.mayServe(setOf(1L, 2L), 3))
        assertFalse(AttachmentPolicy.mayServe(emptySet(), 3))
    }

    @Test fun deletesExpired() =
        assertEquals(setOf("old"), AttachmentPolicy.toDelete(listOf(Stored("old", 1, 0), Stored("new", 1, 2 * day)), 8 * day))

    @Test fun deletesOldestOverQuota() = assertEquals(
        setOf("a"),
        AttachmentPolicy.toDelete(listOf(Stored("b", 120 * mb, 2), Stored("a", 90 * mb, 1)), 3)
    )
}
