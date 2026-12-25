package com.opencall.relay.offline

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RemovedMembersTest {
    private fun temp() = File.createTempFile("removed", ".txt").apply { delete(); deleteOnExit() }

    @Test fun persistsAcrossInstances() {
        val f = temp()
        RemovedMembers(f).apply { add(-5L); add(42L); remove(42L) }
        val again = RemovedMembers(f)
        assertTrue(again.contains(-5L))
        assertFalse(again.contains(42L))
    }

    @Test fun removedNeverGetsTheKey() {
        assertFalse(RemovedMembers.mayReceiveKey(isAdmin = true, peerId = 2, localId = 1, removed = true))
        assertTrue(RemovedMembers.mayReceiveKey(isAdmin = true, peerId = 2, localId = 1, removed = false))
        assertFalse(RemovedMembers.mayReceiveKey(isAdmin = false, peerId = 2, localId = 1, removed = false))
        assertFalse(RemovedMembers.mayReceiveKey(isAdmin = true, peerId = 1, localId = 1, removed = false))
    }

    @Test fun onlyAdminRefusesTheLink() {
        assertTrue(RemovedMembers.refuses(isAdmin = true, removed = true))
        assertFalse(RemovedMembers.refuses(isAdmin = false, removed = true))
        assertFalse(RemovedMembers.refuses(isAdmin = true, removed = false))
    }
}
