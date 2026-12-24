package com.opencall.relay

import org.junit.Assert.*
import org.junit.Test

class UpdateCheckTest {
    @Test fun `valid json is parsed`() { assertEquals(UpdateCheck.Info(5, "3.2"), UpdateCheck.parse("""{"versionCode":5,"versionName":"3.2"}""")) }
    @Test fun `higher code is newer, equal or lower is not`() {
        val i = UpdateCheck.parse("""{"versionCode":5}""")
        assertTrue(UpdateCheck.isNewer(i, 4)); assertFalse(UpdateCheck.isNewer(i, 5)); assertFalse(UpdateCheck.isNewer(i, 9))
    }
    @Test fun `garbage, missing, negative and oversized bodies are ignored`() {
        for (b in listOf(null, "", "<html>", "[]", """{"versionCode":"x"}""", """{"versionCode":-3}""", """{"versionCode":0}""", "{" + "a".repeat(5000)))
            assertNull(UpdateCheck.parse(b))
        assertFalse(UpdateCheck.isNewer(null, 1))
    }
    @Test fun `an unreachable host fails silently`() { assertNull(UpdateCheck.fetch("http://127.0.0.1:1/x.json")) }
}
