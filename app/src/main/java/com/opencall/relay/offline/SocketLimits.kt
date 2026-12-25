package com.opencall.relay.offline

import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/** Resource limits for the mesh listeners. Pure; unit-tested. */
object SocketLimits {
    const val MAX_SIGNALING_LINE_BYTES = 4 * 1024
    /** Longer than LocalSignaling's 45 s keepalive, so the watchdog stays the normal way a quiet peer ends. */
    const val SIGNALING_READ_TIMEOUT_MS = 60_000
    /** Group of 8 plus room for reconnects and make-before-break. */
    const val MAX_MEDIA_LINKS = 16
    const val HELLO_DEADLINE_MS = 5_000L
    /** Far above a relayed group call (7 peers x (50 audio + 30 video) is about 560/s). */
    const val FRAMES_PER_SECOND = 2_000
    const val FRAME_BURST = 4_000

    fun mayAcceptLink(openLinks: Int): Boolean = openLinks < MAX_MEDIA_LINKS
}

class LineTooLongException : IOException("line too long")

/** Next '\n'-terminated line (CR stripped), null at end of stream. Never buffers more than [maxBytes]. */
fun readBoundedLine(input: InputStream, maxBytes: Int): String? {
    val buf = ByteArrayOutputStream()
    while (true) {
        val b = input.read()
        if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
        if (b == '\n'.code) return buf.toString("UTF-8").removeSuffix("\r")
        if (buf.size() >= maxBytes) throw LineTooLongException()
        buf.write(b)
    }
}

/** Token bucket. Not thread-safe: each read loop owns one. */
class FrameRateLimiter(private val perSecond: Int, private val burst: Int) {
    private var tokens = burst.toDouble()
    private var lastMs = -1L

    fun allow(nowMs: Long): Boolean {
        if (lastMs >= 0) tokens = minOf(burst.toDouble(), tokens + (nowMs - lastMs).coerceAtLeast(0) * perSecond / 1000.0)
        lastMs = nowMs
        if (tokens < 1.0) return false
        tokens -= 1.0
        return true
    }
}

/** Counts consumed bytes so a read timeout can be told apart: between frames (quiet link) or inside one (desynced). */
class CountingInputStream(input: InputStream) : FilterInputStream(input) {
    var count = 0L
        private set

    override fun read(): Int = super.read().also { if (it >= 0) count++ }
    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count += it }
    override fun skip(n: Long): Long = super.skip(n).also { count += it }
}
