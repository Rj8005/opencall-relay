package com.opencall.relay.dialer

import com.opencall.relay.dialer.telecom.EmergencyCallGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** String matching only: nothing here dials anything. */
class EmergencyFormsTest {
    private val recognised = mapOf(
        "112" to "112", "911" to "911", "999" to "999", "100" to "100", "101" to "101", "102" to "102", "108" to "108",
        " 112 " to "112", "1 1 2" to "112", "1-1-2" to "112", "9-1-1" to "911", "(112)" to "112", "(9) 11" to "911",
        "1.1.2" to "112", "+112" to "112", "+911" to "911", "+999" to "999", "+100" to "100", "+101" to "101",
        "+102" to "102", "+108" to "108", "00112" to "112", "00911" to "911", "00999" to "999", "00108" to "108",
        "00 112" to "112", "+1 1 2" to "112", "tel:112" to "112", "TEL:911" to "911", "tel:+112" to "112",
        "tel:1-1-2" to "112", "tel:%2B112" to "112", "tel:112;phone-context=+91" to "112", "sip:112@example.com" to "112",
        "sips:911@10.0.0.1" to "911", "SIP:+999@host5060.example:5060" to "999", "sip:00112@sbc.opencall.space" to "112",
        "sip:100;user=phone@host" to "100", "sip://108@host" to "108", "000" to "000", "110" to "110", "122" to "122",
        "*100#" to "100", "#112" to "112", "911#" to "911"   // USSD-like strings: unchanged behaviour
    )

    private val ordinary = listOf(
        "", "   ", "1120", "1911", "9110", "+91112", "+1911", "0091112", "0112", "++112", "000112", "+000",
        "+14155550100", "14155550100", "sip:alice@112.example.com", "sip:2001@112", "tel:+919812345112", "*123#", "*#06#"
    )

    @Test fun recognisedForms() = recognised.forEach { (typed, number) ->
        assertEquals(typed, number, EmergencyCallGuard.staticMatch(typed))
    }

    @Test fun ordinaryNumbers() = ordinary.forEach { assertNull(it, EmergencyCallGuard.staticMatch(it)) }
}
