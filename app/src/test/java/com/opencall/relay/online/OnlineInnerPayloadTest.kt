package com.opencall.relay.online

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A2: S7 inner payloads (always {"v":1,...}), the mime rules for the player, the 60 s / 256 KB limits, S8 tick order. */
class OnlineInnerPayloadTest {
    @Test fun `text is {v,t} and matches the PWA vector byte for byte`() {
        assertEquals("{\"v\":1,\"t\":\"hello bob \u2713\"}", String(OnlineMsg.textPlain("hello bob \u2713"), Charsets.UTF_8))
        assertEquals("hello bob \u2713", OnlineMsg.textFrom(OnlineMsg.textPlain("hello bob \u2713")))
        assertEquals("a \"quoted\"\nline", OnlineMsg.textFrom(OnlineMsg.textPlain("a \"quoted\"\nline")))
    }

    @Test fun `a pre-S7 peer's raw text is still shown`() { assertEquals("plain old text", OnlineMsg.textFrom("plain old text".toByteArray())) }

    @Test fun `voice is {v,mime,dur,d} and declares the codec it really is`() {
        val audio = ByteArray(300) { it.toByte() }
        val aac = JSONObject(String(OnlineMsg.voicePlain(2500, audio)!!, Charsets.UTF_8))
        assertEquals(1, aac.getInt("v")); assertEquals("audio/mp4", aac.getString("mime")); assertEquals(2500, aac.getInt("dur"))
        assertArrayEquals(audio, java.util.Base64.getDecoder().decode(aac.getString("d")))
        val opus = JSONObject(String(OnlineMsg.voicePlain(900, audio, OnlineMsg.VOICE_OGG_OPUS)!!, Charsets.UTF_8))
        assertEquals("audio/ogg;codecs=opus", opus.getString("mime"))
        assertEquals(OnlineMsg.VOICE_OGG_OPUS, OnlineMsg.voiceFrom(OnlineMsg.voicePlain(900, audio, OnlineMsg.VOICE_OGG_OPUS)!!)!!.fmt)
    }

    @Test fun `the PWA's webm opus voice plaintext parses`() {
        val pwa = "{\"v\":1,\"mime\":\"audio/webm;codecs=opus\",\"dur\":2500,\"d\":\"b3B1cy1ieXRlcy1mb3ItdGhlLXZlY3Rvcg==\"}"
        val v = OnlineMsg.voiceFrom(pwa.toByteArray())!!
        assertEquals(2500, v.durationMs); assertEquals("opus-bytes-for-the-vector", String(v.audio)); assertEquals("audio/webm;codecs=opus", v.mime)
        assertTrue(OnlineMsg.isPlayableAudioMime(v.mime))
    }

    @Test fun `the player accepts mp4, ogg opus and webm opus, and nothing else`() {
        listOf("audio/mp4", "audio/ogg", "audio/ogg;codecs=opus", "audio/ogg; codecs=\"opus\"", "audio/webm", "audio/webm;codecs=opus", "AUDIO/WEBM;CODECS=OPUS", "audio/opus")
            .forEach { assertTrue(it, OnlineMsg.isPlayableAudioMime(it)) }
        listOf("audio/ogg;codecs=vorbis", "audio/webm;codecs=vp8", "video/webm", "application/octet-stream", "", "text/plain")
            .forEach { assertFalse(it, OnlineMsg.isPlayableAudioMime(it)) }
    }

    @Test fun `voice over 60 seconds is refused by the codec`() {
        assertTrue(OnlineMsg.voicePlain(60_000, ByteArray(10)) != null)
        assertNull(OnlineMsg.voicePlain(60_001, ByteArray(10)))
        assertEquals(60_000, OnlineMsg.MAX_VOICE_MS)
    }

    @Test fun `file is {v,name,mime,size,sha256,d} and a wrong hash or size is refused`() {
        val data = ByteArray(1000) { (it * 7).toByte() }
        val pt = OnlineMsg.filePlain("a.bin", "application/octet-stream", data)!!
        val j = JSONObject(String(pt, Charsets.UTF_8))
        assertEquals(listOf("v", "name", "mime", "size", "sha256", "d"), j.keys().asSequence().toList().let { k -> listOf("v", "name", "mime", "size", "sha256", "d").filter { it in k } })
        assertEquals(1000, j.getInt("size")); assertEquals(AccountCrypto.sha256Hex(data), j.getString("sha256"))
        val f = OnlineMsg.fileFrom(pt)!!
        assertEquals("a.bin", f.name); assertArrayEquals(data, f.data)
        assertNull(OnlineMsg.fileFrom(JSONObject(j.toString()).put("sha256", "00".repeat(32)).toString().toByteArray()))
        assertNull(OnlineMsg.fileFrom(JSONObject(j.toString()).put("size", 999).toString().toByteArray()))
        assertNull(OnlineMsg.filePlain("big", "x/y", ByteArray(OnlineMsg.MAX_MESSAGE_BYTES + 1)))
    }

    @Test fun `receipt is {v,ref,state} and the old id form is still read`() {
        val pt = OnlineMsg.receiptPlain("abc")
        assertEquals("{\"v\":1,\"ref\":\"abc\",\"state\":\"read\"}", String(pt, Charsets.UTF_8))
        assertEquals("abc" to "read", OnlineMsg.receiptFrom(pt))
        assertEquals("old" to "read", OnlineMsg.receiptFrom("{\"id\":\"old\",\"state\":\"read\"}".toByteArray()))
        assertNull(OnlineMsg.receiptFrom("{\"v\":1,\"state\":\"read\"}".toByteArray()))
    }

    @Test fun `the whole envelope is capped at 256 KB with a clear limit`() {
        val a = AccountCrypto.AccountKey(ByteArray(32) { 1 }); val b = AccountCrypto.msgKeyFor(AccountCrypto.AccountKey(ByteArray(32) { 2 }))
        assertTrue(OnlineMsg.build(a, "ocp:" + "ab".repeat(32), OnlineMsg.Kind.TEXT, OnlineMsg.textPlain("x".repeat(100_000)), b.publicKey) != null)
        assertNull(OnlineMsg.build(a, "ocp:" + "ab".repeat(32), OnlineMsg.Kind.TEXT, OnlineMsg.textPlain("x".repeat(200_000)), b.publicKey))
        assertEquals("Message too large (max 256 KB)", OnlineMessaging.TOO_LARGE)
    }

    @Test fun `directory outcomes keep unreachable apart from not found`() {
        val rec = DirectoryClient.Record("bob", "ocp:" + "ab".repeat(32), null, null, false, emptyList())
        assertTrue(DirectoryClient.classify(200, rec) is DirectoryClient.Lookup.Found)
        assertTrue(DirectoryClient.classify(200, null) is DirectoryClient.Lookup.NotFound)
        assertTrue(DirectoryClient.classify(404, null) is DirectoryClient.Lookup.NotFound)
        listOf(0, 500, 502, 503, 429).forEach { assertTrue("$it", DirectoryClient.classify(it, null) is DirectoryClient.Lookup.Unreachable) }
        assertEquals("Directory unreachable, message not sent", OnlineMessaging.DIRECTORY_UNREACHABLE)
    }

    @Test fun `ticks go sent, delivered, read and never back`() {
        var s = OnlineMsg.State.SENDING
        s = OnlineMsg.advance(s, OnlineMsg.State.SENT); assertEquals("\u2713", OnlineMsg.ticks(s))
        s = OnlineMsg.advance(s, OnlineMsg.State.DELIVERED); assertEquals("\u2713\u2713", OnlineMsg.ticks(s))
        s = OnlineMsg.advance(s, OnlineMsg.State.READ); assertEquals(OnlineMsg.State.READ, s)
        assertEquals(OnlineMsg.State.READ, OnlineMsg.advance(s, OnlineMsg.State.SENT))
    }
}
