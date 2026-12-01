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
}
