package com.opencall.relay.international

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** A1.5: the Tab 1 WebView URL carries no personal data. */
class OcpCallWebViewUrlTest {

    @Test
    fun `load url is the bare home url`() {
        assertEquals("https://opencall.space/", OcpCallWebView.loadUrl())
    }

    @Test
    fun `load url has no query string, so no number and no name`() {
        val url = OcpCallWebView.loadUrl()
        assertFalse(url.contains("?"))
        assertFalse(url.contains("number="))
        assertFalse(url.contains("name="))
        assertFalse(url.contains("app=1"))
    }

    // A3: the dial script and its "function missing" signal.

    @Test
    fun `dial script embeds the quoted number and reports missing when ocpDial is absent`() {
        val script = OcpCallWebView.dialScript("\"+911234567890\"")
        assertEquals(true, script.contains("window.ocpDial(\"+911234567890\")"))
        assertEquals(true, script.contains("'missing'"))
        assertFalse("never falls back to anything but the page", script.contains("tel:"))
    }

    @Test
    fun `only the missing marker counts as a missing function`() {
        assertEquals(true, OcpCallWebView.isDialFunctionMissing("\"missing\""))
        assertFalse(OcpCallWebView.isDialFunctionMissing("\"ok\""))
        assertFalse(OcpCallWebView.isDialFunctionMissing("null"))
        assertFalse(OcpCallWebView.isDialFunctionMissing(null))
    }

    @Test
    fun `dial target is only the opencall space origin`() {
        assertEquals(true, OcpCallWebView.isDialTarget("https://opencall.space/"))
        assertFalse(OcpCallWebView.isDialTarget("https://opencall.space.evil.com/"))
        assertFalse(OcpCallWebView.isDialTarget("http://opencall.space/"))
        assertFalse(OcpCallWebView.isDialTarget(null))
    }
}
