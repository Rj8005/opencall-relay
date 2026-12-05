package com.opencall.relay.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PushEventTest {
    @Test fun `call and msg events parse`() {
        assertEquals(PushEvent.Call("call_17_ab"), PushEvent.parse(mapOf("kind" to "call", "id" to "call_17_ab")))
        assertEquals(PushEvent.Msg("0123abcd"), PushEvent.parse(mapOf("kind" to "msg", "id" to "0123abcd")))
    }
    @Test fun `unknown kind, missing id or odd id is ignored`() {
        assertNull(PushEvent.parse(mapOf("kind" to "text", "id" to "x")))
        assertNull(PushEvent.parse(mapOf("kind" to "call")))
        assertNull(PushEvent.parse(mapOf("kind" to "call", "id" to "has space")))
        assertNull(PushEvent.parse(mapOf("kind" to "msg", "id" to "x".repeat(81))))
        assertNull(PushEvent.parse(emptyMap()))
    }
    @Test fun `extra content fields are ignored — the push never carries content`() {
        assertEquals(PushEvent.Msg("a1"), PushEvent.parse(mapOf("kind" to "msg", "id" to "a1", "body" to "secret")))
    }
}
