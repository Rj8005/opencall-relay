package com.opencall.relay

import org.junit.Assert.*
import org.junit.Test

class ReleaseLoggingTest {
    @Test fun `node ids and keys are redacted`() {
        val r = LogSanitizer.redact("MESH: dropped from=0a1b2c3d4e5f6071 key=" + "ab".repeat(32))
        assertFalse(r.contains("0a1b2c3d4e5f6071")); assertFalse(r.contains("abab")); assertTrue(r.contains("<id>"))
    }
    @Test fun `quoted free text is redacted and length is capped`() {
        assertEquals("CHAT: got \"<text>\"", LogSanitizer.redact("CHAT: got \"hello secret\""))
        assertTrue(LogSanitizer.redact("x".repeat(2000)).length <= 300)
    }
    @Test fun `short numbers and words survive`() {
        assertEquals("STATS: rx=42 drop=3", LogSanitizer.redact("STATS: rx=42 drop=3"))
    }
    @Test fun `non-fatal description carries only a code and the exception class`() {
        assertEquals("decoder_configure_failed:IllegalArgumentException", NonFatal.describe("decoder_configure_failed", IllegalArgumentException("secret text 0a1b2c3d4e5f6071")))
        assertEquals("unknown", NonFatal.describe("!!!", null))
        assertEquals("camera_session_failed", NonFatal.describe("camera_session_failed", null))
    }
}
