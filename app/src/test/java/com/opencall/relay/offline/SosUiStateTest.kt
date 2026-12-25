package com.opencall.relay.offline

import org.junit.Assert.*
import org.junit.Test

class SosUiStateTest {
    @Test fun `just armed with no ack is Sending`() { assertEquals(SosUiState.State.Sending, SosUiState.of(0, 0)); assertEquals(SosUiState.State.Sending, SosUiState.of(0, 4_999)) }
    @Test fun `no ack after the window is No one in range`() { assertEquals(SosUiState.State.NoOneInRange, SosUiState.of(0, 5_000)); assertEquals(SosUiState.State.NoOneInRange, SosUiState.of(0, 600_000)) }
    @Test fun `any ack is Acknowledged with the count, at any time`() {
        assertEquals(SosUiState.State.Acknowledged(1), SosUiState.of(1, 0)); assertEquals(SosUiState.State.Acknowledged(3), SosUiState.of(3, 900_000))
    }
    @Test fun `texts and accessibility descriptions`() {
        assertEquals("Sending…", SosUiState.text(SosUiState.State.Sending))
        assertEquals("Sent — acknowledged by 2", SosUiState.text(SosUiState.State.Acknowledged(2)))
        assertEquals("No one in range yet — still trying", SosUiState.text(SosUiState.State.NoOneInRange))
        for (s in listOf(SosUiState.State.Sending, SosUiState.State.Acknowledged(2), SosUiState.State.NoOneInRange)) assertTrue(SosUiState.description(s).endsWith("cancel the group alert."))
    }
}
