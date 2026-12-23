package com.opencall.relay.online

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** A11b: network capabilities -> (validated, metered, constrained, satellite), and the manifest's satellite declaration. */
class NetworkMonitorMappingTest {
    private fun st(internet: Boolean = true, validated: Boolean = true, notMetered: Boolean = true, sdk: Int = 35,
                   sat: Boolean = false, notConstrained: Boolean = true) =
        NetworkMonitor.stateFor(internet, validated, notMetered, sdk, sat, notConstrained)

    @Test fun `a healthy unmetered wifi is validated, not metered, not constrained, not satellite`() {
        val s = st(); assertTrue(s.validated); assertFalse(s.metered); assertFalse(s.bandwidthConstrained); assertFalse(s.satellite)
    }

    @Test fun `validated needs both INTERNET and VALIDATED`() {
        assertFalse(st(internet = false).validated); assertFalse(st(validated = false).validated); assertTrue(st().validated)
    }

    @Test fun `metered is the absence of NOT_METERED`() { assertTrue(st(notMetered = false).metered); assertFalse(st(notMetered = true).metered) }

    @Test fun `a satellite transport is satellite and constrained, from API 31`() {
        val s = st(sat = true); assertTrue(s.satellite); assertTrue(s.bandwidthConstrained)
        assertTrue(st(sdk = 31, sat = true).satellite)
        assertFalse("below 31 the transport is not trusted", st(sdk = 30, sat = true).satellite)
    }

    @Test fun `a missing NOT_BANDWIDTH_CONSTRAINED means constrained only from API 34`() {
        assertTrue(st(sdk = 34, notConstrained = false).bandwidthConstrained)
        assertTrue(st(sdk = 36, notConstrained = false).bandwidthConstrained)
        assertFalse("the capability does not exist before 34", st(sdk = 33, notConstrained = false).bandwidthConstrained)
        assertFalse(st(sdk = 26, notConstrained = false).bandwidthConstrained)
        assertFalse(st(sdk = 34, notConstrained = true).bandwidthConstrained)
    }

    @Test fun `the mapping feeds the thin-pipe mode as designed`() {
        fun mode(s: NetworkMonitor.State, rtt: Int = 100) = ThinPipe.mode(s.metered, rtt, s.bandwidthConstrained, s.satellite)
        assertEquals(ThinPipe.Mode.NORMAL, mode(st()))
        assertEquals(ThinPipe.Mode.THIN, mode(st(notMetered = false)))
        assertEquals(ThinPipe.Mode.TEXT_ONLY, mode(st(sat = true)))
        assertEquals(ThinPipe.Mode.TEXT_ONLY, mode(st(sdk = 34, notConstrained = false)))
    }

    @Test fun `the manifest declares the satellite property with the package name as value`() {
        var d: File? = File("").absoluteFile
        while (d != null && !File(d, "app/src/main/AndroidManifest.xml").exists()) d = d.parentFile
        val xml = File(d, "app/src/main/AndroidManifest.xml").readText()
        assertTrue(Regex("<meta-data\\s+android:name=\"android.telephony.PROPERTY_SATELLITE_DATA_OPTIMIZED\"\\s+android:value=\"com.opencall.relay\"\\s*/>").containsMatchIn(xml))
    }
}
