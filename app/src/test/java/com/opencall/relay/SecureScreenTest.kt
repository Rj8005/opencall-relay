package com.opencall.relay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecureScreenTest {
    @Test fun onInReleaseOffInDebug() {
        assertTrue(SecureScreen.enabled(debugBuild = false))
        assertFalse(SecureScreen.enabled(debugBuild = true))
    }
}
