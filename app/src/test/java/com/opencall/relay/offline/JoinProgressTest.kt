package com.opencall.relay.offline

import org.junit.Assert.*
import org.junit.Test

class JoinProgressTest {
    @Test fun `joining until 30 s`() {
        assertEquals(JoinProgress.State.JOINING, JoinProgress.of(1_000, 1_000, false))
        assertEquals(JoinProgress.State.JOINING, JoinProgress.of(1_000, 30_999, false))
    }
    @Test fun `timed out at 30 s`() { assertEquals(JoinProgress.State.TIMED_OUT, JoinProgress.of(1_000, 31_000, false)) }
    @Test fun `formed group wins even after the timeout`() { assertEquals(JoinProgress.State.JOINED, JoinProgress.of(0, 99_000, true)) }
    @Test fun `texts`() {
        assertEquals("Joining Sam…", JoinProgress.joiningText("Sam"))
        assertTrue(JoinProgress.timeoutText("Sam").contains("30 seconds"))
    }
}
