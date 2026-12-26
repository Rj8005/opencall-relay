package com.opencall.relay.international

/**
 * What the opencall.space page may capture. Pure; unit-tested.
 * Nothing is ever given to another origin, and nothing the app itself does not hold.
 */
object WebCapturePolicy {
    data class Capture(val audio: Boolean, val video: Boolean) {
        val none get() = !audio && !video
    }

    /** What can be granted right now. */
    fun grant(origin: String?, wanted: Capture, hasMic: Boolean, hasCamera: Boolean): Capture =
        if (!OcpCallWebView.isTrustedOrigin(origin)) Capture(audio = false, video = false)
        else Capture(audio = wanted.audio && hasMic, video = wanted.video && hasCamera)

    /**
     * Which app permissions to ask the user for before answering. The microphone is asked whenever it is missing (as
     * before); the camera only until the user has answered the system prompt once.
     */
    fun ask(origin: String?, wanted: Capture, hasMic: Boolean, hasCamera: Boolean, cameraAnswered: Boolean): Capture =
        if (!OcpCallWebView.isTrustedOrigin(origin)) Capture(audio = false, video = false)
        else Capture(audio = wanted.audio && !hasMic, video = wanted.video && !hasCamera && !cameraAnswered)
}
