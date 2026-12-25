package com.opencall.relay.offline

import com.opencall.relay.offline.ControlSource.Kind
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlSourceTest {
    private val roster = setOf(1L, 2L, 3L)

    @Test fun ownerOnlyFrames() {
        assertTrue(ControlSource.allowed(Kind.OWNER_ONLY, 1, isGroupOwner = false, ownerId = 1, roster = roster))
        assertFalse(ControlSource.allowed(Kind.OWNER_ONLY, 2, false, 1, roster))
        assertFalse(ControlSource.allowed(Kind.OWNER_ONLY, 2, false, null, roster))
        assertFalse(ControlSource.allowed(Kind.OWNER_ONLY, 1, true, null, roster))
    }

    @Test fun cameraAndHeartbeat() {
        assertTrue(ControlSource.allowed(Kind.CAMERA, 2, true, null, roster))
        assertFalse(ControlSource.allowed(Kind.CAMERA, 2, false, 1, roster))
        assertTrue(ControlSource.allowed(Kind.HEARTBEAT, 3, true, null, roster))
        assertFalse(ControlSource.allowed(Kind.HEARTBEAT, 9, true, null, roster))
        assertFalse(ControlSource.allowed(Kind.HEARTBEAT, 3, false, 1, roster))
    }

    @Test fun assignments() {
        val root = Long.MIN_VALUE
        assertTrue(ControlSource.assignmentValid(listOf(2L to root, 3L to 2L), roster, root, true))
        assertFalse(ControlSource.assignmentValid(listOf(9L to root), roster, root, true))
        assertFalse(ControlSource.assignmentValid(listOf(2L to 9L), roster, root, true))
        assertFalse(ControlSource.assignmentValid(listOf(2L to root), roster, root, false))
    }
}
