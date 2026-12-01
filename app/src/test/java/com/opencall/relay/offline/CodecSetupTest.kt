package com.opencall.relay.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** A1.6: a codec that was created but failed to configure/start is always released. */
class CodecSetupTest {

    private class FakeCodec { var released = 0 }

    @Test
    fun `successful setup returns the codec and does not release it`() {
        val c = FakeCodec()
        val out = CodecSetup.createAndSetup(create = { c }, setup = { }, release = { it.released++ })
        assertSame(c, out)
        assertEquals(0, c.released)
    }

    @Test
    fun `a failing setup releases the codec exactly once and rethrows the original exception`() {
        val c = FakeCodec()
        val boom = IllegalStateException("configure failed")
        try {
            CodecSetup.createAndSetup(create = { c }, setup = { throw boom }, release = { it.released++ })
            fail("expected the setup exception")
        } catch (e: IllegalStateException) {
            assertSame(boom, e)
        }
        assertEquals(1, c.released)
    }

    @Test
    fun `a failing create has nothing to release`() {
        var releaseCalls = 0
        try {
            CodecSetup.createAndSetup<FakeCodec>(create = { throw RuntimeException("no decoder") }, setup = { }, release = { releaseCalls++ })
            fail("expected the create exception")
        } catch (e: RuntimeException) {
            assertEquals("no decoder", e.message)
        }
        assertEquals(0, releaseCalls)
    }

    @Test
    fun `an exception thrown by release does not mask the setup failure`() {
        val c = FakeCodec()
        try {
            CodecSetup.createAndSetup(create = { c }, setup = { throw IllegalArgumentException("surface invalid") }, release = { throw IllegalStateException("release failed") })
            fail("expected the setup exception")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("surface invalid"))
        }
    }
}
