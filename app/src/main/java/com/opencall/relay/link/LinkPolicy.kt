package com.opencall.relay.link

/** Which video streams a link may carry. */
enum class VideoAllowed { ALL, LOW_ONLY, NONE }

/**
 * Per-link-class tuning that used to be hard-coded for Wi-Fi: send-queue budgets, read timeout and how long
 * sustained video backpressure is tolerated. [audioQueueChunks] is in 20 ms audio chunks, [videoQueueFrames]
 * in video frames, [controlQueue] in frames.
 */
data class LinkPolicy(
    val linkClass: LinkClass,
    val audioQueueChunks: Int,
    val videoQueueFrames: Int,
    val controlQueue: Int,
    val readTimeoutMs: Int,
    val backpressureMs: Long,
    val videoAllowed: VideoAllowed
) {
    companion object {
        /**
         * Exactly the values that were hard-coded before this class existed: PeerLink's queue capacities
         * (audio 10 chunks, video 8 frames, control 128), its 10 s sustained-backpressure window, and
         * OfflineMediaTransport's 5 s socket read timeout.
         */
        val TCP = LinkPolicy(
            linkClass = LinkClass.TCP,
            audioQueueChunks = 10,
            videoQueueFrames = 8,
            controlQueue = 128,
            readTimeoutMs = 5_000,
            backpressureMs = 10_000L,
            videoAllowed = VideoAllowed.ALL
        )

        // TODO(Phase B): PROVISIONAL guesses, to be replaced by values derived from the measurements taken
        // with the BLE link test tool (RTT, goodput, queue growth). Nothing uses these for real calls yet.
        val BLE_L2CAP = LinkPolicy(
            linkClass = LinkClass.BLE_L2CAP,
            audioQueueChunks = 20,
            videoQueueFrames = 4,
            controlQueue = 128,
            readTimeoutMs = 15_000,
            backpressureMs = 5_000L,
            videoAllowed = VideoAllowed.LOW_ONLY
        )

        fun forClass(linkClass: LinkClass): LinkPolicy = when (linkClass) {
            LinkClass.TCP -> TCP
            LinkClass.BLE_L2CAP -> BLE_L2CAP
        }
    }
}
