package com.opencall.relay.online

import org.junit.Assert.assertEquals
import org.junit.Test

class JsonOutTest {
    private val bs = "\\"   // one backslash
    private val q = "\""    // one double quote

    @Test fun `matches JSON stringify for ordered objects`() {
        assertEquals(
            "{\"type\":\"register\",\"from\":\"ocp:ab\",\"n\":3,\"ok\":true,\"x\":null,\"a\":[1,\"b\"]}",
            JsonOut.stringify(linkedMapOf("type" to "register", "from" to "ocp:ab", "n" to 3, "ok" to true, "x" to null, "a" to listOf(1, "b")))
        )
    }

    @Test fun `escapes like JS`() {
        val input = "a" + q + "b" + bs + "c" + "\n" + "d" + "\u0001" + "é"
        val expected = q + "a" + bs + q + "b" + bs + bs + "c" + bs + "n" + "d" + bs + "u0001" + "é" + q
        assertEquals(expected, JsonOut.stringify(input))
    }

    @Test fun `signed envelope signs the body without the signature and appends it last`() {
        val out = JsonOut.signed(linkedMapOf("type" to "call", "to" to "@bob")) { text -> "SIG[" + text.length + "]" }
        val body = "{\"type\":\"call\",\"to\":\"@bob\"}"
        assertEquals("{\"type\":\"call\",\"to\":\"@bob\",\"signature\":\"SIG[" + body.length + "]\"}", out)
    }

    @Test fun `the signature covers exactly the unsigned json`() {
        var signedText = ""
        JsonOut.signed(linkedMapOf("type" to "call", "to" to "@bob")) { signedText = it; "x" }
        assertEquals("{\"type\":\"call\",\"to\":\"@bob\"}", signedText)
    }

    @Test fun `undefined properties are dropped`() {
        assertEquals("{\"a\":1}", JsonOut.stringify(linkedMapOf("a" to 1, "b" to JsonOut.Undefined)))
    }
}
