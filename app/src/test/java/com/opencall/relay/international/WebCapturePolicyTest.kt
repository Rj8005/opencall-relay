package com.opencall.relay.international

import com.opencall.relay.international.WebCapturePolicy.Capture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebCapturePolicyTest {
    private val ours = "https://opencall.space/"
    private val both = Capture(audio = true, video = true)
    private val videoOnly = Capture(audio = false, video = true)
    private val nothing = Capture(audio = false, video = false)

    @Test fun otherOriginsGetNothingAndCauseNoPrompt() {
        listOf(null, "", "http://opencall.space/", "https://evil.opencall.space/", "https://opencall.space.evil.com/",
            "https://opencall.space:8443/", "https://example.com/").forEach {
            assertEquals(it, nothing, WebCapturePolicy.grant(it, both, hasMic = true, hasCamera = true))
            assertEquals(it, nothing, WebCapturePolicy.ask(it, both, hasMic = false, hasCamera = false, cameraAnswered = false))
        }
    }

    @Test fun videoNeedsTheCameraPermission() {
        assertEquals(both, WebCapturePolicy.grant(ours, both, hasMic = true, hasCamera = true))
        assertEquals(Capture(audio = true, video = false), WebCapturePolicy.grant(ours, both, hasMic = true, hasCamera = false))
        assertTrue(WebCapturePolicy.grant(ours, videoOnly, hasMic = true, hasCamera = false).none)
    }

    @Test fun onlyWhatThePageAskedForIsGranted() {
        val audioOnly = Capture(audio = true, video = false)
        assertEquals(audioOnly, WebCapturePolicy.grant(ours, audioOnly, hasMic = true, hasCamera = true))
        assertEquals(videoOnly, WebCapturePolicy.grant(ours, videoOnly, hasMic = true, hasCamera = true))
        assertTrue(WebCapturePolicy.ask(ours, audioOnly, hasMic = true, hasCamera = false, cameraAnswered = false).none)
    }

    @Test fun cameraIsAskedOnlyUntilAnswered() {
        assertEquals(videoOnly, WebCapturePolicy.ask(ours, both, hasMic = true, hasCamera = false, cameraAnswered = false))
        assertTrue(WebCapturePolicy.ask(ours, both, hasMic = true, hasCamera = false, cameraAnswered = true).none)
        assertEquals(Capture(audio = true, video = false),
            WebCapturePolicy.ask(ours, both, hasMic = false, hasCamera = false, cameraAnswered = true))
        assertTrue(WebCapturePolicy.ask(ours, both, hasMic = true, hasCamera = true, cameraAnswered = false).none)
    }
}
