package com.opencall.relay

import com.opencall.relay.onboarding.OnboardingFlow
import com.opencall.relay.onboarding.PermissionRationale
import org.junit.Assert.*
import org.junit.Test

class PermissionRationaleTest {
    @Test fun `android 14 asks for every group`() {
        val ids = PermissionRationale.stepsFor(34).map { it.id }
        assertEquals(listOf("mic", "camera", "nearby", "location", "notifications"), ids)
        val nearby = PermissionRationale.stepsFor(34).first { it.id == "nearby" }.permissions
        assertTrue("android.permission.NEARBY_WIFI_DEVICES" in nearby && "android.permission.BLUETOOTH_SCAN" in nearby)
    }
    @Test fun `android 12 has no notification step and nearby falls back to location`() {
        val st = PermissionRationale.stepsFor(31)
        assertFalse(st.any { it.id == "notifications" })
        assertTrue("android.permission.ACCESS_FINE_LOCATION" in st.first { it.id == "nearby" }.permissions)
    }
    @Test fun `every step explains itself in plain words`() {
        for (api in listOf(26, 31, 34)) for (s in PermissionRationale.stepsFor(api)) { assertTrue(s.why.length > 30); assertTrue(s.permissions.isNotEmpty()) }
    }
    @Test fun `first run says offline mode and needs no account`() {
        assertTrue(OnboardingFlow.OFFLINE_MODE_LABEL.contains("Offline mode"))
        assertFalse(OnboardingFlow.ONBOARDING_STRINGS.any { it.lowercase().contains("relay") })
    }
}
