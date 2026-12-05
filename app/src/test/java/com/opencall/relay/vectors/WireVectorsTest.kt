package com.opencall.relay.vectors

import com.opencall.relay.offline.MeshCarrier
import com.opencall.relay.offline.MeshFrame
import com.opencall.relay.offline.MeshLocation
import com.opencall.relay.offline.MeshSigner
import com.opencall.relay.offline.OfflineIdentity
import com.opencall.relay.offline.OfflineMediaTransport
import com.opencall.relay.offline.WireSigning
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer

/**
 * Generates docs/vectors/wire-v3.json deterministically (fixed seeds, fixed clock). Frames are built with the
 * production codec ([MeshFrame]) and [WireSigning]; Ed25519 signing is done here with BouncyCastle because
 * [OfflineIdentity.sign] needs the AndroidKeyStore, and every signature is checked with the production
 * [OfflineIdentity.verify]. Payloads of MeshLocation, PHRASE, ATTACHMENT_META, STORE_FWD come from the production
 * codecs; the rest are assembled byte by byte from docs/ocp-wire-v3.md.
 *
 * Expected outcomes of the negative vectors describe the receive loop (`OfflineMediaTransport.runReadLoop`) and
 * `MeshSigner`, which need an Android Context and so cannot run here. Each carries file:line citations, and this
 * test asserts every fact that a pure production function can confirm.
 */
class WireVectorsTest {

    private class Ident(val name: String, seedBase: Int) {
        val seed = ByteArray(32) { (seedBase + it).toByte() }
        private val priv = Ed25519PrivateKeyParameters(seed, 0)
        val pub: ByteArray = priv.generatePublicKey().encoded
        val nodeId: Long = WireSigning.deriveNodeId(pub)
        fun sign(bytes: ByteArray): ByteArray {
            val s = Ed25519Signer()
            s.init(true, priv)
            s.update(bytes, 0, bytes.size)
            return s.generateSignature()
        }
    }

    private val alice = Ident("alice", 0x21)
    private val bob = Ident("bob", 0x61)
    private val now = 1_760_000_000L
    private val broadcast = MeshFrame.BROADCAST_ID
    private val callId = 0x0102030405060708L
    private val msgUuid = "00112233-4455-6677-8899-aabbccddeeff"

    private fun hex(b: ByteArray) = VectorFiles.hex(b)
    private fun hexId(id: Long) = String.format("%016x", id)
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun buf(size: Int, f: ByteBuffer.() -> Unit): ByteArray = ByteBuffer.allocate(size).apply(f).array()
    private fun ttlFor(dst: Long) = if (dst == broadcast) 6 else 8
    private fun uuidBytes(s: String): ByteArray {
        val u = java.util.UUID.fromString(s)
        return buf(16) { putLong(u.mostSignificantBits); putLong(u.leastSignificantBits) }
    }

    private fun frame(src: Long, dst: Long, ttl: Int, type: Int, payload: ByteArray): ByteArray =
        MeshFrame.encode(src, dst, ttl.toByte(), type.toByte(), payload)

    private fun material(src: Ident, dst: Long, type: Int, ts: Long, payload: ByteArray) =
        WireSigning.buildSignedMaterial(src.nodeId, dst, type.toByte(), ts, payload)

    private fun signed(src: Ident, dst: Long, type: Int, payload: ByteArray, ts: Long = now): ByteArray =
        WireSigning.appendTrailer(payload, ts, src.sign(material(src, dst, type, ts, payload)))

    // ── payload builders ────────────────────────────────────────────────────

    private fun helloPayload(nodeId: Long, version: Int, pubkey: ByteArray, name: String, caps: Int): ByteArray {
        val n = name.toByteArray(Charsets.UTF_8)
        return buf(8 + 1 + 32 + 1 + n.size + 1) {
            putLong(nodeId); put(version.toByte()); put(pubkey); put(n.size.toByte()); put(n); put(caps.toByte())
        }
    }

    private fun location(message: String, hasFix: Boolean, seq: Long): ByteArray {
        val loc = MeshLocation(
            payloadVersion = 2, hasFix = hasFix, isMoving = false, batteryLow = false, msgSeq = seq,
            latE7 = if (hasFix) 123456789 else 0, lonE7 = if (hasFix) -987654321 else 0,
            accuracyMeters = 12, altitudeMeters = 345, batteryPercent = 88, unixSeconds = now, message = message,
            locTier = 1, altitudeBaroM = 340, pressureHpaX10 = 10132, headingDeg = 90, speedCms = 120, seqSinceBoot = 9
        )
        val bytes = MeshLocation.encode(loc)
        val back = MeshLocation.decode(bytes)!!
        assertEquals(seq, back.msgSeq)
        assertEquals(message, back.message)
        return bytes
    }

    private class Spec(val type: Int, val name: String, val dst: Long, val fields: Map<String, Any?>, val payload: ByteArray)

    private fun specs(): List<Spec> {
        val chat = "héllo mesh".toByteArray(Charsets.UTF_8)
        val fakeFrame = unhex("0000000165888400")
        val fakeConfig = unhex("000000016742c01e0000000168ce3c80")
        val fakeOpus = unhex("780102030405")
        val queued = MeshCarrier.Queued(
            msgId = msgUuid, originId = alice.nodeId, finalDstId = broadcast, innerType = 4, createdUnix = now,
            expiryMins = 1440, hopCount = 0, inner = chat, deliveredTo = mutableSetOf()
        )
        val storeFwd = MeshCarrier.encode(queued)
        val meta = OfflineMediaTransport.AttachmentMeta(
            msgId = msgUuid, kind = OfflineMediaTransport.AttachmentKind.IMAGE, bodySize = 5,
            filename = "a.jpg", mimeType = "image/jpeg"
        )
        val metaBytes = OfflineMediaTransport.encodeAttachmentMeta(meta)
        val hello = helloPayload(alice.nodeId, 3, alice.pub, "alice", 3)
        assertEquals(alice.nodeId, MeshSigner.decodeHelloInner(hello)!!.nodeId)
        val roster = buf(1 + (8 + 32 + 1 + 5) + (8 + 32 + 1 + 3)) {
            put(2)
            putLong(alice.nodeId); put(alice.pub); put(5); put("alice".toByteArray())
            putLong(bob.nodeId); put(bob.pub); put(3); put("bob".toByteArray())
        }
        val g = LinkedHashMap<Int, Spec>()
        fun add(type: Int, name: String, dst: Long, fields: Map<String, Any?>, payload: ByteArray) {
            g[type] = Spec(type, name, dst, fields, payload)
        }
        add(1, "CONFIG", bob.nodeId, mapOf("note" to "fake SPS+PPS, Annex-B"), fakeConfig)
        add(2, "FRAME", bob.nodeId, mapOf("note" to "fake IDR access unit, Annex-B", "idr" to true), fakeFrame)
        add(3, "AUDIO", bob.nodeId, mapOf("note" to "fake Opus packet"), fakeOpus)
        add(4, "CHAT", broadcast, mapOf("text" to "héllo mesh"), chat)
        add(5, "MODE", bob.nodeId, mapOf("callMode" to 1), byteArrayOf(1))
        add(6, "AUDIO_CODEC", bob.nodeId, mapOf("codec" to 1), byteArrayOf(1))
        add(7, "HELLO", broadcast, mapOf("nodeId" to hexId(alice.nodeId), "version" to 3, "name" to "alice", "caps" to 3), hello)
        add(8, "HANGUP", bob.nodeId, emptyMap(), ByteArray(0))
        add(9, "BUSY", bob.nodeId, mapOf("reason" to 1, "current" to 3, "max" to 8), byteArrayOf(1, 3, 8))
        add(10, "SUBSCRIBE", bob.nodeId, mapOf("high" to listOf(hexId(bob.nodeId)), "low" to listOf(hexId(alice.nodeId))),
            buf(1 + 8 + 1 + 8) { put(1); putLong(bob.nodeId); put(1); putLong(alice.nodeId) })
        add(11, "ROSTER", broadcast, mapOf("members" to listOf("alice", "bob")), roster)
        add(12, "CALL_INVITE", broadcast, mapOf("mode" to 2, "callId" to hexId(callId)), buf(9) { put(2); putLong(callId) })
        add(13, "CALL_ACCEPT", bob.nodeId, mapOf("callId" to hexId(callId)), buf(8) { putLong(callId) })
        add(14, "CALL_LEAVE", bob.nodeId, mapOf("callId" to hexId(callId)), buf(8) { putLong(callId) })
        add(15, "VAD", bob.nodeId, mapOf("speaking" to 1, "energy" to 0x0123, "counter" to 7), buf(4) { put(1); putShort(0x0123); put(7) })
        add(16, "SPEAKER", broadcast, mapOf("nodeId" to hexId(bob.nodeId), "pinned" to 1), buf(9) { putLong(bob.nodeId); put(1) })
        add(17, "PARTICIPANTS", broadcast, mapOf("ids" to listOf(hexId(alice.nodeId), hexId(bob.nodeId))),
            buf(17) { put(2); putLong(alice.nodeId); putLong(bob.nodeId) })
        add(18, "CAM", bob.nodeId, mapOf("nodeId" to hexId(alice.nodeId), "on" to 1), buf(9) { putLong(alice.nodeId); put(1) })
        add(19, "CAM_DENIED", bob.nodeId, emptyMap(), ByteArray(0))
        add(20, "SOS", broadcast, mapOf("msgSeq" to 7, "message" to "help", "hasFix" to true), location("help", true, 7))
        add(21, "FIND_REQ", bob.nodeId, mapOf("msgSeq" to 8, "hasFix" to false), location("", false, 8))
        add(22, "FIND_RESP", bob.nodeId, mapOf("msgSeq" to 9, "hasFix" to true), location("", true, 9))
        add(23, "POSITION", broadcast, mapOf("msgSeq" to 10, "hasFix" to true), location("", true, 10))
        add(24, "SOS_ACK", bob.nodeId, emptyMap(), ByteArray(0))
        add(25, "STORE_FWD", bob.nodeId, mapOf("msgId" to msgUuid, "originId" to hexId(alice.nodeId), "innerType" to 4,
            "createdUnix" to now, "expiryMins" to 1440, "hopCount" to 0, "innerHex" to hex(chat)), storeFwd)
        add(26, "SF_ACK", bob.nodeId, mapOf("msgId" to msgUuid), uuidBytes(msgUuid))
        add(27, "GO_HEARTBEAT", broadcast, emptyMap(), ByteArray(0))
        add(28, "ELECTION_STATUS", broadcast, mapOf("battery" to 87, "visiblePeers" to 3, "charging" to 1), byteArrayOf(87, 3, 1))
        add(29, "KEYFRAME_REQUEST", bob.nodeId, emptyMap(), ByteArray(0))
        add(30, "LINK_REPORT", broadcast, mapOf("rttMs" to 42, "neighbors" to listOf(mapOf("nodeId" to hexId(bob.nodeId), "rssiDbm" to -60))),
            buf(8 + 1 + 9) { putLong(42); put(1); putLong(bob.nodeId); put((-60).toByte()) })
        add(31, "LINK_PROBE", bob.nodeId, mapOf("echoToken" to 0x1122334455667788L.toString()), buf(8) { putLong(0x1122334455667788L) })
        add(32, "LINK_PROBE_ACK", alice.nodeId, mapOf("echoToken" to 0x1122334455667788L.toString()), buf(8) { putLong(0x1122334455667788L) })
        add(33, "TREE_ASSIGN", broadcast, mapOf("genId" to 1, "nodes" to listOf(
            mapOf("nodeId" to hexId(alice.nodeId), "parent" to "8000000000000000", "ipv4" to "192.168.49.1", "port" to 8889),
            mapOf("nodeId" to hexId(bob.nodeId), "parent" to hexId(alice.nodeId), "ipv4" to "192.168.49.7", "port" to 8889))),
            buf(4 + 1 + 22 * 2) {
                putInt(1); put(2)
                putLong(alice.nodeId); putLong(Long.MIN_VALUE); put(byteArrayOf(192.toByte(), 168.toByte(), 49, 1)); putShort(8889.toShort())
                putLong(bob.nodeId); putLong(alice.nodeId); put(byteArrayOf(192.toByte(), 168.toByte(), 49, 7)); putShort(8889.toShort())
            })
        add(34, "UPLINK_STATUS", broadcast, mapOf("actualParent" to hexId(bob.nodeId), "mode" to 0), buf(9) { putLong(bob.nodeId); put(0) })
        add(35, "PHRASE", broadcast, mapOf("code" to 6, "seq" to 5), OfflineMediaTransport.PhraseCode.encode(6, 5L))
        add(36, "VOICE_NOTE_RETIRED", bob.nodeId, mapOf("note" to "retired, never sent; empty payload used to show the signed envelope"), ByteArray(0))
        add(37, "FRAME_TS", bob.nodeId, mapOf("captureMicros" to 123456789L.toString()), buf(8 + fakeFrame.size) { putLong(123456789L); put(fakeFrame) })
        add(38, "AUDIO_TS", bob.nodeId, mapOf("captureMicros" to 123456789L.toString()), buf(8 + fakeOpus.size) { putLong(123456789L); put(fakeOpus) })
        add(39, "CONFIG_LOW", broadcast, mapOf("note" to "fake SPS+PPS"), fakeConfig)
        add(40, "FRAME_LOW", broadcast, mapOf("note" to "fake IDR access unit"), fakeFrame)
        add(41, "ATTACHMENT_META", broadcast, mapOf("msgId" to msgUuid, "kind" to 2, "bodySize" to 5, "filename" to "a.jpg", "mimeType" to "image/jpeg"), metaBytes)
        add(42, "ATTACHMENT_REQUEST", alice.nodeId, mapOf("msgId" to msgUuid), uuidBytes(msgUuid))
        add(43, "ATTACHMENT_DATA", bob.nodeId, mapOf("msgId" to msgUuid, "bodyHex" to "0102030405"),
            buf(16 + 5) { put(uuidBytes(msgUuid)); put(byteArrayOf(1, 2, 3, 4, 5)) })
        return g.values.toList()
    }

    // ── limits ──────────────────────────────────────────────────────────────

    private fun baseCap(type: Int): Int = when (type) {
        4 -> 4096
        25 -> 42 + 4096 + MeshSigner.SIGNATURE_TRAILER_BYTES
        41 -> 16 + 1 + 4 + 2 + 512
        43 -> 16 + 256 * 1024
        2, 40 -> 256 * 1024
        37 -> 256 * 1024 + 8
        3 -> 4096
        38 -> 4096 + 8
        1, 39 -> 4096
        else -> 1024
    }

    private fun wireMax(type: Int) = baseCap(type) + (if (MeshSigner.isSignedType(type.toByte())) MeshSigner.SIGNATURE_TRAILER_BYTES else 0)

    /** The cap table above is transcribed from the private `maxPayloadFor`; this fails if the constants drift. */
    private fun assertCapsMatchSource() {
        val src = File(VectorFiles.dir().parentFile.parentFile, "app/src/main/java/com/opencall/relay/offline/OfflineMediaTransport.kt").readText()
        listOf(
            "MAX_CHAT_PAYLOAD_BYTES = 4096", "MAX_STORE_FWD_PAYLOAD_BYTES = 42 + MAX_CHAT_PAYLOAD_BYTES + MeshSigner.SIGNATURE_TRAILER_BYTES",
            "MAX_VIDEO_PAYLOAD_BYTES = 256 * 1024", "MAX_AUDIO_PAYLOAD_BYTES = 4096", "MAX_CONFIG_PAYLOAD_BYTES = 4096",
            "MAX_CONTROL_PAYLOAD_BYTES = 1024", "MAX_ATTACHMENT_DATA_PAYLOAD_BYTES = 16 + MAX_ATTACHMENT_BODY_BYTES",
            "MAX_ATTACHMENT_BODY_BYTES = 256 * 1024", "MAX_ATTACHMENT_META_PAYLOAD_BYTES = 16 + 1 + 4 + 2 + 512",
            "TTL_UNICAST: Byte = 8", "TTL_BROADCAST: Byte = 6"
        ).forEach { assertTrue("constant drifted: $it", src.contains(it)) }
    }

    // ── test ────────────────────────────────────────────────────────────────

    @Test
    fun `generate wire-v3 vectors`() {
        assertCapsMatchSource()
        val all = specs()
        assertEquals((1..43).toList(), all.map { it.type })

        val typeEntries = all.map { s ->
            val isSigned = MeshSigner.isSignedType(s.type.toByte())
            val ttl = ttlFor(s.dst)
            val entry = linkedMapOf<String, Any?>(
                "type" to s.type, "name" to s.name, "isSigned" to isSigned,
                "srcNodeId" to hexId(alice.nodeId), "dstNodeId" to hexId(s.dst), "ttl" to ttl,
                "fields" to s.fields, "payloadHex" to hex(s.payload),
                "envelopeHex" to hex(frame(alice.nodeId, s.dst, ttl, s.type, s.payload)),
                "wireMaxPayload" to wireMax(s.type)
            )
            if (isSigned) {
                val m = material(alice, s.dst, s.type, now, s.payload)
                val sig = alice.sign(m)
                val trailered = WireSigning.appendTrailer(s.payload, now, sig)
                val split = WireSigning.splitTrailer(trailered)!!
                assertArrayEquals(s.payload, split.innerPayload)
                assertEquals(now, split.timestampSec)
                assertTrue(MeshSigner.isWithinReplayWindow(now, split.timestampSec))
                assertTrue(OfflineIdentity.verify(alice.pub, m, split.signature))
                assertTrue(trailered.size <= wireMax(s.type))
                entry["signedFrame"] = linkedMapOf(
                    "timestamp" to now, "signedMaterialHex" to hex(m), "signatureHex" to hex(sig),
                    "trailerHex" to hex(trailered.copyOfRange(s.payload.size, trailered.size)),
                    "frameHex" to hex(frame(alice.nodeId, s.dst, ttl, s.type, trailered))
                )
            } else {
                assertTrue(s.payload.size <= wireMax(s.type))
            }
            entry
        }

        val limits = (1..44).map { t ->
            linkedMapOf<String, Any?>("type" to t, "isSigned" to MeshSigner.isSignedType(t.toByte()), "basePayloadMax" to baseCap(t), "wireMax" to wireMax(t))
        }

        val negatives = negativeVectors()

        val root = linkedMapOf<String, Any?>(
            "schema" to "ocp-wire-vectors/1",
            "wireVersion" to MeshFrame.VERSION.toInt(),
            "generatedBy" to "app/src/test/java/com/opencall/relay/vectors/WireVectorsTest.kt",
            "nowSec" to now,
            "constants" to linkedMapOf(
                "headerSize" to 23, "trailerBytes" to MeshSigner.SIGNATURE_TRAILER_BYTES,
                "replayWindowSec" to MeshSigner.REPLAY_WINDOW_SEC, "seenSignatureCapacity" to 512,
                "ttlBroadcast" to 6, "ttlUnicast" to 8,
                "broadcastId" to hexId(MeshFrame.BROADCAST_ID), "pendingId" to hexId(MeshFrame.PENDING_ID),
                "unsignedTypes" to listOf(1, 2, 3, 37, 38, 39, 40, 49)
            ),
            "identities" to linkedMapOf(
                "alice" to identityJson(alice), "bob" to identityJson(bob)
            ),
            "limits" to limits,
            "types" to typeEntries,
            "negative" to negatives
        )
        VectorFiles.write("wire-v3.json", root)
    }

    private fun identityJson(i: Ident) = linkedMapOf<String, Any?>(
        "seedHex" to hex(i.seed), "pubkeyHex" to hex(i.pub), "nodeIdHex" to hexId(i.nodeId), "nodeIdDecimal" to i.nodeId.toString()
    )

    // ── negative vectors ────────────────────────────────────────────────────

    private val rx = "app/src/main/java/com/opencall/relay/offline/OfflineMediaTransport.kt"
    private val sg = "app/src/main/java/com/opencall/relay/offline/MeshSigner.kt"

    private fun neg(
        name: String, description: String, outcome: String, reason: String, cites: List<String>,
        frames: List<ByteArray>, expectedPerFrame: List<String>? = null, extra: Map<String, Any?> = emptyMap()
    ): Map<String, Any?> {
        val m = linkedMapOf<String, Any?>(
            "name" to name, "description" to description, "nowSec" to now,
            "framesHex" to frames.map { hex(it) },
            "expectedOutcome" to outcome, "reason" to reason, "citations" to cites
        )
        if (expectedPerFrame != null) m["expectedPerFrame"] = expectedPerFrame
        m.putAll(extra)
        return m
    }

    private fun negativeVectors(): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>()
        val chat = "hello".toByteArray()
        val goodPayload = signed(alice, broadcast, 4, chat)
        val good = frame(alice.nodeId, broadcast, 6, 4, goodPayload)

        // sanity: the positive frame decodes with the production header decoder
        val h = MeshFrame.decodeHeader(DataInputStream(ByteArrayInputStream(good)))
        assertEquals(MeshFrame.VERSION, h.ver)
        assertEquals(goodPayload.size, h.length)

        out += neg("positive_signed_chat", "Control: a valid signed broadcast chat frame is accepted.", "accept", "valid",
            listOf("$rx:4663-4705", "$sg:344-399"), listOf(good))

        val wrongVer = good.copyOf().also { it[0] = 4 }
        assertTrue(MeshFrame.decodeHeader(DataInputStream(ByteArrayInputStream(wrongVer))).ver != MeshFrame.VERSION)
        out += neg("wrong_version", "Envelope version byte 4. The whole link is torn down (not retryable); payload not read.",
            "disconnect", "incompatible protocol version", listOf("$rx:4664-4671"), listOf(wrongVer))

        val ttl0 = frame(alice.nodeId, broadcast, 0, 4, goodPayload)
        out += neg("ttl_zero", "TTL 0: dropped, payload skipped, link kept.", "drop", "ttl <= 0", listOf("$rx:4677-4684"), listOf(ttl0))
        val ttlNeg = frame(alice.nodeId, broadcast, 0x80, 4, goodPayload)
        assertTrue(ttlNeg[17] < 0)
        out += neg("ttl_0x80", "TTL byte 0x80 reads as -128 (signed byte): dropped like 0.", "drop", "ttl <= 0 (signed)", listOf("$rx:4677-4684"), listOf(ttlNeg))
        val ttl1 = frame(alice.nodeId, broadcast, 1, 4, goodPayload)
        out += neg("ttl_one", "TTL 1 is accepted and delivered locally; a relay would not forward it (ttl-1 <= 0).", "accept", "delivered, not forwarded",
            listOf("$rx:4677", "$rx:5144-5148"), listOf(ttl1))

        // bad signature
        val badSigPayload = goodPayload.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        val badSplit = WireSigning.splitTrailer(badSigPayload)!!
        assertFalse(OfflineIdentity.verify(alice.pub, material(alice, broadcast, 4, now, chat), badSplit.signature))
        out += neg("bad_signature", "Last signature bit flipped.", "drop", "bad_signature", listOf("$sg:393-394", "$rx:4861-4865"),
            listOf(frame(alice.nodeId, broadcast, 6, 4, badSigPayload)))
        val wrongSigner = signed(bob, broadcast, 4, chat).let { bobTrailer ->
            // bob signs material that names alice as src
            val m = material(alice, broadcast, 4, now, chat)
            WireSigning.appendTrailer(chat, now, bob.sign(m)).also { assertEquals(bobTrailer.size, it.size) }
        }
        assertFalse(OfflineIdentity.verify(alice.pub, material(alice, broadcast, 4, now, chat), WireSigning.splitTrailer(wrongSigner)!!.signature))
        out += neg("signed_by_wrong_key", "srcId is alice but bob's key signed it.", "drop", "bad_signature", listOf("$sg:393-394"),
            listOf(frame(alice.nodeId, broadcast, 6, 4, wrongSigner)))
        out += neg("dst_not_signed_over", "Signature was made for dst=bob; the frame says dst=BROADCAST.", "drop", "bad_signature (dstId is in the signed material)",
            listOf("$sg:393-394"), listOf(frame(alice.nodeId, broadcast, 6, 4, signed(alice, bob.nodeId, 4, chat))))

        // replay
        out += neg("replayed_signature", "The same frame delivered twice: first accepted, second hits the seen-signature cache.",
            "drop", "second copy: replay rejected (signature already seen)", listOf("$sg:372-377"), listOf(good, good),
            expectedPerFrame = listOf("accept", "drop"))

        // timestamp window
        fun windowCase(name: String, ts: Long, ok: Boolean) {
            assertEquals(ok, MeshSigner.isWithinReplayWindow(now, ts))
            val p = signed(alice, broadcast, 4, chat, ts)
            out += neg(name, "Signed with timestamp ${ts - now} s relative to the receiver clock (nowSec).",
                if (ok) "accept" else "drop", if (ok) "inside +/-120 s" else "replay window exceeded",
                listOf("$sg:365-370", "$sg:186-187"), listOf(frame(alice.nodeId, broadcast, 6, 4, p)))
        }
        windowCase("timestamp_minus_120_boundary", now - 120, true)
        windowCase("timestamp_plus_120_boundary", now + 120, true)
        windowCase("timestamp_minus_121", now - 121, false)
        windowCase("timestamp_plus_121", now + 121, false)

        // missing / short trailer
        out += neg("signed_type_without_trailer", "Chat payload with no timestamp+signature trailer.", "drop", "no_signature_trailer",
            listOf("$sg:346-357"), listOf(frame(alice.nodeId, broadcast, 6, 4, chat)))
        out += neg("signed_type_67_byte_payload", "A 67-byte payload is shorter than the 68-byte trailer.", "drop", "no_signature_trailer",
            listOf("$sg:346-357", "$sg:196"), listOf(frame(alice.nodeId, broadcast, 6, 4, ByteArray(67))))
        assertNull(WireSigning.splitTrailer(ByteArray(67)))

        // unknown type
        val unknownSigned = frame(alice.nodeId, broadcast, 6, 44, signed(alice, broadcast, 44, chat))
        out += neg("unknown_type_44_signed", "Type 44 is not defined. It is signed by default, verifies, is forwarded by relays and ignored by the local dispatcher.",
            "accept", "routed; dispatchLocal logs unknown type and skips", listOf("$sg:134", "$rx:5531-5535"), listOf(unknownSigned))
        out += neg("unknown_type_44_unsigned", "Type 44 with no trailer: unknown types are signed types, so this fails verification.", "drop",
            "no_signature_trailer", listOf("$sg:134", "$sg:346-357"), listOf(frame(alice.nodeId, broadcast, 6, 44, chat)))

        // length problems
        val negLen = good.copyOf(23).also { it[19] = 0xFF.toByte(); it[20] = 0xFF.toByte(); it[21] = 0xFF.toByte(); it[22] = 0xFF.toByte() }
        assertEquals(-1, MeshFrame.decodeHeader(DataInputStream(ByteArrayInputStream(negLen))).length)
        out += neg("negative_length", "Length field 0xFFFFFFFF (-1): corrupt framing, link torn down.", "disconnect", "corrupt frame length",
            listOf("$rx:4672-4676"), listOf(negLen))
        val truncPayload = good.copyOf(23 + 5)
        out += neg("truncated_payload", "Header promises ${goodPayload.size} bytes, stream ends after 5.", "disconnect", "EOF mid-frame -> IOException -> link down",
            listOf("$rx:4692-4693", "$rx:4708-4710"), listOf(truncPayload))
        out += neg("truncated_header", "Stream ends after 10 header bytes.", "disconnect", "EOF mid-header -> IOException -> link down",
            listOf("$rx:4663", "$rx:4708-4710"), listOf(good.copyOf(10)))

        // oversize per type: header only, payload is payloadLength zero bytes (not included)
        val oversize = (1..44).map { t ->
            val max = wireMax(t)
            val hdr = frame(alice.nodeId, if (t == 7) broadcast else bob.nodeId, 8, t, ByteArray(0)).copyOf(23)
            ByteBuffer.wrap(hdr).putInt(19, max + 1)
            linkedMapOf<String, Any?>(
                "type" to t, "wireMax" to max, "headerHex" to hex(hdr), "payloadLength" to max + 1, "payloadFillHex" to "00"
            )
        }
        out += neg("oversize_payload_per_type", "For each type: header whose length is wireMax+1, followed by that many zero bytes (not stored here). " +
            "Dropped, payload skipped, link kept. The same length-minus-one frame is within the cap.", "drop", "length > maxPayloadFor(type)",
            listOf("$rx:4685-4690", "$rx:5803-5842"), emptyList(), extra = mapOf("cases" to oversize))

        // HELLO cases
        fun helloFrame(srcId: Long, payload: ByteArray, signer: Ident, sigSrc: Long = srcId) =
            frame(srcId, broadcast, 6, 7, WireSigning.appendTrailer(payload, now, signer.sign(WireSigning.buildSignedMaterial(sigSrc, broadcast, 7, now, payload))))
        val helloOk = helloFrame(alice.nodeId, helloPayload(alice.nodeId, 3, alice.pub, "alice", 3), alice)
        out += neg("hello_valid", "Control: a valid HELLO resolves the link.", "accept", "valid", listOf("$rx:4058-4106", "$sg:478-535"), listOf(helloOk))
        val helloV4Payload = helloPayload(alice.nodeId, 4, alice.pub, "alice", 3)
        assertEquals(4, MeshSigner.decodeHelloInner(helloV4Payload)!!.protocolVersion.toInt())
        out += neg("hello_payload_version_4", "Valid signature, payload version byte 4: link closed, not retryable.", "disconnect", "incompatible protocol version (hello payload)",
            listOf("$rx:4064-4071"), listOf(helloFrame(alice.nodeId, helloV4Payload, alice)))
        out += neg("hello_src_mismatch", "Envelope srcId is bob, payload nodeId is alice.", "disconnect", "envelope srcId does not match embedded nodeId",
            listOf("$sg:502-506", "$rx:4059-4062"), listOf(helloFrame(bob.nodeId, helloPayload(alice.nodeId, 3, alice.pub, "alice", 3), alice, sigSrc = bob.nodeId)))
        assertTrue(WireSigning.deriveNodeId(bob.pub) != alice.nodeId)
        out += neg("hello_pubkey_does_not_hash_to_nodeid", "nodeId is alice's, pubkey is bob's, signed by bob: signature fits the embedded key but the key does not hash to the id.",
            "disconnect", "nodeId does not match pubkey", listOf("$sg:533", "$sg:593-600"),
            listOf(helloFrame(alice.nodeId, helloPayload(alice.nodeId, 3, bob.pub, "alice", 3), bob)))
        out += neg("hello_replayed", "The same valid HELLO twice: the second fails the seen-signature check and the link is closed.", "disconnect",
            "replay rejected -> verifyHello null -> Identity verification failed", listOf("$sg:514-526", "$rx:4059-4062"), listOf(helloOk, helloOk),
            expectedPerFrame = listOf("accept", "disconnect"))
        out += neg("hello_without_trailer", "HELLO with no signature trailer.", "disconnect", "hello REJECTED no signature trailer",
            listOf("$sg:478-495", "$rx:4059-4062"), listOf(frame(alice.nodeId, broadcast, 6, 7, helloPayload(alice.nodeId, 3, alice.pub, "alice", 3))))
        out += neg("frame_before_hello", "Any non-HELLO frame on a link that has not completed HELLO is dropped (not forwarded, not dispatched).", "drop",
            "frame from unresolved link", listOf("$rx:4699-4704"), listOf(good))

        return out
    }
}
