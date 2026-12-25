package com.opencall.relay.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SocketLimitsTest {
    private fun stream(s: String) = s.toByteArray().inputStream()

    @Test fun readsLines() {
        val s = stream("a\r\nbb\nc")
        assertEquals("a", readBoundedLine(s, 16))
        assertEquals("bb", readBoundedLine(s, 16))
        assertEquals("c", readBoundedLine(s, 16))
        assertNull(readBoundedLine(s, 16))
    }

    @Test fun lineAtCapPasses() = assertEquals(4096, readBoundedLine(stream("x".repeat(4096) + "\n"), 4096)!!.length)

    @Test(expected = LineTooLongException::class) fun longerLineRefused() { readBoundedLine(stream("x".repeat(4097)), 4096) }

    @Test fun linkCap() {
        assertTrue(SocketLimits.mayAcceptLink(15))
        assertFalse(SocketLimits.mayAcceptLink(16))
    }

    @Test fun rateLimiterRefillsOverTime() {
        val l = FrameRateLimiter(perSecond = 10, burst = 2)
        assertTrue(l.allow(0)); assertTrue(l.allow(0)); assertFalse(l.allow(0))
        assertTrue(l.allow(100)); assertFalse(l.allow(100))
    }

    @Test fun countsReadAndSkipped() {
        val c = CountingInputStream(stream("abcdef"))
        c.read(); c.read(ByteArray(2)); c.skip(2)
        assertEquals(5L, c.count)
    }
}
