package com.opencall.relay.offline

import com.opencall.relay.online.JsonOut
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.Base64

/**
 * B5: the wire formats around a gateway — all pure and unit-tested.
 *  - signal-server messages of the active gateway: gw_hello, gw_reach, mesh_frame
 *  - BRIDGED_MSG (50): an online "msg" envelope carried through the mesh BYTE-FOR-BYTE unchanged
 *  - twin groups: the admin-to-admin link offer/record, TWIN_LINK (46), TWIN_ROSTER (47)
 */
object GatewayWire {
    const val TYPE_TWIN_LINK: Byte = 46
    const val TYPE_TWIN_ROSTER: Byte = 47
    const val TYPE_BRIDGED_MSG: Byte = 50
    const val MAX_BRIDGED_BYTES = 64 * 1024

    class Member(val ocp: String, val nodeId: Long)

    private fun hex16(id: Long) = "%016x".format(id)

    // ── gateway <-> signal server ────────────────────────────────────────────
    fun gwHello(groupId: String, linkIds: List<String>, members: List<Member>): LinkedHashMap<String, Any?> = linkedMapOf(
        "type" to "gw_hello", "groupId" to groupId, "linkIds" to linkIds,
        "members" to members.map { linkedMapOf<String, Any?>("ocp" to it.ocp, "nodeId" to hex16(it.nodeId)) }
    )

    fun gwReach(groupId: String, members: List<Member>): LinkedHashMap<String, Any?> = linkedMapOf(
        "type" to "gw_reach", "groupId" to groupId,
        "members" to members.map { linkedMapOf<String, Any?>("ocp" to it.ocp, "nodeId" to hex16(it.nodeId)) }
    )

    /** {type:"mesh_frame", linkId, frame:<base64 raw v3 frame>} — the frame is the exact bytes, header included. */
    fun meshFrame(linkId: String, rawFrame: ByteArray): LinkedHashMap<String, Any?> =
        linkedMapOf("type" to "mesh_frame", "linkId" to linkId, "frame" to Base64.getEncoder().encodeToString(rawFrame))

    class Tunneled(val linkId: String, val raw: ByteArray)
    fun parseMeshFrame(j: JSONObject): Tunneled? {
        if (j.optString("type") != "mesh_frame") return null
        val link = j.optString("linkId"); val f = j.optString("frame")
        if (link.isEmpty() || f.isEmpty()) return null
        return try { Tunneled(link, Base64.getDecoder().decode(f)) } catch (_: Exception) { null }
    }

    /** Reach list pushed by the server for the OTHER side of a link: {type:"gw_reach", groupId:<remote>, members:[{ocp,nodeId}]}. */
    fun parseReach(j: JSONObject): Pair<String, List<Member>>? {
        if (j.optString("type") != "gw_reach") return null
        val g = j.optString("groupId"); val arr = j.optJSONArray("members") ?: return null
        val out = ArrayList<Member>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val ocp = o.optString("ocp"); val nid = o.optString("nodeId")
            if (!Regex("^ocp:[0-9a-f]{64}$").matches(ocp) || !Regex("^[0-9a-f]{16}$").matches(nid)) continue
            out.add(Member(ocp, java.math.BigInteger(nid, 16).toLong()))
        }
        return g to out
    }

    // ── BRIDGED_MSG (50) ─────────────────────────────────────────────────────
    /** The payload IS the online envelope's UTF-8 JSON, unchanged. Null if it is not a "msg" envelope or too big for the mesh. */
    fun wrapBridged(envelopeJson: String): ByteArray? {
        val b = envelopeJson.toByteArray(Charsets.UTF_8)
        if (b.size > MAX_BRIDGED_BYTES) return null
        return try { if (JSONObject(envelopeJson).optString("type") != "msg") null else b } catch (_: Exception) { null }
    }

    /** The exact envelope text, or null if the payload is not a msg envelope. */
    fun unwrapBridged(payload: ByteArray): String? {
        val s = String(payload, Charsets.UTF_8)
        return try { if (JSONObject(s).optString("type") == "msg") s else null } catch (_: Exception) { null }
    }

    // ── twin link ────────────────────────────────────────────────────────────
    private fun linkText(linkId: String, groupA: String, groupB: String) = "ocp-twin-v1|$linkId|$groupA|$groupB"

    /** One admin's half of a link, shown as a QR / link and read by the OTHER admin. It carries this group's id (= its admin's
     *  nodeId), the admin's mesh pubkey, and this group's CURRENT KEY: each side must hold the other group's key to read the
     *  frames the gateways tunnel across. The key travels only on this in-person QR/link — never through the server. */
    class Offer(val linkId: String, val groupId: String, val adminPub: ByteArray, val epoch: Int, val key: ByteArray, val sig: ByteArray? = null)
    private const val OFFER_PREFIX = "ocp-twin:"

    fun offerToken(o: Offer): String =
        OFFER_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(
            JsonOut.stringify(linkedMapOf("v" to 1, "linkId" to o.linkId, "groupId" to o.groupId,
                "adminPub" to Base64.getEncoder().encodeToString(o.adminPub), "ep" to o.epoch,
                "gk" to Base64.getEncoder().encodeToString(o.key)).also { m -> if (o.sig != null) m["sig"] = Base64.getEncoder().encodeToString(o.sig) }).toByteArray())

    fun parseOffer(token: String): Offer? = try {
        val t = token.trim()
        require(t.startsWith(OFFER_PREFIX))
        val j = JSONObject(String(Base64.getUrlDecoder().decode(t.removePrefix(OFFER_PREFIX))))
        val pub = Base64.getDecoder().decode(j.getString("adminPub"))
        val gid = j.getString("groupId")
        val key = Base64.getDecoder().decode(j.getString("gk"))
        // the group id IS the admin's nodeId, so the offer is self-certifying
        require(pub.size == 32 && key.size == 32 && gid == hex16(WireSigning.deriveNodeId(pub)) && Regex("^[0-9a-f]{16,32}$").matches(j.getString("linkId")))
        Offer(j.getString("linkId"), gid, pub, j.getInt("ep"), key, if (j.has("sig")) Base64.getDecoder().decode(j.getString("sig")) else null)
    } catch (_: Exception) { null }

    /** The completed link: both admins sign the same text with their MESH keys. */
    class Link(val linkId: String, val groupA: String, val groupB: String, val pubA: ByteArray, val pubB: ByteArray, val sigA: ByteArray, val sigB: ByteArray)

    fun signLink(linkId: String, groupA: String, groupB: String, sign: (ByteArray) -> ByteArray): ByteArray =
        sign(linkText(linkId, groupA, groupB).toByteArray())

    /** Both signatures valid AND each group id equals the nodeId of the key that signed for it. */
    fun verifyLink(l: Link): Boolean {
        val text = linkText(l.linkId, l.groupA, l.groupB).toByteArray()
        if (l.groupA != hex16(WireSigning.deriveNodeId(l.pubA)) || l.groupB != hex16(WireSigning.deriveNodeId(l.pubB))) return false
        return OfflineIdentity.verify(l.pubA, text, l.sigA) && OfflineIdentity.verify(l.pubB, text, l.sigB)
    }

    /** TWIN_LINK (46) payload: [linkIdLen u8][linkId][groupA 8][groupB 8][pubA 32][pubB 32][sigA 64][sigB 64] — plaintext, signed by the sender. */
    fun encodeLink(l: Link): ByteArray {
        val id = l.linkId.toByteArray()
        return ByteBuffer.allocate(1 + id.size + 8 + 8 + 32 + 32 + 64 + 64).put(id.size.toByte()).put(id)
            .putLong(java.math.BigInteger(l.groupA, 16).toLong()).putLong(java.math.BigInteger(l.groupB, 16).toLong())
            .put(l.pubA).put(l.pubB).put(l.sigA).put(l.sigB).array()
    }

    fun decodeLink(b: ByteArray): Link? {
        if (b.size < 1 + 1 + 16 + 64 + 128) return null
        return try {
            val buf = ByteBuffer.wrap(b)
            val n = buf.get().toInt() and 0xFF
            if (n < 1 || buf.remaining() != n + 16 + 64 + 128) return null
            val id = String(ByteArray(n).also { buf.get(it) })
            val ga = hex16(buf.long); val gb = hex16(buf.long)
            Link(id, ga, gb, ByteArray(32).also { buf.get(it) }, ByteArray(32).also { buf.get(it) }, ByteArray(64).also { buf.get(it) }, ByteArray(64).also { buf.get(it) })
        } catch (_: Exception) { null }
    }

    // ── TWIN_ROSTER (47) ─────────────────────────────────────────────────────
    /** A remote member: its mesh key, the device cert that ties it to an account, and the @username. */
    class RemoteMember(val nodeId: Long, val meshPub: ByteArray, val accountPub: ByteArray, val certIssued: Long, val certSig: ByteArray, val username: String)

    /** [remoteGroupKey] = the remote group's key, so this side can read frames the gateway tunnels in (they are encrypted under it).
     *  This TWIN_ROSTER travels inside OUR group's encryption, so the key never leaves the two groups. */
    class Roster(val linkId: String, val remoteGroupId: String, val remoteEpoch: Int, val remoteGroupKey: ByteArray, val members: List<RemoteMember>)

    fun encodeRoster(r: Roster): ByteArray {
        val id = r.linkId.toByteArray()
        var size = 1 + id.size + 8 + 4 + 32 + 1
        val names = r.members.map { it.username.toByteArray().let { n -> if (n.size > 20) n.copyOf(20) else n } }
        r.members.forEachIndexed { i, _ -> size += 8 + 32 + 32 + 4 + 64 + 1 + names[i].size }
        val buf = ByteBuffer.allocate(size).put(id.size.toByte()).put(id).putLong(java.math.BigInteger(r.remoteGroupId, 16).toLong())
            .putInt(r.remoteEpoch).put(r.remoteGroupKey).put(r.members.size.toByte())
        r.members.forEachIndexed { i, m ->
            buf.putLong(m.nodeId).put(m.meshPub).put(m.accountPub).putInt((m.certIssued and 0xFFFFFFFFL).toInt()).put(m.certSig).put(names[i].size.toByte()).put(names[i])
        }
        return buf.array()
    }

    fun decodeRoster(b: ByteArray): Roster? {
        if (b.size < 1 + 1 + 8 + 4 + 32 + 1) return null
        return try {
            val buf = ByteBuffer.wrap(b)
            val n = buf.get().toInt() and 0xFF
            val id = String(ByteArray(n).also { buf.get(it) })
            val gid = hex16(buf.long); val epoch = buf.int
            val key = ByteArray(32).also { buf.get(it) }
            val count = buf.get().toInt() and 0xFF
            val out = ArrayList<RemoteMember>()
            repeat(count) {
                val nodeId = buf.long
                val mesh = ByteArray(32).also { buf.get(it) }; val acct = ByteArray(32).also { buf.get(it) }
                val issued = buf.int.toLong() and 0xFFFFFFFFL
                val sig = ByteArray(64).also { buf.get(it) }
                val un = buf.get().toInt() and 0xFF
                out.add(RemoteMember(nodeId, mesh, acct, issued, sig, String(ByteArray(un).also { buf.get(it) })))
            }
            if (buf.remaining() != 0) null else Roster(id, gid, epoch, key, out)
        } catch (_: Exception) { null }
    }

    /** A remote member is believable only if its mesh key hashes to its nodeId AND its account key signed the device cert. */
    fun verifyRemoteMember(m: RemoteMember): Boolean {
        if (WireSigning.deriveNodeId(m.meshPub) != m.nodeId) return false
        val ocp = "ocp:" + com.opencall.relay.online.AccountCrypto.hex(m.accountPub)
        val text = com.opencall.relay.online.AccountCrypto.deviceCertText(com.opencall.relay.online.AccountCrypto.hex(m.meshPub), ocp, m.certIssued)
        return com.opencall.relay.online.AccountCrypto.verifyEd25519(m.accountPub, text, m.certSig)
    }
}
