package com.opencall.relay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupResetTest {
    @Test fun releaseIgnoresAnOutsideExtra() {
        assertFalse(SetupReset.honour(extraSet = true, debugBuild = false))
        SetupReset.request()
        assertTrue(SetupReset.honour(extraSet = true, debugBuild = false))
        assertFalse("used once", SetupReset.honour(extraSet = true, debugBuild = false))
    }

    @Test fun debugStillHonoursTheExtra() = assertTrue(SetupReset.honour(extraSet = true, debugBuild = true))
}
