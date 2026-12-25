package com.opencall.relay.international

import com.opencall.relay.international.OcpCallWebView.Companion.Navigation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewOriginTest {
    @Test fun onlyOurOriginGetsTheMicrophone() {
        listOf("https://opencall.space", "https://opencall.space/", "HTTPS://OpenCall.Space/").forEach {
            assertTrue(it, OcpCallWebView.isTrustedOrigin(it))
        }
        listOf(
            null, "", "http://opencall.space/", "https://opencall.space.evil.com/", "https://evil.opencall.space/",
            "https://opencall.space@evil.com/", "https://opencall.space:8443/", "https://opencall.net/", "file://", "null"
        ).forEach { assertFalse(it.toString(), OcpCallWebView.isTrustedOrigin(it)) }
    }

    @Test fun mainFrameNavigation() {
        assertEquals(Navigation.ALLOW, OcpCallWebView.navigationFor("https://opencall.space/answer.html?x=1"))
        assertEquals(Navigation.EXTERNAL, OcpCallWebView.navigationFor("https://example.com/"))
        assertEquals(Navigation.EXTERNAL, OcpCallWebView.navigationFor("http://opencall.space/"))
        listOf("intent://x#Intent;end", "tel:123", "javascript:alert(1)", "file:///data/x", "market://d", "data:text/html,x").forEach {
            assertEquals(it, Navigation.BLOCK, OcpCallWebView.navigationFor(it))
        }
    }
}
